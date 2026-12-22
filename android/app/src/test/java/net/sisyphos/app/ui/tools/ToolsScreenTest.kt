package net.sisyphos.app.ui.tools

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import net.sisyphos.app.R
import net.sisyphos.app.data.FakeJournalDao
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSettings
import net.sisyphos.app.tools.ToolSpec
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The real "Araçlar" screen: what it says, what a switch announces, and that it keeps clear of the system bars. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolsScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val low = ToolSpec("test.low", 1, Risk.LOW, R.string.models_title, R.string.models_empty, defaultPolicy = Policy.AUTO) {
        JsonObject(emptyMap())
    }
    private val registry = ToolRegistry(listOf(low))
    private lateinit var settings: ToolSettings
    private var backed = 0

    private fun show() {
        val store = PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("t.preferences_pb") }
        settings = ToolSettings(store, registry)
        val vm = ToolsViewModel(registry, settings, FakeJournalDao())
        rule.setContent { SisyphosTheme { ToolsScreen(vm) { backed++ } } }
        // The settings are read on another thread and handed to the main looper, which waitUntil alone does not run.
        rule.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.tools.isNotEmpty()
        }
        rule.waitForIdle()
    }

    @After
    fun stop() = scope.cancel()

    @Test
    fun theSwitchIsOneControlThatReadsItsNameAndItsState() {
        show()
        val toggle = rule.onNode(isToggleable())
        toggle.assertIsOff().assertHasClickAction()
        // one node for name, description and switch: a screen reader says "Modeller, ..., kapalı", not a bare "switch"
        val config = toggle.fetchSemanticsNode().config
        val spoken = config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
        assertTrue(spoken, "Modeller" in spoken)
        assertEquals(Role.Switch, config.getOrNull(SemanticsProperties.Role))
    }

    @Test
    fun theBackArrowGoesBack() {
        show()
        rule.onNodeWithContentDescription("Geri").performClick()
        assertEquals(1, backed)
    }

    @Test
    fun theBackArrowStaysBelowTheStatusBar() {
        show()
        val view = rule.activity.window.decorView
        rule.runOnUiThread {
            ViewCompat.dispatchApplyWindowInsets(
                view,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 96, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 120))
                    .build().toWindowInsets()!!.let { WindowInsetsCompat.toWindowInsetsCompat(it) },
            )
        }
        rule.waitForIdle()
        val top = rule.onNodeWithContentDescription("Geri").fetchSemanticsNode().boundsInRoot.top
        assertTrue("the arrow starts at y=$top, under the 96 px status bar", top >= 96f)
    }
}
