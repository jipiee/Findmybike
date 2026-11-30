package com.findmybike.fmblabeller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * FindMyBike Labeller — runs on a SECOND phone, never on the phone that records the sensors.
 *
 * Each state button marks "this state starts now". Every event is stamped with three clocks:
 *   elapsed_us  – this phone's elapsed-realtime clock
 *   wall_ms     – this phone's wall clock (may be off by seconds without mobile data)
 *   gps_utc_ms  – satellite (GPS) time, from the last GPS fix: the clock used to line labels up
 *                 with the collector phone, whose gps.csv also stores GPS time (utc_ms).
 * SYNC records this phone's accelerometer for 6 s: knock the two phones together 3 times,
 * and the knocks appear in both recordings for exact alignment.
 * The log is append-only: Undo and time shifts are written as extra lines, never deletions.
 */
class MainActivity : Activity() {

    // ---------- labels (state changes) ----------
    private data class StateButton(val label: String, val text: String, val color: Int)

    private val states = listOf(
        StateButton("riding", "Riding", Color.rgb(83, 74, 183)),
        StateButton("stopped_on_bike", "Stopped on bike\n(traffic light)", Color.rgb(127, 119, 221)),
        StateButton("pushing", "Pushing bike", Color.rgb(60, 52, 137)),
        StateButton("stopped_at_bike", "Stopped at bike\n(locking)", Color.rgb(95, 94, 90)),
        StateButton("left_bike", "Left bike\n(walking away)", Color.rgb(15, 110, 86)),
        StateButton("back_at_bike", "Back at bike\n(unlocking)", Color.rgb(29, 158, 117)),
        StateButton("in_vehicle", "In vehicle\n(bus / car / train)", Color.rgb(133, 79, 11)),
    )
    private val scenarios = listOf(
        "normal_parking", "push_to_rack", "stand_by_bike_then_ride", "push_then_ride",
        "push_only_no_parking", "short_parking_return", "station_or_bus",
        "traffic_light_commute", "magnetometer_rack_test", "other"
    )
    private val placements = listOf(
        "front_trouser_pocket", "back_trouser_pocket", "jacket_pocket", "backpack", "hand", "handlebar", "other"
    )

    // ---------- clocks / GPS ----------
    private lateinit var locationManager: LocationManager
    private var gpsOffsetMs: Double? = null      // gps_utc_ms - elapsed_ms, from the last fix
    private var lastFixElapsedNs = 0L
    private var lastLocation: Location? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            gpsOffsetMs = location.time - location.elapsedRealtimeNanos / 1e6
            lastFixElapsedNs = location.elapsedRealtimeNanos
            lastLocation = location
        }
        // Implemented explicitly: on Android 10 these are not default methods yet.
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    // ---------- session ----------
    private val prefs by lazy { getSharedPreferences("labeller", Context.MODE_PRIVATE) }
    private var sessionId: String? = null
    private var sessionDir: File? = null
    private var labelsWriter: BufferedWriter? = null
    private var eventIndex = 0
    private var lastStateIndex = -1               // index of the last state event (for undo / shift)
    private var currentState = "—"
    private var sessionStartElapsedNs = 0L
    private var syncCount = 0

    private val ui = Handler(Looper.getMainLooper())
    private var statusView: TextView? = null
    private var stateView: TextView? = null
    private var lastEventView: TextView? = null

    // ---------- lifecycle ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        } else startGps()

        val open = prefs.getString("open_session", null)
        if (open != null && File(getExternalFilesDir(null), open).exists()) resumeSession(open) else showSetup()
        ui.post(tick)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startGps()
        else toast("Without location, labels use only this phone's clock (less exact).")
    }

    private fun startGps() {
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper())
        } catch (e: SecurityException) {
            toast("No location permission")
        } catch (e: IllegalArgumentException) {
            toast("This phone has no GPS provider")
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        try { locationManager.removeUpdates(locationListener) } catch (_: Exception) {}
        labelsWriter?.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (sessionId != null) toast("Press END SESSION first") else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- status line, refreshed every second ----------
    private val tick = object : Runnable {
        override fun run() {
            statusView?.text = statusText()
            ui.postDelayed(this, 1000)
        }
    }

    private fun gpsAgeS(): Double? =
        if (gpsOffsetMs == null) null else (SystemClock.elapsedRealtimeNanos() - lastFixElapsedNs) / 1e9

    private fun statusText(): String {
        val age = gpsAgeS()
        val gps = when {
            age == null -> "GPS time: waiting for first fix (go outside)"
            age < 5 -> "GPS time: OK (fix ±%.0f m)".format(lastLocation?.accuracy ?: 0f)
            else -> "GPS time: OK (last fix %.0f s ago)".format(age)
        }
        val clock = gpsOffsetMs?.let {
            val wallMinusGps = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() / 1e6 + it)
            "  ·  phone clock off by %+.1f s".format(wallMinusGps / 1000)
        } ?: ""
        val sess = if (sessionId != null)
            "\nSession %s · %s".format(sessionId, fmtDuration((SystemClock.elapsedRealtimeNanos() - sessionStartElapsedNs) / 1_000_000_000L))
        else ""
        return gps + clock + sess
    }

    private fun fmtDuration(s: Long) = "%d:%02d".format(s / 60, s % 60)

    // ---------- setup screen ----------
    private fun showSetup() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = column()
        root.addView(title("FindMyBike Labeller"))
        root.addView(small("Use on the SECOND phone. The recording phone stays in the pocket."))
        statusView = small(statusText()).also { root.addView(it) }

        val scenario = spinner(scenarios); val placement = spinner(placements)
        val rider = edit("rider", prefs.getString("rider", "") ?: "")
        val bike = edit("bike", prefs.getString("bike", "") ?: "")
        val rack = edit("rack / spot id", "")
        val notes = edit("notes", "")
        root.addView(small("Scenario")); root.addView(scenario)
        root.addView(small("Recording phone placement")); root.addView(placement)
        listOf(rider, bike, rack, notes).forEach { root.addView(it) }

        root.addView(bigButton("START SESSION", Color.rgb(15, 110, 86)) {
            prefs.edit().putString("rider", rider.text.toString()).putString("bike", bike.text.toString()).apply()
            startSession(JSONObject().apply {
                put("scenario", scenario.selectedItem as String)
                put("recording_phone_placement", placement.selectedItem as String)
                put("rider", rider.text.toString()); put("bike", bike.text.toString())
                put("rack", rack.text.toString()); put("notes", notes.text.toString())
            })
        })
        root.addView(plainButton("Export all sessions to Downloads") { exportAll() })
        root.addView(small("Before riding: start the collector on the other phone, wait here for 'GPS time: OK', " +
                "then press SYNC once the session is running and knock the two phones together 3 times."))
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // ---------- session ----------
    private fun startSession(info: JSONObject) {
        val id = "session_" + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        val dir = File(getExternalFilesDir(null), id).apply { mkdirs() }
        File(dir, "setup.json").writeText(info.toString(2))
        sessionId = id; sessionDir = dir
        sessionStartElapsedNs = SystemClock.elapsedRealtimeNanos()
        prefs.edit().putString("open_session", id).putLong("open_start_ns", sessionStartElapsedNs).apply()
        openWriter(newFile = true)
        eventIndex = 0; lastStateIndex = -1; currentState = "—"; syncCount = 0
        logEvent("session_start", "")
        showSession()
    }

    private fun resumeSession(id: String) {
        sessionId = id; sessionDir = File(getExternalFilesDir(null), id)
        sessionStartElapsedNs = prefs.getLong("open_start_ns", SystemClock.elapsedRealtimeNanos())
        val lines = File(sessionDir, "labels.csv").readLines().drop(1)
        eventIndex = lines.size
        syncCount = sessionDir!!.listFiles { f -> f.name.startsWith("sync_") }?.size ?: 0
        openWriter(newFile = false)
        logEvent("session_resumed", "app was restarted")
        toast("Resumed $id")
        showSession()
    }

    private fun openWriter(newFile: Boolean) {
        val f = File(sessionDir, "labels.csv")
        val writeHeader = newFile || !f.exists()
        labelsWriter = BufferedWriter(FileWriter(f, !newFile))
        if (writeHeader) {
            labelsWriter!!.write("index,elapsed_us,wall_ms,gps_utc_ms,gps_fix_age_s,label,ref_index,shift_s,lat,lon,acc_m,note\n")
            labelsWriter!!.flush()
        }
    }

    private fun showSession() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = column()
        statusView = small(statusText()).also { root.addView(it) }
        stateView = TextView(this).apply {
            textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Now: $currentState"; setPadding(0, 12, 0, 4)
        }
        root.addView(stateView)
        lastEventView = small("Tap a state the moment it starts.").also { root.addView(it) }

        // state buttons, two per row
        states.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { s ->
                row.addView(bigButton(s.text, s.color) { logState(s) }, LinearLayout.LayoutParams(0, dp(96), 1f).apply { setMargins(6, 6, 6, 6) })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, dp(96), 1f))
            root.addView(row)
        }

        val fixRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fixRow.addView(small("Last tap was late:"))
        listOf(3, 5, 10).forEach { s -> fixRow.addView(plainButton("−$s s") { shiftLast(s) }) }
        root.addView(fixRow)

        val toolRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toolRow.addView(plainButton("SYNC (knock ×3)") { startSync() })
        toolRow.addView(plainButton("Undo last") { undoLast() })
        toolRow.addView(plainButton("Note") { noteDialog() })
        root.addView(toolRow)

        root.addView(bigButton("END SESSION", Color.rgb(163, 45, 45)) { confirmEnd() })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun logState(s: StateButton) {
        lastStateIndex = logEvent(s.label, "")
        currentState = s.text.replace("\n", " ")
        stateView?.text = "Now: $currentState"
    }

    /** Appends one line to labels.csv and returns its index. */
    private fun logEvent(label: String, note: String, refIndex: Int? = null, shiftS: Double? = null): Int {
        val elapsedNs = SystemClock.elapsedRealtimeNanos()
        val wall = System.currentTimeMillis()
        val gpsUtc = gpsOffsetMs?.let { elapsedNs / 1e6 + it }
        val age = gpsAgeS()
        val loc = lastLocation?.takeIf { (age ?: 99.0) < 10 }
        val idx = eventIndex++
        val line = listOf(
            idx.toString(), (elapsedNs / 1000).toString(), wall.toString(),
            gpsUtc?.let { "%.0f".format(Locale.US, it) } ?: "",
            age?.let { "%.1f".format(Locale.US, it) } ?: "",
            label, refIndex?.toString() ?: "", shiftS?.let { "%.1f".format(Locale.US, it) } ?: "",
            loc?.let { "%.7f".format(Locale.US, it.latitude) } ?: "",
            loc?.let { "%.7f".format(Locale.US, it.longitude) } ?: "",
            loc?.let { "%.1f".format(Locale.US, it.accuracy) } ?: "",
            "\"" + note.replace("\"", "'") + "\""
        ).joinToString(",")
        labelsWriter?.apply { write(line + "\n"); flush() }
        buzz()
        lastEventView?.text = "#$idx  $label  ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(wall))}" +
                if (gpsUtc == null) "  (no GPS time yet)" else ""
        return idx
    }

    private fun shiftLast(seconds: Int) {
        if (lastStateIndex < 0) { toast("No state tapped yet"); return }
        logEvent("shift", "", refIndex = lastStateIndex, shiftS = -seconds.toDouble())
        lastEventView?.text = "Moved #$lastStateIndex back by $seconds s"
    }

    private fun undoLast() {
        if (lastStateIndex < 0) { toast("Nothing to undo"); return }
        logEvent("undo", "", refIndex = lastStateIndex)
        lastEventView?.text = "Undid #$lastStateIndex"
        lastStateIndex = -1
        currentState = "(undone — tap the correct state)"
        stateView?.text = "Now: $currentState"
    }

    private fun noteDialog() {
        val input = EditText(this).apply { hint = "e.g. waited for a friend, phone moved to jacket" }
        AlertDialog.Builder(this).setTitle("Note").setView(input)
            .setPositiveButton("Save") { _, _ -> logEvent("note", input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- SYNC: record this phone's accelerometer for 6 s ----------
    private fun startSync() {
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: run { toast("No accelerometer"); return }
        val n = ++syncCount
        val f = File(sessionDir, "sync_$n.csv")
        val w = BufferedWriter(FileWriter(f)).apply { write("elapsed_us,gps_utc_ms,ax,ay,az\n") }
        val offset = gpsOffsetMs
        logEvent("sync", "sync_$n.csv")
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val tUs = e.timestamp / 1000        // sensor timestamps use the elapsed-realtime clock
                val gps = offset?.let { "%.1f".format(Locale.US, e.timestamp / 1e6 + it) } ?: ""
                w.write("$tUs,$gps,${e.values[0]},${e.values[1]},${e.values[2]}\n")
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(listener, acc, 5000)
        toast("Knock the two phones together 3 times now")
        ui.postDelayed({
            sm.unregisterListener(listener); w.close()
            lastEventView?.text = "Sync $n saved"
            buzz(); buzz()
        }, 6000)
    }

    // ---------- end + export ----------
    private fun confirmEnd() {
        AlertDialog.Builder(this).setTitle("End session?")
            .setMessage("Stop the collector on the other phone too.")
            .setPositiveButton("End") { _, _ -> endSession() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun endSession() {
        logEvent("session_end", "")
        labelsWriter?.close(); labelsWriter = null
        val setup = File(sessionDir, "setup.json").takeIf { it.exists() }?.readText()?.let { JSONObject(it) } ?: JSONObject()
        val meta = JSONObject().apply {
            put("app", "FindMyBike Labeller 1.0")
            put("session_id", sessionId)
            put("device", Build.MANUFACTURER + " " + Build.MODEL)
            put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
            put("setup", setup)
            put("events", eventIndex)
            put("sync_files", syncCount)
            put("end_wall_ms", System.currentTimeMillis())
            put("end_gps_offset_ms", gpsOffsetMs ?: JSONObject.NULL)
        }
        File(sessionDir, "meta.json").writeText(meta.toString(2))
        val exported = exportDir(sessionDir!!)
        prefs.edit().remove("open_session").apply()
        sessionId = null; sessionDir = null
        toast(if (exported) "Saved to Downloads/FindMyBikeLabels" else "Saved in app storage; use Export")
        showSetup()
    }

    private fun exportAll() {
        val dirs = getExternalFilesDir(null)?.listFiles { f -> f.isDirectory && f.name.startsWith("session_") } ?: emptyArray()
        var ok = 0
        dirs.forEach { if (exportDir(it)) ok++ }
        toast("Exported $ok of ${dirs.size} sessions to Downloads/FindMyBikeLabels")
    }

    /** Copies a session folder into Downloads/FindMyBikeLabels/<session>/ (no storage permission needed). */
    private fun exportDir(dir: File): Boolean = try {
        dir.listFiles()?.forEach { f ->
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                put(MediaStore.Downloads.MIME_TYPE, if (f.name.endsWith(".json")) "application/json" else "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FindMyBikeLabels/" + dir.name)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
        }
        true
    } catch (e: Exception) {
        toast("Export failed: ${e.message}"); false
    }

    // ---------- small UI helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(18), dp(14), dp(18)) }
    private fun title(t: String) = TextView(this).apply { text = t; textSize = 24f; setTypeface(typeface, Typeface.BOLD) }
    private fun small(t: String) = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(6), 0, dp(6)) }
    private fun edit(hint: String, value: String) = EditText(this).apply { this.hint = hint; setText(value); isSingleLine = true }
    private fun spinner(items: List<String>) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
    }
    private fun bigButton(t: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 17f; setTextColor(Color.WHITE); setBackgroundColor(color); isAllCaps = false
        gravity = Gravity.CENTER; setOnClickListener { onClick() }
        minimumHeight = dp(64)
    }
    private fun plainButton(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; setOnClickListener { onClick() }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
    private fun buzz() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
