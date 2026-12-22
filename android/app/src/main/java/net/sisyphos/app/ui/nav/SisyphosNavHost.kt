@file:OptIn(ExperimentalSharedTransitionApi::class)

package net.sisyphos.app.ui.nav

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first
import net.sisyphos.app.net.events.ConnectionState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import net.sisyphos.app.R
import net.sisyphos.app.AppContainer
import net.sisyphos.app.SharedContent
import net.sisyphos.app.pairing.EnrollClient
import net.sisyphos.app.pairing.PairingScreen
import net.sisyphos.app.pairing.PairingViewModel
import android.app.Activity
import androidx.navigation.NavType
import androidx.navigation.navArgument
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.ui.chat.AttachmentPreparer
import net.sisyphos.app.ui.chat.ChatScreen
import net.sisyphos.app.ui.chat.ChatViewModel
import net.sisyphos.app.ui.chat.RepositoryChatBackend
import net.sisyphos.app.ui.conversations.ConversationsScreen
import net.sisyphos.app.ui.conversations.ConversationsViewModel
import net.sisyphos.app.ui.conversations.RepositoryConversationsBackend
import net.sisyphos.app.ui.models.ModelsTab
import net.sisyphos.app.ui.server.ServerTab
import net.sisyphos.app.ui.settings.SettingsTab
import net.sisyphos.app.ui.tools.ToolsScreen
import net.sisyphos.app.ui.tools.ToolsViewModel

/** Set where the list and the chat can hand an element to each other; null in tests and previews. */
val LocalHandover = staticCompositionLocalOf<Handover?> { null }

/** A conversation's title travels from its row to the chat's header and back. */
class Handover(private val shared: SharedTransitionScope, private val visibility: AnimatedVisibilityScope) {
    @Composable
    fun title(id: String): Modifier = with(shared) {
        Modifier.sharedBounds(
            rememberSharedContentState("title-$id"), visibility,
            enter = fadeIn(Motion.fade()), exit = fadeOut(Motion.fade()),
            boundsTransform = { _, _ -> Motion.settle() },
            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(ContentScale.FillWidth, Alignment.CenterStart),
        )
    }
}

@Composable
private fun AnimatedVisibilityScope.Handing(shared: SharedTransitionScope, content: @Composable () -> Unit) {
    val still = LocalStill.current
    val handover = remember(shared, this) { Handover(shared, this) }
    CompositionLocalProvider(LocalHandover provides handover.takeIf { !still }, content = content)
}

@Composable
fun SisyphosNavHost(container: AppContainer, debugQr: String?) {
    val nav = rememberNavController()
    // Decided once: unpairing later sends the user back through this graph's own navigation.
    val intent = (LocalContext.current as? Activity)?.intent
    val seeded = remember { DebugSeed.requested(intent) } // always false in release builds
    val start = remember { if (seeded) Routes.MAIN else startRoute(container.isPaired) }
    val connection by container.connectionState.collectAsState()
    LaunchedEffect(seeded) {
        if (seeded) {
            DebugSeed.seed(container)
            DebugSeed.openId(intent)?.let { container.requestOpenConversation(it) }
        }
    }
    val pending by container.pendingConversationId.collectAsState()
    LaunchedEffect(pending) {
        // A notification asked for a conversation: open it once the main graph is on screen.
        val id = pending ?: return@LaunchedEffect
        val route = nav.currentDestination?.route
        if (route == Routes.PAIRING || route == Routes.REPAIR || route == null) return@LaunchedEffect
        container.consumePendingConversation()
        val current = nav.currentBackStackEntry?.arguments?.getString("id")
        if (route != Routes.CHAT || current != id) nav.navigate(Routes.chat(id)) { launchSingleTop = true }
    }
    val share by container.shares.pending.collectAsState()
    LaunchedEffect(share) {
        // "Paylaş" from another app: a new conversation that holds the file or text; the user sends it.
        val pending = share ?: return@LaunchedEffect
        val route = nav.currentDestination?.route
        if (route == Routes.PAIRING || route == Routes.REPAIR || route == null) return@LaunchedEffect
        // A fresh chat every time (an older new chat may already hold a message), and only it takes this share.
        nav.navigate(Routes.chat(null, pending.serial))
    }
    val paired by container.paired.collectAsState()
    LaunchedEffect(paired) {
        // "Eşleştirmeyi kaldır" (or any other unpair): leave every screen of the wiped session.
        if (!paired && !seeded) {
            val route = nav.currentDestination?.route
            if (route != null && route != Routes.PAIRING && route != Routes.REPAIR) nav.navigate(Routes.PAIRING) { popUpTo(0) }
        }
    }
    LaunchedEffect(connection) {
        // The server revoked this device (4401/4403 or device_revoked over REST): only re-pairing helps.
        val route = nav.currentDestination?.route
        if (connection is ConnectionState.NeedsPairing && route != Routes.REPAIR && route != Routes.PAIRING) {
            nav.navigate(Routes.REPAIR) { popUpTo(nav.graph.findStartDestination().id) { inclusive = true } }
        }
    }
    val still = LocalStill.current
    // Deeper comes in from the right and lies on top; going back uncovers what was there (also under a back swipe).
    fun deeper(sign: Int) = { full: Int -> if (still) 0 else sign * full / 5 }
    SharedTransitionLayout {
    val shared = this
    NavHost(
        navController = nav, startDestination = start,
        enterTransition = { slideInHorizontally(Motion.slide, deeper(1)) + fadeIn(Motion.slowFade()) },
        exitTransition = { slideOutHorizontally(Motion.slide, deeper(-1)) + fadeOut(Motion.fade()) },
        popEnterTransition = { slideInHorizontally(Motion.slide, deeper(-1)) + fadeIn(Motion.slowFade()) },
        popExitTransition = { slideOutHorizontally(Motion.slide, deeper(1)) + fadeOut(Motion.fade()) },
    ) {
        composable(Routes.PAIRING) {
            val vm: PairingViewModel = viewModel(
                factory = PairingViewModel.Factory(
                    container.keyProvider, EnrollClient(), container.chainStore::save, container::onPaired,
                    container::restoredPairing,
                ),
            )
            PairingScreen(vm, debugQr) {
                nav.navigate(Routes.MAIN) { popUpTo(Routes.PAIRING) { inclusive = true } }
            }
        }
        composable(Routes.REPAIR) {
            val expired by container.events.expired.collectAsState()
            RepairScreen(expired) {
                container.unpair()
                nav.navigate(Routes.PAIRING) { popUpTo(Routes.REPAIR) { inclusive = true } }
            }
        }
        composable(Routes.MAIN) {
            Handing(shared) {
                MainScaffold(
                    container,
                    onOpenChat = { nav.navigate(Routes.chat(it)) },
                    onOpenTools = { nav.navigate(Routes.TOOLS) },
                )
            }
        }
        composable(Routes.TOOLS) { entry ->
            val vm: ToolsViewModel = viewModel(
                factory = ToolsViewModel.Factory(container.toolRegistry, container.toolSettings, container.db.journal()),
            )
            ToolsScreen(vm, rememberBack(nav, entry))
        }
        composable(
            Routes.CHAT,
            arguments = listOf(
                navArgument("id") { type = NavType.StringType },
                navArgument("share") { type = NavType.LongType; defaultValue = Routes.NO_SHARE },
            ),
        ) { entry ->
            val id = entry.arguments?.getString("id")?.takeIf { it != Routes.NEW_CHAT }
            val shareSerial = entry.arguments?.getLong("share") ?: Routes.NO_SHARE
            val context = LocalContext.current
            val backend = remember(container) {
                RepositoryChatBackend(
                    container.chat, container.conversations, container.models, container.modelsState,
                    container.db, container.toolRegistry, container.toolSettings, container.proposals, container.sessionScope,
                    container.drafts, container.deletedConversations,
                )
            }
            val preparer = remember(context) { AttachmentPreparer(context.applicationContext) }
            val vm: ChatViewModel = viewModel(
                key = "chat-${id ?: "new"}",
                factory = ChatViewModel.Factory(backend, id, leftovers = shareSerial == Routes.NO_SHARE, preparer::prepare),
            )
            if (id == null && shareSerial != Routes.NO_SHARE) {
                val sharedNow by container.shares.pending.collectAsState()
                LaunchedEffect(sharedNow) {
                    when (val taken = if (sharedNow != null) container.shares.take(shareSerial) else null) {
                        is SharedContent.Text -> vm.appendDraft(taken.text)
                        is SharedContent.File -> vm.attachPrepared(taken.file)
                        null -> Unit
                    }
                }
            }
            // The entry is reused when a notification opens another chat (launchSingleTop), and with it everything
            // rememberSaveable holds: keyed by the conversation, one chat's draft and dialogs can never show in another.
            key(id, shareSerial) {
                Handing(shared) { ChatScreen(vm, connection, rememberBack(nav, entry)) }
            }
        }
    }
    }
}

/**
 * The arrow in a screen's own bar: pops this screen once, and only while it is the one on top and resumed. A second
 * tap before the pop animation has even started finds this screen already marked as leaving and does nothing, so
 * one tap pops one entry and a double tap cannot empty the stack.
 */
@Composable
private fun rememberBack(nav: NavHostController, entry: NavBackStackEntry): () -> Unit {
    var leaving by remember(entry) { mutableStateOf(false) }
    return {
        if (!leaving && entry.lifecycle.currentState == Lifecycle.State.RESUMED) {
            leaving = true
            nav.popBackStack()
        }
    }
}

@Composable
private fun MainScaffold(
    container: AppContainer,
    onOpenChat: (String?) -> Unit,
    onOpenTools: () -> Unit,
) {
    val tabNav = rememberNavController()
    AskNotificationPermissionOnce(container)
    val tabs = listOf(
        NavTab(Routes.CHATS, stringResource(R.string.nav_chats), Icons.Outlined.ChatBubbleOutline, Icons.Filled.ChatBubble),
        NavTab(Routes.MODELS, stringResource(R.string.nav_models), Icons.Outlined.Memory, Icons.Filled.Memory),
        NavTab(Routes.SERVER, stringResource(R.string.nav_server), Icons.Outlined.Dns, Icons.Filled.Dns),
        NavTab(Routes.SETTINGS, stringResource(R.string.nav_settings), Icons.Outlined.Settings, Icons.Filled.Settings),
    )
    fun place(entry: NavBackStackEntry?) = tabs.indexOfFirst { tab -> entry?.destination?.hierarchy?.any { it.route == tab.route } == true }
    val current by tabNav.currentBackStackEntryAsState()
    val still = LocalStill.current
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            HillNav(tabs, place(current).coerceAtLeast(0), onChoose = { tab ->
                tabNav.navigate(tab.route) {
                    popUpTo(tabNav.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            })
        },
    ) { padding ->
        // The pages lie side by side in the order of the bar: a new one comes from its own side, as the stone does.
        fun AnimatedContentTransitionScope<NavBackStackEntry>.way() =
            if (still) 0 else if (place(targetState) > place(initialState)) 1 else -1
        NavHost(
            navController = tabNav,
            startDestination = Routes.CHATS,
            modifier = Modifier.padding(padding),
            enterTransition = { val way = way(); slideInHorizontally(Motion.slide) { way * it / 12 } + fadeIn(Motion.slowFade()) },
            exitTransition = { fadeOut(Motion.fade()) },
        ) {
            composable(Routes.CHATS) {
                val backend = remember(container) { RepositoryConversationsBackend(container.conversations, container.db) }
                val vm: ConversationsViewModel = viewModel(factory = ConversationsViewModel.Factory(backend))
                val connection by container.connectionState.collectAsState()
                ConversationsScreen(vm, connection, onOpen = { onOpenChat(it) }, onNew = { onOpenChat(null) })
            }
            composable(Routes.MODELS) { ModelsTab(container) }
            composable(Routes.SERVER) { ServerTab(container) }
            composable(Routes.SETTINGS) { SettingsTab(container, onOpenTools) }
        }
    }
}

/** Asks for POST_NOTIFICATIONS the first time the main screen shows (Android 13+); never again after that. */
@Composable
private fun AskNotificationPermissionOnce(container: AppContainer) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        val needed = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needed && !container.settings.notificationPermissionAsked.first()) {
            container.settings.setNotificationPermissionAsked(true)
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
