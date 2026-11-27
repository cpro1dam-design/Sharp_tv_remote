package tvremote.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the text field focused on the TV and the phone's text field in step, both ways.
 *
 * The TV inserts what it receives at its cursor (it does not replace the field) and, after
 * each edit, echoes the field's full content with a new field counter that the next edit
 * must carry. So edits go one at a time: send the difference (deletions as DEL keys, or
 * else the new characters), wait for the echo, then send what is still missing.
 * Changes made on the TV itself arrive as echoes too and are shown on the phone.
 */
class LiveText(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val client: () -> RemoteClient?,
    private val echoTimeoutMs: Long = 600,
    private val settleMs: Long = 150,
) {
    private val _text = MutableStateFlow("")
    /** What the phone's text field should show. */
    val text: StateFlow<String> = _text

    private val _label = MutableStateFlow<String?>(null)
    /** The TV field's hint, e.g. "Rechercher". */
    val label: StateFlow<String?> = _label

    /** What we believe the TV field contains. */
    @Volatile private var tvText = ""
    @Volatile private var awaitingEcho = false
    private val echoes = Channel<String>(Channel.UNLIMITED)

    fun start(): Job = scope.launch { syncLoop() }

    /** The user edited the phone's field. */
    fun onPhoneEdit(newText: String) {
        _text.value = newText
    }

    /** Called from [RemoteListener.onTextField]. */
    fun onTvField(value: String?, label: String?, newField: Boolean) {
        if (newField || label != null) _label.value = label
        val v = value ?: ""
        if (awaitingEcho) {
            echoes.trySend(v)
        } else {
            tvText = v
            _text.value = v
        }
    }

    /** Forget everything, e.g. after reconnecting. */
    fun reset() {
        tvText = ""
        _text.value = ""
        _label.value = null
    }

    private suspend fun syncLoop() {
        while (true) {
            val want = _text.first { it != tvText }
            val remote = client()
            if (remote == null || !remote.isConnected) {
                delay(500)
                continue
            }
            val before = tvText
            val (deletions, insertion) = diff(before, want)
            // Deleting renumbers the field, so text is inserted in a later round, once
            // the TV has confirmed the deletions and given the new field counter.
            val expected = if (deletions > 0) want.dropLast(insertion.length) else before + insertion
            while (echoes.tryReceive().isSuccess) { /* drop stale echoes */ }
            awaitingEcho = true
            val sent = withContext(io) {
                runCatching {
                    if (deletions > 0) remote.deleteChars(deletions) else remote.sendText(insertion)
                }.isSuccess
            }
            // Several echoes can come (one per DEL key): keep the last one.
            var echo = if (sent) withTimeoutOrNull(echoTimeoutMs) { echoes.receive() } else null
            while (echo != null) {
                echo = withTimeoutOrNull(settleMs) { echoes.receive() } ?: break
            }
            val last = echo
            awaitingEcho = false
            when {
                last != null -> {
                    tvText = last
                    // The TV did something else than expected (e.g. a field that replaces):
                    // show the truth, unless the user has typed more in the meantime.
                    if (last != expected && _text.value == want) _text.value = last
                }
                sent -> tvText = expected // this TV does not echo: assume it worked
                else -> delay(500) // not sent: retry shortly
            }
        }
    }

    companion object {
        /** Characters to delete at the end of [from], then text to append, to get [to]. */
        fun diff(from: String, to: String): Pair<Int, String> {
            var prefix = 0
            val max = minOf(from.length, to.length)
            while (prefix < max && from[prefix] == to[prefix]) prefix++
            // Don't split a surrogate pair (emoji).
            if (prefix > 0 && prefix < from.length && Character.isLowSurrogate(from[prefix])) prefix--
            val deletions = from.codePointCount(prefix, from.length)
            return deletions to to.substring(prefix)
        }
    }
}
