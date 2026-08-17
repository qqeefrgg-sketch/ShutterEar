package com.fe2time.shutter

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** 一个被检测到的瞬态(起振点) */
data class Onset(
    /** 起振样点索引 */
    val index: Int,
    /** 该瞬态之后短窗内的峰值幅度 */
    val peak: Float
)

data class AnalyzeParams(
    /** 高通截止频率 Hz。滤掉环境低频与反光镜的低频闷响 */
    var highPassHz: Float = 1500f,
    /** 包络释放时间常数 ms。越小越能分辨挨得近的两声 */
    var releaseMs: Float = 1.5f,
    /** 起振判定: 当前幅度需超过"预测衰减值"的倍数 */
    var riseRatio: Float = 1.8f,
    /** 两个起振点的最小间隔 ms */
    var minSepMs: Float = 0.5f,
    /** 相对全局峰值的门限(0-1) */
    var relThreshold: Float = 0.10f,
    /** 相对本底噪声的门限倍数 */
    var noiseMult: Float = 8f
)

data class Analysis(
    val filtered: FloatArray,
    val envelope: FloatArray,
    val onsets: List<Onset>,
    val sampleRate: Int,
    val noiseFloor: Float,
    val threshold: Float
)

object ShutterAnalyzer {

    /**
     * 二阶巴特沃斯高通(单向)。
     * 单向滤波会引入相位延时, 但对两个瞬态是同向的共模延时,
     * 相减后基本抵消, 不影响时间差测量。
     */
    fun highPass(x: FloatArray, fs: Int, fc: Float): FloatArray {
        val out = FloatArray(x.size)
        if (fc <= 0f || fc >= fs / 2f) { x.copyInto(out); return out }
        val w0 = 2.0 * PI * fc / fs
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * 0.70710678)
        val a0 = 1 + alpha
        val b0 = ((1 + cw) / 2.0 / a0).toFloat()
        val b1 = (-(1 + cw) / a0).toFloat()
        val b2 = ((1 + cw) / 2.0 / a0).toFloat()
        val a1 = (-2 * cw / a0).toFloat()
        val a2 = ((1 - alpha) / a0).toFloat()
        var x1 = 0f; var x2 = 0f; var y1 = 0f; var y2 = 0f
        for (i in x.indices) {
            val xi = x[i]
            val yi = b0 * xi + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = xi; y2 = y1; y1 = yi
            out[i] = yi
        }
        return out
    }

    /** 极短窗 RMS, 抑制单样点噪声但几乎不损失时间分辨率 */
    private fun shortRms(x: FloatArray, win: Int): FloatArray {
        val n = x.size
        val out = FloatArray(n)
        if (win <= 1) { for (i in 0 until n) out[i] = abs(x[i]); return out }
        var acc = 0.0
        for (i in 0 until n) {
            acc += x[i].toDouble() * x[i]
            if (i >= win) acc -= x[i - win].toDouble() * x[i - win]
            val cnt = if (i + 1 < win) i + 1 else win
            out[i] = sqrt(acc / cnt).toFloat()
        }
        return out
    }

    fun analyze(raw: FloatArray, fs: Int, p: AnalyzeParams): Analysis {
        val filt = highPass(raw, fs, p.highPassHz)

        // 62.5 µs 短窗 RMS
        val rmsWin = max(2, (fs * 0.0000625).toInt())
        val a = shortRms(filt, rmsWin)

        // 峰值保持 + 指数衰减包络: 攻击是样点级的, 释放可调
        val decay = exp(-1.0 / (fs * (p.releaseMs / 1000.0))).toFloat()
        val env = FloatArray(a.size)
        var f = 0f
        for (i in a.indices) {
            val pred = f * decay
            f = if (a[i] > pred) a[i] else pred
            env[i] = f
        }

        // 本底噪声: 取包络的 20% 分位数
        val noiseFloor = percentile(env, 0.20f)
        var globalPeak = 0f
        for (v in a) if (v > globalPeak) globalPeak = v
        val threshold = max(noiseFloor * p.noiseMult, globalPeak * p.relThreshold)

        // 起振检测: 幅度既要过门限, 又要显著超过"上一时刻按衰减外推的预测值"。
        // 这样即使前一声的尾巴还没落下去, 后一声照样能被检出。
        val minSep = max(1, (fs * (p.minSepMs / 1000.0)).toInt())
        val peakWin = max(1, (fs * 0.0005).toInt())
        val onsets = ArrayList<Onset>()
        var follower = 0f
        var lastOnset = -minSep * 2
        for (i in a.indices) {
            val pred = follower * decay
            if (a[i] > threshold && a[i] > pred * p.riseRatio && i - lastOnset >= minSep) {
                var pk = 0f
                val end = minOf(a.size, i + peakWin)
                for (j in i until end) if (a[j] > pk) pk = a[j]
                onsets.add(Onset(i, pk))
                lastOnset = i
            }
            follower = if (a[i] > pred) a[i] else pred
        }

        return Analysis(filt, env, onsets, fs, noiseFloor, threshold)
    }

    private fun percentile(x: FloatArray, q: Float): Float {
        if (x.isEmpty()) return 0f
        // 抽样排序, 避免对百万级数组全排序
        val step = max(1, x.size / 20000)
        val n = (x.size + step - 1) / step
        val s = FloatArray(n)
        var k = 0
        var i = 0
        while (i < x.size && k < n) { s[k++] = x[i]; i += step }
        val arr = if (k == n) s else s.copyOf(k)
        arr.sort()
        val idx = ((arr.size - 1) * q).toInt().coerceIn(0, arr.size - 1)
        return arr[idx]
    }

    /**
     * 配对策略。
     *
     * 金属机械快门单反的典型声学特征是 4 个峰:
     *   ① 快门按下(释放/反光镜抬起)  ② 前帘打开  ③ 后帘关闭  ④ 帘幕复位(反光镜落下)
     * 曝光时间是 ②→③, 所以 SECOND_THIRD 是默认策略。
     */
    enum class PairMode { SECOND_THIRD, FIRST_TWO, FIRST_LAST, TWO_LOUDEST, MANUAL }

    /** 按策略挑出两个起振点索引, 返回 null 表示挑不出 */
    fun pick(onsets: List<Onset>, mode: PairMode): Pair<Int, Int>? {
        if (onsets.size < 2) return null
        return when (mode) {
            // 峰不够 3 个时退回前两声, 总比什么都不给强
            PairMode.SECOND_THIRD ->
                if (onsets.size >= 3) onsets[1].index to onsets[2].index
                else onsets[0].index to onsets[1].index
            PairMode.FIRST_TWO -> onsets[0].index to onsets[1].index
            PairMode.FIRST_LAST -> onsets.first().index to onsets.last().index
            PairMode.TWO_LOUDEST -> {
                val sorted = onsets.sortedByDescending { it.peak }.take(2).sortedBy { it.index }
                sorted[0].index to sorted[1].index
            }
            PairMode.MANUAL -> null
        }
    }
}
