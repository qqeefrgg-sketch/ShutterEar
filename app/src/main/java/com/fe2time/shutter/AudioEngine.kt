package com.fe2time.shutter

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 常开录音 + 环形预录缓冲 + 电平触发抓取。
 *
 * 关键点: 必须用 UNPROCESSED 音源并关掉 AGC/降噪/回声消除,
 * 否则手机的语音增强会把快门的瞬态削平, 时间差就没法测了。
 */
class AudioEngine(private val listener: Listener) {

    interface Listener {
        fun onLevel(peakDb: Float, noiseDb: Float, capturing: Boolean)
        fun onCapture(data: FloatArray, sampleRate: Int, preRollSamples: Int)
        fun onError(msg: String)
        fun onStarted(actualSampleRate: Int, effectsOff: String)
    }

    @Volatile var armed = false
    /** 触发门限 dBFS */
    @Volatile var thresholdDb = -40f
    /** 触发后继续录制的秒数 */
    @Volatile var captureSeconds = 2.0
    /** 触发点之前保留的秒数 */
    @Volatile var preRollSeconds = 0.08

    private var thread: Thread? = null
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private val fxHandles = ArrayList<Any>()

    companion object {
        val SOURCES = listOf(
            "UNPROCESSED (推荐)" to MediaRecorder.AudioSource.UNPROCESSED,
            "VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
            "CAMCORDER" to MediaRecorder.AudioSource.CAMCORDER,
            "MIC" to MediaRecorder.AudioSource.MIC
        )
        val RATES = intArrayOf(192000, 96000, 48000, 44100)

        /** 探测本机真正能用的采样率 */
        @SuppressLint("MissingPermission")
        fun probeRates(source: Int): List<Int> {
            val ok = ArrayList<Int>()
            for (r in RATES) {
                val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                var ar: AudioRecord? = null
                try {
                    ar = AudioRecord(source, r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2)
                    if (ar.state == AudioRecord.STATE_INITIALIZED) ok.add(r)
                } catch (_: Throwable) {
                } finally {
                    try { ar?.release() } catch (_: Throwable) {}
                }
            }
            return ok
        }
    }

    @SuppressLint("MissingPermission")
    fun start(sampleRate: Int, source: Int) {
        stop()
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) { listener.onError("该采样率不被支持: $sampleRate"); return }
        val bufBytes = max(minBuf * 4, sampleRate / 4 * 2)

        val ar = try {
            AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
        } catch (t: Throwable) { listener.onError("创建 AudioRecord 失败: ${t.message}"); return }

        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release(); listener.onError("AudioRecord 初始化失败(检查录音权限)"); return
        }

        val fxNote = disableEffects(ar.audioSessionId)
        record = ar
        running = true
        ar.startRecording()
        listener.onStarted(ar.sampleRate, fxNote)

        val t = Thread { loop(ar, sampleRate) }
        t.priority = Thread.MAX_PRIORITY
        t.name = "fe2-audio"
        thread = t
        t.start()
    }

    private fun disableEffects(sessionId: Int): String {
        val notes = ArrayList<String>()
        try {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(sessionId)?.let { it.enabled = false; fxHandles.add(it); notes.add("AGC off") }
            }
        } catch (_: Throwable) { notes.add("AGC?") }
        try {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.let { it.enabled = false; fxHandles.add(it); notes.add("NS off") }
            }
        } catch (_: Throwable) { notes.add("NS?") }
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.let { it.enabled = false; fxHandles.add(it); notes.add("AEC off") }
            }
        } catch (_: Throwable) { notes.add("AEC?") }
        return if (notes.isEmpty()) "无音效可关" else notes.joinToString(" ")
    }

    private fun loop(ar: AudioRecord, fs: Int) {
        val chunk = max(512, fs / 200)              // ~5 ms
        val shorts = ShortArray(chunk)
        val preRoll = (fs * preRollSeconds).toInt().coerceAtLeast(1)
        val ringSize = preRoll + chunk * 4
        val ring = FloatArray(ringSize)
        var total = 0L                              // 已写入的绝对样点数

        var capture: FloatArray? = null
        var captureFill = 0
        var capturePre = 0

        var noiseEst = 1e-5f
        var lastReport = 0L

        while (running) {
            val n = try { ar.read(shorts, 0, chunk) } catch (_: Throwable) { -1 }
            if (n <= 0) { if (!running) break else continue }

            val thrLin = dbToLin(thresholdDb)
            var peak = 0f
            var trigAt = -1
            for (i in 0 until n) {
                val v = shorts[i] / 32768f
                ring[((total + i) % ringSize).toInt()] = v
                val av = abs(v)
                if (av > peak) peak = av
                if (trigAt < 0 && av >= thrLin) trigAt = i
            }
            val chunkStart = total
            total += n

            // 慢速跟踪本底噪声(仅在没触发时更新)
            if (peak < thrLin) {
                noiseEst = noiseEst * 0.95f + peak * 0.05f
            }

            val cap = capture
            if (cap == null) {
                if (armed && trigAt >= 0) {
                    val trigAbs = chunkStart + trigAt
                    val startAbs = max(0L, trigAbs - preRoll)
                    capturePre = (trigAbs - startAbs).toInt()
                    val totalLen = capturePre + (fs * captureSeconds).toInt()
                    val buf = FloatArray(totalLen)
                    // 把 startAbs..total 之间已经在环里的样点先搬进去
                    var idx = 0
                    var abs0 = startAbs
                    while (abs0 < total && idx < totalLen) {
                        buf[idx++] = ring[(abs0 % ringSize).toInt()]
                        abs0++
                    }
                    captureFill = idx
                    capture = buf
                    if (captureFill >= buf.size) { emit(buf, fs, capturePre); capture = null }
                }
            } else {
                var idx = captureFill
                var i = 0
                while (i < n && idx < cap.size) { cap[idx++] = shorts[i] / 32768f; i++ }
                captureFill = idx
                if (captureFill >= cap.size) { emit(cap, fs, capturePre); capture = null }
            }

            val now = System.currentTimeMillis()
            if (now - lastReport > 60) {
                lastReport = now
                listener.onLevel(linToDb(peak), linToDb(noiseEst), capture != null)
            }
        }
    }

    private fun emit(buf: FloatArray, fs: Int, pre: Int) {
        armed = false
        listener.onCapture(buf, fs, pre)
    }

    fun stop() {
        running = false
        thread?.let { try { it.join(500) } catch (_: InterruptedException) {} }
        thread = null
        record?.let {
            try { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() } catch (_: Throwable) {}
            try { it.release() } catch (_: Throwable) {}
        }
        record = null
        for (h in fxHandles) {
            try {
                when (h) {
                    is AutomaticGainControl -> h.release()
                    is NoiseSuppressor -> h.release()
                    is AcousticEchoCanceler -> h.release()
                }
            } catch (_: Throwable) {}
        }
        fxHandles.clear()
    }
}

fun dbToLin(db: Float): Float = Math.pow(10.0, db / 20.0).toFloat()
fun linToDb(v: Float): Float = if (v <= 1e-9f) -180f else (20.0 * log10(v.toDouble())).toFloat()
fun Float.round1(): String = (this * 10).roundToInt().let { (it / 10.0).toString() }
