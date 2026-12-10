package com.fabian.player.presentation.utils

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AdaptiveLayoutUtilsTest {

    @Test
    fun `portrait tablet container dimensions stay vertical even when fallback matches portrait`() {
        val isWide = resolveIsLandscapeOrWideWindow(
            containerWidthPx = 1200,
            containerHeightPx = 2000,
            containerWidthDp = 600.dp,
            containerHeightDp = 1000.dp,
            fallbackScreenWidthDp = 600,
            fallbackScreenHeightDp = 1000
        )

        assertFalse(isWide)
        assertFalse(
            resolveUseNavigationRail(
                isLandscapeOrWide = isWide,
                windowWidthDp = 600.dp,
                isAtLeastMediumWidth = true
            )
        )
    }

    @Test
    fun `landscape tablet container dimensions enable navigation rail`() {
        val isWide = resolveIsLandscapeOrWideWindow(
            containerWidthPx = 2000,
            containerHeightPx = 1200,
            containerWidthDp = 1000.dp,
            containerHeightDp = 600.dp,
            fallbackScreenWidthDp = 600,
            fallbackScreenHeightDp = 1000
        )

        assertTrue(isWide)
        assertTrue(
            resolveUseNavigationRail(
                isLandscapeOrWide = isWide,
                windowWidthDp = 1000.dp,
                isAtLeastMediumWidth = false
            )
        )
    }

    @Test
    fun `compact width landscape phone keeps bottom bar instead of navigation rail`() {
        val isWide = resolveIsLandscapeOrWideWindow(
            containerWidthPx = 1100,
            containerHeightPx = 700,
            containerWidthDp = 550.dp,
            containerHeightDp = 350.dp,
            fallbackScreenWidthDp = 550,
            fallbackScreenHeightDp = 350
        )

        assertTrue(isWide)
        assertFalse(
            resolveUseNavigationRail(
                isLandscapeOrWide = isWide,
                windowWidthDp = 550.dp,
                isAtLeastMediumWidth = true
            )
        )
    }

    @Test
    fun `square medium-width window enables navigation rail`() {
        val isWide = resolveIsLandscapeOrWideWindow(
            containerWidthPx = 1340,
            containerHeightPx = 1340,
            containerWidthDp = 670.dp,
            containerHeightDp = 670.dp,
            fallbackScreenWidthDp = 670,
            fallbackScreenHeightDp = 670
        )

        assertTrue(isWide)
        assertTrue(
            resolveUseNavigationRail(
                isLandscapeOrWide = isWide,
                windowWidthDp = 670.dp,
                isAtLeastMediumWidth = true
            )
        )
    }

    @Test
    fun `unspecified container size falls back cleanly to dp and configuration dimensions`() {
        assertTrue(
            resolveIsLandscapeOrWideWindow(
                containerWidthPx = 0,
                containerHeightPx = 0,
                containerWidthDp = 840.dp,
                containerHeightDp = 420.dp,
                fallbackScreenWidthDp = 420,
                fallbackScreenHeightDp = 840
            )
        )
        assertFalse(
            resolveIsLandscapeOrWideWindow(
                containerWidthPx = 0,
                containerHeightPx = 0,
                containerWidthDp = Dp.Unspecified,
                containerHeightDp = Dp.Unspecified,
                fallbackScreenWidthDp = 600,
                fallbackScreenHeightDp = 1000
            )
        )
        assertTrue(
            resolveUseNavigationRail(
                isLandscapeOrWide = true,
                windowWidthDp = Dp.Unspecified,
                isAtLeastMediumWidth = true
            )
        )
    }
}
