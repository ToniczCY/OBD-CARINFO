package com.obdcarinfo.app.obd

import android.content.Context
import org.json.JSONArray
import kotlin.math.abs

/**
 * Works out the gear from engine speed and road speed. Each gear has a fixed
 * "km/h per 1000 rpm", so while driving steadily the app collects these values,
 * groups them into gears, and then names the gear by its place in that list
 * (lowest ratio = 1st). Learned per car (by VIN) and kept between drives.
 * Works on manuals and dual-clutch automatics like Ford's PowerShift; on a
 * torque-converter automatic it can be off while the converter slips.
 */
class GearEstimator(context: Context) {

    private class Cluster(var ratio: Double, var count: Int)

    private val prefs = context.getSharedPreferences("gears", Context.MODE_PRIVATE)
    private val clusters = mutableListOf<Cluster>()
    private var key = "default"
    private var samples = 0

    @Synchronized
    fun setCar(vin: String?) {
        val k = vin ?: "default"
        if (k == key && clusters.isNotEmpty()) return
        key = k
        clusters.clear()
        runCatching {
            val arr = JSONArray(prefs.getString(key, "[]"))
            for (i in 0 until arr.length()) {
                val c = arr.getJSONArray(i)
                clusters += Cluster(c.getDouble(0), c.getInt(1))
            }
        }
    }

    /** Feeds one reading taken while driving steadily (not changing gear). */
    @Synchronized
    fun learn(kmh: Double, rpm: Double) {
        if (kmh < 8 || rpm < 1000) return
        val r = kmh * 1000 / rpm
        val near = clusters.minByOrNull { abs(it.ratio - r) / it.ratio }
        if (near != null && abs(near.ratio - r) / near.ratio < 0.06) {
            near.ratio = near.ratio * 0.98 + r * 0.02
            near.count = minOf(near.count + 1, 100000)
        } else {
            if (clusters.size >= 9) clusters.removeAll { it.count < 10 }
            if (clusters.size < 9) clusters += Cluster(r, 1)
        }
        // Merge clusters that drifted together.
        clusters.sortBy { it.ratio }
        var i = 0
        while (i < clusters.size - 1) {
            val a = clusters[i]
            val b = clusters[i + 1]
            if ((b.ratio - a.ratio) / a.ratio < 0.06) {
                a.ratio = (a.ratio * a.count + b.ratio * b.count) / (a.count + b.count)
                a.count += b.count
                clusters.removeAt(i + 1)
            } else i++
        }
        if (++samples % 100 == 0) save()
    }

    /** The gear for this reading, or null while the ratios are still being learned. */
    @Synchronized
    fun estimate(kmh: Double, rpm: Double): Int? {
        if (kmh < 3 || rpm < 500) return null
        val known = clusters.filter { it.count >= 15 }.sortedBy { it.ratio }
        if (known.size < 3) return null
        val r = kmh * 1000 / rpm
        val idx = known.indices.minByOrNull { abs(known[it].ratio - r) / known[it].ratio } ?: return null
        return if (abs(known[idx].ratio - r) / known[idx].ratio < 0.08) idx + 1 else null
    }

    @Synchronized
    fun save() {
        val arr = JSONArray()
        clusters.forEach { arr.put(JSONArray().put(it.ratio).put(it.count)) }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}
