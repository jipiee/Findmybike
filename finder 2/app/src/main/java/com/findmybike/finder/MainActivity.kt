package com.findmybike.finder

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Navigation screen: pick or create a pin, then follow the arrow.
 * For testing, pins are set by hand ("I parked here" or typed coordinates);
 * the automatic parking detector can save pins the same way later.
 */
class MainActivity : ComponentActivity() {

    companion object {
        const val ACTION_NAVIGATE = "com.findmybike.finder.NAVIGATE"
        const val ACTION_WRONG = "com.findmybike.finder.WRONG_SPOT"
    }

    private lateinit var store: PinStore
    private lateinit var gps: Gps
    private lateinit var heading: Heading

    private lateinit var gpsChip: TextView
    private lateinit var compassWarn: TextView
    private lateinit var pinTitle: TextView
    private lateinit var pinMeta: TextView
    private lateinit var arrow: ArrowView
    private lateinit var distance: TextView
    private lateinit var hint: TextView
    private lateinit var autoSwitch: android.widget.Switch
    private lateinit var autoStatus: TextView
    private lateinit var pinsSub: TextView
    private lateinit var bikeSub: TextView
    private var updatingSwitch = false
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { showAuto(); showGps(); showCounts(); ticker.postDelayed(this, 2000) } }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.ACCESS_FINE_LOCATION] == true) startGps()
        else toast("Location is needed to navigate to the bike")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = PinStore(this)
        gps = Gps(this) { loc -> heading.updateDeclination(loc); refresh() }
        heading = Heading(this, cameraMode = false) { refresh() }
        buildUi()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startGps()
        else askPermissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        if (!heading.available) toast("This phone has no compass sensor — the arrow will not turn")
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handleIntent(intent) }

    /** Buttons on the "Bike parked" notification land here. */
    private fun handleIntent(i: Intent?) {
        val id = i?.getLongExtra(DemoParkingService.EXTRA_PIN, -1L) ?: -1L
        if (id < 0) return
        val pin = store.all().firstOrNull { it.id == id } ?: run { toast("That pin was deleted"); return }
        NotificationManagerCompat.from(this).cancel(DemoParkingService.parkingNotifId(id))
        store.select(id); refresh()
        when (i?.action) {
            ACTION_NAVIGATE -> Feedback.log(this, pin, "navigate", "")
            ACTION_WRONG -> AlertDialog.Builder(this).setTitle("Wrong spot")
                .setMessage("Walk to where the bike really is, stand next to it, then tap \"Bike is here\". The pin is moved and the error is saved as a label.")
                .setPositiveButton("Bike is here") { _, _ -> correctPin(pin) }
                .setNegativeButton("Later", null).show()
        }
        i?.removeExtra(DemoParkingService.EXTRA_PIN)
    }

    private fun correctPin(old: Pin) {
        if (gps.last == null) { toast("No GPS fix yet — go outside and wait"); return }
        val dlg = AlertDialog.Builder(this).setTitle("Correcting bike position")
            .setMessage("Keep still next to the bike for 10 seconds…").setCancelable(false).show()
        gps.average(10, done = { lat, lon, acc, _ ->
            dlg.dismiss()
            val (err, _) = Geo.distanceAndBearing(old.lat, old.lon, lat, lon)
            Feedback.log(this, old, "wrong_spot", "%.1f".format(err))
            store.add(old.copy(lat = lat, lon = lon, accM = acc, source = "corrected"))
            toast("Moved the pin %s. Thanks — saved as a label.".format(Geo.formatDistance(err)))
            refresh()
        }, fail = { dlg.dismiss(); toast("No GPS fix in 10 s — try again outside") })
    }

    private fun startGps() { if (!gps.start()) toast("Could not start GPS") }

    override fun onResume() { super.onResume(); heading.start(); refresh(); ticker.post(tick) }
    override fun onPause() { ticker.removeCallbacks(tick); heading.stop(); super.onPause() }
    override fun onDestroy() { gps.stop(); super.onDestroy() }

    // ---------------- UI ----------------
    private fun buildUi() {
        val c = this
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG)
            setPadding(dp(18), 0, dp(18), 0)
        }

        // header
        root.addView(Ui.title(c, "Find My Bike"))
        root.addView(Ui.text(c, "Park, walk away, find it again.", 15f, Ui.MUTED).apply { setPadding(0, dp(2), 0, dp(12)) })
        val chips = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        gpsChip = Ui.chip(c); chips.addView(gpsChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        compassWarn = Ui.chip(c).apply { visibility = android.view.View.GONE }
        chips.addView(compassWarn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(chips)

        // auto-detect switch
        val auto = Ui.card(c, 16).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        auto.addView(TextView(c).apply {
            text = "🚲"; textSize = 18f; gravity = Gravity.CENTER; background = Ui.rounded(c, Ui.PRIMARY_SOFT, 14f)
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val autoText = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0) }
        autoText.addView(Ui.text(c, "Auto-detect parking", 16f, Ui.INK, true))
        autoStatus = Ui.text(c, "Off", 13f, Ui.MUTED); autoText.addView(autoStatus)
        auto.addView(autoText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        autoSwitch = android.widget.Switch(c).apply {
            Ui.styleSwitch(this)
            setOnCheckedChangeListener { _, on -> if (!updatingSwitch && on != AutoParkService.running) toggleAuto() }
        }
        auto.addView(autoSwitch)
        root.addView(auto, Ui.cardParams(c, 14))

        // the bike: arrow, distance, actions
        val hero = Ui.card(c, 20)
        pinTitle = Ui.text(c, "", 19f, Ui.INK, true)
        pinMeta = Ui.text(c, "", 13f, Ui.MUTED)
        hero.addView(pinTitle); hero.addView(pinMeta)
        arrow = ArrowView(c)
        hero.addView(arrow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(230)).apply { topMargin = dp(6) })
        distance = Ui.text(c, "—", 44f, Ui.INK, true).apply { gravity = Gravity.CENTER; letterSpacing = -0.02f }
        hero.addView(distance, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        hint = Ui.text(c, "", 14f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(2), dp(8), dp(14)) }
        hero.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val actions = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Ui.primary(c, "Open camera") {
            if (store.selected() == null) toast("Choose or set a pin first")
            else startActivity(Intent(this, ArActivity::class.java))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(5) })
        actions.addView(Ui.tonal(c, "Google Maps") {
            val p = store.selected()
            if (p == null) toast("Choose or set a pin first") else googleMaps(p)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(5) })
        hero.addView(actions)
        root.addView(hero, Ui.cardParams(c, 12))

        // pins
        root.addView(Ui.section(c, "Bike location"))
        val pins = Ui.card(c, 8)
        pins.addView(Ui.row(c, "📍", Ui.PRIMARY_SOFT, "I parked here", "Save this spot from 10 s of GPS") { parkHere() }.first)
        pins.addView(Ui.divider(c))
        val (savedRow, savedSub) = Ui.row(c, "🗂", Ui.PRIMARY_SOFT, "Saved pins", "") { pinList() }
        pinsSub = savedSub; pins.addView(savedRow)
        pins.addView(Ui.divider(c))
        pins.addView(Ui.row(c, "⌨", Ui.PRIMARY_SOFT, "Enter coordinates", "e.g. 36.0155, 129.3227") { typePin() }.first)
        root.addView(pins, Ui.cardParams(c))

        // my bike
        root.addView(Ui.section(c, "Your bike"))
        val bikeCard = Ui.card(c, 8)
        val (bikeRow, bSub) = Ui.row(c, "📷", Ui.BIKE_SOFT, "My bike photos", "") {
            startActivity(Intent(this, RegisterBikeActivity::class.java))
        }
        bikeSub = bSub; bikeCard.addView(bikeRow)
        root.addView(bikeCard, Ui.cardParams(c))

        // testing
        root.addView(Ui.section(c, "Demo and testing"))
        val test = Ui.card(c, 8)
        test.addView(Ui.row(c, "▶", Ui.WARN_SOFT, "Replay a recorded trip", "Run a real ride through the detector") { replayMenu() }.first)
        test.addView(Ui.divider(c))
        test.addView(Ui.row(c, "🚶", Ui.WARN_SOFT, "Demo: park, then walk away", "Notification flow with a hand-set pin") { demoPark() }.first)
        test.addView(Ui.divider(c))
        test.addView(Ui.row(c, "≡", Ui.WARN_SOFT, "Auto-detect log", "What the detector did") {
            val f = java.io.File(filesDir, "auto_log.txt")
            AlertDialog.Builder(this@MainActivity).setTitle("Auto-detect log")
                .setMessage(if (f.exists()) f.readLines().takeLast(60).joinToString("\n") else "(nothing yet)")
                .setPositiveButton("Close", null).show()
        }.first)
        test.addView(Ui.divider(c))
        test.addView(Ui.row(c, "✓", Ui.WARN_SOFT, "Feedback log", "Your notification answers (labels)") {
            AlertDialog.Builder(this@MainActivity).setTitle("Feedback log").setMessage(Feedback.read(this@MainActivity))
                .setPositiveButton("Close", null).show()
        }.first)
        root.addView(test, Ui.cardParams(c))

        // the bar spacing goes on the scrolling view itself (clipToPadding = false: content still scrolls behind the bars)
        val scroll = ScrollView(c).apply { setBackgroundColor(Ui.BG); isFillViewport = true; clipToPadding = false; addView(root) }
        setContentView(scroll)
        Ui.edgeToEdge(this, scroll)
    }

    /** Pin and photo counts in the list rows (checked every 2 s, not on every compass update). */
    private fun showCounts() {
        if (!::pinsSub.isInitialized) return
        val n = store.all().size
        pinsSub.text = if (n == 0) "None yet" else if (n == 1) "1 pin" else "$n pins"
        val photos = BikeStore(this).photos().size
        bikeSub.text = if (photos == 0) "Add 2–5 photos so the camera can spot it" else "$photos photos · tap to add more"
    }

    /** Coloured dot + GPS status ("GPS good · ±4 m · using 14 of 30 satellites"). */
    private fun showGps() {
        if (!::gpsChip.isInitialized) return
        val (level, text) = gps.signal()
        Ui.setChip(this, gpsChip, level.color, text)
    }

    private fun refresh() {
        val loc = gps.last
        showGps()
        val note = compassNote().trim()
        compassWarn.visibility = if (note.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        if (note.isNotEmpty()) Ui.setChip(this, compassWarn, Ui.WARN, note)

        val pin = store.selected()
        if (pin == null) {
            pinTitle.text = "No bike location yet"
            pinMeta.text = "Turn on auto-detect and ride, or tap \"I parked here\" at the bike."
            arrow.angle = null; distance.text = "—"; hint.text = ""; return
        }
        pinTitle.text = pin.name
        pinMeta.text = "Saved %s · ±%.0f m".format(fmtTime(pin.timeMs), pin.accM)
        if (loc == null) { arrow.angle = null; distance.text = "—"; hint.text = "Waiting for GPS…"; return }

        val (d, bearing) = Geo.distanceAndBearing(loc.latitude, loc.longitude, pin.lat, pin.lon)
        val radius = Geo.searchRadius(pin.accM, loc.accuracy)
        val rel = Geo.angleDiff(bearing, heading.degrees)
        arrow.angle = rel
        arrow.close = d <= radius
        distance.text = Geo.formatDistance(d)
        hint.text = when {
            d <= radius -> "Your bike is within ~%.0f m. Open the camera and look around.".format(radius)
            d <= 25f -> "Almost there. Open the camera to spot it."
            else -> "Hold the phone flat in front of you and follow the arrow."
        }
    }

    private fun compassNote(): String = when (heading.accuracy) {
        SensorManager.SENSOR_STATUS_UNRELIABLE, SensorManager.SENSOR_STATUS_ACCURACY_LOW ->
            "\nCompass needs calibration: move the phone in a figure 8"
        else -> ""
    }

    // ---------------- pins ----------------
    private fun parkHere() {
        if (gps.last == null) { toast("No GPS fix yet — go outside and wait"); return }
        val dlg = AlertDialog.Builder(this).setTitle("Saving bike position")
            .setMessage("Stand next to the bike and keep still for 10 seconds…").setCancelable(false).show()
        gps.average(10, done = { lat, lon, acc, n ->
            dlg.dismiss()
            val now = System.currentTimeMillis()
            val pin = Pin(now, "Parked " + fmtTime(now), lat, lon, acc, now, "park_here")
            store.add(pin)
            toast("Saved from $n GPS fixes (±%.0f m)".format(acc))
            refresh()
        }, fail = { dlg.dismiss(); toast("No GPS fix in 10 s — try again outside") })
    }

    // ---------------- automatic detection (the real thing) ----------------
    private val askNotifyAuto = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) toggleAuto() else toast("Notifications are off, so you wouldn't see the parking")
    }

    private fun toggleAuto() {
        if (AutoParkService.running) { AutoParkService.stop(this); ticker.postDelayed({ showAuto() }, 300); return }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Location permission is needed"); return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifyAuto.launch(Manifest.permission.POST_NOTIFICATIONS); return
        }
        AutoParkService.start(this)
        AlertDialog.Builder(this).setTitle("Auto-detect is on")
            .setMessage("Just ride. Pedalling is noticed after about 40 s, then GPS checks your speed. About 2 minutes after you park and walk away, the \"Bike parked\" notification appears.\n\nWhen you're not riding it costs very little: the motion sensor is read in batches by the sensor chip, and after 2 minutes of the phone lying still it sleeps until you move. Only rides use GPS.")
            .setPositiveButton("OK", null).show()
        ticker.postDelayed({ showAuto() }, 500)
    }

    private fun showAuto() {
        if (!::autoSwitch.isInitialized) return
        val on = AutoParkService.running
        updatingSwitch = true; autoSwitch.isChecked = on; updatingSwitch = false
        autoStatus.text = if (on) AutoParkService.status else "Off · turn on to save your bike automatically"
        autoStatus.setTextColor(if (on) Ui.PRIMARY else Ui.MUTED)
    }

    // ---------------- replay a recorded trip through the same pipeline ----------------
    private val pickZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runReplay("your trip") { contentResolver.openInputStream(uri)!! }
    }

    private val askNotifyPlain = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) replayMenu() else toast("Notifications are off, so the replay can't show the result")
    }

    private fun replayMenu() {
        AlertDialog.Builder(this).setTitle("Replay a recorded trip")
            .setItems(arrayOf("Built-in demo: 10 Dec ride, bike pushed to the rack", "Pick a trip zip from the collector…")) { _, k ->
                if (k == 0) runReplay("the demo trip") { assets.open("demo_trip.zip") }
                else pickZip.launch(arrayOf("application/zip", "application/octet-stream"))
            }.setNegativeButton("Cancel", null).show()
    }

    private fun runReplay(what: String, open: () -> java.io.InputStream) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifyPlain.launch(Manifest.permission.POST_NOTIFICATIONS); return
        }
        DemoParkingService.makeChannels(this)
        val dlg = AlertDialog.Builder(this).setTitle("Replaying $what")
            .setMessage("Running the recording through the detector…").setCancelable(false).show()
        Thread {
            val out = try { open().use { ReplayRunner.run(it) } }
                      catch (e: Exception) { ReplayRunner.Outcome(emptyList(), null, 0.0, e.message ?: "could not read the file") }
            runOnUiThread {
                dlg.dismiss()
                val r = out.result
                val msg = StringBuilder()
                if (out.error != null) msg.append(out.error)
                else {
                    msg.append(out.timeline.joinToString("\n"))
                    if (r == null) msg.append("\n\nNo parking found in this recording.")
                    else {
                        ParkNotifier.onParked(this, r, "replay", if (r.pushed) " · pushed to the rack" else "")
                        refresh()
                        msg.append("\n\nPin saved and selected. Pull down the notification shade to see \"Bike parked\".")
                    }
                }
                AlertDialog.Builder(this).setTitle("Replay result").setMessage(msg.toString())
                    .setPositiveButton("OK", null).show()
            }
        }.start()
    }

    // ---------------- demo of the automatic flow ----------------
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) demoPark() else toast("Notifications are off, so the demo can't show the result")
    }

    private fun demoPark() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS); return
        }
        if (gps.last == null) { toast("No GPS fix yet — go outside and wait"); return }
        val labels = arrayOf("30 seconds (quick test)", "1 minute", "2 minutes (like the real app)")
        val secs = intArrayOf(30, 60, 120)
        AlertDialog.Builder(this).setTitle("Demo: when should the notification come?")
            .setItems(labels) { _, k -> demoSavePin(secs[k]) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun demoSavePin(delayS: Int) {
        val dlg = AlertDialog.Builder(this).setTitle("Parking (demo)")
            .setMessage("Stand next to the bike and keep still for 10 seconds…").setCancelable(false).show()
        gps.average(10, done = { lat, lon, acc, _ ->
            dlg.dismiss()
            val now = System.currentTimeMillis()
            val pin = Pin(now, "Demo " + fmtTime(now), lat, lon, acc, now, "demo")
            store.add(pin)
            ContextCompat.startForegroundService(this, Intent(this, DemoParkingService::class.java)
                .putExtra(DemoParkingService.EXTRA_PIN, pin.id).putExtra(DemoParkingService.EXTRA_DELAY, delayS))
            AlertDialog.Builder(this).setTitle("Now walk away")
                .setMessage("Lock the phone, put it in your pocket and walk away. The notification arrives in about $delayS s, with the path you walked.")
                .setPositiveButton("OK", null).show()
            refresh()
        }, fail = { dlg.dismiss(); toast("No GPS fix in 10 s — try again outside") })
    }

    private fun typePin() {
        val input = EditText(this).apply {
            hint = "e.g. 36.0155, 129.3227"; inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this).setTitle("Bike coordinates")
            .setMessage("Paste latitude, longitude (for example copied from Google Maps).")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val ll = Geo.parseLatLon(input.text.toString())
                if (ll == null) toast("Could not read coordinates")
                else {
                    val now = System.currentTimeMillis()
                    store.add(Pin(now, "Typed %.5f, %.5f".format(ll.first, ll.second), ll.first, ll.second, 5f, now, "typed"))
                    refresh()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun pinList() {
        val pins = store.all()
        if (pins.isEmpty()) { toast("No saved pins yet"); return }
        val selected = store.selected()?.id
        val labels = pins.map { (if (it.id == selected) "● " else "") + it.name }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Saved pins")
            .setItems(labels) { _, i -> pinActions(pins[i]) }
            .setNegativeButton("Close", null).show()
    }

    private fun pinActions(p: Pin) {
        AlertDialog.Builder(this).setTitle(p.name)
            .setMessage("%.6f, %.6f\n±%.0f m · %s · %s".format(p.lat, p.lon, p.accM, fmtTime(p.timeMs), p.source))
            .setPositiveButton("Navigate here") { _, _ -> store.select(p.id); refresh() }
            .setNeutralButton("Google Maps") { _, _ -> googleMaps(p) }
            .setNegativeButton("More…") { _, _ ->
                AlertDialog.Builder(this).setTitle(p.name)
                    .setItems(arrayOf("Rename", "Delete")) { _, k ->
                        if (k == 0) {
                            val input = EditText(this).apply { setText(p.name) }
                            AlertDialog.Builder(this).setTitle("Rename").setView(input)
                                .setPositiveButton("OK") { _, _ -> store.rename(p.id, input.text.toString()); refresh() }
                                .setNegativeButton("Cancel", null).show()
                        } else { store.delete(p.id); refresh() }
                    }.setNegativeButton("Cancel", null).show()
            }
            .show()
    }

    // ---------------- export to Google Maps ----------------
    private fun googleMaps(p: Pin) {
        val ll = String.format(java.util.Locale.US, "%.6f,%.6f", p.lat, p.lon)
        val show = "https://www.google.com/maps/search/?api=1&query=$ll"
        val walk = "https://www.google.com/maps/dir/?api=1&destination=$ll&travelmode=walking"
        AlertDialog.Builder(this).setTitle("Google Maps: ${p.name}")
            .setItems(arrayOf("Walking directions to the bike", "Show the pin on the map",
                "Share the location (link)", "Copy coordinates ($ll)")) { _, k ->
                Feedback.log(this, p, "google_maps", arrayOf("directions", "show", "share", "copy")[k])
                when (k) {
                    0, 1 -> try {
                        // opens the Google Maps app if installed, otherwise the browser
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(if (k == 0) walk else show)))
                    } catch (e: Exception) { toast("No app can open maps on this phone") }
                    2 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Where my bike is")
                        putExtra(Intent.EXTRA_TEXT, "My bike (${p.name}, ±%.0f m): $show".format(p.accM))
                    }, "Share bike location"))
                    3 -> {
                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("bike", ll))
                        toast("Copied $ll")
                    }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    // ---------------- helpers ----------------
    private fun fmtTime(ms: Long) = SimpleDateFormat("d MMM HH:mm", Locale.US).format(Date(ms))
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun small(t: String) = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(4), 0, dp(4)) }
    private fun button(t: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 17f; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(color)
        minimumHeight = dp(60); setOnClickListener { onClick() }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
