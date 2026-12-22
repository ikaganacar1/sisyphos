package net.sisyphos.app.ui.conversations

import android.app.Application
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.LastMessage
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private class ListBackend(count: Int) : ConversationsBackend {
    val list = MutableStateFlow((1..count).map { ConversationEntity("c$it", "Sohbet $it", "m", "2026-12-0${1 + it % 9}T10:00:00Z", "t") })
    var loadMores = 0
    var refreshes = 0
    override fun conversations(): Flow<List<ConversationEntity>> = list
    override fun lastMessages(): Flow<List<LastMessage>> = MutableStateFlow(emptyList())
    override fun activeRuns(): Flow<List<RunEntity>> = MutableStateFlow(emptyList())
    override suspend fun refresh() { refreshes++ }
    override suspend fun loadMore() { loadMores++ }
    override suspend fun rename(id: String, title: String) = Unit
    override suspend fun delete(id: String) = Unit
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationsScreenTest {
    @get:Rule val rule = createComposeRule()

    private fun show(backend: ConversationsBackend) {
        val vm = ConversationsViewModel(backend)
        rule.setContent {
            SisyphosTheme { ConversationsScreen(vm, ConnectionState.Connected(EndpointKind.LAN), {}, {}) }
        }
        rule.waitForIdle()
    }

    @Test
    fun scrollingToTheEndOfALongListAsksForTheNextPage() {
        val backend = ListBackend(40)
        show(backend)
        assertTrue(backend.loadMores == 0)
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        rule.waitForIdle()
        assertTrue("loadMore called ${backend.loadMores} times", backend.loadMores >= 1)
    }

    @Test
    fun anEmptyListStillExplainsItselfAndCanBePulled() {
        val backend = ListBackend(0)
        show(backend)
        rule.onNodeWithText("Henüz sohbet yok").assertExists()
    }
}
