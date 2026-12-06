package app.vela.connect.proto

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** Checks the car side against protocol/test-vectors.json (made by the Python reference) and the
 *  security rules of PROTOCOL.md. */
class ProtocolTest {
    private val v = JSONObject(javaClass.getResource("/velaconnect/test-vectors.json")!!.readText())
    private fun hx(o: JSONObject, k: String) = Hex.bytes(o.getString(k))

    /** Hands out queued bytes first, then zeros: makes the engine's "random" values fixed. */
    private class QueueRandom(vararg chunks: ByteArray) : SecureRandom() {
        private val q = ArrayDeque(chunks.toList())
        override fun nextBytes(bytes: ByteArray) {
            val c = q.removeFirstOrNull()
            if (c == null) bytes.fill(7) else { require(c.size == bytes.size) { "chunk ${c.size} for ${bytes.size}" }; c.copyInto(bytes) }
        }
    }

    private class MemStore(var p: PairedPhone? = null) : PairingStore {
        override fun load() = p
        override fun save(p: PairedPhone) { this.p = p }
        override fun clear() { p = null }
    }

    private val pv get() = v.getJSONObject("pairing")
    private val sv get() = v.getJSONObject("session")
    private var now = 1_765_000_000_000L

    private fun sends(out: List<CarEngine.Out>) = out.filterIsInstance<CarEngine.Out.Send>().map { it.message }
    private fun error(out: List<CarEngine.Out>) = (Msg.decode(sends(out).single()) as Msg.Error).code

    @Test fun hkdfMatchesRfc5869() {
        val h = v.getJSONObject("hkdf")
        assertEquals(h.getString("okm"), Hex.of(Crypto.hkdf(hx(h, "ikm"), hx(h, "salt"), hx(h, "info"), h.getInt("length"))))
    }

    @Test fun pairingKeysMatchVectors() {
        val phone = Crypto.keyPairFromPrivate(pv.getString("phonePriv"))
        val car = Crypto.keyPairFromPrivate(pv.getString("carPriv"))
        assertEquals(pv.getString("phonePub"), Hex.of(Crypto.encodePublic(phone.public)))
        assertEquals(pv.getString("carPub"), Hex.of(Crypto.encodePublic(car.public)))
        val z = Crypto.ecdh(car.private, Crypto.decodePublic(hx(pv, "phonePub")))
        assertEquals(pv.getString("z"), Hex.of(z))
        val k = Pairing.keys(z, hx(pv, "secret"), hx(pv, "sid"), hx(pv, "phonePub"), hx(pv, "carPub"), hx(pv, "phoneId"), hx(pv, "carId"), pv.getString("phoneName"), pv.getString("carName"))
        assertEquals(pv.getString("th"), Hex.of(k.th))
        assertEquals(pv.getString("k"), Hex.of(k.k))
        assertEquals(pv.getString("macCar"), Hex.of(k.macCar))
        assertEquals(pv.getString("macPhone"), Hex.of(k.macPhone))
    }

    /** Car engine with the vector's fixed key, ids and pairing window. */
    private fun vectorEngine(store: MemStore, enabled: () -> Boolean = { true }, vararg extraRandom: ByteArray): CarEngine {
        val e = CarEngine(
            store, QueueRandom(hx(pv, "sid"), hx(pv, "secret"), *extraRandom), { now }, { pv.getString("carName") }, enabled,
            ephemeral = { Crypto.keyPairFromPrivate(pv.getString("carPriv")) },
        )
        return e
    }

    private fun pairWithVectors(store: MemStore): CarEngine {
        // A previously paired phone holds the car id the vectors use; pairing must replace that phone.
        store.p = PairedPhone(ByteArray(16) { 9 }, "Old phone", hx(pv, "carId"), ByteArray(32) { 1 }, 0)
        val e = vectorEngine(store)
        e.openPairing()
        val c = e.connection()
        val challenge = sends(c.onMessage(hx(pv, "pairHello"))).single()
        assertEquals(pv.getString("pairChallenge"), Hex.of(challenge))
        val done = c.onMessage(hx(pv, "pairConfirm"))
        assertEquals(pv.getString("pairDone"), Hex.of(sends(done).single()))
        assertTrue(done.any { it is CarEngine.Out.Paired })
        return e
    }

    @Test fun pairingReplacesOldPhoneAndStoresKey() {
        val store = MemStore()
        val e = pairWithVectors(store)
        assertArrayEquals(hx(pv, "phoneId"), store.p!!.phoneId)
        assertArrayEquals(hx(pv, "k"), store.p!!.key)
        assertNull(e.window) // single use
        assertTrue(!e.pairingActive())
    }

    @Test fun qrTextMatchesVector() {
        val q = v.getJSONObject("qr").getJSONObject("valid")
        val w = CarEngine.PairingWindow(Hex.bytes(q.getString("sid")), Hex.bytes(q.getString("secret")), q.getLong("expiry") * 1000)
        assertEquals(q.getString("text"), CarEngine(MemStore()).qrText(w, q.getString("carName")))
    }

    @Test fun expiredWindowRefusesPairing() {
        val e = vectorEngine(MemStore())
        e.openPairing()
        now += CarEngine.PAIRING_WINDOW_MS + 1
        assertEquals(ErrorCode.PAIRING_NOT_ACTIVE, error(e.connection().onMessage(hx(pv, "pairHello"))))
    }

    @Test fun noWindowRefusesPairing() {
        assertEquals(ErrorCode.PAIRING_NOT_ACTIVE, error(vectorEngine(MemStore()).connection().onMessage(hx(pv, "pairHello"))))
    }

    @Test fun wrongConfirmationFailsAndLocksAfterFive() {
        val store = MemStore()
        val e = vectorEngine(store)
        e.openPairing()
        repeat(CarEngine.PAIRING_MAX_FAILURES) {
            val c = e.connection()
            sends(c.onMessage(hx(pv, "pairHello")))
            assertEquals(ErrorCode.PAIRING_FAILED, error(c.onMessage(Msg.PairConfirm(ByteArray(32)).encode())))
        }
        assertNull(store.p)
        assertEquals(ErrorCode.PAIRING_NOT_ACTIVE, error(e.connection().onMessage(hx(pv, "pairHello"))))
    }

    /** Engine paired with the vector phone whose next random bytes are the vector's nonceC. */
    private fun sessionEngine(store: MemStore = MemStore()): Pair<CarEngine, CarEngine.Connection> {
        store.p = PairedPhone(hx(sv, "phoneId"), "Test iPhone", hx(sv, "carId"), hx(sv, "k"), 0)
        val e = CarEngine(store, QueueRandom(hx(sv, "nonceC")), { now })
        val c = e.connection()
        assertEquals(sv.getString("helloAck"), Hex.of(sends(c.onMessage(hx(sv, "hello"))).single()))
        return e to c
    }

    @Test fun sessionKeysMatchVectors() {
        val s = Session.keys(hx(sv, "k"), hx(sv, "nonceP"), hx(sv, "nonceC"), hx(sv, "phoneId"), hx(sv, "carId"))
        assertEquals(sv.getString("kP2C"), Hex.of(s.kP2C))
        assertEquals(sv.getString("kC2P"), Hex.of(s.kC2P))
        assertEquals(sv.getString("helloMac"), Hex.of(s.helloMac))
    }

    @Test fun secureMessagesMatchVectors() {
        val s = Session.keys(hx(sv, "k"), hx(sv, "nonceP"), hx(sv, "nonceC"), hx(sv, "phoneId"), hx(sv, "carId"))
        val d = v.getJSONObject("secure").getJSONObject("destination")
        val inner = Inner.Destination(hx(d, "msgId"), d.getDouble("lat"), d.getDouble("lng"), d.getLong("createdAtMs"), d.getString("name"), d.getString("address"))
        assertEquals(d.getString("plaintext"), Hex.of(inner.encode()))
        assertEquals(d.getString("message"), Hex.of(Secure.seal(s.kP2C, Proto.DIR_P2C, 1, inner)))
        val a = v.getJSONObject("secure").getJSONObject("ack")
        val opened = Secure.open(s.kC2P, Proto.DIR_C2P, Msg.decode(hx(a, "message")) as Msg.Secure) as Inner.Ack
        assertEquals(AckState.NAV_STARTED, opened.state)
        val p = v.getJSONObject("secure").getJSONObject("pong")
        assertEquals(p.getString("message"), Hex.of(Secure.seal(s.kC2P, Proto.DIR_C2P, 2, Inner.Pong(true, true, p.getString("version")))))
    }

    @Test fun destinationIsAcceptedOnceAndDuplicatesAnswerLastState() {
        now = v.getJSONObject("secure").getJSONObject("destination").getLong("createdAtMs") + 5_000
        val (e, c) = sessionEngine()
        val msg = hx(v.getJSONObject("secure").getJSONObject("destination"), "message")
        val out = c.onMessage(msg)
        assertEquals(2, sends(out).size) // RECEIVED, VALIDATED
        val dest = out.filterIsInstance<CarEngine.Out.Destination>().single().dest
        assertEquals(38.5449, dest.lat, 0.0)
        c.ackAndRecord(dest.msgId, AckState.NAV_STARTED, "")
        // the phone resends the same message id (a retry after a lost ACK): no second start
        val keys = Session.keys(hx(sv, "k"), hx(sv, "nonceP"), hx(sv, "nonceC"), hx(sv, "phoneId"), hx(sv, "carId"))
        val plain = Inner.decode(hx(v.getJSONObject("secure").getJSONObject("destination"), "plaintext"))
        val again = c.onMessage(Secure.seal(keys.kP2C, Proto.DIR_P2C, 5, plain))
        assertTrue(again.none { it is CarEngine.Out.Destination })
        val ack = Secure.open(keys.kC2P, Proto.DIR_C2P, Msg.decode(sends(again).single()) as Msg.Secure) as Inner.Ack
        assertEquals(AckState.NAV_STARTED, ack.state)
        // and the same id in a new session of the same car gets the same answer
        assertEquals(AckState.NAV_STARTED, e.lastState(dest.idHex)!!.first)
    }

    @Test fun aNewHelloOnAnOpenLinkStartsAFreshSession() {
        now = v.getJSONObject("secure").getJSONObject("destination").getLong("createdAtMs")
        val store = MemStore(PairedPhone(hx(sv, "phoneId"), "p", hx(sv, "carId"), hx(sv, "k"), 0))
        val e = CarEngine(store, QueueRandom(ByteArray(16) { 0x11 }, hx(sv, "nonceC")), { now })
        val c = e.connection()
        // first session (the app holding the link), with another nonceC
        assertTrue(Msg.decode(sends(c.onMessage(Msg.Hello(hx(sv, "phoneId"), ByteArray(16) { 0x22 }).encode())).single()) is Msg.HelloAck)
        // second HELLO on the same link (the share sheet): the vector session, counters from 1
        assertEquals(sv.getString("helloAck"), Hex.of(sends(c.onMessage(hx(sv, "hello"))).single()))
        val out = c.onMessage(hx(v.getJSONObject("secure").getJSONObject("destination"), "message"))
        assertTrue(out.any { it is CarEngine.Out.Destination })
        // an unknown phone still cannot take over an open link
        assertEquals(ErrorCode.UNAUTHORIZED, error(c.onMessage(Msg.Hello(ByteArray(16) { 5 }, ByteArray(16)).encode())))
    }

    @Test fun replayedCounterIsRejected() {
        now = v.getJSONObject("secure").getJSONObject("destination").getLong("createdAtMs")
        val (_, c) = sessionEngine()
        val msg = hx(v.getJSONObject("secure").getJSONObject("destination"), "message")
        c.onMessage(msg)
        assertEquals(ErrorCode.MALFORMED, error(c.onMessage(msg)))
    }

    @Test fun recordedMessageDoesNotWorkInANewSession() {
        now = v.getJSONObject("secure").getJSONObject("destination").getLong("createdAtMs")
        val store = MemStore(PairedPhone(hx(sv, "phoneId"), "p", hx(sv, "carId"), hx(sv, "k"), 0))
        // the car picks a different nonceC this time
        val e = CarEngine(store, QueueRandom(ByteArray(16) { 0x55 }), { now })
        val c = e.connection()
        c.onMessage(hx(sv, "hello"))
        val out = c.onMessage(hx(v.getJSONObject("secure").getJSONObject("destination"), "message"))
        assertEquals(ErrorCode.UNAUTHORIZED, error(out))
        assertTrue(out.any { it is CarEngine.Out.Disconnect })
    }

    @Test fun tamperedCiphertextIsRejected() {
        val (_, c) = sessionEngine()
        val msg = hx(v.getJSONObject("secure").getJSONObject("destination"), "message")
        msg[msg.size - 3] = (msg[msg.size - 3].toInt() xor 1).toByte()
        assertEquals(ErrorCode.UNAUTHORIZED, error(c.onMessage(msg)))
    }

    @Test fun unknownPhoneIsUnauthorized() {
        val e = CarEngine(MemStore(PairedPhone(ByteArray(16) { 1 }, "other", ByteArray(16), ByteArray(32), 0)), clock = { now })
        assertEquals(ErrorCode.UNAUTHORIZED, error(e.connection().onMessage(hx(sv, "hello"))))
    }

    @Test fun revokedPhoneIsUnauthorized() {
        val store = MemStore()
        val (e, _) = sessionEngine(store)
        e.revoke()
        assertEquals(ErrorCode.UNAUTHORIZED, error(e.connection().onMessage(hx(sv, "hello"))))
    }

    @Test fun secureBeforeHelloIsRejected() {
        val e = CarEngine(MemStore(PairedPhone(hx(sv, "phoneId"), "p", hx(sv, "carId"), hx(sv, "k"), 0)), clock = { now })
        assertEquals(ErrorCode.UNAUTHORIZED, error(e.connection().onMessage(hx(v.getJSONObject("secure").getJSONObject("destination"), "message"))))
    }

    @Test fun pairingSurvivesRestart() {
        val store = MemStore()
        pairWithVectors(store)
        // "restart": a new engine over the same store accepts the session hello
        val e2 = CarEngine(store, QueueRandom(hx(sv, "nonceC")), { now })
        val out = e2.connection().onMessage(Msg.Hello(hx(pv, "phoneId"), hx(sv, "nonceP")).encode())
        assertTrue(Msg.decode(sends(out).single()) is Msg.HelloAck)
    }

    @Test fun staleAndInvalidDestinationsAreRefused() {
        val keys = Session.keys(hx(sv, "k"), hx(sv, "nonceP"), hx(sv, "nonceC"), hx(sv, "phoneId"), hx(sv, "carId"))
        fun send(c: CarEngine.Connection, ctr: Long, lat: Double, lng: Double, created: Long): Inner.Ack {
            val out = c.onMessage(Secure.seal(keys.kP2C, Proto.DIR_P2C, ctr, Inner.Destination(ByteArray(16) { ctr.toByte() }, lat, lng, created, "", "")))
            assertTrue(out.none { it is CarEngine.Out.Destination })
            return Secure.open(keys.kC2P, Proto.DIR_C2P, Msg.decode(sends(out).last()) as Msg.Secure) as Inner.Ack
        }
        val (_, c) = sessionEngine()
        assertEquals(AckState.INVALID, send(c, 1, 38.5, -121.7, now - CarEngine.STALE_MS - 1).state)
        assertEquals(AckState.INVALID, send(c, 2, 91.0, 0.5, now).state)
        assertEquals(AckState.INVALID, send(c, 3, 0.0, 0.0, now).state)
        assertEquals(AckState.INVALID, send(c, 4, Double.NaN, 1.0, now).state)
    }

    @Test fun disabledCarRefuses() {
        val e = CarEngine(MemStore(PairedPhone(hx(sv, "phoneId"), "p", hx(sv, "carId"), hx(sv, "k"), 0)), clock = { now }, enabled = { false })
        assertEquals(ErrorCode.DISABLED, error(e.connection().onMessage(hx(sv, "hello"))))
    }

    @Test fun malformedMessagesAreRejected() {
        val e = CarEngine(MemStore(), clock = { now })
        assertEquals(ErrorCode.MALFORMED, error(e.connection().onMessage(byteArrayOf(1))))
        assertEquals(ErrorCode.MALFORMED, error(e.connection().onMessage(byteArrayOf(1, 0x55))))
        assertEquals(ErrorCode.VERSION, error(e.connection().onMessage(byteArrayOf(2, 0x10))))
        assertEquals(ErrorCode.MALFORMED, error(e.connection().onMessage(hx(sv, "hello").copyOf(20))))
        // a hello with trailing bytes
        assertEquals(ErrorCode.MALFORMED, error(e.connection().onMessage(hx(sv, "hello") + byteArrayOf(0))))
        // a point that is not on the curve
        val e2 = CarEngine(MemStore(), QueueRandom(hx(pv, "sid"), hx(pv, "secret")), { now })
        e2.openPairing()
        val badPoint = hx(pv, "pairHello").also { it[2 + 8 + 10] = (it[2 + 8 + 10].toInt() xor 1).toByte() }
        assertEquals(ErrorCode.MALFORMED, error(e2.connection().onMessage(badPoint)))
    }

    @Test fun fragmentsMatchVectorsAndReassemble() {
        val f = v.getJSONObject("fragments")
        val msg = hx(f, "message")
        val frags = Fragmenter().split(msg, f.getInt("payload"))
        val expected = f.getJSONArray("fragments")
        assertEquals(expected.length(), frags.size)
        frags.forEachIndexed { i, b -> assertEquals(expected.getString(i), Hex.of(b)) }
        val r = Reassembler({ now })
        frags.dropLast(1).forEach { assertTrue(r.accept(it) is Reassembler.Result.Partial) }
        assertArrayEquals(msg, (r.accept(frags.last()) as Reassembler.Result.Complete).message)
    }

    @Test fun reassemblyDropsGapsTimeoutsAndOversize() {
        val msg = ByteArray(100) { it.toByte() }
        val frags = Fragmenter().split(msg, 19)
        val r = Reassembler({ now })
        r.accept(frags[0])
        assertTrue(r.accept(frags[2]) is Reassembler.Result.Dropped) // gap: fragment 1 lost
        val r2 = Reassembler({ now })
        r2.accept(frags[0]); now += 6_000
        assertTrue(r2.accept(frags[1]) is Reassembler.Result.Dropped)
        // an interrupted message is discarded by the next FIRST, and the next message still arrives
        val frag = Fragmenter()
        val a = frag.split(msg, 19); val b = frag.split(byteArrayOf(9, 9, 9), 19)
        val r3 = Reassembler({ now })
        r3.accept(a[0]); r3.accept(a[1])
        assertArrayEquals(byteArrayOf(9, 9, 9), (r3.accept(b[0]) as Reassembler.Result.Complete).message)
        val big = Fragmenter().split(ByteArray(Proto.MAX_MESSAGE) { 1 }, 200)
        val r4 = Reassembler({ now })
        big.dropLast(1).forEach { r4.accept(it) }
        assertTrue(r4.accept(byteArrayOf((0x40 or (big.size and 0x3F)).toByte()) + ByteArray(200)) is Reassembler.Result.Dropped)
    }
}
