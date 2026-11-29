package com.fabian.player.presentation.utils

import android.content.res.Configuration
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.window.core.layout.WindowSizeClass

@Composable
fun rememberIsLandscapeOrWideLayout(): Boolean {
    val configuration = LocalConfiguration.current
    return configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        configuration.screenWidthDp >= configuration.screenHeightDp
}

/**
 * Only switches to wide/tablet rail & multi-pane layouts when horizontal/landscape AND at least
 * medium width, so vertical tablets keep a clean phone-style layout instead of elongated panes.
 */
@Composable
fun rememberUseNavigationRail(): Boolean {
    val windowSizeClass = currentWindowAdaptiveInfoV2().windowSizeClass
    val isLandscapeOrWide = rememberIsLandscapeOrWideLayout()
    return isLandscapeOrWide &&
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
}
