package app.vela.connect

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostics for Vela Connect, kept so a failed test on the car can be exported and shared.
 * Lines never carry keys, nonces, coordinates or place names (Vela's location hygiene rule): only
 * events, states and error reasons. The file is capped at [MAX_LINES].
 */
object ConnectLog {
    private const val MAX_LINES = 400
    private var file: File? = null
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized fun init(c: Context) {
        if (file != null) return
        file = File(c.filesDir, "vela-connect.log").also { f ->
            if (f.exists()) runCatching { f.readLines().takeLast(MAX_LINES).forEach(lines::addLast) }
        }
    }

    @Synchronized fun i(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        android.util.Log.i("VelaConnect", msg)
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        runCatching { file?.writeText(lines.joinToString("\n", postfix = "\n")) }
    }

    @Synchronized fun text(): String = lines.joinToString("\n")

    @Synchronized fun clear() { lines.clear(); runCatching { file?.delete() } }
}
