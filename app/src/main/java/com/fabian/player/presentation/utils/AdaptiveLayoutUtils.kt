package com.fabian.player.presentation.utils

import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.window.core.layout.WindowSizeClass

internal fun resolveIsLandscapeOrWideWindow(
    containerWidthPx: Int,
    containerHeightPx: Int,
    containerWidthDp: Dp,
    containerHeightDp: Dp,
    fallbackScreenWidthDp: Int,
    fallbackScreenHeightDp: Int
): Boolean {
    if (containerWidthPx > 0 && containerHeightPx > 0) {
        return containerWidthPx >= containerHeightPx
    }
    if (containerWidthDp.isSpecified &&
        containerHeightDp.isSpecified &&
        containerWidthDp.value.isFinite() &&
        containerHeightDp.value.isFinite() &&
        containerWidthDp > 0.dp &&
        containerHeightDp > 0.dp
    ) {
        return containerWidthDp >= containerHeightDp
    }
    return fallbackScreenWidthDp >= fallbackScreenHeightDp
}

internal fun resolveUseNavigationRail(
    isLandscapeOrWide: Boolean,
    windowWidthDp: Dp,
    isAtLeastMediumWidth: Boolean
): Boolean {
    if (!isLandscapeOrWide) return false
    return if (windowWidthDp.isSpecified && windowWidthDp.value.isFinite() && windowWidthDp > 0.dp) {
        windowWidthDp >= WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND.dp
    } else {
        isAtLeastMediumWidth
    }
}

@Composable
fun rememberWindowWidthDp(): Dp {
    val windowInfo = LocalWindowInfo.current
    val configuration = LocalConfiguration.current
    val containerWidthDp = windowInfo.containerDpSize.width
    return if (containerWidthDp.isSpecified && containerWidthDp.value.isFinite() && containerWidthDp > 0.dp) {
        containerWidthDp
    } else {
        configuration.screenWidthDp.dp
    }
}

@Composable
fun rememberIsLandscapeOrWideLayout(): Boolean {
    val windowInfo = LocalWindowInfo.current
    val configuration = LocalConfiguration.current
    return resolveIsLandscapeOrWideWindow(
        containerWidthPx = windowInfo.containerSize.width,
        containerHeightPx = windowInfo.containerSize.height,
        containerWidthDp = windowInfo.containerDpSize.width,
        containerHeightDp = windowInfo.containerDpSize.height,
        fallbackScreenWidthDp = configuration.screenWidthDp,
        fallbackScreenHeightDp = configuration.screenHeightDp
    )
}

/**
 * Only switches to wide/tablet rail & multi-pane layouts when horizontal/landscape AND at least
 * medium width, so vertical tablets keep a clean phone-style layout instead of elongated panes.
 */
@Composable
fun rememberUseNavigationRail(): Boolean {
    val windowSizeClass = currentWindowAdaptiveInfoV2().windowSizeClass
    val isLandscapeOrWide = rememberIsLandscapeOrWideLayout()
    val windowWidthDp = rememberWindowWidthDp()
    return resolveUseNavigationRail(
        isLandscapeOrWide = isLandscapeOrWide,
        windowWidthDp = windowWidthDp,
        isAtLeastMediumWidth = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    )
}
