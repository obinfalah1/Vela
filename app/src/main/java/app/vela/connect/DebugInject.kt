package app.vela.connect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import app.vela.connect.proto.AcceptedDestination

/**
 * DEBUG BUILDS ONLY: lets an emulator test hand a destination to the map exactly as
 * the BLE receiver does, without Bluetooth:
 *   adb shell am broadcast -a app.vela.connect.DEBUG_DESTINATION --ed lat 38.54 --ed lng -121.74 --es name Test
 * Release builds return before registering anything.
 */
object DebugInject {
    fun register(c: Context) {
        if (!app.vela.BuildConfig.DEBUG) return
        ContextCompat.registerReceiver(c, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val d = AcceptedDestination(
                    ByteArray(16).also { java.security.SecureRandom().nextBytes(it) },
                    intent.getDoubleExtra("lat", 0.0), intent.getDoubleExtra("lng", 0.0),
                    intent.getStringExtra("name") ?: "", "",
                )
                ConnectLog.i("debug: injected destination ${d.idHex.take(8)}")
                ConnectNavigator.deliver(d) { st, detail -> android.util.Log.i("VelaConnectTest", "ACK ${st.name} $detail") }
            }
        }, IntentFilter("app.vela.connect.DEBUG_DESTINATION"), ContextCompat.RECEIVER_EXPORTED)
        // Keystore-wrapped pairing store: save a fixed test record, then check it, also after a
        // process restart (am force-stop, start, check).
        ContextCompat.registerReceiver(c, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val store = ConnectStore(context)
                val test = app.vela.connect.proto.PairedPhone(ByteArray(16) { 1 }, "Store test", ByteArray(16) { 2 }, ByteArray(32) { (it * 7).toByte() }, 1234L)
                val result = when (intent.getStringExtra("op")) {
                    "save" -> { store.save(test); "saved" }
                    "check" -> store.load().let { p -> if (p != null && p.key.contentEquals(test.key) && p.phoneId.contentEquals(test.phoneId) && p.phoneName == test.phoneName) "match" else "no match (${p != null})" }
                    "clear" -> { store.clear(); "cleared, load=${store.load()}" }
                    else -> "?"
                }
                android.util.Log.i("VelaConnectTest", "STORE $result")
            }
        }, IntentFilter("app.vela.connect.DEBUG_STORE"), ContextCompat.RECEIVER_EXPORTED)
    }
}
