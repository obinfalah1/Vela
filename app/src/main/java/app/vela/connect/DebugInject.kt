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
    }
}
