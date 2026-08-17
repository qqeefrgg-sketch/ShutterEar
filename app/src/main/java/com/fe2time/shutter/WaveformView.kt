package com.fe2time.shutter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 波形显示: 双指缩放 / 单指拖动 / 拖动 A B 游标手动打点。
 */
class WaveformView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    private var data: FloatArray? = null
    private var env: FloatArray? = null
    private var onsets: IntArray = IntArray(0)
    private var threshold = 0f
    var sampleRate = 48000
        private set
    /** 时间轴零点(触发点)样点索引 */
    var zeroSample = 0
        private set

    var cursorA = 0
        private set
    var cursorB = 0
        private set

    /** 用户拖动游标后的回调 */
    var onCursorMoved: ((Int, Int) -> Unit)? = null

    private var maxAbs = 1f
    private val pyrFactor = 64
    private var pyrMin: FloatArray? = null
    private var pyrMax: FloatArray? = null

    private var viewStart = 0.0
    private var spp = 1.0    // samples per pixel

    private val dp = resources.displayMetrics.density

    private val pBg = Paint().apply { color = Color.parseColor("#0B0E13") }
    private val pGrid = Paint().apply { color = Color.parseColor("#1E2733"); strokeWidth = 1f * dp }
    private val pWave = Paint().apply { color = Color.parseColor("#5FD3F3"); strokeWidth = 1f * dp; isAntiAlias = false }
    private val pEnv = Paint().apply {
        color = Color.parseColor("#8899AACC"); strokeWidth = 1.2f * dp
        style = Paint.Style.STROKE; isAntiAlias = true
    }
    private val pThresh = Paint().apply {
        color = Color.parseColor("#66FFB000"); strokeWidth = 1f * dp
        pathEffect = DashPathEffect(floatArrayOf(6f * dp, 6f * dp), 0f)
    }
    private val pOnset = Paint().apply { color = Color.parseColor("#77FF6B6B"); strokeWidth = 1.2f * dp }
    private val pA = Paint().apply { color = Color.parseColor("#4CE07A"); strokeWidth = 2f * dp }
    private val pB = Paint().apply { color = Color.parseColor("#FF7A4C"); strokeWidth = 2f * dp }
    private val pSpan = Paint().apply { color = Color.parseColor("#1A4CE07A") }
    private val pText = Paint().apply {
        color = Color.parseColor("#A8B6C4"); textSize = 10f * dp; isAntiAlias = true
    }
    private val pTextHi = Paint().apply {
        color = Color.WHITE; textSize = 11f * dp; isAntiAlias = true; isFakeBoldText = true
    }
    private val pHint = Paint().apply {
        color = Color.parseColor("#4A5563"); textSize = 12f * dp; isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    private val rulerH get() = 24f * dp
    private val plotBottom get() = height - rulerH
    private val mid get() = plotBottom / 2f

    private var dragging = 0      // 0=pan 1=A 2=B
    private var lastX = 0f

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val n = data?.size ?: return true
            val anchorSample = viewStart + d.focusX * spp
            spp = (spp / d.scaleFactor).coerceIn(1.0 / 64.0, max(1.0, n.toDouble() / max(1, width)))
            viewStart = anchorSample - d.focusX * spp
            clampView()
            invalidate()
            return true
        }
    })

    private val tapDet = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { fitAll(); return true }
    })

    fun setAnalysis(a: Analysis, zero: Int) {
        data = a.filtered
        env = a.envelope
        onsets = a.onsets.map { it.index }.toIntArray()
        threshold = a.threshold
        sampleRate = a.sampleRate
        zeroSample = zero
        var m = 1e-6f
        for (v in a.filtered) { val av = abs(v); if (av > m) m = av }
        maxAbs = m
        buildPyramid(a.filtered)
        val pick = ShutterAnalyzer.pick(a.onsets, ShutterAnalyzer.PairMode.SECOND_THIRD)
        cursorA = pick?.first ?: (a.filtered.size / 3)
        cursorB = pick?.second ?: (a.filtered.size * 2 / 3)
        fitToOnsets()
        invalidate()
    }

    fun setCursors(a: Int, b: Int) {
        val n = data?.size ?: return
        cursorA = a.coerceIn(0, n - 1)
        cursorB = b.coerceIn(0, n - 1)
        invalidate()
    }

    private fun buildPyramid(x: FloatArray) {
        val n = (x.size + pyrFactor - 1) / pyrFactor
        val mn = FloatArray(n); val mx = FloatArray(n)
        for (k in 0 until n) {
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            val s = k * pyrFactor
            val e = min(x.size, s + pyrFactor)
            for (i in s until e) { val v = x[i]; if (v < lo) lo = v; if (v > hi) hi = v }
            mn[k] = if (lo == Float.MAX_VALUE) 0f else lo
            mx[k] = if (hi == -Float.MAX_VALUE) 0f else hi
        }
        pyrMin = mn; pyrMax = mx
    }

    fun fitAll() {
        val n = data?.size ?: return
        viewStart = 0.0
        spp = max(1.0, n.toDouble() / max(1, width))
        invalidate()
    }

    /** 逐步缩放。factor > 1 放大, < 1 缩小。以视野中心为锚点 */
    fun zoomBy(factor: Float) {
        val n = data?.size ?: return
        val anchor = viewStart + width / 2.0 * spp
        spp = (spp / factor).coerceIn(1.0 / 64.0, max(1.0, n.toDouble() / max(1, width)))
        viewStart = anchor - width / 2.0 * spp
        clampView()
        invalidate()
    }

    /** 自动缩放到所有瞬态所在的区间 */
    fun fitToOnsets() {
        val n = data?.size ?: return
        if (onsets.size < 2) { fitAll(); return }
        val lo = onsets.first().toDouble()
        val hi = onsets.last().toDouble()
        var span = (hi - lo) * 1.6
        val minSpan = sampleRate * 0.004      // 至少显示 4 ms
        if (span < minSpan) span = minSpan
        val center = (lo + hi) / 2
        viewStart = center - span / 2
        spp = span / max(1, width)
        spp = spp.coerceIn(1.0 / 64.0, max(1.0, n.toDouble() / max(1, width)))
        clampView()
        invalidate()
    }

    fun zoomAroundCursors() {
        val n = data?.size ?: return
        val lo = min(cursorA, cursorB).toDouble()
        val hi = max(cursorA, cursorB).toDouble()
        var span = max((hi - lo) * 2.5, sampleRate * 0.002)
        val center = (lo + hi) / 2
        spp = (span / max(1, width)).coerceIn(1.0 / 64.0, max(1.0, n.toDouble() / max(1, width)))
        viewStart = center - width * spp / 2
        clampView(); invalidate()
    }

    private fun clampView() {
        val n = data?.size ?: return
        val visible = width * spp
        if (visible >= n) { viewStart = (n - visible) / 2.0; return }
        viewStart = viewStart.coerceIn(0.0, n - visible)
    }

    private fun sampleToX(s: Int): Float = ((s - viewStart) / spp).toFloat()
    private fun xToSample(x: Float): Int = (viewStart + x * spp).roundToInt()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (data != null && ow == 0) fitToOnsets()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), pBg)
        val d = data
        if (d == null || width == 0) {
            canvas.drawText("点「开始」后按快门，波形会显示在这里", width / 2f, height / 2f, pHint)
            canvas.drawText("双指缩放 · 单指拖动 · 拖 A/B 游标手动打点", width / 2f, height / 2f + 18f * dp, pHint)
            return
        }

        val scale = (plotBottom / 2f) * 0.92f / maxAbs

        // 游标之间的高亮区
        val xa = sampleToX(cursorA); val xb = sampleToX(cursorB)
        canvas.drawRect(min(xa, xb), 0f, max(xa, xb), plotBottom, pSpan)

        drawTimeGrid(canvas)

        // 中线
        canvas.drawLine(0f, mid, width.toFloat(), mid, pGrid)

        // 波形 (每像素列 min/max)
        val usePyr = spp >= pyrFactor
        val mnA = pyrMin; val mxA = pyrMax
        var x = 0
        while (x < width) {
            val s0 = viewStart + x * spp
            val s1 = s0 + spp
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            if (usePyr && mnA != null && mxA != null) {
                var k = floor(s0 / pyrFactor).toInt()
                val kEnd = floor((s1 - 1) / pyrFactor).toInt()
                while (k <= kEnd) {
                    if (k in mnA.indices) {
                        if (mnA[k] < lo) lo = mnA[k]
                        if (mxA[k] > hi) hi = mxA[k]
                    }
                    k++
                }
            } else {
                var i = s0.toInt()
                val e = max(i + 1, s1.toInt())
                while (i < e) {
                    if (i in d.indices) { val v = d[i]; if (v < lo) lo = v; if (v > hi) hi = v }
                    i++
                }
            }
            if (lo != Float.MAX_VALUE) {
                canvas.drawLine(x.toFloat(), mid - hi * scale, x.toFloat(), mid - lo * scale, pWave)
            }
            x++
        }

        // 包络(画在中线上方)
        val e = env
        if (e != null) {
            var px = -1f; var py = 0f
            var xx = 0
            while (xx < width) {
                val i = (viewStart + xx * spp).toInt()
                if (i in e.indices) {
                    val y = mid - e[i] * scale
                    if (px >= 0) canvas.drawLine(px, py, xx.toFloat(), y, pEnv)
                    px = xx.toFloat(); py = y
                }
                xx++
            }
            canvas.drawLine(0f, mid - threshold * scale, width.toFloat(), mid - threshold * scale, pThresh)
            canvas.drawText("门限", 4f * dp, mid - threshold * scale - 3f * dp, pText)
        }

        // 瞬态标记
        for ((i, s) in onsets.withIndex()) {
            val px = sampleToX(s)
            if (px < -20 || px > width + 20) continue
            canvas.drawLine(px, 0f, px, 10f * dp, pOnset)
            canvas.drawText("${i + 1}", px + 2f * dp, 10f * dp, pText)
        }

        drawCursor(canvas, cursorA, pA, "A")
        drawCursor(canvas, cursorB, pB, "B")
        drawRuler(canvas)
    }

    private fun drawCursor(c: Canvas, s: Int, p: Paint, label: String) {
        val px = sampleToX(s)
        if (px < -40 || px > width + 40) return
        c.drawLine(px, 0f, px, plotBottom, p)
        val w = 24f * dp
        c.drawRect(px - w / 2, plotBottom - 18f * dp, px + w / 2, plotBottom, p)
        val old = pTextHi.textAlign
        pTextHi.textAlign = Paint.Align.CENTER
        c.drawText(label, px, plotBottom - 4f * dp, pTextHi)
        pTextHi.textAlign = old
    }

    private fun drawTimeGrid(c: Canvas) {
        val secPerPx = spp / sampleRate
        val target = 70f * dp
        var step = niceStep(secPerPx * target)
        val t0 = (viewStart - zeroSample) / sampleRate
        var t = floor(t0 / step) * step
        var guard = 0
        while (t * sampleRate + zeroSample < viewStart + width * spp && guard++ < 200) {
            val px = sampleToX((t * sampleRate + zeroSample).roundToInt())
            if (px >= 0 && px <= width) c.drawLine(px, 0f, px, plotBottom, pGrid)
            t += step
        }
    }

    private fun drawRuler(c: Canvas) {
        c.drawLine(0f, plotBottom, width.toFloat(), plotBottom, pGrid)
        val secPerPx = spp / sampleRate
        val step = niceStep(secPerPx * 70f * dp)
        val t0 = (viewStart - zeroSample) / sampleRate
        var t = floor(t0 / step) * step
        var guard = 0
        while (t * sampleRate + zeroSample < viewStart + width * spp && guard++ < 200) {
            val px = sampleToX((t * sampleRate + zeroSample).roundToInt())
            if (px >= 0 && px <= width - 30 * dp) c.drawText(fmtT(t), px + 2f * dp, height - 7f * dp, pText)
            t += step
        }
        val dt = abs(cursorB - cursorA).toDouble() / sampleRate
        val old = pTextHi.textAlign
        pTextHi.textAlign = Paint.Align.RIGHT
        c.drawText("Δ ${Nominal.fmtTime(dt)}", width - 4f * dp, height - 7f * dp, pTextHi)
        pTextHi.textAlign = old
    }

    private fun fmtT(t: Double): String = when {
        abs(t) >= 1.0 -> String.format("%.2fs", t)
        abs(t) >= 0.001 -> String.format("%.1fms", t * 1000)
        else -> String.format("%.0fµs", t * 1e6)
    }

    private fun niceStep(raw: Double): Double {
        if (raw <= 0 || !raw.isFinite()) return 0.001
        val exp = floor(log10(raw))
        val base = 10.0.pow(exp)
        val m = raw / base
        return base * when {
            m <= 1 -> 1.0
            m <= 2 -> 2.0
            m <= 5 -> 5.0
            else -> 10.0
        }
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (data == null) return false
        scaleDet.onTouchEvent(ev)
        tapDet.onTouchEvent(ev)
        if (scaleDet.isInProgress) { dragging = 0; return true }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val grab = 40f * dp
                val da = abs(ev.x - sampleToX(cursorA))
                val db = abs(ev.x - sampleToX(cursorB))
                dragging = when {
                    da < grab && da <= db -> 1
                    db < grab -> 2
                    else -> 0
                }
                lastX = ev.x
                if (dragging != 0) performClick()
            }
            MotionEvent.ACTION_MOVE -> {
                when (dragging) {
                    1 -> { cursorA = xToSample(ev.x).coerceIn(0, data!!.size - 1); onCursorMoved?.invoke(cursorA, cursorB) }
                    2 -> { cursorB = xToSample(ev.x).coerceIn(0, data!!.size - 1); onCursorMoved?.invoke(cursorA, cursorB) }
                    else -> { viewStart -= (ev.x - lastX) * spp; lastX = ev.x; clampView() }
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                // 松手时自动吸一下: 手指的精度到不了样点级, 落在瞬态附近就算数
                when (dragging) {
                    1 -> cursorA = snapIfClose(cursorA)
                    2 -> cursorB = snapIfClose(cursorB)
                }
                if (dragging != 0) { onCursorMoved?.invoke(cursorA, cursorB); invalidate() }
                dragging = 0
            }
        }
        return true
    }

    private fun nearestOnset(s: Int): Int = onsets.minByOrNull { abs(it - s) } ?: s

    /** 松手时的轻量吸附: 只有落点离瞬态足够近才吸 */
    private fun snapIfClose(s: Int): Int {
        if (onsets.isEmpty()) return s
        val near = nearestOnset(s)
        val maxDist = (36f * dp * spp).toInt()
        return if (abs(near - s) <= maxDist) near else s
    }

    /**
     * 把 A B 都吸附到最近的瞬态, 不设距离上限。
     * 返回实际移动了几个游标, -1 表示压根没有检测到瞬态。
     */
    fun snapCursors(): Int {
        if (onsets.isEmpty()) return -1
        val oldA = cursorA
        val oldB = cursorB
        var na = nearestOnset(cursorA)
        var nb = nearestOnset(cursorB)

        // 两个游标吸到同一个瞬态上就没意义了(Δt=0), 把其中一个推到相邻的那个
        if (na == nb && onsets.size >= 2) {
            val i = onsets.indexOf(na)
            if (abs(cursorA - na) <= abs(cursorB - nb)) {
                nb = if (i + 1 < onsets.size) onsets[i + 1] else onsets[i - 1]
            } else {
                na = if (i - 1 >= 0) onsets[i - 1] else onsets[i + 1]
            }
        }
        cursorA = na
        cursorB = nb
        onCursorMoved?.invoke(cursorA, cursorB)
        invalidate()
        return (if (na != oldA) 1 else 0) + (if (nb != oldB) 1 else 0)
    }
}
