package net.sisyphos.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import net.sisyphos.app.pairing.DebugPayload
import net.sisyphos.app.ui.nav.SisyphosNavHost
import net.sisyphos.app.ui.theme.SisyphosTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        val container = (application as SisyphosApp).container
        val debugQr = DebugPayload.fromIntent(intent) // always null in release builds
        setContent {
            SisyphosTheme {
                SisyphosNavHost(container, debugQr)
            }
        }
    }
}
