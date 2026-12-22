package net.sisyphos.app

import android.graphics.Color
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.sisyphos.app.ui.chat.AttachmentPreparer
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import net.sisyphos.app.pairing.DebugPayload
import net.sisyphos.app.ui.nav.SisyphosNavHost
import net.sisyphos.app.ui.theme.SisyphosTheme
import net.sisyphos.app.ui.theme.ThemeChoice
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

class MainActivity : ComponentActivity() {
    private val container get() = (application as SisyphosApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        // Only the launching intent counts: after a recreation (rotation, process death) the old extras are stale.
        if (savedInstanceState == null) handleIntent(intent)
        val debugQr = DebugPayload.fromIntent(intent) // always null in release builds
        // Read before the first frame, so that the app never flashes in the other theme. A small local file.
        val saved = runBlocking { runCatching { container.settings.theme.first() }.getOrNull() }
        setContent {
            val theme by container.settings.theme.collectAsState(saved)
            SisyphosTheme(ThemeChoice.parse(theme)) {
                SisyphosNavHost(container, debugQr)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /**
     * Intents from other apps are untrusted (the activity is exported). A "Yanıt hazır" notification carries the
     * conversation to open (a valid ULID only); "Paylaş" carries one file or some text for a new conversation. Both
     * are ignored while the app is not paired, and the extras are removed once used.
     */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val conversation = runCatching { intent.getStringExtra(EXTRA_CONVERSATION_ID) }.getOrNull()
        intent.removeExtra(EXTRA_CONVERSATION_ID)
        if (!container.isPaired) {
            if (intent.action == Intent.ACTION_SEND) {
                intent.action = Intent.ACTION_MAIN
                intent.removeExtra(Intent.EXTRA_STREAM)
                intent.removeExtra(Intent.EXTRA_TEXT)
            }
            return
        }
        IntentInput.conversationId(conversation)?.let { container.requestOpenConversation(it) }
        if (intent.action == Intent.ACTION_SEND) {
            val stream = runCatching { intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()
            val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
            val request = IntentInput.parseShare(intent.action, intent.type, stream?.toString(), text)
            intent.action = Intent.ACTION_MAIN
            intent.removeExtra(Intent.EXTRA_STREAM)
            intent.removeExtra(Intent.EXTRA_TEXT)
            if (request != null) offerShare(request)
        }
    }

    /** Reads a shared file at once (the read grant ends with this activity) and hands it to the new chat. */
    private fun offerShare(request: ShareRequest) {
        when (request) {
            is ShareRequest.Text -> container.offerShare(SharedContent.Text(request.text))
            is ShareRequest.File -> {
                val preparer = AttachmentPreparer(applicationContext)
                container.appScope.launch {
                    try {
                        container.offerShare(SharedContent.File(preparer.prepare(request.uri)))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(applicationContext, R.string.share_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "net.sisyphos.app.extra.CONVERSATION_ID"
    }
}
