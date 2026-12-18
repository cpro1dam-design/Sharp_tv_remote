package tvremote.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import tvremote.core.KeyCodes
import tvremote.core.VolumeInfo

/**
 * The remote in the notification shade and on the lock screen, styled like Google Cast:
 * a media session with Back, Play/Pause, Home, Power and Mute, whose volume is the TV's.
 * The phone's volume buttons (and Android's volume slider) then set the TV volume, even
 * outside the app. Runs while the switch in the app is on, and comes back after a reboot.
 */
class RemoteNotificationService : Service() {

    private lateinit var conn: TvConnection
    private lateinit var session: MediaSession
    private var volumeProvider: TvVolume? = null
    private var watch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        conn = TvConnection.get(this)
        createChannel()
        // Assign first: setting the TV volume below uses the session.
        session = MediaSession(this, "TelecommandeTV")
        session.setCallback(callback)
        session.setPlaybackState(playbackState())
        session.setSessionActivity(openAppIntent())
        useTvVolume(null)
        session.isActive = true
        runCatching { startInForeground() }.onFailure {
            // Android refused: keep a trace for the app to show, and stop.
            CrashLog.record(this, it)
            stopSelf()
            return
        }
        conn.hold(HOLDER)
        watch = conn.scope.launch {
            combine(conn.status, conn.tv) { status, tv -> status to tv }.collect { (status, tv) ->
                if (tv == null) {
                    stopSelf()
                    return@collect
                }
                session.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, tv.name)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, statusText(status))
                        .build()
                )
                status.volume?.let { useTvVolume(it) }
                notificationManager().notify(NOTIFICATION_ID, buildNotification(tv.name, statusText(status)))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KEY -> conn.key(intent.getIntExtra(EXTRA_KEY, 0))
            ACTION_STOP -> {
                setEnabled(this, false)
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watch?.cancel()
        if (::conn.isInitialized) conn.release(HOLDER)
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    // ---- media session ------------------------------------------------------

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = conn.key(KeyCodes.MEDIA_PLAY_PAUSE)
        override fun onPause() = conn.key(KeyCodes.MEDIA_PLAY_PAUSE)
        override fun onCustomAction(action: String, extras: Bundle?) {
            BUTTONS.firstOrNull { it.action == action }?.let { conn.key(it.keyCode) }
        }
    }

    /**
     * Always "playing": Android only sends the volume buttons to a playing session. The
     * play/pause button is a toggle for the TV either way. Back and Home come first, so that
     * they take the side places next to Play/Pause in the compact player.
     */
    private fun playbackState(): PlaybackState {
        val builder = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
        BUTTONS.forEach { builder.addCustomAction(it.action, it.label, it.icon) }
        return builder.build()
    }

    /** Makes the session's volume the TV's: absolute once the TV has told us its scale. */
    private fun useTvVolume(volume: VolumeInfo?) {
        val max = volume?.max?.takeIf { it > 0 } ?: 100
        val current = volume?.level?.coerceIn(0, max) ?: 50
        val provider = volumeProvider
        if (provider != null && provider.maxVolume == max && (volume == null) == provider.relative) {
            provider.currentVolume = current
            return
        }
        TvVolume(relative = volume == null, max = max, current = current).also {
            volumeProvider = it
            session.setPlaybackToRemote(it)
        }
    }

    private inner class TvVolume(val relative: Boolean, max: Int, current: Int) : VolumeProvider(
        if (relative) VOLUME_CONTROL_RELATIVE else VOLUME_CONTROL_ABSOLUTE, max, current,
    ) {
        override fun onAdjustVolume(direction: Int) {
            when (direction) {
                AudioManager.ADJUST_RAISE -> conn.key(KeyCodes.VOLUME_UP)
                AudioManager.ADJUST_LOWER -> conn.key(KeyCodes.VOLUME_DOWN)
                AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.ADJUST_MUTE, AudioManager.ADJUST_UNMUTE ->
                    conn.key(KeyCodes.VOLUME_MUTE)
            }
        }

        // The slider was dragged: the TV only has +/- keys, so press them as many times as needed.
        override fun onSetVolumeTo(volume: Int) {
            val steps = (volume - currentVolume).coerceIn(-MAX_STEPS, MAX_STEPS)
            repeat(kotlin.math.abs(steps)) { conn.key(if (steps > 0) KeyCodes.VOLUME_UP else KeyCodes.VOLUME_DOWN) }
            currentVolume = volume
        }
    }

    // ---- notification -------------------------------------------------------

    private fun startInForeground() {
        val tv = conn.tv.value
        val notification = buildNotification(tv?.name ?: "Télé", statusText(conn.status.value))
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        // Older Android versions draw the notification's own buttons; newer ones draw the
        // session's (same buttons, same order).
        val actions = listOf(
            action(R.drawable.ic_nav_back, "Retour", KeyCodes.BACK),
            action(R.drawable.ic_play_pause, "Lecture / pause", KeyCodes.MEDIA_PLAY_PAUSE),
            action(R.drawable.ic_nav_home, "Accueil", KeyCodes.HOME),
            action(R.drawable.ic_power, "Marche / arrêt", KeyCodes.POWER),
            action(R.drawable.ic_mute, "Sourdine", KeyCodes.VOLUME_MUTE),
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setVisibility(Notification.VISIBILITY_PUBLIC) // usable on the lock screen
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .apply { actions.forEach { addAction(it) } }
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun action(icon: Int, label: String, keyCode: Int): Notification.Action {
        val intent = Intent(this, RemoteNotificationService::class.java)
            .setAction(ACTION_KEY).putExtra(EXTRA_KEY, keyCode)
        val pending = PendingIntent.getService(
            this, keyCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pending).build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun statusText(status: TvStatus) = when {
        status.needsPairing -> "Ouvre l'appli pour appairer la télé"
        status.connection == Connection.Connected -> "Télécommande prête"
        status.connection == Connection.Connecting -> "Connexion à la télé…"
        conn.ir.available -> "Télé injoignable en Wi-Fi · infrarouge"
        else -> "Télé injoignable (éteinte ou autre Wi-Fi)"
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Télécommande", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Contrôler la télé sans ouvrir l'appli"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager() = getSystemService(NotificationManager::class.java)

    private data class Button(val action: String, val label: String, val icon: Int, val keyCode: Int)

    companion object {
        private const val HOLDER = "notification"
        private const val CHANNEL_ID = "remote"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_KEY = "tvremote.KEY"
        private const val ACTION_STOP = "tvremote.STOP"
        private const val EXTRA_KEY = "key"
        private const val MAX_STEPS = 30
        private const val PREF_ENABLED = "notification_enabled"

        /** Session buttons besides Play/Pause, in display order. */
        private val BUTTONS = listOf(
            Button("back", "Retour", R.drawable.ic_nav_back, KeyCodes.BACK),
            Button("home", "Accueil", R.drawable.ic_nav_home, KeyCodes.HOME),
            Button("power", "Marche / arrêt", R.drawable.ic_power, KeyCodes.POWER),
            Button("mute", "Sourdine", R.drawable.ic_mute, KeyCodes.VOLUME_MUTE),
        )

        fun isEnabled(context: Context) =
            context.getSharedPreferences("tv", Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, false)

        private fun setEnabled(context: Context, enabled: Boolean) =
            context.getSharedPreferences("tv", Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, enabled).apply()

        /**
         * Switches the notification on (and remembers it). Needs a chosen TV.
         * From the app, a plain start is enough (the app is in the foreground) and, unlike a
         * foreground-service start, can't get the app killed if Android refuses the
         * notification; after a reboot there is no app on screen, so a foreground start is used.
         */
        fun start(context: Context, fromBackground: Boolean = false) {
            setEnabled(context, true)
            if (TvConnection.get(context).tv.value == null) return
            val intent = Intent(context, RemoteNotificationService::class.java)
            runCatching {
                if (fromBackground) context.startForegroundService(intent) else context.startService(intent)
            }.onFailure { CrashLog.record(context, it) }
        }

        /** Removes the notification; [keepEnabled] keeps the switch on (e.g. while changing TV). */
        fun stop(context: Context, keepEnabled: Boolean = false) {
            if (!keepEnabled) setEnabled(context, false)
            context.stopService(Intent(context, RemoteNotificationService::class.java))
        }
    }

    /** Brings the notification back after a reboot or an app update, if it was switched on. */
    class Restarter : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isEnabled(context)) start(context, fromBackground = true)
        }
    }
}
