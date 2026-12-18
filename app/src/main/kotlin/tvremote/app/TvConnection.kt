package tvremote.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tvremote.core.ClientIdentity
import tvremote.core.LiveText
import tvremote.core.NotPairedException
import tvremote.core.RemoteClient
import tvremote.core.RemoteListener
import tvremote.core.TvInfo
import tvremote.core.VolumeInfo
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class Connection { Disconnected, Connecting, Connected }

data class SavedTv(val name: String, val host: String)

data class TvStatus(
    val connection: Connection = Connection.Disconnected,
    val tvInfo: TvInfo? = null,
    val volume: VolumeInfo? = null,
    val message: String? = null,
    /** The TV does not know this phone (any more): pairing is needed, in the app. */
    val needsPairing: Boolean = false,
)

/**
 * The one connection to the TV, shared by the app screen and the remote notification
 * (so the notification keeps working when the app is closed). Main thread only, except
 * where noted.
 *
 * Whoever needs the connection [hold]s it; it is kept up (and re-established after a drop)
 * while someone holds it, and closed when nobody does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvConnection private constructor(private val app: Context) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Keys must reach the TV in order: one sender at a time. */
    val io = Dispatchers.IO.limitedParallelism(1)

    private val prefs = app.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val identityFile = File(app.filesDir, "identity.p12")

    private val _status = MutableStateFlow(TvStatus())
    val status: StateFlow<TvStatus> = _status

    private val _notPaired = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires when a connection attempt finds that the TV doesn't know us. */
    val notPaired: SharedFlow<Unit> = _notPaired

    private val _tv = MutableStateFlow(loadTv())
    val tv: StateFlow<SavedTv?> = _tv

    val ir = IrBlaster(app)

    @Volatile private var remote: RemoteClient? = null
    private var identity: ClientIdentity? = null
    private var connectJob: Job? = null
    private var reconnectAttempts = 0
    private val holders = mutableSetOf<String>()
    /** Presses made while not connected, with their time. */
    private val pending = ArrayDeque<Pair<Long, (RemoteClient) -> Unit>>()

    val liveText = LiveText(scope, io, { remote }).also { it.start() }

    // ---- who needs the connection ---------------------------------------

    fun hold(who: String) {
        holders += who
        connect()
    }

    fun release(who: String) {
        holders -= who
        if (holders.isEmpty()) disconnect()
    }

    // ---- which TV ---------------------------------------------------------

    fun setTv(tv: SavedTv?) {
        disconnect()
        if (tv == null) prefs.edit().remove("host").remove("name").apply()
        else prefs.edit().putString("host", tv.host).putString("name", tv.name).apply()
        _tv.value = tv
        _status.value = TvStatus()
    }

    private fun loadTv(): SavedTv? {
        val host = prefs.getString("host", null) ?: return null
        return SavedTv(prefs.getString("name", null) ?: host, host)
    }

    // ---- connection -------------------------------------------------------

    fun connect() {
        val tv = _tv.value ?: return
        if (connectJob?.isActive == true) return
        val current = remote
        if (current != null) {
            if (current.isAlive()) return
            // Looks open but the TV has gone quiet (phone slept, Wi-Fi changed): start over.
            remote = null
            scope.launch(io) { current.close() }
        }
        connectJob = scope.launch {
            _status.update { it.copy(connection = Connection.Connecting, message = null) }
            try {
                val client = withContext(io) { newClient(tv.host).also { it.connect() } }
                remote = client
                reconnectAttempts = 0
                flushPending(client)
            } catch (e: NotPairedException) {
                pending.clear()
                _status.update { it.copy(connection = Connection.Disconnected, needsPairing = true) }
                _notPaired.tryEmit(Unit)
            } catch (e: Exception) {
                pending.clear()
                _status.update { it.copy(connection = Connection.Disconnected, message = friendly(e)) }
                scheduleReconnect()
            }
        }
    }

    fun disconnect() {
        pending.clear()
        connectJob?.cancel()
        remote?.let { r -> scope.launch(io) { r.close() } }
        remote = null
        _status.update { it.copy(connection = Connection.Disconnected) }
    }

    /** Called once pairing has succeeded. */
    fun onPaired() {
        _status.update { it.copy(needsPairing = false, message = null) }
        connect()
    }

    /** While someone holds the connection, retry after a failure: soon, then less and less often. */
    private fun scheduleReconnect() {
        if (holders.isEmpty()) return
        val wait = RECONNECT_DELAYS_MS[minOf(reconnectAttempts++, RECONNECT_DELAYS_MS.lastIndex)]
        scope.launch {
            delay(wait)
            if (holders.isNotEmpty() && remote == null) connect()
        }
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

    // Called on the connection's reader thread.
    private val listener = object : RemoteListener {
        override fun onReady(info: TvInfo) {
            liveText.reset()
            _status.update { it.copy(connection = Connection.Connected, tvInfo = info, message = null, needsPairing = false) }
        }

        override fun onTextField(value: String?, label: String?, newField: Boolean) =
            liveText.onTvField(value, label, newField)

        override fun onVolumeChanged(volume: VolumeInfo) = _status.update { it.copy(volume = volume) }

        override fun onDisconnected(error: Throwable?) {
            _status.update { it.copy(connection = Connection.Disconnected) }
            remote = null
            // The connection dropped (Wi-Fi hiccup, TV standby...): reconnect at once, then back off.
            if (error != null) scope.launch { scheduleReconnect() }
        }
    }

    // ---- commands ---------------------------------------------------------

    fun key(code: Int) {
        val r = remote
        // Not reachable over Wi-Fi (TV off, connecting...): use infrared if the phone has it.
        if ((r == null || !r.isAlive()) && ir.hasCode(code)) {
            scope.launch(Dispatchers.IO) { ir.send(code) }
            connect()
            return
        }
        send { it.sendKey(code) }
    }

    fun openLink(link: String) = send { it.openLink(link) }

    fun editText(text: String) {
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
        scope.launch(io) {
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
        scope.launch(io) { actions.forEach { runCatching { it(client) } } }
    }

    // ---- helpers ------------------------------------------------------------

    /** The phone's certificate, created once and remembered by the TV. Call off the main thread. */
    @Synchronized
    fun identity(): ClientIdentity {
        identity?.let { return it }
        val id = if (identityFile.exists()) {
            runCatching { ClientIdentity.fromPkcs12(identityFile.readBytes()) }.getOrNull()
        } else null
        return (id ?: ClientIdentity.generate().also { identityFile.writeBytes(it.toPkcs12()) })
            .also { identity = it }
    }

    companion object {
        const val PENDING_MAX_AGE_MS = 4_000L
        /** Quick retries for a hiccup, then slower ones (TV off) to spare the battery. */
        val RECONNECT_DELAYS_MS = longArrayOf(0, 500, 1_500, 3_000, 10_000, 30_000, 60_000)

        @Volatile private var instance: TvConnection? = null

        fun get(context: Context): TvConnection =
            instance ?: synchronized(this) {
                instance ?: TvConnection(context.applicationContext).also { instance = it }
            }

        fun friendly(e: Throwable): String = when (e) {
            is SocketTimeoutException, is NoRouteToHostException ->
                "La télé ne répond pas. Vérifie qu'elle est allumée et que le téléphone est sur le même Wi-Fi."
            is ConnectException ->
                "Connexion refusée. La télé est peut-être en veille profonde, ou l'adresse IP n'est pas la bonne."
            is UnknownHostException -> "Adresse IP invalide."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
