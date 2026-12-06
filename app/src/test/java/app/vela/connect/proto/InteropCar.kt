package app.vela.connect.proto

/**
 * Test-only harness: the real car protocol engine behind stdin/stdout, so the Swift test suite
 * (ios/Packages/VelaKit, InteropTests) can pair and send to it with the phone code it ships.
 * One command per line; every command's answer ends with a line "end".
 *   open                 -> "qr <text>"
 *   conn                 -> starts a new connection (a reconnect)
 *   frag <hex>           -> feeds one fragment; prints "out <hex>" per outgoing fragment
 *                           (19-byte payloads, the smallest MTU), "dest <idhex> <lat> <lng> <name>",
 *                           "paired", "ping", "disconnect"
 *   ack <idhex> <state>  -> sends an ACK on the current connection
 *   revoke               -> forgets the paired phone
 *   advance <ms>         -> moves the clock forward
 */
fun main() {
    var now = System.currentTimeMillis()
    var stored: PairedPhone? = null
    val store = object : PairingStore {
        override fun load() = stored
        override fun save(p: PairedPhone) { stored = p }
        override fun clear() { stored = null }
    }
    val engine = CarEngine(store, clock = { now }, carName = { "Interop Car" })
    var conn = engine.connection()
    var reasm = Reassembler({ now })
    val frag = Fragmenter()
    fun emit(msg: ByteArray) = frag.split(msg, 19).forEach { println("out ${Hex.of(it)}") }
    while (true) {
        val line = readLine() ?: break
        val parts = line.trim().split(" ", limit = 2)
        when (parts[0]) {
            "open" -> println("qr ${engine.qrText(engine.openPairing())}")
            "conn" -> { conn = engine.connection(); reasm = Reassembler({ now }) }
            "frag" -> when (val r = reasm.accept(Hex.bytes(parts[1]))) {
                is Reassembler.Result.Complete -> for (o in conn.onMessage(r.message)) when (o) {
                    is CarEngine.Out.Send -> emit(o.message)
                    CarEngine.Out.Disconnect -> println("disconnect")
                    is CarEngine.Out.Paired -> println("paired")
                    is CarEngine.Out.Destination -> println("dest ${o.dest.idHex} ${o.dest.lat} ${o.dest.lng} ${o.dest.name}")
                    is CarEngine.Out.Ping -> { println("ping"); emit(conn.pong(false, true, "interop")) }
                }
                is Reassembler.Result.Dropped -> println("dropped ${r.reason}")
                Reassembler.Result.Partial -> Unit
            }
            "ack" -> { val (id, st) = parts[1].split(" "); emit(conn.ackAndRecord(Hex.bytes(id), AckState.of(st.toInt())!!, "")) }
            "revoke" -> engine.revoke()
            "advance" -> now += parts[1].toLong()
        }
        println("end")
        System.out.flush()
    }
}
