package tvremote.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProtocolTest {

    @Test
    fun `protobuf round trip`() {
        val bytes = ProtoWriter()
            .int(1, 2).int(2, 200).int(3, -1)
            .message(10) { string(1, "atvremote"); string(2, "Téléphone") }
            .bytes(40, byteArrayOf(1, 2, 3))
            .toByteArray()
        val msg = ProtoMessage.parse(bytes)
        assertEquals(2, msg.int(1))
        assertEquals(200, msg.int(2))
        assertEquals(-1, msg.int(3))
        assertEquals("Téléphone", msg.message(10)?.string(2))
        assertContentEquals(byteArrayOf(1, 2, 3), msg.bytes(40))
    }

    @Test
    fun `known encoding`() {
        // protocol_version=2, status=200 -> 08 02 10 c8 01
        assertContentEquals(
            byteArrayOf(0x08, 0x02, 0x10, 0xC8.toByte(), 0x01),
            ProtoWriter().int(1, 2).int(2, 200).toByteArray(),
        )
    }

    @Test
    fun `framing round trip with long message`() {
        val payload = ByteArray(300) { it.toByte() }
        val out = ByteArrayOutputStream()
        Framing.write(out, payload)
        assertEquals(302, out.size()) // 2-byte varint length
        assertContentEquals(payload, Framing.read(ByteArrayInputStream(out.toByteArray())))
    }

    @Test
    fun `identity survives pkcs12`() {
        val id = ClientIdentity.generate()
        val back = ClientIdentity.fromPkcs12(id.toPkcs12())
        assertEquals(id.certificate, back.certificate)
        assertContentEquals(id.privateKey.encoded, back.privateKey.encoded)
    }

    @Test
    fun `sharp infrared frames`() {
        val power = SharpIr.patternFor(KeyCodes.POWER)!!
        assertEquals(67, power.size)
        assertEquals(listOf(9000, 4500), power.take(2))
        // Decode the 32 bits back: 00 7F 0A F5, least significant bit first.
        val bits = (0 until 32).map { power[3 + 2 * it] > 1000 }
        val bytes = bits.chunked(8).map { byte -> byte.foldIndexed(0) { i, acc, on -> if (on) acc or (1 shl i) else acc } }
        assertEquals(listOf(0x00, 0x7F, 0x0A, 0xF5), bytes)
        assertEquals(null, SharpIr.patternFor(KeyCodes.HOME))
    }

    @Test
    fun `text diff`() {
        assertEquals(0 to "abc", LiveText.diff("", "abc"))
        assertEquals(0 to "d", LiveText.diff("abc", "abcd"))
        assertEquals(2 to "", LiveText.diff("abcd", "ab"))
        assertEquals(2 to "Xcd", LiveText.diff("abcd", "abXcd"))
        assertEquals(1 to "😃", LiveText.diff("a😀", "a😃")) // emoji: one character, two chars in Java
    }

    private fun eventually(timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met in time" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `pairing then remote session against a fake TV`() {
        val tv = FakeTv()
        try {
            val phone = ClientIdentity.generate()

            // Wrong code is rejected locally, the connection stays usable.
            PairingClient("127.0.0.1", phone, "Test", tv.pairingPort).use { pairing ->
                pairing.start()
                val code = tv.code.poll(5, TimeUnit.SECONDS)!!
                val wrong = (if (code[0] == '0') "1" else "0") + code.substring(1)
                assertFailsWith<InvalidCodeException> { pairing.finish(wrong) }
                pairing.finish(code)
            }
            assertTrue(tv.isPaired(phone))

            val keys = CopyOnWriteArrayList<Int>()
            tv.onKey = { keys += it }
            val ready = CountDownLatch(1)
            val volume = CountDownLatch(1)
            val app = CountDownLatch(1)
            var tvInfo: TvInfo? = null
            var remoteRef: RemoteClient? = null
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            val live = LiveText(scope, kotlinx.coroutines.Dispatchers.IO, { remoteRef })
            live.start()
            val remote = RemoteClient("127.0.0.1", phone, object : RemoteListener {
                override fun onReady(info: TvInfo) { tvInfo = info; ready.countDown() }
                override fun onVolumeChanged(volume: VolumeInfo) {
                    if (volume.level == 12 && volume.max == 100) volumeLatch.countDown()
                }
                override fun onTextField(value: String?, label: String?, newField: Boolean) =
                    live.onTvField(value, label, newField)
                override fun onCurrentApp(packageName: String) {
                    if (packageName == "org.smarttube.stable") appLatch.countDown()
                }
                private val volumeLatch = volume
                private val appLatch = app
            }, tv.remotePort)
            remote.connect()
            remoteRef = remote
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertEquals(TvInfo("FakeTV", "Sharp", "5.0"), tvInfo)
            remote.sendKey(KeyCodes.VOLUME_UP)
            remote.sendKey(KeyCodes.HOME)
            assertTrue(volume.await(5, TimeUnit.SECONDS))
            tv.awaitKeys(2)
            assertEquals(listOf(KeyCodes.VOLUME_UP, KeyCodes.HOME), keys.toList())
            // The ping answer comes from the reader thread: give it a moment.
            val deadline = System.currentTimeMillis() + 5000
            while (tv.pongs.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(tv.pongs.get() >= 1)
            assertEquals(RemoteClient.WANTED_FEATURES.toLong(), tv.configuredFeatures)
            assertEquals(0L, tv.configuredFeatures and 8L) // no voice

            // Text goes through the input method, addressed to the focused field.
            assertTrue(app.await(5, TimeUnit.SECONDS))
            remote.sendText("Héllo ça")
            assertEquals(listOf<Any?>(5L, 9L, 1L, 8L, 8L, "Héllo ça"), tv.typed.poll(5, TimeUnit.SECONDS))

            // Live text: the TV's echo shows on the phone...
            eventually { live.text.value == "Héllo ça" }
            assertEquals("Rechercher", live.label.value)
            // ...typing on the phone, slowly then quickly, reaches the TV...
            live.onPhoneEdit("Héllo ça v"); live.onPhoneEdit("Héllo ça va")
            eventually { tv.fieldText() == "Héllo ça va" }
            for (end in " bien ? 😀".indices) live.onPhoneEdit("Héllo ça va" + " bien ? 😀".substring(0, end + 1))
            eventually { tv.fieldText() == "Héllo ça va bien ? 😀" && live.text.value == "Héllo ça va bien ? 😀" }
            // ...deleting too...
            live.onPhoneEdit("Héllo")
            eventually { tv.fieldText() == "Héllo" && live.text.value == "Héllo" }
            live.onPhoneEdit("Hello")
            eventually { tv.fieldText() == "Hello" }
            // ...and what is typed on the TV shows on the phone.
            tv.typeOnTv("Bonjour")
            eventually { live.text.value == "Bonjour" }
            live.onPhoneEdit("")
            eventually { tv.fieldText() == "" && live.text.value == "" }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            remote.close()

            // An unknown phone is refused.
            val stranger = ClientIdentity.generate()
            assertFailsWith<NotPairedException> {
                RemoteClient("127.0.0.1", stranger, object : RemoteListener {}, tv.remotePort).connect()
            }
        } finally {
            tv.close()
        }
    }
}

/**
 * Minimal stand-in for an Android TV, written independently of the client code
 * (secret computed from hex strings, the way the reference implementations do).
 */
private class FakeTv : AutoCloseable {
    private val identity = ClientIdentity.generate("FakeTV")
    private val ctx = identity.sslContext()
    private val pairing = (ctx.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket)
        .apply { needClientAuth = true }
    private val remote = (ctx.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket)
        .apply { needClientAuth = true }
    private val paired = CopyOnWriteArrayList<BigInteger>()
    val code = java.util.concurrent.LinkedBlockingQueue<String>()
    val pongs = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var onKey: (Int) -> Unit = {}
    @Volatile var configuredFeatures = -1L
    val typed = java.util.concurrent.LinkedBlockingQueue<List<Any?>>()
    private val keyCount = java.util.concurrent.Semaphore(0)

    val pairingPort get() = pairing.localPort
    val remotePort get() = remote.localPort

    fun isPaired(id: ClientIdentity) = (id.certificate.publicKey as RSAPublicKey).modulus in paired

    fun awaitKeys(n: Int) = check(keyCount.tryAcquire(n, 5, TimeUnit.SECONDS))

    init {
        thread(isDaemon = true) { while (!pairing.isClosed) runCatching { servePairing(pairing.accept() as SSLSocket) } }
        thread(isDaemon = true) {
            while (!remote.isClosed) {
                val s = runCatching { remote.accept() as SSLSocket }.getOrNull() ?: continue
                thread(isDaemon = true) { runCatching { serveRemote(s) } }
            }
        }
    }

    private fun reply(s: SSLSocket, body: ProtoWriter.() -> Unit) =
        Framing.write(s.outputStream, ProtoWriter().int(1, 2).int(2, 200).apply(body).toByteArray())

    private fun servePairing(s: SSLSocket) = s.use {
        val clientKey = s.session.peerCertificates.first().publicKey as RSAPublicKey
        val serverKey = identity.certificate.publicKey as RSAPublicKey
        var expected = ""
        while (true) {
            val m = ProtoMessage.parse(Framing.read(s.inputStream))
            check(m.int(1) == 2L && m.int(2) == 200L)
            when {
                m.has(10) -> reply(s) { message(11) { string(1, "FakeTV") } }
                m.has(20) -> {
                    val enc = m.message(20)!!.messages(1).single()
                    check(enc.int(1) == 3L && enc.int(2) == 6L)
                    reply(s) { message(20) { message(2) { int(1, 3); int(2, 6) }; int(3, 1) } }
                }
                m.has(30) -> {
                    check(m.message(30)!!.int(2) == 1L)
                    reply(s) { message(31) {} }
                    // Pick a random 4-hex suffix, derive the checksum byte, "display" the code.
                    val suffix = "%04X".format(java.util.Random().nextInt(0x10000))
                    val hash = hash(clientKey, serverKey, suffix)
                    expected = "%02X".format(hash[0].toInt() and 0xFF) + suffix
                    code.put(expected)
                }
                m.has(40) -> {
                    val secret = m.message(40)!!.bytes(1)!!
                    if (secret.contentEquals(hash(clientKey, serverKey, expected.substring(2)))) {
                        paired += clientKey.modulus
                        reply(s) { message(41) { bytes(1, secret) } }
                    } else {
                        Framing.write(s.outputStream, ProtoWriter().int(1, 2).int(2, 402).toByteArray())
                    }
                    return
                }
            }
        }
    }

    private fun hash(client: RSAPublicKey, server: RSAPublicKey, suffix: String): ByteArray {
        fun hex(s: String) = BigInteger(s, 16).toByteArray().let { if (it[0] == 0.toByte() && it.size * 2 > s.length) it.copyOfRange(1, it.size) else it }
        val d = MessageDigest.getInstance("SHA-256")
        d.update(hex(client.modulus.toString(16).uppercase()))
        d.update(hex("0" + client.publicExponent.toString(16).uppercase()))
        d.update(hex(server.modulus.toString(16).uppercase()))
        d.update(hex("0" + server.publicExponent.toString(16).uppercase()))
        d.update(hex(suffix).let { b -> ByteArray(suffix.length / 2 - b.size) + b })
        return d.digest()
    }

    // The focused text field: edits are appended at the end; each change renumbers the
    // field and is echoed with the full content (what real TVs do).
    private val fieldLock = Any()
    val field = StringBuilder()
    private var fieldCounter = 9L
    @Volatile private var remoteOut: java.io.OutputStream? = null

    private fun sendRemote(w: ProtoWriter) = synchronized(fieldLock) { Framing.write(remoteOut!!, w.toByteArray()) }

    private fun echoField() {
        Thread.sleep(30) // the TV takes a moment
        synchronized(fieldLock) {
            fieldCounter++
            val text = field.toString()
            val len = text.codePointCount(0, text.length)
            sendRemote(ProtoWriter().message(22) {
                message(2) { int(1, fieldCounter); string(2, text); int(3, len); int(4, len); string(6, "Rechercher") }
            })
        }
    }

    /** The user types on the TV itself (on-screen keyboard). */
    fun typeOnTv(text: String) {
        synchronized(fieldLock) { field.setLength(0); field.append(text) }
        echoField()
    }

    fun fieldText() = synchronized(fieldLock) { field.toString() }

    private fun serveRemote(s: SSLSocket) = s.use {
        val clientKey = s.session.peerCertificates.first().publicKey as RSAPublicKey
        if (clientKey.modulus !in paired) return
        remoteOut = s.outputStream
        fun send(w: ProtoWriter) = sendRemote(w)
        // Advertise every feature, voice included: the client must not ask for voice.
        send(ProtoWriter().message(1) { int(1, 1023); message(2) { string(1, "FakeTV"); string(2, "Sharp"); string(6, "5.0") } })
        configuredFeatures = ProtoMessage.parse(Framing.read(s.inputStream)).message(1)!!.int(1)
        send(ProtoWriter().message(2) { int(1, 1023) })
        check(ProtoMessage.parse(Framing.read(s.inputStream)).has(2))
        // A search field gets focus in an app.
        send(ProtoWriter().message(20) {
            message(1) { int(1, 5); string(12, "org.smarttube.stable") }
            message(2) { int(1, 9) }
        })
        send(ProtoWriter().message(8) { int(1, 7); int(2, 1) })
        send(ProtoWriter().message(50) { int(6, 100); int(7, 12); bool(8, false) })
        while (true) {
            val m = ProtoMessage.parse(Framing.read(s.inputStream))
            when {
                m.has(9) -> { check(m.message(9)!!.int(1) == 7L); pongs.incrementAndGet() }
                m.has(21) -> {
                    val edit = m.message(21)!!
                    val info = edit.message(3)!!
                    val status = info.message(2)!!
                    typed.put(listOf(edit.int(1), edit.int(2), info.int(1), status.int(1), status.int(2), status.string(3)))
                    // An edit carrying a stale field counter is ignored, as on a real TV.
                    val applied = synchronized(fieldLock) {
                        (edit.int(2) == fieldCounter).also { if (it) field.append(status.string(3)) }
                    }
                    if (applied) echoField()
                }
                m.has(10) -> {
                    val k = m.message(10)!!
                    check(k.int(2) == 3L)
                    if (k.int(1) == KeyCodes.DEL.toLong()) {
                        synchronized(fieldLock) {
                            if (field.isNotEmpty()) field.setLength(field.offsetByCodePoints(field.length, -1))
                        }
                        echoField()
                    }
                    onKey(k.int(1).toInt()); keyCount.release()
                }
            }
        }
    }

    override fun close() {
        pairing.close(); remote.close()
    }
}
