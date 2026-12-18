package tvremote.app

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tvremote.app.ui.AppTheme
import tvremote.app.ui.PairingScreen
import tvremote.app.ui.RemoteScreen
import tvremote.app.ui.SetupScreen

class MainActivity : ComponentActivity() {

    private val vm: RemoteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = vm.onForeground()
            override fun onStop(owner: LifecycleOwner) = vm.onBackground()
        })

        val lastError = CrashLog.take(this)

        setContent {
            AppTheme {
                val state by vm.state.collectAsStateWithLifecycle()
                when (state.screen) {
                    Screen.Setup -> SetupScreen(state, vm)
                    Screen.Pairing -> PairingScreen(state, vm)
                    Screen.Remote -> RemoteScreen(state, vm)
                }
                var error by remember { mutableStateOf(lastError) }
                error?.let { text -> ErrorReport(text) { error = null } }
            }
        }
    }

    /** Shows the last recorded error, ready to copy and send. */
    @androidx.compose.runtime.Composable
    private fun ErrorReport(text: String, onClose: () -> Unit) {
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text("L'appli a rencontré une erreur") },
            text = {
                Text(
                    "Copie ce rapport et envoie-le pour qu'on corrige le problème :\n\n$text",
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Erreur Télécommande TV", text))
                    Toast.makeText(this, "Rapport copié", Toast.LENGTH_SHORT).show()
                    onClose()
                }) { Text("Copier") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Fermer") } },
        )
    }

    // The phone's volume buttons drive the TV volume instead of the phone's.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> vm.onPhoneVolumeKey(up = true) || super.onKeyDown(keyCode, event)
        KeyEvent.KEYCODE_VOLUME_DOWN -> vm.onPhoneVolumeKey(up = false) || super.onKeyDown(keyCode, event)
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            vm.state.value.screen == Screen.Remote
        ) true else super.onKeyUp(keyCode, event)
}
