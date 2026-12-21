package net.sisyphos.app.ui.nav

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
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
import net.sisyphos.app.pairing.EnrollClient
import net.sisyphos.app.pairing.PairingScreen
import net.sisyphos.app.pairing.PairingViewModel
import net.sisyphos.app.ui.conversations.ConversationsPlaceholderScreen
import net.sisyphos.app.ui.models.ModelsPlaceholderScreen
import net.sisyphos.app.ui.server.ServerPlaceholderScreen
import net.sisyphos.app.ui.settings.SettingsPlaceholderScreen

private data class Tab(val route: String, val labelRes: Int, val icon: ImageVector)

private val Tabs = listOf(
    Tab(Routes.CHATS, R.string.nav_chats, Icons.Outlined.ChatBubbleOutline),
    Tab(Routes.MODELS, R.string.nav_models, Icons.Outlined.Memory),
    Tab(Routes.SERVER, R.string.nav_server, Icons.Outlined.Dns),
    Tab(Routes.SETTINGS, R.string.nav_settings, Icons.Outlined.Settings),
)

@Composable
fun SisyphosNavHost(container: AppContainer, debugQr: String?) {
    val nav = rememberNavController()
    // Decided once: unpairing later sends the user back through this graph's own navigation.
    val start = remember { startRoute(container.isPaired) }
    NavHost(navController = nav, startDestination = start) {
        composable(Routes.PAIRING) {
            val vm: PairingViewModel = viewModel(
                factory = PairingViewModel.Factory(container.keyProvider, EnrollClient(), container.chainStore::save),
            )
            PairingScreen(vm, debugQr) {
                nav.navigate(Routes.MAIN) { popUpTo(Routes.PAIRING) { inclusive = true } }
            }
        }
        composable(Routes.MAIN) { MainScaffold() }
    }
}

@Composable
private fun MainScaffold() {
    val tabNav = rememberNavController()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = { BottomBar(tabNav) },
    ) { padding ->
        NavHost(
            navController = tabNav,
            startDestination = Routes.CHATS,
            modifier = Modifier.padding(padding),
        ) {
            composable(Routes.CHATS) { ConversationsPlaceholderScreen() }
            composable(Routes.MODELS) { ModelsPlaceholderScreen() }
            composable(Routes.SERVER) { ServerPlaceholderScreen() }
            composable(Routes.SETTINGS) { SettingsPlaceholderScreen() }
        }
    }
}

@Composable
private fun BottomBar(nav: NavHostController) {
    val entry by nav.currentBackStackEntryAsState()
    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Tabs.forEach { tab ->
            val selected = entry?.destination?.hierarchy?.any { it.route == tab.route } == true
            NavigationBarItem(
                selected = selected,
                onClick = {
                    nav.navigate(tab.route) {
                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { Text(stringResource(tab.labelRes)) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primary,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}
