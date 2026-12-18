package tvremote.app

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Starts the remote notification the way the phone does, to catch crashes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationServiceTest {

    @Test
    fun `service starts in the foreground with the remote notification`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TvConnection.get(context).setTv(SavedTv("Sharp Android TV", "192.0.2.1"))

        val controller = Robolectric.buildService(RemoteNotificationService::class.java).create()
        val service = controller.get()
        val shadow = shadowOf(service)
        assertEquals(false, shadow.isStoppedBySelf)
        val notification = shadow.lastForegroundNotification
        assertNotNull("startForeground was not called", notification)
        assertEquals(5, notification!!.actions.size)

        val nm = context.getSystemService(NotificationManager::class.java)
        assertNotNull(nm.getNotificationChannel("remote"))
        assertEquals(android.app.Notification.VISIBILITY_PUBLIC, notification.visibility)

        // The media player: playing (so volume keys go to it), 4 buttons besides play/pause,
        // and its volume is the TV's (remote), not the phone's.
        @Suppress("DEPRECATION")
        val token = notification.extras.getParcelable<android.media.session.MediaSession.Token>(android.app.Notification.EXTRA_MEDIA_SESSION)
        assertNotNull(token)
        // (Robolectric has no media session service, so look at what the service gives it.)
        val state = RemoteNotificationService::class.java.getDeclaredMethod("playbackState")
            .apply { isAccessible = true }.invoke(service) as android.media.session.PlaybackState
        assertEquals(android.media.session.PlaybackState.STATE_PLAYING, state.state)
        assertEquals(listOf("back", "home", "power", "mute"), state.customActions.map { it.action })
        val volume = RemoteNotificationService::class.java.getDeclaredField("volumeProvider")
            .apply { isAccessible = true }.get(service) as android.media.VolumeProvider
        assertEquals(android.media.VolumeProvider.VOLUME_CONTROL_RELATIVE, volume.volumeControl)

        // A button of the notification (older Android versions) is handled without crashing.
        controller.withIntent(
            android.content.Intent(context, RemoteNotificationService::class.java)
                .setAction("tvremote.KEY").putExtra("key", tvremote.core.KeyCodes.HOME)
        ).startCommand(0, 1)
        controller.destroy()
    }

    @Test
    fun `switching on from the app uses a plain start`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TvConnection.get(context).setTv(SavedTv("Sharp Android TV", "192.0.2.1"))
        RemoteNotificationService.start(context)
        val started = shadowOf(context as android.app.Application).nextStartedService
        assertEquals(RemoteNotificationService::class.java.name, started.component!!.className)
        assertEquals(true, RemoteNotificationService.isEnabled(context))
        RemoteNotificationService.stop(context)
        assertEquals(false, RemoteNotificationService.isEnabled(context))
    }
}
