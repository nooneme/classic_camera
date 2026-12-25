package com.classic.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoExposureTest {

    @Test
    fun targetMid_isIdentityWhenNotUnderexposed() {
        val mid = 0.35f
        assertEquals(mid, AutoExposure.targetMid(mid, 0.8f), 1e-6f)
        val lut = AutoExposure.buildCurveLut(mid, 0.8f)
        for (i in lut.indices) {
            val x = i.toFloat() / (lut.size - 1)
            assertEquals(x, lut[i], 1e-4f)
        }
    }

    @Test
    fun targetMid_liftsDarkSceneWithinEvLimit() {
        val mid = 0.04f
        val strength = 1f
        val out = AutoExposure.targetMid(mid, strength)
        assertTrue(out > mid)
        val ev = kotlin.math.log2(out / mid)
        assertTrue("EV $ev exceeded limit", ev <= AutoExposure.MAX_GLOBAL_EV + 1e-4f)
        assertEquals(0f, AutoExposure.targetMid(0f, strength), 1e-6f)
        assertEquals(mid, AutoExposure.targetMid(mid, 0f), 1e-6f)
    }

    @Test
    fun curveLut_isMonotonicAndBounded() {
        val lut = AutoExposure.buildCurveLut(0.05f, 0.7f)
        assertEquals(0f, lut.first(), 1e-6f)
        assertEquals(1f, lut.last(), 1e-6f)
        for (i in 1 until lut.size) {
            assertTrue("non-monotonic at $i", lut[i] >= lut[i - 1] - 1e-6f)
            assertTrue(lut[i] >= 0f && lut[i] <= 1f)
        }
    }

    @Test
    fun percentile_findsExpectedBin() {
        val hist = IntArray(256)
        hist[10] = 50
        hist[100] = 50
        assertEquals(10.5f / 256f, AutoExposure.percentile(hist, 100, 0.25f), 1e-6f)
        assertEquals(100.5f / 256f, AutoExposure.percentile(hist, 100, 0.75f), 1e-6f)
        assertEquals(0f, AutoExposure.percentile(hist, 0, 0.5f), 1e-6f)
    }
}
