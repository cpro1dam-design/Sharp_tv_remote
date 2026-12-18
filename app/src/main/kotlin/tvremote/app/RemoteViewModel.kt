package tvremote.app

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tvremote.core.InvalidCodeException
import tvremote.core.KeyCodes
import tvremote.core.PairingClient
import tvremote.core.TvInfo
import tvremote.core.VolumeInfo

enum class Screen { Setup, Pairing, Remote }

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
    /** The remote notification (outside the app) is switched on. */
    val notificationEnabled: Boolean = false,
    val message: String? = null,
)

class RemoteViewModel(app: Application) : AndroidViewModel(app), RemoteActions {

    private val prefs = app.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val conn = TvConnection.get(app)
    private val io = conn.io

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var pairing: PairingClient? = null
    private var discovery: TvDiscovery? = null
    private var idleRelease: Job? = null

    override val tvText: StateFlow<String> = conn.liveText.text
    override val tvTextLabel: StateFlow<String?> = conn.liveText.label

    init {
        prefs.edit().apply { (0..3).forEach { remove("app_$it") } }.apply()
        val tv = conn.tv.value
        _state.update {
            it.copy(
                irAvailable = conn.ir.available,
                notificationEnabled = RemoteNotificationService.isEnabled(app),
                screen = if (tv != null) Screen.Remote else Screen.Setup,
                tv = tv,
            )
        }
        // Mirror the shared connection's state on the screen.
        viewModelScope.launch {
            conn.status.collect { s ->
                _state.update {
                    it.copy(
                        connection = s.connection, tvInfo = s.tvInfo, volume = s.volume,
                        message = if (it.screen == Screen.Remote) s.message else it.message,
                    )
                }
            }
        }
        viewModelScope.launch { conn.notPaired.collect { startPairing() } }
    }

    // ---- lifecycle -------------------------------------------------------

    fun onForeground() {
        idleRelease?.cancel()
        when (_state.value.screen) {
            Screen.Remote -> conn.hold(HOLDER)
            Screen.Setup -> startSearch()
            Screen.Pairing -> {}
        }
    }

    fun onBackground() {
        stopSearch()
        // Stay connected for a while: coming back to the remote is then instant.
        idleRelease?.cancel()
        idleRelease = viewModelScope.launch {
            delay(BACKGROUND_GRACE_MS)
            conn.release(HOLDER)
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
        val tv = SavedTv(name.ifBlank { clean }, clean)
        conn.setTv(tv)
        _state.update { it.copy(tv = tv, screen = Screen.Remote, message = null) }
        conn.hold(HOLDER)
        if (_state.value.notificationEnabled) RemoteNotificationService.start(getApplication())
    }

    override fun changeTv() {
        cancelPairing()
        RemoteNotificationService.stop(getApplication(), keepEnabled = true)
        conn.release(HOLDER)
        conn.setTv(null)
        _state.update { UiState(screen = Screen.Setup, irAvailable = it.irAvailable, notificationEnabled = it.notificationEnabled) }
        startSearch()
    }

    override fun connect() = conn.connect()

    // ---- notification ------------------------------------------------------

    override fun setNotificationEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        if (enabled) RemoteNotificationService.start(app) else RemoteNotificationService.stop(app)
        _state.update { it.copy(notificationEnabled = enabled) }
    }

// ---- pairing -----------------------------------------------------------

    private fun startPairing(message: String? = null) {
        val tv = _state.value.tv ?: return
        cancelPairing()
        _state.update { it.copy(screen = Screen.Pairing, pairingBusy = true, pairingReady = false, message = message) }
        viewModelScope.launch {
            try {
                val p = withContext(io) {
                    PairingClient(tv.host, conn.identity(), "${Build.MANUFACTURER} ${Build.MODEL}").also { it.start() }
                }
                pairing = p
                _state.update { it.copy(pairingBusy = false, pairingReady = true) }
            } catch (e: Exception) {
                _state.update { it.copy(pairingBusy = false, message = TvConnection.friendly(e)) }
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
                conn.hold(HOLDER)
                conn.onPaired()
            } catch (e: InvalidCodeException) {
                if (e.cause != null) {
                    // The TV refused it and closed the session: ask for a new code.
                    startPairing("${e.message}. Un nouveau code va s'afficher sur la télé.")
                } else {
                    // Wrong checksum: the TV still shows the same code, let the user retype it.
                    _state.update { it.copy(pairingBusy = false, message = e.message) }
                }
            } catch (e: Exception) {
                _state.update { it.copy(pairingBusy = false, pairingReady = false, message = TvConnection.friendly(e)) }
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

    override fun key(code: Int) = conn.key(code)

    override fun openApp(slot: Int) = conn.openLink(APP_SLOTS[slot].link)

    /** Physical volume keys of the phone, routed to the TV while the remote is shown. */
    fun onPhoneVolumeKey(up: Boolean): Boolean {
        if (_state.value.screen != Screen.Remote) return false
        key(if (up) KeyCodes.VOLUME_UP else KeyCodes.VOLUME_DOWN)
        return true
    }

    override fun editText(text: String) = conn.editText(text)

    fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        stopSearch()
        cancelPairing()
        conn.release(HOLDER)
    }

    private companion object {
        const val HOLDER = "app"
        /** How long the connection is kept when the app goes to the background. */
        const val BACKGROUND_GRACE_MS = 3 * 60_000L
    }
}
