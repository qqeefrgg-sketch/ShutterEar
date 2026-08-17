package com.fe2time.shutter

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 自检: 用扬声器播放两声间隔精确已知的"咔哒", 让整条分析链路自己测一遍。
 * 如果自检测出来的间隔和设定值对不上, 说明参数或音源设置有问题, 而不是相机的问题。
 */
object SelfTest {

    /** 生成并播放两个脉冲, 间隔 gapMs 毫秒 */
    fun play(sampleRate: Int, gapMs: Double, leadMs: Double = 120.0): AudioTrack? {
        val fs = sampleRate
        val lead = (fs * leadMs / 1000).toInt()
        val gap = (fs * gapMs / 1000).toInt()
        val tail = (fs * 0.15).toInt()
        val n = lead + gap + tail
        val buf = ShortArray(n)

        fun burst(at: Int) {
            // 0.4 ms 的衰减啁啾, 频谱够宽, 起振够陡
            val len = (fs * 0.0004).toInt().coerceAtLeast(4)
            for (i in 0 until len) {
                val t = i.toDouble() / fs
                val envv = exp(-t / 0.00008)
                val f = 3000.0 + 9000.0 * (i.toDouble() / len)
                val v = sin(2 * PI * f * t) * envv * 0.9
                val idx = at + i
                if (idx in 0 until n) buf[idx] = (v * 32000).toInt().toShort()
            }
        }
        burst(lead)
        burst(lead + gap)

        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(fs)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(n * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(buf, 0, n)
            track.play()
            track
        } catch (_: Throwable) {
            @Suppress("DEPRECATION")
            val track = AudioTrack(
                AudioManager.STREAM_MUSIC, fs, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, n * 2, AudioTrack.MODE_STATIC
            )
            track.write(buf, 0, n)
            track.play()
            track
        }
    }
}
