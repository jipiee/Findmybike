package com.findmybike.finder

import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Feeds a recorded trip (the collector's trip zip, or its accel.csv + gps.csv) through ParkEngine
 * as if it were happening now, so the whole pipeline can be shown without riding.
 */
object ReplayRunner {

    class Outcome(val timeline: List<String>, val result: ParkEngine.Result?, val durationS: Double, val error: String?)

    fun run(zip: InputStream): Outcome {
        var accel: List<String>? = null; var gps: List<String>? = null; var meta: String? = null
        ZipInputStream(zip.buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                when (name) {
                    // readBytes() reads just this entry and leaves the zip stream open
                    "accel.csv" -> accel = String(z.readBytes()).lines().filter { it.isNotBlank() }
                    "gps.csv" -> gps = String(z.readBytes()).lines().filter { it.isNotBlank() }
                    "meta.json" -> meta = String(z.readBytes())
                }
            }
        }
        val a = accel ?: return Outcome(emptyList(), null, 0.0, "No accel.csv in that zip")
        val g = gps ?: return Outcome(emptyList(), null, 0.0, "No gps.csv in that zip")
        val t0 = meta?.let { Regex("\"start_elapsed_us\"\\s*:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            ?: a.getOrNull(1)?.substringBefore(',')?.toLongOrNull() ?: 0L

        // accel: t_us,ax,ay,az   gps: t_us,utc_ms,lat,lon,acc_m,alt_m,vacc_m,speed_mps,...
        val at = DoubleArray(a.size - 1); val ax = FloatArray(a.size - 1); val ay = FloatArray(a.size - 1); val az = FloatArray(a.size - 1)
        var n = 0
        for (i in 1 until a.size) {
            val f = a[i].split(','); if (f.size < 4) continue
            at[n] = (f[0].toLong() - t0) / 1e6; ax[n] = f[1].toFloat(); ay[n] = f[2].toFloat(); az[n] = f[3].toFloat(); n++
        }
        class G(val t: Double, val utc: Long, val lat: Double, val lon: Double, val acc: Float, val sp: Float)
        val fixes = g.drop(1).mapNotNull { l ->
            val f = l.split(','); if (f.size < 8) null
            else G((f[0].toLong() - t0) / 1e6, f[1].toLongOrNull() ?: 0L, f[2].toDouble(), f[3].toDouble(), f[4].toFloat(), f[7].toFloatOrNull() ?: 0f)
        }.sortedBy { it.t }

        val timeline = ArrayList<String>()
        var result: ParkEngine.Result? = null
        fun clock(t: Double) = "%d:%02d".format((t / 60).toInt(), (t % 60).toInt())
        val engine = ParkEngine(object : ParkEngine.Listener {
            override fun onState(s: ParkEngine.State, msg: String) {}
            override fun onGpsNeeded(on: Boolean) {}
            override fun onParked(r: ParkEngine.Result) { result = r }
            override fun onLog(t: Double, msg: String) { timeline.add(clock(t) + "  " + msg) }
        })
        var j = 0
        for (i in 0 until n) {
            while (j < fixes.size && fixes[j].t <= at[i]) {
                val x = fixes[j]; engine.onGps(x.t, x.lat, x.lon, x.acc, x.sp, x.utc); j++
            }
            engine.onAccel(at[i], ax[i], ay[i], az[i])
        }
        if (result == null) engine.finish()?.let { timeline.add("(recording ended before the 2-minute wait was over; using what was there)") }
        val dur = if (n > 0) at[n - 1] else 0.0
        timeline.add(clock(dur) + "  end of recording")
        return Outcome(timeline, result, dur, null)
    }
}
