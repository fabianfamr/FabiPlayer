package com.fabian.player.presentation.components

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader as AndroidShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import kotlin.math.roundToInt

/**
 * Caches the (expensive) RenderEffect Java object so a blurred graphicsLayer doesn't
 * allocate a new native blur every animation frame. Callers should quantize the radius
 * (e.g. to whole pixels or 2 px buckets) before calling [get] or [getShared] so this only
 * rebuilds when the blur visibly crosses a step, instead of on every frame of a continuous animation.
 */
class BlurEffectCache {
    private var lastRadiusPx: Float = Float.NaN
    private var cached: RenderEffect? = null

    @RequiresApi(Build.VERSION_CODES.S)
    fun get(radiusPx: Float): RenderEffect? {
        if (radiusPx <= 0f) {
            lastRadiusPx = 0f
            cached = null
            return null
        }
        if (radiusPx != lastRadiusPx) {
            lastRadiusPx = radiusPx
            cached = AndroidRenderEffect
                .createBlurEffect(radiusPx, radiusPx, AndroidShader.TileMode.CLAMP)
                .asComposeRenderEffect()
        }
        return cached
    }

    companion object {
        private const val DEFAULT_STEP_PX = 2f
        private const val MAX_SHARED_ENTRIES = 24
        private val sharedLock = Any()
        private val sharedEffects = object : LruCache<Int, RenderEffect>(MAX_SHARED_ENTRIES) {}

        internal fun quantizeRadiusPx(radiusPx: Float, stepPx: Float = DEFAULT_STEP_PX): Float {
            if (!radiusPx.isFinite() || radiusPx <= 0.5f) return 0f
            val safeStep = stepPx.coerceAtLeast(1f)
            return ((radiusPx / safeStep).roundToInt() * safeStep).coerceAtLeast(1f)
        }

        @RequiresApi(Build.VERSION_CODES.S)
        fun getShared(radiusPx: Float, stepPx: Float = DEFAULT_STEP_PX): RenderEffect? {
            val quantized = quantizeRadiusPx(radiusPx, stepPx)
            if (quantized <= 0f) return null
            val bucketKey = quantized.roundToInt()
            synchronized(sharedLock) {
                sharedEffects.get(bucketKey)?.let { return it }
                val created = AndroidRenderEffect
                    .createBlurEffect(quantized, quantized, AndroidShader.TileMode.CLAMP)
                    .asComposeRenderEffect()
                sharedEffects.put(bucketKey, created)
                return created
            }
        }
    }
}
