package com.findmybike.finder

import android.content.Context
import android.location.Location
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

/** A saved bike position. accM = how uncertain the position is (GPS accuracy, metres). */
data class Pin(
    val id: Long,
    val name: String,
    val lat: Double,
    val lon: Double,
    val accM: Float,
    val timeMs: Long,
    val source: String          // "park_here", "typed", later "detector"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("lat", lat).put("lon", lon)
        .put("acc_m", accM.toDouble()).put("time_ms", timeMs).put("source", source)

    companion object {
        fun fromJson(o: JSONObject) = Pin(
            o.getLong("id"), o.getString("name"), o.getDouble("lat"), o.getDouble("lon"),
            o.optDouble("acc_m", 10.0).toFloat(), o.optLong("time_ms", 0L), o.optString("source", "typed")
        )
    }
}

/** Keeps the saved pins and which one is selected, in SharedPreferences. */
class PinStore(context: Context) {
    private val prefs = context.getSharedPreferences("pins", Context.MODE_PRIVATE)

    fun all(): List<Pin> {
        val arr = JSONArray(prefs.getString("pins", "[]"))
        return (0 until arr.length()).map { Pin.fromJson(arr.getJSONObject(it)) }.sortedByDescending { it.timeMs }
    }

    private fun save(list: List<Pin>) {
        val arr = JSONArray(); list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("pins", arr.toString()).apply()
    }

    fun add(p: Pin) { save(all().filter { it.id != p.id } + p); select(p.id) }
    fun delete(id: Long) {
        save(all().filter { it.id != id })
        if (selectedId() == id) prefs.edit().remove("selected").apply()
    }
    fun rename(id: Long, name: String) { save(all().map { if (it.id == id) it.copy(name = name) else it }) }
    fun select(id: Long) { prefs.edit().putLong("selected", id).apply() }
    private fun selectedId(): Long = prefs.getLong("selected", -1L)
    fun selected(): Pin? = all().firstOrNull { it.id == selectedId() }
}

object Geo {
    /** Distance (m) and initial bearing (degrees from true north, 0..360) from (lat1,lon1) to (lat2,lon2). */
    fun distanceAndBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Pair<Float, Float> {
        val r = FloatArray(2)
        Location.distanceBetween(lat1, lon1, lat2, lon2, r)
        return r[0] to ((r[1] + 360f) % 360f)
    }

    /** Signed difference a - b folded into -180..180 degrees. */
    fun angleDiff(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    /** Rough search radius: pin uncertainty and current GPS uncertainty combined. */
    fun searchRadius(pinAcc: Float, nowAcc: Float): Float = sqrt(pinAcc * pinAcc + nowAcc * nowAcc)

    fun formatDistance(m: Float): String = when {
        m < 10f -> String.format(java.util.Locale.US, "%.1f m", m)
        m < 1000f -> String.format(java.util.Locale.US, "%.0f m", m)
        else -> String.format(java.util.Locale.US, "%.2f km", m / 1000f)
    }

    /** Accepts "36.0155, 129.3227", "36.0155 129.3227" or a Google Maps style "36.0155,129.3227". */
    fun parseLatLon(text: String): Pair<Double, Double>? {
        val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(text).map { it.value.toDouble() }.toList()
        if (nums.size < 2) return null
        val (lat, lon) = nums[0] to nums[1]
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }
}
