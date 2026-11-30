package com.fabian.player.presentation.components

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// Only the no-blur path and quantization logic run on the JVM: the platform RenderEffect is stubbed here,
// so cached instances are covered by BlurEffectCacheInstrumentedTest.
class BlurEffectCacheTest {

    @Test
    fun get_returnsNoEffectForZeroRadius() {
        val cache = BlurEffectCache()

        assertNull(cache.get(0f))
    }

    @Test
    fun get_returnsNoEffectForNegativeRadius() {
        val cache = BlurEffectCache()

        assertNull(cache.get(-1f))
    }

    @Test
    fun get_keepsReturningNoEffectWhileRadiusStaysAtZero() {
        val cache = BlurEffectCache()

        assertNull(cache.get(0f))
        assertNull(cache.get(-1f))
        assertNull(cache.get(0f))
    }

    @Test
    fun quantizeRadiusPx_ignoresSubThresholdAndNonFiniteValues() {
        assertEquals(0f, BlurEffectCache.quantizeRadiusPx(0f))
        assertEquals(0f, BlurEffectCache.quantizeRadiusPx(0.5f))
        assertEquals(0f, BlurEffectCache.quantizeRadiusPx(-4f))
        assertEquals(0f, BlurEffectCache.quantizeRadiusPx(Float.NaN))
        assertEquals(0f, BlurEffectCache.quantizeRadiusPx(Float.POSITIVE_INFINITY))
    }

    @Test
    fun quantizeRadiusPx_snapsPositiveRadiiToSharedTwoPixelBuckets() {
        assertEquals(1f, BlurEffectCache.quantizeRadiusPx(0.6f))
        assertEquals(2f, BlurEffectCache.quantizeRadiusPx(1.8f))
        assertEquals(8f, BlurEffectCache.quantizeRadiusPx(7.4f))
        assertEquals(8f, BlurEffectCache.quantizeRadiusPx(8.6f))
    }

    @Test
    fun getShared_returnsNullWhenBelowThreshold() {
        assertNull(BlurEffectCache.getShared(0.4f))
        assertNull(BlurEffectCache.getShared(Float.NaN))
    }
}
