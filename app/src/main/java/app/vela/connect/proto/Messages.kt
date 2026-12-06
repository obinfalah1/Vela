package app.vela.connect.proto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Wire format of PROTOCOL.md section 3. Every decoder throws [Malformed] on anything off-spec. */
class Malformed(msg: String) : Exception(msg)

object Proto {
    const val VERSION: Byte = 1
    const val MAX_MESSAGE = 2048
    const val MAX_NAME = 48
    const val MAX_DEST_NAME = 200
    const val MAX_DEST_ADDRESS = 300

    const val T_PAIR_HELLO: Byte = 0x01
    const val T_PAIR_CHALLENGE: Byte = 0x02
    const val T_PAIR_CONFIRM: Byte = 0x03
    const val T_PAIR_DONE: Byte = 0x04
    const val T_HELLO: Byte = 0x10
    const val T_HELLO_ACK: Byte = 0x11
    const val T_SECURE: Byte = 0x20
    const val T_ERROR: Byte = 0x7F

    const val I_DESTINATION: Byte = 0x01
    const val I_PING: Byte = 0x02
    const val I_ACK: Byte = 0x81.toByte()
    const val I_PONG: Byte = 0x82.toByte()

    const val DIR_P2C: Byte = 0x50
    const val DIR_C2P: Byte = 0x43
}

enum class ErrorCode(val code: Int) {
    UNAUTHORIZED(1), MALFORMED(2), PAIRING_NOT_ACTIVE(3), PAIRING_FAILED(4), DISABLED(5), VERSION(6);
    companion object { fun of(c: Int) = entries.firstOrNull { it.code == c } }
}

enum class AckState(val code: Int) {
    RECEIVED(1), VALIDATED(2), ROUTE_STARTED(3), NAV_STARTED(4), ROUTE_FAILED(5), UNAUTHORIZED(6),
    INVALID(7), NEEDS_TAP(8), SHOWN(9),
    /** Given to the car's Vela app, which could not confirm guidance itself (protocol 1.1). */
    HANDED_OFF(10);
    /** No later state follows this one. */
    val final: Boolean get() = this in setOf(NAV_STARTED, ROUTE_FAILED, UNAUTHORIZED, INVALID, NEEDS_TAP, SHOWN, HANDED_OFF)
    companion object { fun of(c: Int) = entries.firstOrNull { it.code == c } }
}

sealed class Msg {
    data class PairHello(val sid: ByteArray, val phonePub: ByteArray, val phoneId: ByteArray, val phoneName: String) : Msg()
    data class PairChallenge(val carPub: ByteArray, val carId: ByteArray, val carName: String, val macCar: ByteArray) : Msg()
    data class PairConfirm(val macPhone: ByteArray) : Msg()
    object PairDone : Msg()
    data class Hello(val phoneId: ByteArray, val nonceP: ByteArray) : Msg()
    data class HelloAck(val nonceC: ByteArray, val mac: ByteArray) : Msg()
    data class Secure(val counter: Long, val sealed: ByteArray) : Msg()
    data class Error(val code: ErrorCode) : Msg()

    fun encode(): ByteArray {
        val w = Writer()
        w.u8(Proto.VERSION.toInt())
        when (this) {
            is PairHello -> { w.u8(1); w.raw(sid, 8); w.raw(phonePub, 65); w.raw(phoneId, 16); w.str8(phoneName) }
            is PairChallenge -> { w.u8(2); w.raw(carPub, 65); w.raw(carId, 16); w.str8(carName); w.raw(macCar, 32) }
            is PairConfirm -> { w.u8(3); w.raw(macPhone, 32) }
            PairDone -> w.u8(4)
            is Hello -> { w.u8(0x10); w.raw(phoneId, 16); w.raw(nonceP, 16) }
            is HelloAck -> { w.u8(0x11); w.raw(nonceC, 16); w.raw(mac, 32) }
            is Secure -> { w.u8(0x20); w.u32(counter); w.bytes(sealed) }
            is Error -> { w.u8(0x7F); w.u8(code.code) }
        }
        return w.done()
    }

    companion object {
        fun decode(b: ByteArray): Msg {
            if (b.size < 2) throw Malformed("short")
            if (b.size > Proto.MAX_MESSAGE) throw Malformed("too long")
            val r = Reader(b)
            if (r.u8() != Proto.VERSION.toInt()) throw Malformed("version")
            val m = when (r.u8()) {
                0x01 -> PairHello(r.raw(8), r.raw(65), r.raw(16), r.str8(Proto.MAX_NAME))
                0x02 -> PairChallenge(r.raw(65), r.raw(16), r.str8(Proto.MAX_NAME), r.raw(32))
                0x03 -> PairConfirm(r.raw(32))
                0x04 -> PairDone
                0x10 -> Hello(r.raw(16), r.raw(16))
                0x11 -> HelloAck(r.raw(16), r.raw(32))
                0x20 -> {
                    val c = r.u32()
                    val rest = r.rest()
                    if (rest.size < 17) throw Malformed("secure too short")
                    Secure(c, rest)
                }
                0x7F -> Error(ErrorCode.of(r.u8()) ?: throw Malformed("error code"))
                else -> throw Malformed("type")
            }
            if (m !is Secure) r.end()
            return m
        }
    }
}

sealed class Inner {
    data class Destination(
        val msgId: ByteArray, val lat: Double, val lng: Double, val createdAtMs: Long,
        val name: String, val address: String,
    ) : Inner()
    object Ping : Inner()
    data class Ack(val msgId: ByteArray, val state: AckState, val detail: String) : Inner()
    data class Pong(val navigating: Boolean, val autoNav: Boolean, val version: String) : Inner()

    fun encode(): ByteArray {
        val w = Writer()
        when (this) {
            is Destination -> {
                w.u8(0x01); w.raw(msgId, 16); w.f64(lat); w.f64(lng); w.i64(createdAtMs)
                w.str16(name, Proto.MAX_DEST_NAME); w.str16(address, Proto.MAX_DEST_ADDRESS)
            }
            Ping -> w.u8(0x02)
            is Ack -> { w.u8(0x81); w.raw(msgId, 16); w.u8(state.code); w.str16(detail, 300) }
            is Pong -> { w.u8(0x82); w.u8((if (navigating) 1 else 0) or (if (autoNav) 2 else 0)); w.str8(version) }
        }
        return w.done()
    }

    companion object {
        fun decode(b: ByteArray): Inner {
            val r = Reader(b)
            val m = when (r.u8()) {
                0x01 -> Destination(r.raw(16), r.f64(), r.f64(), r.i64(), r.str16(Proto.MAX_DEST_NAME), r.str16(Proto.MAX_DEST_ADDRESS))
                0x02 -> Ping
                0x81 -> Ack(r.raw(16), AckState.of(r.u8()) ?: throw Malformed("state"), r.str16(300))
                0x82 -> { val f = r.u8(); Pong(f and 1 != 0, f and 2 != 0, r.str8(64)) }
                else -> throw Malformed("inner type")
            }
            r.end()
            return m
        }
    }
}

/** AES-GCM framing of SECURE messages (PROTOCOL.md 5). */
object Secure {
    fun nonce(dir: Byte, counter: Long): ByteArray =
        ByteBuffer.allocate(12).put(dir).put(0).put(0).put(0).putLong(counter).array()

    fun aad(counter: Long): ByteArray =
        ByteBuffer.allocate(6).put(Proto.VERSION).put(Proto.T_SECURE).putInt(counter.toInt()).array()

    fun seal(key: ByteArray, dir: Byte, counter: Long, inner: Inner): ByteArray =
        Msg.Secure(counter, Crypto.sealGcm(key, nonce(dir, counter), aad(counter), inner.encode())).encode()

    /** Null when the message does not authenticate. Throws [Malformed] when it does but is off-spec. */
    fun open(key: ByteArray, dir: Byte, m: Msg.Secure): Inner? =
        Crypto.openGcm(key, nonce(dir, m.counter), aad(m.counter), m.sealed)?.let { Inner.decode(it) }
}

internal class Writer {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = out.write(v and 0xFF)
    fun u16(v: Int) { u8(v shr 8); u8(v) }
    fun u32(v: Long) { for (s in 24 downTo 0 step 8) u8((v shr s).toInt()) }
    fun i64(v: Long) { for (s in 56 downTo 0 step 8) u8((v shr s).toInt()) }
    fun f64(v: Double) = i64(java.lang.Double.doubleToRawLongBits(v))
    fun raw(b: ByteArray, len: Int) { require(b.size == len) { "field length" }; out.write(b) }
    fun bytes(b: ByteArray) = out.write(b)
    fun str8(s: String) { val b = s.toByteArray(Charsets.UTF_8); require(b.size <= 255); u8(b.size); out.write(b) }
    fun str16(s: String, max: Int) { val b = s.toByteArray(Charsets.UTF_8); require(b.size <= max) { "string too long" }; u16(b.size); out.write(b) }
    fun done(): ByteArray = out.toByteArray()
}

internal class Reader(private val b: ByteArray) {
    private var i = 0
    private fun need(n: Int) { if (i + n > b.size) throw Malformed("truncated") }
    fun u8(): Int { need(1); return b[i++].toInt() and 0xFF }
    fun u16(): Int = (u8() shl 8) or u8()
    fun u32(): Long { var v = 0L; repeat(4) { v = (v shl 8) or u8().toLong() }; return v }
    fun i64(): Long { var v = 0L; repeat(8) { v = (v shl 8) or u8().toLong() }; return v }
    fun f64(): Double = java.lang.Double.longBitsToDouble(i64())
    fun raw(n: Int): ByteArray { need(n); return b.copyOfRange(i, i + n).also { i += n } }
    fun str8(max: Int): String { val n = u8(); if (n > max) throw Malformed("string"); return utf8(raw(n)) }
    fun str16(max: Int): String { val n = u16(); if (n > max) throw Malformed("string"); return utf8(raw(n)) }
    fun rest(): ByteArray = b.copyOfRange(i, b.size).also { i = b.size }
    fun end() { if (i != b.size) throw Malformed("trailing bytes") }
    private fun utf8(x: ByteArray): String {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return runCatching { dec.decode(ByteBuffer.wrap(x)).toString() }.getOrElse { throw Malformed("utf8") }
    }
}

object Hex {
    fun of(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun bytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

object B64Url {
    fun encode(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun decode(s: String): ByteArray? = runCatching { java.util.Base64.getUrlDecoder().decode(s) }.getOrNull()
}
