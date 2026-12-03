package com.fabian.player.presentation.components

import android.graphics.Matrix
import android.graphics.RectF
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import com.fabian.player.data.preferences.CollagePattern
import com.fabian.player.utils.shapes.RoundedStarShape

private val WideCollageBreakpoint = 420.dp

@Stable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun buildCollageConfigs(
    pattern: CollagePattern,
    min: Dp,
    boxMaxWidth: Dp = 300.dp,
    boxMaxHeight: Dp
): List<Config> {
    if (boxMaxWidth >= WideCollageBreakpoint) {
        return when (pattern) {
            CollagePattern.COSMIC_SWIRL -> cosmicSwirlWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.HONEYCOMB_GROOVE -> honeycombGrooveWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.VINYL_STACK -> vinylStackWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.PIXEL_MOSAIC -> pixelMosaicWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.STARDUST_SCATTER -> stardustScatterWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.SOFT_ORBIT -> softOrbitWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.ARROW_FANFARE -> arrowFanfareWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.SUNNY_BLOOM -> sunnyBloomWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.PIXEL_COOKIE -> pixelCookieWideConfigs(min, boxMaxWidth, boxMaxHeight)
            CollagePattern.HEART_GARDEN -> heartGardenWideConfigs(min, boxMaxWidth, boxMaxHeight)
        }
    }
    return when (pattern) {
        CollagePattern.COSMIC_SWIRL -> cosmicSwirlConfigs(min, boxMaxHeight)
        CollagePattern.HONEYCOMB_GROOVE -> honeycombGrooveConfigs(min, boxMaxHeight)
        CollagePattern.VINYL_STACK -> vinylStackConfigs(min, boxMaxHeight)
        CollagePattern.PIXEL_MOSAIC -> pixelMosaicConfigs(min, boxMaxHeight)
        CollagePattern.STARDUST_SCATTER -> stardustScatterConfigs(min, boxMaxHeight)
        CollagePattern.SOFT_ORBIT -> softOrbitConfigs(min, boxMaxHeight)
        CollagePattern.ARROW_FANFARE -> arrowFanfareConfigs(min, boxMaxHeight)
        CollagePattern.SUNNY_BLOOM -> sunnyBloomConfigs(min, boxMaxHeight)
        CollagePattern.PIXEL_COOKIE -> pixelCookieConfigs(min, boxMaxHeight)
        CollagePattern.HEART_GARDEN -> heartGardenConfigs(min, boxMaxHeight)
    }
}

/**
 * Fits a [RoundedPolygon] into the outline size with uniform scaling and centres it, so wide tiles
 * keep the polygon's proportions instead of stretching it. The polygon path and its bounds are
 * computed once; each outline transforms a copy.
 */
private class MaterialPolygonShape(polygon: RoundedPolygon) : Shape {
    private val basePath: android.graphics.Path = polygon.toPath()
    private val bounds = RectF().also { basePath.computeBounds(it, true) }

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        val androidPath = android.graphics.Path(basePath)
        val sourceWidth = bounds.width()
        val sourceHeight = bounds.height()
        if (sourceWidth > 0f && sourceHeight > 0f) {
            val matrix = Matrix()
            matrix.postTranslate(-bounds.left, -bounds.top)
            val scale = minOf(size.width / sourceWidth, size.height / sourceHeight)
            matrix.postScale(scale, scale)
            matrix.postTranslate(
                (size.width - sourceWidth * scale) / 2f,
                (size.height - sourceHeight * scale) / 2f,
            )
            androidPath.transform(matrix)
        }

        return Outline.Generic(androidPath.asComposePath())
    }
}

private fun RoundedPolygon.asShape(): Shape = MaterialPolygonShape(this)

/** Original pattern — preserved exactly as-is. */
private fun cosmicSwirlConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.8f, width = min * 0.48f, height = min * 0.8f, align = Alignment.Center, rot = 45f, shape = RoundedCornerShape(percent = 50), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.4f, width = min * 0.24f, height = min * 0.24f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = (300.dp * 0.05f), offsetY = (boxMaxHeight * 0.05f)),
    Config(size = min * 0.4f, width = min * 0.24f, height = min * 0.24f, align = Alignment.BottomEnd, rot = 0f, shape = CircleShape, offsetX = -(300.dp * 0.05f), offsetY = -(boxMaxHeight * 0.05f)),
    Config(size = min * 0.6f, width = min * 0.35f, height = min * 0.35f, align = Alignment.TopStart, rot = -20f, shape = RoundedCornerShape(20.dp), offsetX = (300.dp * 0.1f), offsetY = (boxMaxHeight * 0.1f)),
    Config(size = min * 0.9f, width = min * 0.9f, height = min * 0.9f, align = Alignment.BottomEnd, rot = 0f, shape = RoundedStarShape(sides = 6, curve = 0.09, rotation = 45f), offsetX = 42.dp, offsetY = 0.dp)
)

/** Hexagon-themed organic layout with rounded stars and mixed shapes. */
private fun honeycombGrooveConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.7f, width = min * 0.7f, height = min * 0.7f, align = Alignment.Center, rot = 0f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 0f), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.35f, width = min * 0.22f, height = min * 0.22f, align = Alignment.TopEnd, rot = 15f, shape = RoundedCornerShape(16.dp), offsetX = -(300.dp * 0.03f), offsetY = (boxMaxHeight * 0.04f)),
    Config(size = min * 0.3f, width = min * 0.18f, height = min * 0.18f, align = Alignment.BottomStart, rot = 0f, shape = CircleShape, offsetX = (300.dp * 0.04f), offsetY = -(boxMaxHeight * 0.04f)),
    Config(size = min * 0.55f, width = min * 0.55f, height = min * 0.55f, align = Alignment.BottomStart, rot = -10f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 30f), offsetX = (300.dp * 0.02f), offsetY = -(boxMaxHeight * 0.02f)),
    Config(size = min * 0.55f, width = min * 0.42f, height = min * 0.55f, align = Alignment.TopEnd, rot = 30f, shape = RoundedCornerShape(percent = 50), offsetX = -(300.dp * 0.06f), offsetY = (boxMaxHeight * 0.03f))
)

/** Cascading discs / record-inspired circles. */
private fun vinylStackConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.55f, width = min * 0.55f, height = min * 0.55f, align = Alignment.CenterStart, rot = 0f, shape = CircleShape, offsetX = (300.dp * 0.02f), offsetY = 0.dp),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.38f, align = Alignment.CenterEnd, rot = 0f, shape = CircleShape, offsetX = -(300.dp * 0.04f), offsetY = -(boxMaxHeight * 0.08f)),
    Config(size = min * 0.0f, width = min * 0.15f, height = min * 0.15f, align = Alignment.TopEnd, rot = -45f, shape = RoundedCornerShape(percent = 50), offsetX = -(300.dp * 0.02f), offsetY = (boxMaxHeight * 0.43f)),
    Config(size = min * 0.5f, width = min * 0.5f, height = min * 0.5f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = 70.dp, offsetY = -(boxMaxHeight * 0.02f)),
    Config(size = min * 0.35f, width = min * 0.35f, height = min * 0.35f, align = Alignment.BottomStart, rot = 0f, shape = RoundedStarShape(sides = 8, curve = 0.06, rotation = 22f), offsetX = (300.dp * 0.05f), offsetY = -(boxMaxHeight * 0.03f))
)

/** Grid-like arrangement of tilted rounded rectangles. */
private fun pixelMosaicConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.65f, width = min * 0.42f, height = min * 0.65f, align = Alignment.TopStart, rot = 0f, shape = RoundedCornerShape(24.dp), offsetX = (300.dp * 0.03f), offsetY = (boxMaxHeight * 0.02f)),
    Config(size = min * 0.45f, width = min * 0.52f, height = min * 0.42f, align = Alignment.TopEnd, rot = 8f, shape = RoundedCornerShape(20.dp), offsetX = -(300.dp * 0.04f), offsetY = (boxMaxHeight * 0.06f)),
    Config(size = min * 0.1f, width = min * 0.52f, height = min * 0.12f, align = Alignment.BottomEnd, rot = -5f, shape = RoundedCornerShape(12.dp), offsetX = -(300.dp * 0.06f), offsetY = -(boxMaxHeight * 0.05f)),
    Config(size = min * 0.55f, width = min * 0.42f, height = min * 0.52f, align = Alignment.BottomEnd, rot = -12f, shape = RoundedCornerShape(28.dp), offsetX = -(300.dp * 0.02f), offsetY = -(boxMaxHeight * 0.02f)),
    Config(size = min * 0.4f, width = min * 0.50f, height = min * 0.48f, align = Alignment.TopStart, rot = 5f, shape = RoundedCornerShape(16.dp), offsetX = (300.dp * 0.04f), offsetY = (boxMaxHeight * 0.04f))
)

/** Star-heavy whimsical arrangement with mixed star variants. */
private fun stardustScatterConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.65f, width = min * 0.65f, height = min * 0.65f, align = Alignment.Center, rot = 10f, shape = RoundedStarShape(sides = 5, curve = 0.12, rotation = 0f), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.37f, width = min * 0.22f, height = min * 0.22f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = (300.dp * 0.04f), offsetY = (boxMaxHeight * 0.03f)),
    Config(size = min * 0.36f, width = min * 0.26f, height = min * 0.26f, align = Alignment.BottomEnd, rot = 0f, shape = RoundedStarShape(sides = 4, curve = 0.18, rotation = 45f), offsetX = -(300.dp * 0.06f), offsetY = (boxMaxHeight * 0.00f)),
    Config(size = min * 0.5f, width = min * 0.5f, height = min * 0.5f, align = Alignment.CenterEnd, rot = -15f, shape = RoundedStarShape(sides = 8, curve = 0.04, rotation = 0f), offsetX = -(300.dp * 0.04f), offsetY = 0.dp),
    Config(size = min * 0.5f, width = min * 0.5f, height = min * 0.42f, align = Alignment.BottomStart, rot = 25f, shape = RoundedCornerShape(percent = 50), offsetX = (300.dp * 0.06f), offsetY = -(boxMaxHeight * 0.03f))
)

/** Soft rounded pieces that feel like artwork drifting in a calm orbit. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun softOrbitConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Puffy.asShape(), offsetX = 10.dp, offsetY = 4.dp),
    Config(size = min * 0.46f, width = min * 0.46f, height = min * 0.28f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Bun.asShape(), offsetX = (-10).dp, offsetY = 10.dp),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.42f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.Ghostish.asShape(), offsetX = 0.dp, offsetY = (-6).dp),
    Config(size = min * 0.50f, width = min * 0.50f, height = min * 0.20f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Pill.asShape(), offsetX = 8.dp, offsetY = 4.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.PuffyDiamond.asShape(), offsetX = (-12).dp, offsetY = 0.dp),
    Config(size = min * 0.54f, width = min * 0.54f, height = min * 0.18f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.Oval.asShape(), offsetX = 0.dp, offsetY = (-2).dp),
)

/** Directional shapes with a musical "sweep" from left to right. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun arrowFanfareConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.44f, width = min * 0.44f, height = min * 0.32f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Arrow.asShape(), offsetX = 8.dp, offsetY = 6.dp),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Fan.asShape(), offsetX = (-12).dp, offsetY = 4.dp),
    Config(size = min * 0.54f, width = min * 0.54f, height = min * 0.20f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.Slanted.asShape(), offsetX = 0.dp, offsetY = (-8).dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Gem.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.22f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Arch.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Triangle.asShape(), offsetX = 0.dp, offsetY = 0.dp),
)

/** Bright radial accents, but balanced with softer silhouettes so it does not become noisy. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun sunnyBloomConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Sunny.asShape(), offsetX = 8.dp, offsetY = 2.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Flower.asShape(), offsetX = (-12).dp, offsetY = 6.dp),
    Config(size = min * 0.44f, width = min * 0.44f, height = min * 0.44f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.SoftBurst.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Clover4Leaf.asShape(), offsetX = 8.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Boom.asShape(), offsetX = (-8).dp, offsetY = 0.dp),
    Config(size = min * 0.50f, width = min * 0.50f, height = min * 0.18f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = 0.dp, offsetY = (-2).dp),
)

/** Pixelated and cookie-like shapes for a crisp, playful grid that differs from Pixel Mosaic. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun pixelCookieConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.PixelCircle.asShape(), offsetX = 8.dp, offsetY = 4.dp),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Cookie4Sided.asShape(), offsetX = (-10).dp, offsetY = 8.dp),
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.40f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.PixelTriangle.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Cookie7Sided.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Cookie12Sided.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Cookie6Sided.asShape(), offsetX = 0.dp, offsetY = 0.dp),
)

/** Friendly, rounded motifs with hearts and clovers arranged like a small garden. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun heartGardenConfigs(min: Dp, boxMaxHeight: Dp): List<Config> = listOf(
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Heart.asShape(), offsetX = 8.dp, offsetY = 4.dp),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Clover8Leaf.asShape(), offsetX = (-10).dp, offsetY = 4.dp),
    Config(size = min * 0.54f, width = min * 0.54f, height = min * 0.20f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.SemiCircle.asShape(), offsetX = 0.dp, offsetY = (-2).dp),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.24f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.18f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Oval.asShape(), offsetX = 0.dp, offsetY = 0.dp),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.30f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Diamond.asShape(), offsetX = 0.dp, offsetY = 0.dp),
)

// ── Wide-screen & tablet landscape collage presets (10 spaced shapes) ───────────────────────────────

private fun cosmicSwirlWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    // Top band (6 covers distributed across full width)
    Config(size = min * 0.52f, width = min * 0.38f, height = min * 0.58f, align = Alignment.Center, rot = 38f, shape = RoundedCornerShape(percent = 50), offsetX = -(w * 0.04f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.26f, width = min * 0.26f, height = min * 0.26f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = w * 0.04f, offsetY = h * 0.04f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterStart, rot = -14f, shape = RoundedCornerShape(22.dp), offsetX = w * 0.17f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.38f, align = Alignment.TopEnd, rot = 12f, shape = RoundedStarShape(sides = 6, curve = 0.08, rotation = 20f), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.CenterEnd, rot = 0f, shape = CircleShape, offsetX = -(w * 0.03f), offsetY = -(h * 0.04f), isTopBand = true),
    Config(size = min * 0.22f, width = min * 0.22f, height = min * 0.22f, align = Alignment.BottomStart, rot = 18f, shape = RoundedCornerShape(16.dp), offsetX = w * 0.05f, offsetY = 0.dp, isTopBand = true),
    // Bottom band (4 covers)
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterStart, rot = -18f, shape = RoundedCornerShape(20.dp), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.30f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = -(w * 0.15f), offsetY = -(h * 0.02f), isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.26f, align = Alignment.Center, rot = -10f, shape = RoundedCornerShape(percent = 50), offsetX = w * 0.15f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.42f, align = Alignment.BottomEnd, rot = 0f, shape = RoundedStarShape(sides = 6, curve = 0.09, rotation = 45f), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = false)
)

private fun honeycombGrooveWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.48f, width = min * 0.48f, height = min * 0.48f, align = Alignment.Center, rot = 0f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 0f), offsetX = 0.dp, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterStart, rot = 15f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 30f), offsetX = w * 0.04f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = w * 0.24f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.28f, height = min * 0.40f, align = Alignment.TopEnd, rot = 24f, shape = RoundedCornerShape(percent = 50), offsetX = -(w * 0.22f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = -10f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 15f), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.22f, width = min * 0.22f, height = min * 0.22f, align = Alignment.BottomEnd, rot = 15f, shape = RoundedCornerShape(14.dp), offsetX = -(w * 0.26f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterStart, rot = -10f, shape = RoundedStarShape(sides = 6, curve = 0.05, rotation = 30f), offsetX = w * 0.08f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.Center, rot = 12f, shape = RoundedCornerShape(18.dp), offsetX = -(w * 0.14f), offsetY = -(h * 0.02f), isTopBand = false),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = 18f, shape = RoundedStarShape(sides = 6, curve = 0.06, rotation = 0f), offsetX = -(w * 0.06f), offsetY = 0.dp, isTopBand = false)
)

private fun vinylStackWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.46f, width = min * 0.46f, height = min * 0.46f, align = Alignment.CenterStart, rot = 0f, shape = CircleShape, offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.38f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = w * 0.22f, offsetY = h * 0.03f, isTopBand = true),
    Config(size = min * 0.44f, width = min * 0.44f, height = min * 0.44f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = w * 0.02f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = CircleShape, offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.40f, align = Alignment.CenterEnd, rot = 0f, shape = CircleShape, offsetX = -(w * 0.02f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.20f, width = min * 0.20f, height = min * 0.20f, align = Alignment.BottomCenter, rot = -35f, shape = RoundedCornerShape(percent = 50), offsetX = w * 0.16f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterStart, rot = 0f, shape = RoundedStarShape(sides = 8, curve = 0.06, rotation = 22f), offsetX = w * 0.08f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = -(w * 0.14f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = w * 0.14f, offsetY = -(h * 0.02f), isTopBand = false),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.CenterEnd, rot = 0f, shape = RoundedStarShape(sides = 8, curve = 0.06, rotation = 0f), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

private fun pixelMosaicWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.46f, width = min * 0.34f, height = min * 0.48f, align = Alignment.CenterStart, rot = -4f, shape = RoundedCornerShape(22.dp), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.40f, height = min * 0.32f, align = Alignment.TopStart, rot = 6f, shape = RoundedCornerShape(18.dp), offsetX = w * 0.22f, offsetY = h * 0.03f, isTopBand = true),
    Config(size = min * 0.40f, width = min * 0.36f, height = min * 0.42f, align = Alignment.Center, rot = -6f, shape = RoundedCornerShape(22.dp), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.32f, align = Alignment.TopEnd, rot = 8f, shape = RoundedCornerShape(18.dp), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.42f, width = min * 0.34f, height = min * 0.44f, align = Alignment.CenterEnd, rot = 5f, shape = RoundedCornerShape(24.dp), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.22f, width = min * 0.30f, height = min * 0.16f, align = Alignment.BottomCenter, rot = -3f, shape = RoundedCornerShape(12.dp), offsetX = -(w * 0.16f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.36f, height = min * 0.30f, align = Alignment.CenterStart, rot = 6f, shape = RoundedCornerShape(18.dp), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.38f, height = min * 0.26f, align = Alignment.Center, rot = -5f, shape = RoundedCornerShape(16.dp), offsetX = -(w * 0.13f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.38f, height = min * 0.28f, align = Alignment.Center, rot = 7f, shape = RoundedCornerShape(18.dp), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = -10f, shape = RoundedCornerShape(22.dp), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

private fun stardustScatterWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.48f, width = min * 0.48f, height = min * 0.48f, align = Alignment.Center, rot = 10f, shape = RoundedStarShape(sides = 5, curve = 0.12, rotation = 0f), offsetX = 0.dp, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.26f, width = min * 0.26f, height = min * 0.26f, align = Alignment.TopStart, rot = 0f, shape = CircleShape, offsetX = w * 0.04f, offsetY = h * 0.03f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterStart, rot = -12f, shape = RoundedStarShape(sides = 4, curve = 0.16, rotation = 22f), offsetX = w * 0.18f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.TopEnd, rot = 14f, shape = RoundedStarShape(sides = 8, curve = 0.05, rotation = 0f), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = -15f, shape = RoundedStarShape(sides = 5, curve = 0.10, rotation = 18f), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.22f, width = min * 0.22f, height = min * 0.22f, align = Alignment.BottomStart, rot = 0f, shape = CircleShape, offsetX = w * 0.05f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.28f, align = Alignment.CenterStart, rot = 18f, shape = RoundedCornerShape(percent = 50), offsetX = w * 0.07f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.32f, align = Alignment.Center, rot = 0f, shape = RoundedStarShape(sides = 4, curve = 0.18, rotation = 45f), offsetX = -(w * 0.14f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.30f, align = Alignment.Center, rot = 0f, shape = CircleShape, offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = -10f, shape = RoundedStarShape(sides = 8, curve = 0.04, rotation = 0f), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun softOrbitWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Puffy.asShape(), offsetX = w * 0.03f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.26f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Bun.asShape(), offsetX = w * 0.21f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.38f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Ghostish.asShape(), offsetX = w * 0.02f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.PuffyDiamond.asShape(), offsetX = -(w * 0.19f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.24f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Pill.asShape(), offsetX = -(w * 0.02f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.BottomStart, rot = 0f, shape = MaterialShapes.Puffy.asShape(), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.20f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Pill.asShape(), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.PuffyDiamond.asShape(), offsetX = -(w * 0.13f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.22f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Oval.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Ghostish.asShape(), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun arrowFanfareWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.30f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Arrow.asShape(), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Fan.asShape(), offsetX = w * 0.23f, offsetY = h * 0.03f, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Triangle.asShape(), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Gem.asShape(), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.40f, width = min * 0.40f, height = min * 0.28f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Arrow.asShape(), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.22f, align = Alignment.BottomEnd, rot = 0f, shape = MaterialShapes.Arch.asShape(), offsetX = -(w * 0.26f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.44f, width = min * 0.44f, height = min * 0.22f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Slanted.asShape(), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Gem.asShape(), offsetX = -(w * 0.13f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.24f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Arch.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Fan.asShape(), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun sunnyBloomWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Sunny.asShape(), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Flower.asShape(), offsetX = w * 0.22f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.42f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.SoftBurst.asShape(), offsetX = w * 0.02f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Clover4Leaf.asShape(), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Boom.asShape(), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.30f, width = min * 0.30f, height = min * 0.20f, align = Alignment.BottomStart, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = w * 0.16f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Clover4Leaf.asShape(), offsetX = w * 0.07f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Flower.asShape(), offsetX = -(w * 0.14f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.22f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Sunny.asShape(), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun pixelCookieWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.PixelCircle.asShape(), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Cookie4Sided.asShape(), offsetX = w * 0.22f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.38f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Cookie6Sided.asShape(), offsetX = w * 0.02f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Cookie7Sided.asShape(), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Cookie12Sided.asShape(), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.28f, width = min * 0.28f, height = min * 0.28f, align = Alignment.BottomCenter, rot = 0f, shape = MaterialShapes.PixelTriangle.asShape(), offsetX = -(w * 0.16f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Cookie7Sided.asShape(), offsetX = w * 0.07f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.PixelTriangle.asShape(), offsetX = -(w * 0.14f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Cookie4Sided.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.PixelCircle.asShape(), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun heartGardenWideConfigs(min: Dp, w: Dp, h: Dp): List<Config> = listOf(
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.34f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.Heart.asShape(), offsetX = w * 0.03f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.TopStart, rot = 0f, shape = MaterialShapes.Clover8Leaf.asShape(), offsetX = w * 0.22f, offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Diamond.asShape(), offsetX = w * 0.02f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.34f, align = Alignment.TopEnd, rot = 0f, shape = MaterialShapes.Heart.asShape(), offsetX = -(w * 0.20f), offsetY = h * 0.02f, isTopBand = true),
    Config(size = min * 0.36f, width = min * 0.36f, height = min * 0.36f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Clover8Leaf.asShape(), offsetX = -(w * 0.03f), offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.32f, width = min * 0.32f, height = min * 0.20f, align = Alignment.BottomStart, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = true),
    Config(size = min * 0.42f, width = min * 0.42f, height = min * 0.22f, align = Alignment.CenterStart, rot = 0f, shape = MaterialShapes.SemiCircle.asShape(), offsetX = w * 0.06f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.24f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.ClamShell.asShape(), offsetX = -(w * 0.13f), offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.38f, width = min * 0.38f, height = min * 0.22f, align = Alignment.Center, rot = 0f, shape = MaterialShapes.Oval.asShape(), offsetX = w * 0.14f, offsetY = 0.dp, isTopBand = false),
    Config(size = min * 0.34f, width = min * 0.34f, height = min * 0.34f, align = Alignment.CenterEnd, rot = 0f, shape = MaterialShapes.Diamond.asShape(), offsetX = -(w * 0.05f), offsetY = 0.dp, isTopBand = false)
)
