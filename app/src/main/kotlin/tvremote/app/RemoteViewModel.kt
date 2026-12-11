package tvremote.app

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tvremote.core.ClientIdentity
import tvremote.core.InvalidCodeException
import tvremote.core.KeyCodes
import tvremote.core.LiveText
import tvremote.core.NotPairedException
import tvremote.core.PairingClient
import tvremote.core.RemoteClient
import tvremote.core.RemoteListener
import tvremote.core.TvInfo
import tvremote.core.VolumeInfo
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class Screen { Setup, Pairing, Remote }

enum class Connection { Disconnected, Connecting, Connected }

data class SavedTv(val name: String, val host: String)

data class UiState(
    val screen: Screen = Screen.Setup,
    val tv: SavedTv? = null,
    val found: List<FoundTv> = emptyList(),
    val searching: Boolean = false,
    val connection: Connection = Connection.Disconnected,
    val pairingBusy: Boolean = false,
    val pairingReady: Boolean = false,
    val tvInfo: TvInfo? = null,
    val volume: VolumeInfo? = null,
    /** The phone has an infrared emitter (backup when Wi-Fi can't reach the TV). */
    val irAvailable: Boolean = false,
    val message: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteViewModel(app: Application) : AndroidViewModel(app), RemoteActions {

    private val prefs = app.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val identityFile = File(app.filesDir, "identity.p12")
    /** Keys must reach the TV in order: one sender at a time. */
    private val io = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var identity: ClientIdentity? = null
    @Volatile private var remote: RemoteClient? = null
    private var pairing: PairingClient? = null
    private var discovery: TvDiscovery? = null
    private var connectJob: Job? = null
    private var foreground = false
    private var idleDisconnect: Job? = null
    private var reconnectAttempts = 0
    /** Presses made while not connected, with their time (main thread only). */
    private val pending = ArrayDeque<Pair<Long, (RemoteClient) -> Unit>>()

    private val ir = IrBlaster(app)
    private val liveText = LiveText(viewModelScope, io, { remote })
    override val tvText: StateFlow<String> = liveText.text
    override val tvTextLabel: StateFlow<String?> = liveText.label

    init {
        liveText.start()
        _state.update { it.copy(irAvailable = ir.available) }
        prefs.edit().apply { (0..3).forEach { remove("app_$it") } }.apply()
        val host = prefs.getString("host", null)
        if (host != null) {
            _state.update { it.copy(screen = Screen.Remote, tv = SavedTv(prefs.getString("name", null) ?: host, host)) }
        }
    }

    // ---- lifecycle -------------------------------------------------------

    fun onForeground() {
        foreground = true
        idleDisconnect?.cancel()
        when (_state.value.screen) {
            Screen.Remote -> connect()
            Screen.Setup -> startSearch()
            Screen.Pairing -> {}
        }
    }

    fun onBackground() {
        foreground = false
        stopSearch()
        // Stay connected for a while: coming back to the remote is then instant.
        idleDisconnect?.cancel()
        idleDisconnect = viewModelScope.launch {
            delay(BACKGROUND_GRACE_MS)
            disconnect()
        }
    }

    // ---- discovery / setup ----------------------------------------------

    override fun startSearch() {
        if (discovery == null) {
            discovery = TvDiscovery(getApplication()) { tv ->
                _state.update { s -> if (s.found.any { it.host == tv.host }) s else s.copy(found = s.found + tv) }
            }
        }
        _state.update { it.copy(found = emptyList(), searching = true) }
        discovery?.start()
        viewModelScope.launch {
            delay(15_000)
            _state.update { it.copy(searching = false) }
        }
    }

    private fun stopSearch() {
        discovery?.stop()
        _state.update { it.copy(searching = false) }
    }

    override fun chooseTv(name: String, host: String) {
        val clean = host.trim()
        if (clean.isEmpty()) return
        stopSearch()
        prefs.edit().putString("host", clean).putString("name", name.ifBlank { clean }).apply()
        _state.update { it.copy(tv = SavedTv(name.ifBlank { clean }, clean), screen = Screen.Remote, message = null) }
        connect()
    }

    override fun changeTv() {
        disconnect()
        cancelPairing()
        prefs.edit().remove("host").remove("name").apply()
        _state.update { UiState(screen = Screen.Setup) }
        startSearch()
    }

    // ---- connection -------------------------------------------------------

    override fun connect() {
        val tv = _state.value.tv ?: return
        if (connectJob?.isActive == true) return
        val current = remote
        if (current != null) {
            if (current.isAlive()) return
            // Looks open but the TV has gone quiet (phone slept, Wi-Fi changed): start over.
            remote = null
            viewModelScope.launch(io) { current.close() }
        }
        connectJob = viewModelScope.launch {
            _state.update { it.copy(connection = Connection.Connecting, message = null) }
            try {
                val client = withContext(io) {
                    newClient(tv.host).also { it.connect() }
                }
                remote = client
                reconnectAttempts = 0
                flushPending(client)
            } catch (e: NotPairedException) {
                pending.clear()
                _state.update { it.copy(connection = Connection.Disconnected) }
                startPairing()
            } catch (e: Exception) {
                pending.clear()
                _state.update { it.copy(connection = Connection.Disconnected, message = friendly(e)) }
            }
        }
    }

    private fun disconnect() {
        pending.clear()
        connectJob?.cancel()
        remote?.let { r -> viewModelScope.launch(io) { r.close() } }
        remote = null
        _state.update { it.copy(connection = Connection.Disconnected) }
    }

    /** A client whose "disconnected" event only counts while it is the current connection. */
    private fun newClient(host: String): RemoteClient {
        lateinit var client: RemoteClient
        client = RemoteClient(host, identity(), object : RemoteListener by listener {
            override fun onDisconnected(error: Throwable?) {
                if (remote === client) listener.onDisconnected(error)
            }
        })
        return client
    }

    private val listener = object : RemoteListener {
        override fun onReady(info: TvInfo) {
            liveText.reset()
            _state.update { it.copy(connection = Connection.Connected, tvInfo = info, message = null) }
        }

        override fun onTextField(value: String?, label: String?, newField: Boolean) =
            liveText.onTvField(value, label, newField)

        override fun onVolumeChanged(volume: VolumeInfo) = _state.update { it.copy(volume = volume) }

        override fun onDisconnected(error: Throwable?) {
            _state.update { it.copy(connection = Connection.Disconnected) }
            remote = null
            // The connection dropped (Wi-Fi hiccup, TV standby...): reconnect at once, then back off.
            if (error != null && foreground) viewModelScope.launch {
                delay(RECONNECT_DELAYS_MS[minOf(reconnectAttempts++, RECONNECT_DELAYS_MS.lastIndex)])
                if (foreground) connect()
            }
        }
    }

    // ---- pairing -----------------------------------------------------------

    private fun startPairing(message: String? = null) {
        val tv = _state.value.tv ?: return
        cancelPairing()
        _state.update { it.copy(screen = Screen.Pairing, pairingBusy = true, pairingReady = false, message = message) }
        viewModelScope.launch {
            try {
                val p = withContext(io) {
                    PairingClient(tv.host, identity(), "${Build.MANUFACTURER} ${Build.MODEL}").also { it.start() }
                }
                pairing = p
                _state.update { it.copy(pairingBusy = false, pairingReady = true) }
            } catch (e: Exception) {
                _state.update { it.copy(pairingBusy = false, message = friendly(e)) }
            }
        }
    }

    override fun retryPairing() = startPairing()

    override fun submitCode(code: String) {
        val p = pairing ?: return startPairing()
        _state.update { it.copy(pairingBusy = true, message = null) }
        viewModelScope.launch {
            try {
                withContext(io) { p.finish(code) }
                cancelPairing()
                _state.update { it.copy(screen = Screen.Remote, pairingBusy = false, pairingReady = false) }
                connect()
            } catch (e: InvalidCodeException) {
                if (e.cause != null) {
                    // The TV refused it and closed the session: ask for a new code.
                    startPairing("${e.message}. Un nouveau code va s'afficher sur la télé.")
                } else {
                    // Wrong checksum: the TV still shows the same code, let the user retype it.
                    _state.update { it.copy(pairingBusy = false, message = e.message) }
                }
            } catch (e: Exception) {
                _state.update { it.copy(pairingBusy = false, pairingReady = false, message = friendly(e)) }
            }
        }
    }

    fun cancelPairing() {
        pairing?.let { p -> viewModelScope.launch(io) { p.close() } }
        pairing = null
    }

    override fun backToSetup() {
        cancelPairing()
        changeTv()
    }

    // ---- commands ---------------------------------------------------------

    override fun key(code: Int) {
        val r = remote
        // Not reachable over Wi-Fi (TV off, connecting...): use infrared if the phone has it.
        if ((r == null || !r.isAlive()) && ir.hasCode(code)) {
            viewModelScope.launch(Dispatchers.IO) { ir.send(code) }
            connect()
            return
        }
        send { it.sendKey(code) }
    }

    override fun openApp(slot: Int) {
        val link = APP_SLOTS[slot].link
        send { it.openLink(link) }
    }

    /** Physical volume keys of the phone, routed to the TV while the remote is shown. */
    fun onPhoneVolumeKey(up: Boolean): Boolean {
        if (_state.value.screen != Screen.Remote) return false
        key(if (up) KeyCodes.VOLUME_UP else KeyCodes.VOLUME_DOWN)
        return true
    }


    override fun editText(text: String) {
        liveText.onPhoneEdit(text)
        if (remote?.isConnected != true) connect()
    }

    /**
     * Runs [action] on the TV connection. While (re)connecting, presses are kept and sent
     * as soon as the connection is up, instead of being lost.
     */
    private fun send(action: (RemoteClient) -> Unit) {
        val r = remote
        if (r == null || !r.isAlive()) {
            pending.addLast(System.currentTimeMillis() to action)
            connect()
            return
        }
        viewModelScope.launch(io) {
            runCatching { action(r) }.onFailure {
                // The connection broke under us: retry this press after reconnecting.
                withContext(Dispatchers.Main) {
                    pending.addLast(System.currentTimeMillis() to action)
                    connect()
                }
            }
        }
    }

    private fun flushPending(client: RemoteClient) {
        val now = System.currentTimeMillis()
        // Presses older than a few seconds would surprise more than help.
        val actions = pending.filter { now - it.first <= PENDING_MAX_AGE_MS }.map { it.second }
        pending.clear()
        if (actions.isEmpty()) return
        viewModelScope.launch(io) { actions.forEach { runCatching { it(client) } } }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    // ---- helpers ------------------------------------------------------------

    private fun identity(): ClientIdentity {
        identity?.let { return it }
        val id = if (identityFile.exists()) {
            runCatching { ClientIdentity.fromPkcs12(identityFile.readBytes()) }.getOrNull()
        } else null
        return (id ?: ClientIdentity.generate().also { identityFile.writeBytes(it.toPkcs12()) })
            .also { identity = it }
    }

    private fun friendly(e: Throwable): String = when (e) {
        is SocketTimeoutException, is NoRouteToHostException ->
            "La télé ne répond pas. Vérifie qu'elle est allumée et que le téléphone est sur le même Wi-Fi."
        is ConnectException ->
            "Connexion refusée. La télé est peut-être en veille profonde, ou l'adresse IP n'est pas la bonne."
        is UnknownHostException -> "Adresse IP invalide."
        else -> e.message ?: e.javaClass.simpleName
    }

    override fun onCleared() {
        stopSearch()
        cancelPairing()
        remote?.close()
    }

    private companion object {
        /** How long the connection is kept when the app goes to the background. */
        const val BACKGROUND_GRACE_MS = 3 * 60_000L
        const val PENDING_MAX_AGE_MS = 4_000L
        val RECONNECT_DELAYS_MS = longArrayOf(0, 500, 1_500, 3_000)
    }
}
