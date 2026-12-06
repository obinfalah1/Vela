package app.vela.connect.proto

import java.security.KeyPair
import java.security.SecureRandom

/** The phone this car trusts. One at a time (PROTOCOL.md 4). */
data class PairedPhone(
    val phoneId: ByteArray, val phoneName: String, val carId: ByteArray, val key: ByteArray, val pairedAtMs: Long,
)

interface PairingStore {
    fun load(): PairedPhone?
    fun save(p: PairedPhone)
    fun clear()
}

private enum class State { START, PAIR_SENT, WAIT_HELLO_AFTER_PAIR, SESSION, CLOSED }

/** What a destination check decided, before Vela is asked to route. */
data class AcceptedDestination(val msgId: ByteArray, val lat: Double, val lng: Double, val name: String, val address: String) {
    val idHex: String get() = Hex.of(msgId)
}

/**
 * The car side of the protocol, free of Android so the JVM tests drive it directly. One
 * [Connection] per BLE link; the pairing window and the paired phone are shared by all of them.
 */
class CarEngine(
    private val store: PairingStore,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val carName: () -> String = { "Vela" },
    private val enabled: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    /** Test hook: a fixed ephemeral key pair instead of a fresh one. */
    private val ephemeral: () -> KeyPair = { Crypto.newKeyPair(random) },
) {
    companion object {
        const val PAIRING_WINDOW_MS = 120_000L
        const val PAIRING_MAX_FAILURES = 5
        const val STALE_MS = 30 * 60_000L
        const val DEDUP_KEEP = 32
    }

    class PairingWindow(val sid: ByteArray, val secret: ByteArray, val expiresAtMs: Long) {
        var failures = 0
        var used = false
    }

    @Volatile var window: PairingWindow? = null
        private set

    /** Last state reported per message id, newest last. Shared across connections. */
    private val seen = LinkedHashMap<String, Pair<AckState, String>>()

    fun openPairing(): PairingWindow {
        val sid = ByteArray(8).also(random::nextBytes)
        val secret = ByteArray(32).also(random::nextBytes)
        return PairingWindow(sid, secret, clock() + PAIRING_WINDOW_MS).also { window = it; log("pairing window opened") }
    }

    fun closePairing() { window = null }

    fun pairingActive(): Boolean = window?.let { !it.used && clock() < it.expiresAtMs && it.failures < PAIRING_MAX_FAILURES } == true

    fun qrText(w: PairingWindow, name: String = carName()): String =
        "velaconnect://pair?v=1&s=${B64Url.encode(w.sid)}&t=${B64Url.encode(w.secret)}&e=${w.expiresAtMs / 1000}" +
            "&n=${java.net.URLEncoder.encode(name.take(Proto.MAX_NAME), "UTF-8").replace("+", "%20")}"

    fun revoke() { store.clear(); log("pairing revoked") }

    /** Remember (or update) what was reported for [msgId]. */
    @Synchronized fun record(msgId: String, state: AckState, detail: String) {
        seen.remove(msgId)
        seen[msgId] = state to detail
        while (seen.size > DEDUP_KEEP) seen.remove(seen.keys.first())
    }

    @Synchronized fun lastState(msgId: String): Pair<AckState, String>? = seen[msgId]

    sealed class Out {
        data class Send(val message: ByteArray) : Out()
        object Disconnect : Out()
        data class Paired(val phoneName: String) : Out()
        data class Destination(val dest: AcceptedDestination) : Out()
        data class Ping(val conn: Connection) : Out()
    }

    fun connection(): Connection = Connection()

    inner class Connection internal constructor() {
        private var state = State.START

        // pairing
        private var th: ByteArray? = null
        private var kConfPhone: ByteArray? = null
        private var pendingPair: PairedPhone? = null

        // session
        private var kP2C: ByteArray? = null
        private var kC2P: ByteArray? = null
        private var recvCounter = 0L
        private var sendCounter = 0L

        val authenticated: Boolean get() = state == State.SESSION && recvCounter > 0

        private fun fail(code: ErrorCode, why: String): List<Out> {
            log("reject: $why")
            state = State.CLOSED
            return listOf(Out.Send(Msg.Error(code).encode()), Out.Disconnect)
        }

        @Synchronized fun onMessage(bytes: ByteArray): List<Out> {
            if (state == State.CLOSED) return emptyList()
            val msg = try { Msg.decode(bytes) } catch (e: Malformed) {
                return fail(if (e.message == "version") ErrorCode.VERSION else ErrorCode.MALFORMED, "malformed: ${e.message}")
            }
            if (!enabled()) return fail(ErrorCode.DISABLED, "Vela Connect is off")
            return when (msg) {
                // Pairing may also start on a link that holds a session (the iPhone app keeps one);
                // it still needs the open pairing window and the QR secret.
                is Msg.PairHello -> if (state == State.START || state == State.SESSION) pairHello(msg) else fail(ErrorCode.MALFORMED, "pair hello out of order")
                is Msg.PairConfirm -> if (state == State.PAIR_SENT) pairConfirm(msg) else fail(ErrorCode.MALFORMED, "pair confirm out of order")
                // A new HELLO on an open link starts a fresh session (new nonces, keys and counters):
                // the iPhone app can hold the link while its share sheet runs its own session on it.
                is Msg.Hello -> if (state == State.START || state == State.WAIT_HELLO_AFTER_PAIR || state == State.SESSION) hello(msg) else fail(ErrorCode.MALFORMED, "hello out of order")
                is Msg.Secure -> if (state == State.SESSION) secure(msg) else fail(ErrorCode.UNAUTHORIZED, "secure before hello")
                else -> fail(ErrorCode.MALFORMED, "unexpected ${msg::class.simpleName}")
            }
        }

        private fun pairHello(m: Msg.PairHello): List<Out> {
            val w = window
            if (w == null || !pairingActive() || !Crypto.constantTimeEquals(w.sid, m.sid)) return fail(ErrorCode.PAIRING_NOT_ACTIVE, "no matching pairing window")
            val phonePub = runCatching { Crypto.decodePublic(m.phonePub) }.getOrNull() ?: return fail(ErrorCode.MALFORMED, "bad phone key")
            val eph = ephemeral()
            val carPub = Crypto.encodePublic(eph.public)
            val carId = ByteArray(16).also(random::nextBytes).let { fresh -> store.load()?.carId ?: fresh }
            val name = fitUtf8(carName(), Proto.MAX_NAME)
            val z = Crypto.ecdh(eph.private, phonePub)
            val keys = Pairing.keys(z, w.secret, m.sid, m.phonePub, carPub, m.phoneId, carId, m.phoneName, name)
            th = keys.th; kConfPhone = keys.kConfPhone
            pendingPair = PairedPhone(m.phoneId, m.phoneName, carId, keys.k, clock())
            state = State.PAIR_SENT
            log("pairing: challenge sent")
            return listOf(Out.Send(Msg.PairChallenge(carPub, carId, name, keys.macCar).encode()))
        }

        private fun pairConfirm(m: Msg.PairConfirm): List<Out> {
            val w = window
            val expected = Crypto.hmac(kConfPhone!!, "phone".toByteArray(), th!!)
            if (w == null || !pairingActive()) return fail(ErrorCode.PAIRING_NOT_ACTIVE, "pairing window closed during pairing")
            if (!Crypto.constantTimeEquals(expected, m.macPhone)) {
                w.failures++
                return fail(ErrorCode.PAIRING_FAILED, "pairing confirmation did not verify (${w.failures}/$PAIRING_MAX_FAILURES)")
            }
            val p = pendingPair!!
            store.save(p)
            w.used = true
            window = null
            th = null; kConfPhone = null; pendingPair = null
            state = State.WAIT_HELLO_AFTER_PAIR
            log("paired")
            return listOf(Out.Send(Msg.PairDone.encode()), Out.Paired(p.phoneName))
        }

        private fun hello(m: Msg.Hello): List<Out> {
            val p = store.load()
            if (p == null || !Crypto.constantTimeEquals(p.phoneId, m.phoneId)) return fail(ErrorCode.UNAUTHORIZED, "phone not paired")
            val nonceC = ByteArray(16).also(random::nextBytes)
            val s = Session.keys(p.key, m.nonceP, nonceC, p.phoneId, p.carId)
            kP2C = s.kP2C; kC2P = s.kC2P
            recvCounter = 0; sendCounter = 0
            state = State.SESSION
            return listOf(Out.Send(Msg.HelloAck(nonceC, s.helloMac).encode()))
        }

        private fun secure(m: Msg.Secure): List<Out> {
            if (m.counter <= recvCounter) return fail(ErrorCode.MALFORMED, "replayed counter ${m.counter}")
            val inner = try { Secure.open(kP2C!!, Proto.DIR_P2C, m) } catch (e: Malformed) {
                return fail(ErrorCode.MALFORMED, "inner: ${e.message}")
            } ?: return fail(ErrorCode.UNAUTHORIZED, "message did not authenticate")
            recvCounter = m.counter
            return when (inner) {
                is Inner.Destination -> destination(inner)
                Inner.Ping -> listOf(Out.Ping(this))
                else -> fail(ErrorCode.MALFORMED, "car-bound message expected")
            }
        }

        private fun destination(d: Inner.Destination): List<Out> {
            val id = Hex.of(d.msgId)
            lastState(id)?.let { (st, detail) ->
                log("duplicate destination, answering ${st.name}")
                return listOf(Out.Send(ack(d.msgId, st, detail)))
            }
            val out = mutableListOf<Out>(Out.Send(ackAndRecord(d.msgId, AckState.RECEIVED, "")))
            val problem = Destinations.problem(d.lat, d.lng, d.createdAtMs, clock())
            if (problem != null) {
                out += Out.Send(ackAndRecord(d.msgId, AckState.INVALID, problem))
                return out
            }
            out += Out.Send(ackAndRecord(d.msgId, AckState.VALIDATED, ""))
            out += Out.Destination(AcceptedDestination(d.msgId, d.lat, d.lng, d.name.trim(), d.address.trim()))
            return out
        }

        /** An encrypted ACK on this connection, recorded for duplicate answers. */
        @Synchronized fun ackAndRecord(msgId: ByteArray, st: AckState, detail: String): ByteArray {
            record(Hex.of(msgId), st, detail)
            return ack(msgId, st, detail)
        }

        @Synchronized fun ack(msgId: ByteArray, st: AckState, detail: String): ByteArray =
            Secure.seal(kC2P!!, Proto.DIR_C2P, ++sendCounter, Inner.Ack(msgId, st, detail.take(150)))

        @Synchronized fun pong(navigating: Boolean, autoNav: Boolean, version: String): ByteArray =
            Secure.seal(kC2P!!, Proto.DIR_C2P, ++sendCounter, Inner.Pong(navigating, autoNav, version.take(60)))

        val inSession: Boolean get() = state == State.SESSION
    }
}

/** [s] cut at a character boundary so its UTF-8 form fits in [max] bytes. */
fun fitUtf8(s: String, max: Int): String {
    var t = s
    while (t.toByteArray(Charsets.UTF_8).size > max) t = t.dropLast(1)
    return t
}

object Pairing {
    class Keys(val th: ByteArray, val kConfCar: ByteArray, val kConfPhone: ByteArray, val k: ByteArray, val macCar: ByteArray, val macPhone: ByteArray)

    fun keys(
        z: ByteArray, secret: ByteArray, sid: ByteArray, phonePub: ByteArray, carPub: ByteArray,
        phoneId: ByteArray, carId: ByteArray, phoneName: String, carName: String,
    ): Keys {
        val w = Writer()
        w.bytes("VC1-pair".toByteArray()); w.bytes(sid); w.bytes(phonePub); w.bytes(carPub); w.bytes(phoneId); w.bytes(carId)
        w.str8(phoneName); w.str8(carName)
        val th = Crypto.sha256(w.done())
        val okm = Crypto.hkdf(z, secret, "VC1 pair keys".toByteArray() + th, 96)
        val kc = okm.copyOfRange(0, 32); val kp = okm.copyOfRange(32, 64); val k = okm.copyOfRange(64, 96)
        return Keys(th, kc, kp, k, Crypto.hmac(kc, "car".toByteArray(), th), Crypto.hmac(kp, "phone".toByteArray(), th))
    }
}

object Session {
    class Keys(val kP2C: ByteArray, val kC2P: ByteArray, val kAuth: ByteArray, val helloMac: ByteArray)

    fun keys(k: ByteArray, nonceP: ByteArray, nonceC: ByteArray, phoneId: ByteArray, carId: ByteArray): Keys {
        val sk = Crypto.hkdf(k, nonceP + nonceC, "VC1 session".toByteArray() + phoneId + carId, 96)
        val auth = sk.copyOfRange(64, 96)
        return Keys(sk.copyOfRange(0, 32), sk.copyOfRange(32, 64), auth, Crypto.hmac(auth, "car-hello".toByteArray(), nonceP, nonceC))
    }
}

object Destinations {
    /** Null when the destination may be routed to; otherwise the reason it may not. */
    fun problem(lat: Double, lng: Double, createdAtMs: Long, nowMs: Long): String? = when {
        !lat.isFinite() || !lng.isFinite() -> "coordinates are not numbers"
        lat < -90 || lat > 90 || lng < -180 || lng > 180 -> "coordinates out of range"
        lat == 0.0 && lng == 0.0 -> "coordinates are 0,0"
        nowMs - createdAtMs > CarEngine.STALE_MS -> "destination is older than 30 minutes"
        else -> null
    }
}
