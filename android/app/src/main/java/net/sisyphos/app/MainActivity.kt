package net.sisyphos.app

import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import net.sisyphos.app.pairing.DebugPayload
import net.sisyphos.app.ui.nav.SisyphosNavHost
import net.sisyphos.app.ui.theme.SisyphosTheme

class MainActivity : ComponentActivity() {
    private val container get() = (application as SisyphosApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        takeConversationExtra(intent)
        val debugQr = DebugPayload.fromIntent(intent) // always null in release builds
        setContent {
            SisyphosTheme {
                SisyphosNavHost(container, debugQr)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeConversationExtra(intent)
    }

    /** A "Yanıt hazır" notification carries the conversation to open; the chat UI consumes the request. */
    private fun takeConversationExtra(intent: Intent?) {
        intent?.getStringExtra(EXTRA_CONVERSATION_ID)?.let { container.requestOpenConversation(it) }
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "net.sisyphos.app.extra.CONVERSATION_ID"
    }
}
