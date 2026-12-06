package app.vela.connect

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import app.vela.connect.proto.AcceptedDestination
import app.vela.connect.proto.CarEngine
import kotlinx.coroutines.flow.MutableStateFlow

/** Process-wide holder: one protocol engine, the BLE server while the service runs, and the
 *  hand-off of destinations to the map (ConnectNavigator). */
object ConnectRuntime {
    lateinit var app: Context
        private set
    lateinit var engine: CarEngine
        private set
    var versionName = ""
        private set

    /** The phone just paired (settings shows it). */
    val pairedEvents = MutableStateFlow(0L)
    @Volatile private var ble: ConnectBle? = null
    /** Set by the map while it is alive: whether Vela is guiding right now. */
    @Volatile var navigatingProbe: () -> Boolean = { false }

    fun init(c: Context) {
        if (::app.isInitialized) return
        app = c.applicationContext
        ConnectLog.init(app)
        versionName = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
        engine = CarEngine(
            ConnectStore(app), carName = { ConnectPrefs.carName(app) }, enabled = { ConnectPrefs.enabled(app) },
            log = { ConnectLog.i("protocol: $it") },
        )
        DebugInject.register(app)
        if (ConnectPrefs.enabled(app)) ConnectService.start(app)
    }

    fun navigating(): Boolean = runCatching { navigatingProbe() }.getOrDefault(false)

    fun onPaired(phoneName: String) { pairedEvents.value = System.currentTimeMillis(); ConnectLog.i("pairing stored") }

    internal fun attach(b: ConnectBle?) { ble = b }
    fun bleRunning(): Boolean = ble != null

    fun onDestination(link: ConnectBle.Link, d: AcceptedDestination) {
        ConnectLog.i("destination received (${d.idHex.take(8)})")
        ConnectNavigator.deliver(d) { state, detail -> link.report(d.msgId, state, detail) }
    }
}

object ConnectPermissions {
    /** Runtime Bluetooth permissions the server needs on this Android version. */
    fun needed(): Array<String> = if (Build.VERSION.SDK_INT >= 31)
        arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    fun granted(c: Context) = needed().all { ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED }

    /** "Display over other apps": what lets Vela come to the front by itself (Android 10+). */
    fun canDrawOverlays(c: Context) = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(c)
}

/**
 * Keeps the BLE server alive while Vela Connect is on, also when another app is on screen and
 * after the car restarts. Type connectedDevice: allowed from BOOT_COMPLETED (Android 15 blocks
 * other types there) once the Bluetooth permission is granted.
 */
class ConnectService : Service() {
    private var ble: ConnectBle? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** Bluetooth often comes up after the car has booted, and can be toggled: follow it. */
    private val btState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                android.bluetooth.BluetoothAdapter.STATE_ON -> { ConnectLog.i("service: Bluetooth turned on"); ble?.stop(); ble?.start() }
                android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF -> { ConnectLog.i("service: Bluetooth turning off"); ble?.stop() }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ConnectRuntime.init(this)
        ContextCompat.registerReceiver(this, btState, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !ConnectPrefs.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        if (!ConnectPermissions.granted(this)) {
            ConnectLog.i("service: Bluetooth permission missing, not starting")
            stopSelf(); return START_NOT_STICKY
        }
        val started = runCatching {
            val n = notification()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIF_ID, n)
        }
        if (started.isFailure) {
            ConnectLog.i("service: startForeground refused (${started.exceptionOrNull()?.javaClass?.simpleName})")
            stopSelf(); return START_NOT_STICKY
        }
        if (ble == null) {
            ble = ConnectBle(this, ConnectRuntime.engine, ConnectRuntime::onDestination).also { it.start(); ConnectRuntime.attach(it) }
            ConnectLog.i("service: started")
        } else if (intent?.action == ACTION_RESTART) {
            ble?.stop(); ble?.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(btState) }
        ble?.quit(); ble = null
        ConnectRuntime.attach(null)
        ConnectLog.i("service: stopped")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Vela Connect", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        }
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(app.vela.R.drawable.ic_nav)
            .setContentTitle("Vela Connect")
            .setContentText("Ready for destinations from your iPhone")
            .setOngoing(true).setSilent(true).setContentIntent(open)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
            .build()
    }

    companion object {
        const val CHANNEL = "vela_connect"
        const val NOTIF_ID = 0x7e1a
        const val ACTION_STOP = "app.vela.connect.STOP"
        const val ACTION_RESTART = "app.vela.connect.RESTART"

        fun start(c: Context, restart: Boolean = false) {
            if (!ConnectPermissions.granted(c)) { ConnectLog.i("service: permission missing"); return }
            runCatching { ContextCompat.startForegroundService(c, Intent(c, ConnectService::class.java).setAction(if (restart) ACTION_RESTART else null)) }
                .onFailure { ConnectLog.i("service: start refused (${it.javaClass.simpleName})") }
        }

        fun stop(c: Context) { c.stopService(Intent(c, ConnectService::class.java)) }
    }
}

/** The car started, or this build was updated: bring the receiver back if it was on. */
class ConnectBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                ConnectRuntime.init(context)
                if (ConnectPrefs.enabled(context)) { ConnectLog.i("boot: starting receiver"); ConnectService.start(context) }
            }
        }
    }
}
