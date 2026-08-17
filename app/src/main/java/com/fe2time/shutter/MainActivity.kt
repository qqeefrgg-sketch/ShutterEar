package com.fe2time.shutter

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), AudioEngine.Listener {

    private lateinit var tvMeasured: TextView
    private lateinit var tvFraction: TextView
    private lateinit var tvDeviation: TextView
    private lateinit var tvVerdict: TextView
    private lateinit var tvCursorInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvHistory: TextView
    private lateinit var pbLevel: ProgressBar
    private lateinit var wave: WaveformView
    private lateinit var btnArm: Button
    private lateinit var spNominal: Spinner
    private lateinit var spPair: Spinner
    private lateinit var spWindow: Spinner
    private lateinit var spSource: Spinner
    private lateinit var spRate: Spinner
    private lateinit var spSelfGap: Spinner
    private lateinit var cbAutoArm: CheckBox
    private lateinit var cbTheoretical: CheckBox

    private lateinit var engine: AudioEngine
    private lateinit var history: History
    private val params = AnalyzeParams()
    private val handler = Handler(Looper.getMainLooper())

    private var lastRaw: FloatArray? = null
    private var lastPre = 0
    private var lastAnalysis: Analysis? = null
    private var measured = Double.NaN

    private var nominalIdx = 0
    private var pairMode = ShutterAnalyzer.PairMode.SECOND_THIRD
    private var useTheoretical = false
    private var currentSource = AudioEngine.SOURCES[0].second
    private var currentRate = 48000
    private var availableRates: List<Int> = listOf(48000)
    private var booting = true
    private var engineRunning = false

    private var selfTrack: AudioTrack? = null
    private var selfExpectSec: Double? = null

    private val windowLabels = listOf("自动(按档位)", "0.3 s", "1 s", "3 s", "10 s")
    private val windowValues = doubleArrayOf(Double.NaN, 0.3, 1.0, 3.0, 10.0)
    // 顺序必须和 ShutterAnalyzer.PairMode 的枚举顺序一致
    private val pairLabels = listOf(
        "第②峰 → 第③峰 (金属机械快门，推荐)",
        "第①峰 → 第②峰",
        "第①峰 → 最后一峰",
        "最响的两峰",
        "手动 (只用游标)"
    )
    private val selfGapLabels = listOf("100 ms", "10 ms", "4 ms", "2 ms", "1 ms", "0.5 ms")
    private val selfGapValues = doubleArrayOf(100.0, 10.0, 4.0, 2.0, 1.0, 0.5)

    private val REQ_MIC = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvMeasured = findViewById(R.id.tvMeasured)
        tvFraction = findViewById(R.id.tvFraction)
        tvDeviation = findViewById(R.id.tvDeviation)
        tvVerdict = findViewById(R.id.tvVerdict)
        tvCursorInfo = findViewById(R.id.tvCursorInfo)
        tvStatus = findViewById(R.id.tvStatus)
        tvHistory = findViewById(R.id.tvHistory)
        pbLevel = findViewById(R.id.pbLevel)
        wave = findViewById(R.id.wave)
        btnArm = findViewById(R.id.btnArm)
        spNominal = findViewById(R.id.spNominal)
        spPair = findViewById(R.id.spPair)
        spWindow = findViewById(R.id.spWindow)
        spSource = findViewById(R.id.spSource)
        spRate = findViewById(R.id.spRate)
        spSelfGap = findViewById(R.id.spSelfGap)
        cbAutoArm = findViewById(R.id.cbAutoArm)
        cbTheoretical = findViewById(R.id.cbTheoretical)

        history = History(this)
        engine = AudioEngine(this)

        setupSpinners()
        setupSeekBars()
        setupButtons()

        // 拖游标不再强制切到「手动」——取点方式是一个设置, 不是一个状态。
        // 手动拖完还想回到自动取点, 点「放置」就行。
        wave.onCursorMoved = { _, _ -> updateResult() }

        refreshHistory()
        booting = false

        if (!hasMicPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    // ---------------------------------------------------------------- UI 装配

    private fun bindSpinner(sp: Spinner, items: List<String>, initial: Int, onSel: (Int) -> Unit) {
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sp.adapter = ad
        sp.setSelection(initial, false)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (!booting) onSel(pos)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun setupSpinners() {
        bindSpinner(spNominal, Nominal.labels, 0) { nominalIdx = it; updateResult() }
        bindSpinner(spPair, pairLabels, 0) {
            pairMode = ShutterAnalyzer.PairMode.values()[it]
            applyPairMode(refit = false)
        }
        bindSpinner(spWindow, windowLabels, 0) { }
        bindSpinner(spSelfGap, selfGapLabels, 0) { }
        bindSpinner(spSource, AudioEngine.SOURCES.map { it.first }, 0) {
            currentSource = AudioEngine.SOURCES[it].second
            restartEngine(reprobe = true)
        }
        bindSpinner(spRate, listOf("48000 Hz"), 0) { }
    }

    private fun setupSeekBars() {
        bindSeek(
            findViewById(R.id.sbThreshold), findViewById(R.id.tvThreshold),
            -75f, -8f, false, engine.thresholdDb,
            { "触发门限  ${it.roundToInt()} dBFS" }
        ) { engine.thresholdDb = it }

        bindSeek(
            findViewById(R.id.sbHp), findViewById(R.id.tvHp),
            100f, 8000f, true, params.highPassHz,
            { "高通滤波  ${it.roundToInt()} Hz" }
        ) { params.highPassHz = it; scheduleReanalyze() }

        bindSeek(
            findViewById(R.id.sbRelease), findViewById(R.id.tvRelease),
            0.1f, 20f, true, params.releaseMs,
            { String.format("包络释放  %.2f ms  (越小越能分开挨得近的两声)", it) }
        ) { params.releaseMs = it; scheduleReanalyze() }

        bindSeek(
            findViewById(R.id.sbRise), findViewById(R.id.tvRise),
            1.1f, 8f, true, params.riseRatio,
            { String.format("起振倍数  ×%.2f  (越小越灵敏)", it) }
        ) { params.riseRatio = it; scheduleReanalyze() }

        bindSeek(
            findViewById(R.id.sbMinSep), findViewById(R.id.tvMinSep),
            0.05f, 50f, true, params.minSepMs,
            { String.format("最小间隔  %.2f ms", it) }
        ) { params.minSepMs = it; scheduleReanalyze() }

        bindSeek(
            findViewById(R.id.sbRelThresh), findViewById(R.id.tvRelThresh),
            0.01f, 0.6f, true, params.relThreshold,
            { String.format("相对门限  %.0f%% of peak", it * 100) }
        ) { params.relThreshold = it; scheduleReanalyze() }
    }

    private fun bindSeek(
        sb: SeekBar, tv: TextView,
        minV: Float, maxV: Float, logScale: Boolean, initial: Float,
        label: (Float) -> String, onChange: (Float) -> Unit
    ) {
        fun toValue(p: Int): Float {
            val f = p / 1000.0
            return if (logScale) (minV * (maxV / minV).toDouble().pow(f)).toFloat()
            else (minV + (maxV - minV) * f).toFloat()
        }

        fun toProgress(v: Float): Int {
            val f = if (logScale) ln((v / minV).toDouble()) / ln((maxV / minV).toDouble())
            else (v - minV).toDouble() / (maxV - minV)
            return (f * 1000).roundToInt().coerceIn(0, 1000)
        }
        sb.progress = toProgress(initial)
        tv.text = label(initial)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = toValue(p)
                tv.text = label(v)
                onChange(v)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun setupButtons() {
        btnArm.setOnClickListener {
            if (!hasMicPermission()) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return@setOnClickListener
            }
            if (!engineRunning) restartEngine(reprobe = true)
            selfExpectSec = null
            engine.captureSeconds = computeWindow()
            engine.armed = !engine.armed
            updateArmUi()
        }

        findViewById<Button>(R.id.btnFit).setOnClickListener { wave.fitAll() }
        findViewById<Button>(R.id.btnZoomIn).setOnClickListener { wave.zoomBy(2f) }
        findViewById<Button>(R.id.btnZoomOut).setOnClickListener { wave.zoomBy(0.5f) }
        findViewById<Button>(R.id.btnSave).setOnClickListener { saveMeasurement() }

        findViewById<Button>(R.id.btnSnap).setOnClickListener {
            when (wave.snapCursors()) {
                -1 -> toast("没有检测到瞬态，试试调低「相对门限」或「起振倍数」")
                0 -> toast("两个游标已经在瞬态上了")
                else -> {}
            }
            updateResult()
        }

        findViewById<Button>(R.id.btnAutoPlace).setOnClickListener {
            val a = lastAnalysis
            when {
                a == null -> toast("还没有波形")
                pairMode == ShutterAnalyzer.PairMode.MANUAL -> toast("当前是手动模式，先在上面选一种取点方式")
                else -> {
                    val p = ShutterAnalyzer.pick(a.onsets, pairMode)
                    if (p == null) toast("只检出 ${a.onsets.size} 个峰，不够按这个方式取点")
                    else { wave.setCursors(p.first, p.second); updateResult() }
                }
            }
        }

        val steps = findViewById<TextView>(R.id.tvSteps)
        val btnSteps = findViewById<Button>(R.id.btnSteps)
        btnSteps.setOnClickListener {
            val show = steps.visibility != View.VISIBLE
            steps.visibility = if (show) View.VISIBLE else View.GONE
            btnSteps.text = if (show) "收起" else "展开"
        }

        val box = findViewById<LinearLayout>(R.id.boxAdvanced)
        val btnAdv = findViewById<Button>(R.id.btnAdvanced)
        btnAdv.setOnClickListener {
            val show = box.visibility != View.VISIBLE
            box.visibility = if (show) View.VISIBLE else View.GONE
            btnAdv.text = if (show) "收起" else "展开"
        }

        findViewById<Button>(R.id.btnResetParams).setOnClickListener {
            val d = AnalyzeParams()
            params.highPassHz = d.highPassHz
            params.releaseMs = d.releaseMs
            params.riseRatio = d.riseRatio
            params.minSepMs = d.minSepMs
            params.relThreshold = d.relThreshold
            params.noiseMult = d.noiseMult
            setupSeekBars()
            scheduleReanalyze()
        }

        findViewById<Button>(R.id.btnUndo).setOnClickListener { history.removeLast(); refreshHistory() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { history.clear(); refreshHistory() }
        findViewById<Button>(R.id.btnExport).setOnClickListener { exportCsv() }

        findViewById<Button>(R.id.btnSelfTest).setOnClickListener { runSelfTest() }

        cbTheoretical.setOnCheckedChangeListener { _, c -> useTheoretical = c; updateResult(); refreshHistory() }
    }

    // ---------------------------------------------------------------- 录音引擎

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (hasMicPermission()) restartEngine(reprobe = true)
            else tvStatus.text = "没有录音权限，无法工作。请到系统设置里授予麦克风权限。"
        }
    }

    private fun restartEngine(reprobe: Boolean) {
        if (!hasMicPermission()) return
        engine.stop()
        engineRunning = false
        if (reprobe) {
            val rates = AudioEngine.probeRates(currentSource)
            availableRates = if (rates.isEmpty()) listOf(48000) else rates
            // 默认取本机能开起来的最高采样率
            val preferred = availableRates.maxOrNull() ?: 48000
            currentRate = preferred
            val labels = availableRates.map { "$it Hz" }
            val prev = booting
            booting = true
            bindSpinner(spRate, labels, availableRates.indexOf(preferred)) {
                currentRate = availableRates[it]
                restartEngine(reprobe = false)
            }
            booting = prev
        }
        engine.captureSeconds = computeWindow()
        engine.start(currentRate, currentSource)
        engineRunning = true
        updateArmUi()
    }

    override fun onResume() {
        super.onResume()
        if (hasMicPermission() && !engineRunning) restartEngine(reprobe = availableRates.size <= 1)
    }

    override fun onPause() {
        super.onPause()
        engine.armed = false
        engine.stop()
        engineRunning = false
        selfTrack?.let { try { it.release() } catch (_: Throwable) {} }
        selfTrack = null
        updateArmUi()
    }

    override fun onStarted(actualSampleRate: Int, effectsOff: String) {
        runOnUiThread {
            currentRate = actualSampleRate
            tvStatus.text = "已就绪 · $actualSampleRate Hz · $effectsOff · 时间分辨率 ${
                String.format("%.1f", 1e6 / actualSampleRate)
            } µs/样点"
        }
    }

    override fun onError(msg: String) {
        runOnUiThread {
            tvStatus.text = "错误: $msg"
            engineRunning = false
            updateArmUi()
        }
    }

    override fun onLevel(peakDb: Float, noiseDb: Float, capturing: Boolean) {
        runOnUiThread {
            pbLevel.progress = (((peakDb + 90f) / 90f) * 1000).toInt().coerceIn(0, 1000)
            if (engine.armed || capturing) {
                btnArm.text = if (capturing) "录制中…" else "等待快门声…"
            }
        }
    }

    override fun onCapture(data: FloatArray, sampleRate: Int, preRollSamples: Int) {
        runOnUiThread {
            lastRaw = data
            lastPre = preRollSamples
            currentRate = sampleRate
            reanalyze()
            if (cbAutoArm.isChecked && selfExpectSec == null) {
                handler.postDelayed({
                    if (engineRunning) { engine.captureSeconds = computeWindow(); engine.armed = true; updateArmUi() }
                }, 400)
            }
            updateArmUi()
        }
    }

    private fun updateArmUi() {
        btnArm.text = when {
            !engineRunning -> "启动麦克风"
            engine.armed -> "等待快门声…"
            else -> "开始"
        }
    }

    // ---------------------------------------------------------------- 分析

    private var reanalyzeQueued = false

    private fun scheduleReanalyze() {
        if (reanalyzeQueued) return
        reanalyzeQueued = true
        handler.postDelayed({ reanalyzeQueued = false; reanalyze() }, 120)
    }

    private fun reanalyze() {
        val raw = lastRaw ?: return
        val a = ShutterAnalyzer.analyze(raw, currentRate, params)
        lastAnalysis = a
        wave.setAnalysis(a, lastPre)
        applyPairMode(refit = true)
    }

    private fun applyPairMode(refit: Boolean) {
        val a = lastAnalysis
        if (a != null && pairMode != ShutterAnalyzer.PairMode.MANUAL) {
            ShutterAnalyzer.pick(a.onsets, pairMode)?.let { wave.setCursors(it.first, it.second) }
            if (refit) wave.fitToOnsets()
        }
        updateResult()
    }

    private fun updateResult() {
        val a = lastAnalysis ?: return
        val fs = a.sampleRate
        val dt = abs(wave.cursorB - wave.cursorA).toDouble() / fs
        measured = dt

        tvMeasured.text = Nominal.fmtTime(dt)
        val idx = if (nominalIdx == 0) Nominal.nearestIndex(dt, useTheoretical) else nominalIdx
        val nom = Nominal.value(idx, useTheoretical)
        val st = Nominal.stops(dt, nom)
        val auto = if (nominalIdx == 0) " (自动)" else ""
        tvFraction.text = "≈ ${Nominal.fmtFraction(dt)}   对比 ${Nominal.labels[idx]}$auto = ${Nominal.fmtTime(nom)}"

        tvDeviation.text = if (st.isFinite()) String.format("%+.2f EV", st) else "—"
        val g = Nominal.grade(st)
        val c = when (g) {
            0 -> 0xFF4CE07A.toInt()
            1 -> 0xFFFFC44C.toInt()
            else -> 0xFFFF6B6B.toInt()
        }
        tvDeviation.setTextColor(c)
        tvVerdict.setTextColor(c)
        tvVerdict.text = Nominal.gradeText(g)

        val expect = selfExpectSec
        val extra = if (expect != null) {
            val err = (dt - expect) / expect * 100
            "  ‖ 自检: 期望 ${Nominal.fmtTime(expect)}, 误差 ${String.format("%+.1f%%", err)}"
        } else ""
        tvCursorInfo.text = "检出 ${a.onsets.size} 个峰 · A=${relT(wave.cursorA)} B=${relT(wave.cursorB)} · Δ=${Nominal.fmtTime(dt)}$extra"
    }

    private fun relT(sample: Int): String {
        val t = (sample - lastPre).toDouble() / currentRate
        return if (abs(t) >= 0.001) String.format("%.2fms", t * 1000) else String.format("%.0fµs", t * 1e6)
    }

    private fun computeWindow(): Double {
        val sel = spWindow.selectedItemPosition
        if (sel > 0) return windowValues[sel]
        val nom = Nominal.value(nominalIdx, useTheoretical)
        return if (nom.isFinite()) (nom * 3 + 0.25).coerceIn(0.3, 12.0) else 2.0
    }

    // ---------------------------------------------------------------- 记录

    private fun saveMeasurement() {
        if (!measured.isFinite() || measured <= 0) { toast("还没有有效的测量结果"); return }
        val idx = if (nominalIdx == 0) Nominal.nearestIndex(measured, useTheoretical) else nominalIdx
        val nom = Nominal.value(idx, useTheoretical)
        history.add(
            Measurement(
                System.currentTimeMillis(), idx, nom, measured,
                Nominal.stops(measured, nom), currentRate
            )
        )
        refreshHistory()
        toast("已记录 ${Nominal.labels[idx]} → ${Nominal.fmtTime(measured)}")
    }

    private fun refreshHistory() {
        tvHistory.text = history.summary()
    }

    private fun exportCsv() {
        if (history.items.isEmpty()) { toast("没有记录可导出"); return }
        val name = "fe2_shutter_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri == null) { toast("无法在 Download 里创建文件"); return }
                contentResolver.openOutputStream(uri)?.use { it.write(history.toCsv().toByteArray()) }
                toast("已导出到 Download/$name")
            } else {
                val f = File(getExternalFilesDir(null), name)
                f.writeText(history.toCsv())
                toast("已导出: ${f.absolutePath}")
            }
        } catch (t: Throwable) {
            toast("导出失败: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- 自检

    private fun runSelfTest() {
        if (!engineRunning) { toast("麦克风还没启动"); return }
        val gapMs = selfGapValues[spSelfGap.selectedItemPosition]
        selfExpectSec = gapMs / 1000.0
        engine.captureSeconds = maxOf(0.4, gapMs / 1000.0 * 4)
        engine.armed = true
        updateArmUi()
        tvStatus.text = "自检中: 播放间隔 ${gapMs} ms 的两声脉冲…"
        handler.postDelayed({
            try {
                selfTrack?.release()
                selfTrack = SelfTest.play(currentRate, gapMs)
            } catch (t: Throwable) {
                toast("播放失败: ${t.message}")
            }
        }, 300)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
