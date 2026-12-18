package tvremote.app

import kotlinx.coroutines.flow.StateFlow

/** Everything the screens can ask for; implemented by [RemoteViewModel]. */
interface RemoteActions {
    fun startSearch()
    fun chooseTv(name: String, host: String)
    fun changeTv()
    fun connect()
    fun retryPairing()
    fun submitCode(code: String)
    fun backToSetup()
    fun key(code: Int)
    /** Opens the app of button [slot] (index in [APP_SLOTS]). */
    fun openApp(slot: Int)
    /** Content of the text field focused on the TV, kept in step with [editText]. */
    val tvText: StateFlow<String>
    /** Hint of that field, e.g. "Rechercher". */
    val tvTextLabel: StateFlow<String?>
    /** The phone's text field changed: mirror it on the TV, live. */
    fun editText(text: String)
    /** Switches the remote notification (usable outside the app) on or off. */
    fun setNotificationEnabled(enabled: Boolean)
}
