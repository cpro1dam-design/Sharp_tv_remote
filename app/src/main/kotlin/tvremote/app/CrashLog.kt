package tvremote.app

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Keeps the last error (crash or refused notification) in a file, so the app can show it
 * at the next start, ready to copy and send: there is no other way to see what went wrong
 * on the phone.
 */
object CrashLog {
    private fun file(context: Context) = File(context.filesDir, "last_error.txt")

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(context: Context, error: Throwable) {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        file(context).writeText(
            "Télécommande TV ${info.versionName} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n\n" +
                error.stackTraceToString().take(6000)
        )
    }

    /** The recorded error, if any, removed once read. */
    fun take(context: Context): String? {
        val f = file(context)
        if (!f.exists()) return null
        return f.readText().also { f.delete() }
    }
}

class TvRemoteApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
