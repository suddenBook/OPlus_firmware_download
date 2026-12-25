package com.desmond.ofd.ui.nav

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import com.desmond.ofd.R
import kotlinx.serialization.Serializable

/**
 * Type-safe navigation routes — Compose Navigation 2.8+ resolves these via Kotlin
 * Serialization, eliminating string-typo bugs at compile time.
 */
@Serializable object HomeRoute
@Serializable object DownloadsRoute
@Serializable object InfoRoute

/** Top-level destination metadata used by the adaptive navigation suite (rail/bar/drawer). */
enum class TopDestination(
    @param:StringRes val labelRes: Int,
    @param:DrawableRes val iconRes: Int,
    val matches: (NavDestination?) -> Boolean,
) {
    Home(R.string.nav_home, R.drawable.ic_home, { it?.hasRoute<HomeRoute>() == true }),
    Downloads(R.string.nav_downloads, R.drawable.ic_download, { it?.hasRoute<DownloadsRoute>() == true }),
    Settings(R.string.nav_info, R.drawable.ic_info, { it?.hasRoute<InfoRoute>() == true });

    companion object {
        fun fromDestination(destination: NavDestination?): TopDestination =
            entries.firstOrNull { it.matches(destination) } ?: Home
    }
}
