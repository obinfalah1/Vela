package app.vela.connect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import app.vela.connect.proto.AckState
import app.vela.connect.proto.CarEngine
import app.vela.connect.proto.Fragmenter
import app.vela.connect.proto.Reassembler
import java.util.UUID

/**
 * The car end of PROTOCOL.md: a BLE GATT server with one service, advertised by UUID only. Every
 * callback is moved onto one handler thread, so the protocol engine and the notification queue
 * are never touched from two threads at once. One phone link at a time.
 */
@SuppressLint("MissingPermission") // callers check ConnectPermissions first
class ConnectBle(private val context: Context, private val engine: CarEngine, private val onDestination: (Link, app.vela.connect.proto.AcceptedDestination) -> Unit) {
    companion object {
        val SERVICE: UUID = UUID.fromString("a3c87500-8ed3-4bdf-8a39-a01bebede295")
        val RX: UUID = UUID.fromString("a3c87501-8ed3-4bdf-8a39-a01bebede295")
        val TX: UUID = UUID.fromString("a3c87502-8ed3-4bdf-8a39-a01bebede295")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** A link that has not started a session (or a pairing) by then is dropped, so a stranger
         *  in range cannot keep the paired phone out for long. Pairing and a session start take
         *  well under a second once connected. */
        const val UNAUTHENTICATED_HOLD_MS = 6_000L
    }

    private val thread = HandlerThread("vela-connect-ble").apply { start() }
    private val h = Handler(thread.looper)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var advertising = false
    @Volatile private var running = false
    private var link: Link? = null

    /** Shown on the diagnostics screen. */
    object Status {
        @Volatile var adapterOn = false
        @Volatile var advertiserAvailable: Boolean? = null
        @Volatile var multiAdvertisement: Boolean? = null
        @Volatile var gattServerOpened: Boolean? = null
        @Volatile var advertising = false
        @Volatile var advertiseError: String? = null
        @Volatile var connectedPhone: String? = null
        @Volatile var lastMtu = 23
    }

    /** One connected phone: its protocol connection, reassembly and outgoing queue. */
    inner class Link(val device: BluetoothDevice) {
        val conn: CarEngine.Connection = engine.connection()
        val reasm = Reassembler({ SystemClock.elapsedRealtime() })
        val frag = Fragmenter()
        var mtu = 23
        var subscribed = false
        val queue = ArrayDeque<ByteArray>()
        var sending = false
        var closeAfterSend = false
        val prepared = java.io.ByteArrayOutputStream()
        val connectedAt = SystemClock.elapsedRealtime()

        fun send(message: ByteArray) = h.post { enqueue(this, message) }

        /** Report a destination's progress to the phone on whatever link is open now: after a
         *  drop and a retry the phone listens on a new link, not the one that delivered it. */
        fun report(msgId: ByteArray, st: AckState, detail: String) = h.post {
            val target = link?.takeIf { it.conn.inSession }
            if (target == null) { engine.record(app.vela.connect.proto.Hex.of(msgId), st, detail); return@post }
            enqueue(target, target.conn.ackAndRecord(msgId, st, detail))
        }
    }

    fun start() = h.post {
        if (running) return@post
        running = true
        val adapter = manager?.adapter
        Status.adapterOn = adapter?.isEnabled == true
        if (adapter == null || !adapter.isEnabled) { ConnectLog.i("ble: Bluetooth is off or missing"); running = false; return@post }
        Status.multiAdvertisement = runCatching { adapter.isMultipleAdvertisementSupported }.getOrNull()
        Status.advertiserAvailable = adapter.bluetoothLeAdvertiser != null
        openServer()
        startAdvertising()
    }

    fun stop() = h.post {
        running = false
        stopAdvertising()
        link?.let { l -> runCatching { server?.cancelConnection(l.device) } }
        link = null
        runCatching { server?.close() }
        server = null
        Status.connectedPhone = null
        ConnectLog.i("ble: stopped")
    }

    fun quit() { stop(); h.post { thread.quitSafely() } }

    private fun openServer() {
        val s = runCatching { manager?.openGattServer(context, callback) }.getOrNull()
        Status.gattServerOpened = s != null
        if (s == null) { ConnectLog.i("ble: openGattServer failed"); return }
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(RX, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val t = BluetoothGattCharacteristic(TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        t.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(rx)
        service.addCharacteristic(t)
        tx = t
        if (!s.addService(service)) ConnectLog.i("ble: addService refused")
        server = s
        ConnectLog.i("ble: GATT server open")
    }

    private fun startAdvertising() {
        if (advertising || !running) return
        val adv = manager?.adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            Status.advertiseError = "This head unit has no BLE advertiser (peripheral mode unsupported)"
            ConnectLog.i("ble: no advertiser"); return
        }
        val settings = AdvertiseSettings.Builder()
            // Low latency (about every 100 ms) so the iPhone finds the car within a fraction of a
            // second; the head unit runs on car power, and it stops advertising once linked.
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true).setTimeout(0).build()
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build()
        runCatching { adv.startAdvertising(settings, data, advCallback) }
            .onFailure { Status.advertiseError = it.message; ConnectLog.i("ble: startAdvertising threw ${it.javaClass.simpleName}") }
        advertising = true
    }

    private fun stopAdvertising() {
        if (!advertising) return
        runCatching { manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback) }
        advertising = false
        Status.advertising = false
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Status.advertising = true; Status.advertiseError = null
            ConnectLog.i("ble: advertising")
        }
        override fun onStartFailure(errorCode: Int) {
            h.post { advertising = false }
            Status.advertising = false
            Status.advertiseError = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "internal error"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "BLE advertising not supported"
                else -> "error $errorCode"
            }
            ConnectLog.i("ble: advertising failed: ${Status.advertiseError}")
        }
    }

    private fun enqueue(l: Link, message: ByteArray) {
        if (link !== l) return
        val payload = (l.mtu - 4).coerceAtLeast(1)
        l.frag.split(message, payload).forEach(l.queue::addLast)
        pump(l)
    }

    private fun pump(l: Link) {
        if (l.sending || link !== l) return
        val next = l.queue.removeFirstOrNull()
        if (next == null) {
            if (l.closeAfterSend) h.postDelayed({ runCatching { server?.cancelConnection(l.device) } }, 150)
            return
        }
        val s = server ?: return
        val c = tx ?: return
        l.sending = true
        val ok = if (android.os.Build.VERSION.SDK_INT >= 33) {
            s.notifyCharacteristicChanged(l.device, c, false, next) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION") c.value = next
            @Suppress("DEPRECATION") s.notifyCharacteristicChanged(l.device, c, false)
        }
        if (!ok) {
            l.sending = false
            // The stack is busy: try again shortly rather than dropping the fragment.
            l.queue.addFirst(next)
            h.postDelayed({ pump(l) }, 30)
        }
    }

    private fun handle(l: Link, message: ByteArray) {
        val outs = l.conn.onMessage(message)
        for (o in outs) when (o) {
            is CarEngine.Out.Send -> enqueue(l, o.message)
            CarEngine.Out.Disconnect -> { l.closeAfterSend = true; pump(l) }
            is CarEngine.Out.Paired -> { ConnectLog.i("paired with a new phone"); ConnectRuntime.onPaired(o.phoneName) }
            is CarEngine.Out.Destination -> onDestination(l, o.dest)
            is CarEngine.Out.Ping -> {
                ConnectLog.i("test connection from the phone")
                enqueue(l, l.conn.pong(ConnectRuntime.navigating(), ConnectPrefs.autoNav(context), ConnectRuntime.versionName))
            }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = h.post {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (link != null && link!!.device != device) {
                    ConnectLog.i("ble: second phone link refused")
                    runCatching { server?.cancelConnection(device) }
                    return@post
                }
                link = Link(device)
                Status.connectedPhone = "connected"
                stopAdvertising()
                ConnectLog.i("ble: phone connected")
                // A link that never authenticates is not allowed to hold the car.
                val l = link
                h.postDelayed({ if (link === l && l != null && !l.conn.authenticated && !l.conn.inSession) { ConnectLog.i("ble: idle unauthenticated link closed"); runCatching { server?.cancelConnection(l.device) } } }, UNAUTHENTICATED_HOLD_MS)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (link?.device == device) {
                    link = null
                    Status.connectedPhone = null
                    ConnectLog.i("ble: phone disconnected (status $status)")
                    startAdvertising()
                }
            }
        }.let { }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = h.post {
            link?.takeIf { it.device == device }?.mtu = mtu.coerceIn(23, 517)
            Status.lastMtu = mtu
        }.let { }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) = h.post {
            val l = link?.takeIf { it.device == device }
            val ok = l != null && characteristic.uuid == RX && value != null
            if (responseNeeded) runCatching { server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, null) }
            if (!ok || l == null || value == null) return@post
            if (preparedWrite) { if (l.prepared.size() + value.size <= 4096) l.prepared.write(value); return@post }
            receive(l, value)
        }.let { }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) = h.post {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
            val l = link?.takeIf { it.device == device } ?: return@post
            val bytes = l.prepared.toByteArray(); l.prepared.reset()
            if (execute && bytes.isNotEmpty()) receive(l, bytes)
        }.let { }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) = h.post {
            if (responseNeeded) runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) }
            val l = link?.takeIf { it.device == device } ?: return@post
            if (descriptor.uuid == CCCD) l.subscribed = value?.firstOrNull()?.toInt()?.and(1) == 1
        }.let { }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) = h.post {
            val l = link?.takeIf { it.device == device }
            val v = if (l?.subscribed == true) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, v) }
        }.let { }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = h.post {
            val l = link?.takeIf { it.device == device } ?: return@post
            l.sending = false
            pump(l)
        }.let { }
    }

    private fun receive(l: Link, fragment: ByteArray) {
        when (val r = l.reasm.accept(fragment)) {
            is Reassembler.Result.Complete -> handle(l, r.message)
            is Reassembler.Result.Dropped -> ConnectLog.i("ble: fragment dropped (${r.reason})")
            Reassembler.Result.Partial -> Unit
        }
    }

    /** For diagnostics: whether the adapter can act as a BLE peripheral at all. */
    fun adapterSummary(): String {
        val a: BluetoothAdapter? = manager?.adapter
        return if (a == null) "no Bluetooth adapter" else "on=${a.isEnabled}"
    }
}
