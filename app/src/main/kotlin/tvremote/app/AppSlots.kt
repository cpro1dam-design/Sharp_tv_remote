package tvremote.app

/**
 * The app buttons of the remote. [link] is sent to the TV, which opens the app
 * that declares it in its manifest. Opening an app by package name
 * (`market://launch?id=...`) goes through the Play Store and no longer works
 * for many apps, so each button uses a link the app itself handles.
 */
data class AppSlot(val name: String, val link: String)

val APP_SLOTS = listOf(
    // SmartTube handles youtube://play (the official YouTube app does not). It opens its home
    // screen without an error only for a link ending in ".com" that names no video, channel or
    // playlist (SplashPresenter / IntentExtractor.isRootUrl in SmartTube's sources).
    AppSlot("SmartTube", "youtube://play/www.youtube.com"),
    AppSlot("Netflix", "https://www.netflix.com/title"),
    // VLC's Android TV channel link: the /startapp path opens the app (StartActivity in VLC's
    // sources). Without it VLC does nothing, which only looked fine when VLC was already open.
    AppSlot("VLC", "vlclauncher://org.videolan.vlc/startapp"),
    AppSlot("Disney+", "https://www.disneyplus.com"),
)
