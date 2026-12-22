package net.sisyphos.app.ui.tools

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The project has no Compose UI test runner, so this guards the live-test bug (the top bar under the status bar)
 * at the source: the window is edge-to-edge, and a full-screen route has to claim the bar insets itself.
 */
class ToolsScreenInsetsTest {
    @Test
    fun theToolsScreenKeepsClearOfTheSystemBars() {
        val source = File("src/main/java/net/sisyphos/app/ui/tools/ToolsScreen.kt").readText()
        val root = source.substringAfter("fun ToolsScreen(").substringBefore("Row(")
        assertTrue(root, "Modifier.fillMaxSize().statusBarsPadding()" in root)
        assertTrue(root, "navigationBarsPadding()" in root)
    }
}
