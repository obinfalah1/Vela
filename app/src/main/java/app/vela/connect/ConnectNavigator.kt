package app.vela.connect

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.vela.connect.proto.AcceptedDestination
import app.vela.connect.proto.AckState
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Hands an authenticated destination to the map. The map (MapViewModel, "Vela Connect" block)
 * claims it and drives Vela's own link-to-directions path, so routing, route choice and the
 * Start gates are Vela's. If the map is not alive, Vela is brought to the front when Android
 * allows it ("Display over other apps"); otherwise a notification asks for one tap.
 */
object ConnectNavigator {
    /** A destination waiting for the map. Dropped after [TTL_MS] so nothing stale starts later. */
    class Request(val dest: AcceptedDestination, val autoNav: Boolean, val atMs: Long, private val reportFn: (AckState, String) -> Unit) {
        @Volatile var claimed = false
        @Volatile var finalState: AckState? = null
        fun report(state: AckState, detail: String = "") {
            if (finalState != null) return
            if (state.final) finalState = state
            // The detail can carry a routing error's text; the log keeps the state only.
            ConnectLog.i("destination ${dest.idHex.take(8)}: ${state.name}")
            ConnectPrefs.setLast(ConnectRuntime.app, label(dest), state.name, System.currentTimeMillis())
            reportFn(state, detail)
        }
        val fresh: Boolean get() = System.currentTimeMillis() - atMs < TTL_MS
    }

    const val TTL_MS = 10 * 60_000L
    private const val PICKUP_WAIT_MS = 8_000L
    private const val NOTIF_ID = 0x7e1b

    val pending = MutableStateFlow<Request?>(null)
    private val main = Handler(Looper.getMainLooper())

    fun label(d: AcceptedDestination): String =
        d.name.ifBlank { d.address }.ifBlank { "%.5f, %.5f".format(java.util.Locale.US, d.lat, d.lng) }

    /** Called on the BLE thread once a destination passed every check. */
    fun deliver(d: AcceptedDestination, report: (AckState, String) -> Unit) {
        val c = ConnectRuntime.app
        val req = Request(d, ConnectPrefs.autoNav(c), System.currentTimeMillis(), report)
        // A newer destination replaces one the map has not taken yet.
        pending.value?.takeIf { !it.claimed }?.report(AckState.ROUTE_FAILED, "replaced by a newer destination")
        pending.value = req
        main.post { bringToFront(c, req) }
    }

    /** The map takes [r]; false when it is stale or already taken. */
    @Synchronized fun claim(r: Request): Boolean {
        if (r.claimed || !r.fresh || pending.value !== r) return false
        r.claimed = true
        cancelNotification()
        return true
    }

    private fun bringToFront(c: Context, req: Request) {
        val visible = app.vela.ui.AppVisibility.foreground.value
        if (visible) {
            // the running map claims it
        } else if (ConnectPermissions.canDrawOverlays(c)) {
            val ok = runCatching { c.startActivity(launchIntent(c)) }.isSuccess
            ConnectLog.i("bring to front: ${if (ok) "started" else "refused"}")
        } else {
            ConnectLog.i("bring to front: no overlay permission")
        }
        // Whatever happened, if the map has not taken it shortly, ask for a tap instead.
        main.postDelayed({
            if (!req.claimed && pending.value === req && req.fresh) {
                notifyTap(c, req)
                req.report(AckState.NEEDS_TAP, "Vela could not come to the front by itself")
            }
        }, PICKUP_WAIT_MS)
    }

    private fun launchIntent(c: Context): Intent =
        Intent(c, app.vela.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .setAction(ACTION_OPEN)

    private fun notifyTap(c: Context, req: Request) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Vela Connect destinations", NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(c, 1, launchIntent(c), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = androidx.core.app.NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(app.vela.R.drawable.ic_nav)
            .setContentTitle("Destination from your iPhone")
            .setContentText("Tap to navigate to ${label(req.dest)}")
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_NAVIGATION)
            .setAutoCancel(true).setContentIntent(pi)
            .setTimeoutAfter(TTL_MS)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }

    private fun cancelNotification() {
        runCatching { ConnectRuntime.app.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
    }

    /** MainActivity's action when Vela Connect opens it. Carries nothing: the destination is in
     *  [pending], in this process, so no other app can start a drive through this intent. */
    const val ACTION_OPEN = "app.vela.connect.OPEN"
    private const val CHANNEL = "vela_connect_dest"
}
