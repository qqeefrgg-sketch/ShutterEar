package com.fe2time.shutter

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

data class Measurement(
    val timeMs: Long,
    val nominalIdx: Int,
    val nominalSec: Double,
    val measuredSec: Double,
    val stops: Double,
    val sampleRate: Int
)

class History(ctx: Context) {

    private val prefs = ctx.getSharedPreferences("fe2_history", Context.MODE_PRIVATE)
    val items = ArrayList<Measurement>()

    init { load() }

    fun add(m: Measurement) { items.add(m); save() }

    fun removeLast() { if (items.isNotEmpty()) { items.removeAt(items.size - 1); save() } }

    fun clear() { items.clear(); save() }

    private fun load() {
        items.clear()
        val s = prefs.getString("data", null) ?: return
        try {
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    Measurement(
                        o.getLong("t"), o.getInt("ni"), o.getDouble("nom"),
                        o.getDouble("meas"), o.getDouble("stops"), o.getInt("fs")
                    )
                )
            }
        } catch (_: Throwable) { items.clear() }
    }

    private fun save() {
        val arr = JSONArray()
        for (m in items) {
            arr.put(JSONObject().apply {
                put("t", m.timeMs); put("ni", m.nominalIdx); put("nom", m.nominalSec)
                put("meas", m.measuredSec); put("stops", m.stops); put("fs", m.sampleRate)
            })
        }
        prefs.edit().putString("data", arr.toString()).apply()
    }

    /** 按档位汇总: 次数 / 均值 / 标准差 / 平均偏差(级) */
    fun summary(): String {
        if (items.isEmpty()) return "还没有保存的测量记录。"
        val sb = StringBuilder()
        sb.append(String.format("%-8s %3s %11s %9s %7s\n", "档位", "n", "均值", "标准差", "偏差EV"))
        for (idx in 1 until Nominal.labels.size) {
            val g = items.filter { it.nominalIdx == idx }
            if (g.isEmpty()) continue
            val vals = g.map { it.measuredSec }
            val mean = vals.average()
            val sd = if (vals.size < 2) 0.0
            else sqrt(vals.sumOf { (it - mean) * (it - mean) } / (vals.size - 1))
            val stops = Nominal.stops(mean, g[0].nominalSec)
            val flag = when (Nominal.grade(stops)) { 0 -> "✓"; 1 -> "~"; else -> "✗" }
            sb.append(
                String.format(
                    "%-8s %3d %11s %9s %+6.2f %s\n",
                    Nominal.labels[idx], g.size, fmtMs(mean), fmtMs(sd), stops, flag
                )
            )
        }
        return sb.toString()
    }

    private fun fmtMs(s: Double): String =
        if (s >= 1.0) String.format("%.4fs", s) else String.format("%.3fms", s * 1000)

    fun toCsv(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("datetime,nominal_label,nominal_s,measured_s,measured_ms,deviation_ev,sample_rate_hz\n")
        for (m in items) {
            sb.append(sdf.format(Date(m.timeMs))).append(',')
                .append(Nominal.labels.getOrElse(m.nominalIdx) { "?" }).append(',')
                .append(String.format(Locale.US, "%.6f", m.nominalSec)).append(',')
                .append(String.format(Locale.US, "%.8f", m.measuredSec)).append(',')
                .append(String.format(Locale.US, "%.4f", m.measuredSec * 1000)).append(',')
                .append(String.format(Locale.US, "%.4f", m.stops)).append(',')
                .append(m.sampleRate).append('\n')
        }
        return sb.toString()
    }
}
