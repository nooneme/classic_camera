package com.classic.camera

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * 欠曝校正的纯数学部分（CPU 侧，便于单元测试）：
 *  - 根据线性亮度直方图计算分位数；
 *  - 由场景中位亮度与用户强度计算目标中位亮度；
 *  - 生成单调三次 Hermite（PCHIP）S 曲线 LUT。
 */
object AutoExposure {
    const val METER_W = 64
    const val METER_H = 64
    const val LUT_SIZE = 1024

    /** 中间灰目标（线性域） */
    const val TARGET_MID = 0.18f
    /** 全局曲线最多提亮 1.5 EV（再乘以用户强度） */
    const val MAX_GLOBAL_EV = 1.5f
    /** 局部增益最多提亮 0.9 EV（再乘以用户强度） */
    const val MAX_LOCAL_EV = 0.9f

    /** 从 256 bin 直方图取分位数，返回线性亮度 [0,1]。 */
    fun percentile(hist: IntArray, total: Int, p: Float): Float {
        if (total <= 0) return 0f
        val target = (total * p.coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
        var acc = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= target) return (i + 0.5f) / hist.size
        }
        return 1f
    }

    /**
     * 计算中位输入 pMid 在 S 曲线中的输出。
     * - pMid >= 目标中间灰：不做提亮（返回原值，曲线退化为恒等）；
     * - 越暗提亮越多，但总 EV 受 MAX_GLOBAL_EV * strength 限制，避免夜景被强行拉亮。
     */
    fun targetMid(pMid: Float, strength: Float): Float {
        val s = strength.coerceIn(0f, 1f)
        val x = pMid.coerceIn(0f, 1f)
        if (s <= 0f || x <= 0f || x >= TARGET_MID) return x
        val desired = x + s * 0.8f * (TARGET_MID - x)
        val maxOut = min(TARGET_MID, x * 2f.pow(MAX_GLOBAL_EV * s))
        return min(desired, maxOut).coerceIn(x, TARGET_MID)
    }

    /**
     * 生成 size 点单调 S 曲线 LUT：输入 x∈[0,1] → 输出 f(x)。
     * 控制点 (0,0)、(pMid, targetMid)、(1,1)，使用 Fritsch-Carlson 风格的
     * 单调三次 Hermite 插值，保证无过冲、单调递增；pMid 未欠曝时退化为恒等曲线。
     */
    fun buildCurveLut(pMid: Float, strength: Float, size: Int = LUT_SIZE): FloatArray {
        val xm = pMid.coerceIn(0.002f, 0.998f)
        val ym = targetMid(pMid, strength).coerceIn(0.0005f, 0.9995f)

        val x0 = 0.0
        val x1 = xm.toDouble()
        val x2 = 1.0
        val y0 = 0.0
        val y1 = ym.toDouble()
        val y2 = 1.0

        val h0 = x1 - x0
        val h1 = x2 - x1
        val d0 = (y1 - y0) / h0
        val d1 = (y2 - y1) / h1

        // 端点斜率（三点 PCHIP 公式）
        var m0 = ((2.0 * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
        var m2 = ((2.0 * h1 + h0) * d1 - h1 * d0) / (h0 + h1)
        if (sign(m0) != sign(d0)) m0 = 0.0 else if (sign(d0) != sign(d1) && abs(m0) > 3.0 * abs(d0)) m0 = 3.0 * d0
        if (sign(m2) != sign(d1)) m2 = 0.0 else if (sign(d0) != sign(d1) && abs(m2) > 3.0 * abs(d1)) m2 = 3.0 * d1

        // 内点斜率：加权调和平均
        val m1 = if (d0 * d1 <= 0.0) 0.0 else {
            val w1 = 2.0 * h1 + h0
            val w2 = h1 + 2.0 * h0
            (w1 + w2) / (w1 / d0 + w2 / d1)
        }

        val lut = FloatArray(size)
        for (i in 0 until size) {
            val x = i.toDouble() / (size - 1).toDouble()
            val y = when {
                x <= x1 -> hermite(x, x0, x1, y0, y1, m0, m1)
                else -> hermite(x, x1, x2, y1, y2, m1, m2)
            }
            lut[i] = y.toFloat().coerceIn(0f, 1f)
        }
        // 消除浮点误差导致的非单调
        for (i in 1 until size) {
            if (lut[i] < lut[i - 1]) lut[i] = lut[i - 1]
        }
        lut[0] = 0f
        lut[size - 1] = 1f
        return lut
    }

    private fun hermite(
        x: Double, xa: Double, xb: Double,
        ya: Double, yb: Double, ma: Double, mb: Double
    ): Double {
        val h = xb - xa
        if (h <= 0.0) return yb
        val t = ((x - xa) / h).coerceIn(0.0, 1.0)
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2.0 * t3 - 3.0 * t2 + 1.0
        val h10 = t3 - 2.0 * t2 + t
        val h01 = -2.0 * t3 + 3.0 * t2
        val h11 = t3 - t2
        return h00 * ya + h10 * h * ma + h01 * yb + h11 * h * mb
    }

    private fun sign(v: Double): Int = when {
        v > 0.0 -> 1
        v < 0.0 -> -1
        else -> 0
    }
}
