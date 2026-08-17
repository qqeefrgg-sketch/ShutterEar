package com.fe2time.shutter

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * FE2 快门速度标称值表与格式化工具。
 *
 * FE2 手动挡: 8s(A挡可更慢) … 1/4000。表盘刻度是"标称值"(1/125),
 * 而理论值是 2 的幂 (1/128)。两者相差约 0.03 EV, 提供开关自选。
 */
object Nominal {

    val labels = listOf(
        "自动识别", "8s", "4s", "2s", "1s", "1/2", "1/4", "1/8", "1/15",
        "1/30", "1/60", "1/125", "1/250", "1/500", "1/1000", "1/2000", "1/4000"
    )

    /** 表盘标称值(秒)。索引 0 = 自动 */
    val marked = doubleArrayOf(
        Double.NaN, 8.0, 4.0, 2.0, 1.0, 1 / 2.0, 1 / 4.0, 1 / 8.0, 1 / 15.0,
        1 / 30.0, 1 / 60.0, 1 / 125.0, 1 / 250.0, 1 / 500.0, 1 / 1000.0, 1 / 2000.0, 1 / 4000.0
    )

    /** 理论值 2^-n (秒)。索引 0 = 自动 */
    val theoretical = doubleArrayOf(
        Double.NaN, 8.0, 4.0, 2.0, 1.0, 1 / 2.0, 1 / 4.0, 1 / 8.0, 1 / 16.0,
        1 / 32.0, 1 / 64.0, 1 / 128.0, 1 / 256.0, 1 / 512.0, 1 / 1024.0, 1 / 2048.0, 1 / 4096.0
    )

    fun value(idx: Int, useTheoretical: Boolean): Double =
        if (idx <= 0) Double.NaN else if (useTheoretical) theoretical[idx] else marked[idx]

    /** 找出与实测时间最接近的标称档位(按对数距离) */
    fun nearestIndex(seconds: Double, useTheoretical: Boolean): Int {
        if (seconds <= 0 || !seconds.isFinite()) return 0
        var best = 1
        var bestErr = Double.MAX_VALUE
        for (i in 1 until labels.size) {
            val e = abs(stops(seconds, value(i, useTheoretical)))
            if (e < bestErr) { bestErr = e; best = i }
        }
        return best
    }

    /** 实测相对标称的偏差, 单位 EV(级)。正数=曝光过度(快门偏慢) */
    fun stops(measured: Double, nominal: Double): Double {
        if (measured <= 0 || nominal <= 0 || !nominal.isFinite()) return Double.NaN
        return ln(measured / nominal) / ln(2.0)
    }

    fun fmtTime(t: Double): String = when {
        !t.isFinite() || t <= 0 -> "—"
        t >= 1.0 -> String.format("%.4f s", t)
        t >= 0.001 -> String.format("%.3f ms", t * 1000)
        else -> String.format("%.1f µs", t * 1e6)
    }

    fun fmtFraction(t: Double): String {
        if (!t.isFinite() || t <= 0) return "—"
        if (t >= 1.0) return String.format("%.3f s", t)
        val inv = 1.0 / t
        return if (inv >= 100) "1/" + inv.roundToInt() else "1/" + String.format("%.1f", inv)
    }

    /** 评级: 0=好 1=可接受 2=超差 */
    fun grade(stops: Double): Int {
        val a = abs(stops)
        return when {
            !stops.isFinite() -> 2
            a <= 1.0 / 3.0 -> 0
            a <= 0.5 -> 1
            else -> 2
        }
    }

    fun gradeText(g: Int) = when (g) {
        0 -> "良好 (≤1/3 级)"
        1 -> "可接受 (≤1/2 级)"
        else -> "超差 (>1/2 级)"
    }
}
