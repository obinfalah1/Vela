package app.vela.connect.proto

/** PROTOCOL.md section 2: one GATT value per fragment, `[FIRST|LAST|seq6][payload]`. */
class Fragmenter {
    private var seq = 0

    /** [payload] is the bytes per fragment after the header (ATT_MTU - 4). */
    fun split(message: ByteArray, payload: Int): List<ByteArray> {
        require(payload >= 1)
        require(message.isNotEmpty() && message.size <= Proto.MAX_MESSAGE)
        val count = (message.size + payload - 1) / payload
        return List(count) { i ->
            val from = i * payload
            val chunk = message.copyOfRange(from, minOf(message.size, from + payload))
            val hdr = (if (i == 0) 0x80 else 0) or (if (i == count - 1) 0x40 else 0) or (seq and 0x3F)
            seq = (seq + 1) and 0x3F
            byteArrayOf(hdr.toByte()) + chunk
        }
    }
}

class Reassembler(private val clock: () -> Long, private val timeoutMs: Long = 5_000) {
    sealed class Result {
        object Partial : Result()
        data class Complete(val message: ByteArray) : Result()
        data class Dropped(val reason: String) : Result()
    }

    private var expected = -1 // next sequence number, -1 before the first fragment of the link
    private var buf: java.io.ByteArrayOutputStream? = null
    private var startedAt = 0L

    fun accept(fragment: ByteArray): Result {
        if (fragment.isEmpty()) return Result.Dropped("empty fragment")
        val hdr = fragment[0].toInt() and 0xFF
        val first = hdr and 0x80 != 0
        val last = hdr and 0x40 != 0
        val seq = hdr and 0x3F
        val inOrder = expected < 0 || seq == expected
        expected = (seq + 1) and 0x3F
        if (first) {
            buf = java.io.ByteArrayOutputStream(); startedAt = clock()
        } else {
            val b = buf ?: return Result.Dropped("continuation without start")
            if (!inOrder) { buf = null; return Result.Dropped("sequence gap") }
            if (clock() - startedAt > timeoutMs) { buf = null; return Result.Dropped("timeout") }
        }
        val b = buf!!
        if (b.size() + fragment.size - 1 > Proto.MAX_MESSAGE) { buf = null; return Result.Dropped("too long") }
        b.write(fragment, 1, fragment.size - 1)
        if (!last) return Result.Partial
        buf = null
        return Result.Complete(b.toByteArray())
    }
}
