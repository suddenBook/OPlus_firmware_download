package com.desmond.ofd.ui

import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.desmond.ofd.R
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.needsUser
import com.desmond.ofd.ui.nav.DownloadsRoute
import com.desmond.ofd.ui.nav.HomeRoute
import com.desmond.ofd.ui.nav.InfoRoute
import com.desmond.ofd.ui.nav.TopDestination
import com.desmond.ofd.ui.screens.DownloadsScreen
import com.desmond.ofd.ui.screens.HomeScreen
import com.desmond.ofd.ui.screens.SettingsScreen
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Opens the downloads when [showDownloads] is set, and then calls [onDownloadsShown]. */
@Composable
fun AppRoot(showDownloads: Boolean = false, onDownloadsShown: () -> Unit = {}) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val current = TopDestination.fromDestination(backStackEntry?.destination)
    val context = LocalContext.current
    val downloadsNeedUser by remember {
        // Only the answer matters here, not the progress that changes several times a second.
        DownloadCoordinator.get(context).jobs
            .map { jobs -> jobs.values.any { it.state.needsUser } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            TopDestination.entries.forEach { dest ->
                item(
                    selected = current == dest,
                    onClick = { navigateToDestination(navController, dest) },
                    icon = {
                        Icon(painterResource(dest.iconRes), contentDescription = stringResource(dest.labelRes))
                    },
                    label = { Text(stringResource(dest.labelRes)) },
                    badge = if (dest == TopDestination.Downloads && downloadsNeedUser) {
                        { AttentionBadge() }
                    } else null,
                )
            }
        },
    ) {
        NavHost(
            navController = navController,
            startDestination = HomeRoute,
        ) {
            composable<HomeRoute> { HomeScreen() }
            composable<DownloadsRoute> { DownloadsScreen() }
            composable<InfoRoute> { SettingsScreen() }
        }
        // Not before the NavHost, which gives the controller its destinations.
        LaunchedEffect(showDownloads) {
            if (!showDownloads) return@LaunchedEffect
            navigateToDestination(navController, TopDestination.Downloads)
            onDownloadsShown()
        }
    }
}

@Composable
private fun AttentionBadge() {
    val description = stringResource(R.string.download_needs_attention)
    Badge(Modifier.semantics { contentDescription = description })
}

private fun navigateToDestination(navController: NavHostController, destination: TopDestination) {
    val route: Any = when (destination) {
        TopDestination.Home -> HomeRoute
        TopDestination.Downloads -> DownloadsRoute
        TopDestination.Settings -> InfoRoute
    }
    navController.navigate(route) {
        popUpTo(navController.graph.startDestinationId) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}
