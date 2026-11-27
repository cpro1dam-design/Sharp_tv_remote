package tvremote.core

import java.io.Closeable
import java.io.EOFException
import java.net.SocketException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** What the TV reports about itself. */
data class TvInfo(val model: String?, val vendor: String?, val appVersion: String?)

data class VolumeInfo(val level: Int, val max: Int, val muted: Boolean)

interface RemoteListener {
    /** The TV accepted us: keys can be sent. */
    fun onReady(info: TvInfo) {}
    fun onPowerChanged(isOn: Boolean) {}
    fun onVolumeChanged(volume: VolumeInfo) {}
    fun onCurrentApp(packageName: String) {}
    /**
     * A text field got focus on the TV ([newField] true), or the TV reports the content of
     * the focused field, e.g. after each edit. [value] is null when the TV did not send it.
     */
    fun onTextField(value: String?, label: String?, newField: Boolean) {}
    /** The connection is gone; [error] is null when [RemoteClient.close] was called. */
    fun onDisconnected(error: Throwable?) {}
}

/** Thrown when the TV does not know our certificate: pair again. */
class NotPairedException(cause: Throwable? = null) :
    ProtocolException("Ce téléphone n'est pas (ou plus) appairé avec la télé", cause)

/**
 * Remote-control session over port 6466 (Android TV Remote v2).
 *
 * [connect] blocks until the TV has accepted the session (or fails); afterwards a
 * background thread answers the TV's pings and reports state changes.
 */
class RemoteClient(
    private val host: String,
    private val identity: ClientIdentity,
    private val listener: RemoteListener,
    private val port: Int = REMOTE_PORT,
) : Closeable {

    @Volatile private var socket: SSLSocket? = null
    @Volatile private var closed = false
    private val writeLock = Any()
    /** Features agreed with the TV: what we want, limited to what it supports. */
    private var features = WANTED_FEATURES

    // Identify the focused text field on the TV; required to type into it (see [sendText]).
    @Volatile private var imeCounter = 0L
    @Volatile private var imeFieldCounter = 0L
    @Volatile private var hasImeCounter = false
    @Volatile private var hasImeFieldCounter = false

    val isConnected: Boolean get() = socket != null && !closed

    /** When the TV last sent something (it pings about every 5 s while connected). */
    @Volatile var lastMessageAt = System.currentTimeMillis()
        private set

    /**
     * Connected and heard from recently. After the phone slept, a dead connection can still
     * look open: this tells it apart, so we reconnect instead of sending into the void.
     */
    fun isAlive(silenceMs: Long = 12_000): Boolean =
        isConnected && System.currentTimeMillis() - lastMessageAt < silenceMs

    fun connect(timeoutMs: Int = 6000) {
        val s = try {
            identity.connect(host, port, timeoutMs)
        } catch (e: SSLException) {
            // A TV that does not know our certificate aborts the TLS handshake.
            throw NotPairedException(e)
        }
        socket = s
        var info = TvInfo(null, null, null)

        // Handshake: TV sends configure -> we answer; TV sends set_active -> we answer.
        try {
            s.soTimeout = timeoutMs
            while (true) {
                val msg = ProtoMessage.parse(Framing.read(s.inputStream))
                if (msg.has(F_CONFIGURE)) {
                    val configure = msg.message(F_CONFIGURE)
                    val device = configure?.message(2)
                    info = TvInfo(device?.string(1), device?.string(2), device?.string(6))
                    val supported = configure?.int(1) ?: 0L
                    features = if (supported != 0L) WANTED_FEATURES and supported.toInt() else WANTED_FEATURES
                    send(ProtoWriter().message(F_CONFIGURE) {
                        int(1, features)
                        message(2) {
                            string(1, "Telephone")
                            string(2, "TelecommandeTV")
                            int(3, 1)
                            string(4, "1")
                            string(5, "tvremote.app")
                            string(6, "1.0.0")
                        }
                    })
                } else if (msg.has(F_SET_ACTIVE)) {
                    send(ProtoWriter().message(F_SET_ACTIVE) { int(1, features) })
                    break
                } else {
                    handle(msg)
                }
            }
        } catch (e: Exception) {
            runCatching { s.close() }
            socket = null
            throw when (e) {
                is EOFException, is SSLException, is SocketException -> NotPairedException(e)
                else -> e
            }
        }

        s.soTimeout = 0
        lastMessageAt = System.currentTimeMillis()
        listener.onReady(info)
        thread(name = "tv-remote-reader", isDaemon = true) { readLoop(s) }
    }

    /** Short press of an Android key code (see [KeyCodes]). */
    fun sendKey(keyCode: Int) = sendKey(keyCode, DIRECTION_SHORT)

    fun sendKey(keyCode: Int, direction: Int) =
        send(ProtoWriter().message(F_KEY_INJECT) { int(1, keyCode); int(2, direction) })

    /**
     * Types [text] into the text field focused on the TV, through its input method
     * (like the official remote app). Key presses are ignored by most search fields.
     * The text is inserted at the cursor.
     */
    fun sendText(text: String) {
        if (text.isEmpty()) return
        val length = text.codePointCount(0, text.length)
        send(ProtoWriter().message(F_IME_BATCH_EDIT) {
            int(1, imeCounter)
            int(2, imeFieldCounter)
            message(3) { // edit_info
                int(1, 1) // insert
                message(2) { int(1, length); int(2, length); string(3, text) } // start, end, value
            }
        })
    }

    /** Deletes [count] characters before the cursor of the focused text field. */
    fun deleteChars(count: Int) = repeat(count) { sendKey(KeyCodes.DEL) }

    /** Opens an app on the TV from a deep link, e.g. `https://www.youtube.com`. */
    fun openLink(url: String) =
        send(ProtoWriter().message(F_APP_LINK_LAUNCH) { string(1, url) })

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
    }

    private fun readLoop(s: SSLSocket) {
        var error: Throwable? = null
        try {
            while (!closed) {
                val msg = ProtoMessage.parse(Framing.read(s.inputStream))
                lastMessageAt = System.currentTimeMillis()
                handle(msg)
            }
        } catch (e: Throwable) {
            if (!closed) error = e
        } finally {
            runCatching { s.close() }
            if (socket === s) socket = null
            listener.onDisconnected(error)
        }
    }

    private fun handle(msg: ProtoMessage) {
        when {
            msg.has(F_PING_REQUEST) -> {
                val v = msg.message(F_PING_REQUEST)?.int(1) ?: 0
                send(ProtoWriter().message(F_PING_RESPONSE) { int(1, v) })
            }
            msg.has(F_START) -> listener.onPowerChanged(msg.message(F_START)?.bool(1) ?: false)
            msg.has(F_SET_VOLUME_LEVEL) -> msg.message(F_SET_VOLUME_LEVEL)?.let {
                listener.onVolumeChanged(VolumeInfo(it.int(7).toInt(), it.int(6).toInt(), it.bool(8)))
            }
            // Sent when the focused app or text field changes.
            msg.has(F_IME_KEY_INJECT) -> msg.message(F_IME_KEY_INJECT)?.let { inject ->
                val app = inject.message(1)
                imeCounter = app?.int(1) ?: 0
                imeFieldCounter = inject.message(2)?.int(1) ?: 0
                hasImeCounter = imeCounter != 0L
                hasImeFieldCounter = imeFieldCounter != 0L
                app?.string(12)?.let { listener.onCurrentApp(it) }
                inject.message(2)?.let { status ->
                    if (status.int(1) != 0L) listener.onTextField(status.string(2), status.string(6), newField = true)
                }
            }
            // Sent when the TV shows its keyboard and after each edit, with the field's full content
            // and a new field counter that the next edit must use.
            msg.has(F_IME_SHOW_REQUEST) -> msg.message(F_IME_SHOW_REQUEST)?.message(2)?.let { status ->
                imeFieldCounter = status.int(1)
                hasImeFieldCounter = true
                listener.onTextField(status.string(2) ?: "", status.string(6), newField = false)
            }
            msg.has(F_IME_BATCH_EDIT) -> msg.message(F_IME_BATCH_EDIT)?.let { edit ->
                if (!hasImeCounter) imeCounter = edit.int(1)
                if (!hasImeFieldCounter) imeFieldCounter = edit.int(2)
            }
        }
    }

    private fun send(message: ProtoWriter) {
        val s = socket ?: throw SocketException("Pas connecté à la télé")
        synchronized(writeLock) { Framing.write(s.outputStream, message.toByteArray()) }
    }

    companion object {
        const val REMOTE_PORT = 6466

        const val DIRECTION_START_LONG = 1
        const val DIRECTION_END_LONG = 2
        const val DIRECTION_SHORT = 3

        private const val FEATURE_PING = 1
        private const val FEATURE_KEY = 2
        private const val FEATURE_IME = 4
        private const val FEATURE_POWER = 32
        private const val FEATURE_VOLUME = 64
        private const val FEATURE_APP_LINK = 512

        /** Voice (8) is left out: with it, the search key would wait for a voice session. */
        const val WANTED_FEATURES =
            FEATURE_PING or FEATURE_KEY or FEATURE_IME or FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

        private const val F_CONFIGURE = 1
        private const val F_SET_ACTIVE = 2
        private const val F_PING_REQUEST = 8
        private const val F_PING_RESPONSE = 9
        private const val F_KEY_INJECT = 10
        private const val F_IME_KEY_INJECT = 20
        private const val F_IME_BATCH_EDIT = 21
        private const val F_IME_SHOW_REQUEST = 22
        private const val F_START = 40
        private const val F_SET_VOLUME_LEVEL = 50
        private const val F_APP_LINK_LAUNCH = 90
    }
}
