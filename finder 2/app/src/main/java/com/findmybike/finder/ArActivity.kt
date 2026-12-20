package com.findmybike.finder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan

/**
 * Camera view for the last metres: a marker toward the saved pin, plus boxes around bicycles.
 * Hold the phone upright, like taking a photo.
 */
class ArActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var info: TextView
    private lateinit var gps: Gps
    private lateinit var heading: Heading
    private var detector: BikeDetector? = null
    private lateinit var analysisExecutor: ExecutorService
    private var pin: Pin? = null
    private var matcher: BikeMatcher? = null
    @Volatile private var myBike: List<FloatArray> = emptyList()
    @Volatile private var mySaddle: List<FloatArray> = emptyList()
    private var bikeStore: BikeStore? = null
    @Volatile private var sessionBest = 0f        // best look-alike seen since the camera opened
    private var lastScored: List<Bike> = emptyList()
    private var lastMatchMs = 0L
    private var modeSwitch: TextView? = null
    private var textCue: TextCue? = null
    @Volatile private var words: List<String> = emptyList()   // "text on your bike"

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else { toast("Camera permission is needed for this view"); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pin = PinStore(this).selected()
        if (pin == null) { toast("No pin selected"); finish(); return }

        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        overlay = OverlayView(this).apply { hfovDeg = backCameraHfovPortrait(this@ArActivity) }
        val dp = { v: Int -> Ui.dp(this, v) }
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setLineSpacing(0f, 1.15f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = Ui.rounded(this@ArActivity, Color.argb(160, 0, 0, 0), 18f)
        }
        val close = TextView(this).apply {
            text = "✕  Close camera"; textSize = 15f; setTextColor(Ui.INK); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            background = Ui.pressable(this@ArActivity, Color.WHITE, 24f); isClickable = true
            setPadding(dp(22), dp(12), dp(22), dp(12))
            setOnClickListener { finish() }
        }
        // "Your bike only" / "All bikes" switch (remembered between visits)
        val prefs = getSharedPreferences("ar", MODE_PRIVATE)
        overlay.showAll = prefs.getBoolean("show_all", true)
        val modeBtn = TextView(this).apply {
            textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(dp(18), dp(10), dp(18), dp(10)); isClickable = true
        }
        fun showMode() {
            modeBtn.text = if (overlay.showAll) "◉ All bikes   ○ Best match" else "○ All bikes   ◉ Best match"
            modeBtn.background = Ui.pressable(this, if (overlay.showAll) Color.argb(170, 0, 0, 0) else Ui.BIKE, 24f)
        }
        showMode()
        modeBtn.setOnClickListener {
            overlay.showAll = !overlay.showAll
            prefs.edit().putBoolean("show_all", overlay.showAll).apply()
            showMode(); overlay.invalidate()
        }
        val modeLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(84) }
        val infoLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            .apply { setMargins(dp(12), dp(12), dp(12), 0) }
        val closeLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(24) }
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(this@ArActivity.overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(info, infoLp)
            addView(close, closeLp)
            addView(modeBtn, modeLp)
        }
        setContentView(frame)
        modeSwitch = modeBtn
        // keep the panel and the button clear of the status and navigation bars
        window.statusBarColor = Color.TRANSPARENT; window.navigationBarColor = Color.TRANSPARENT
        androidx.core.view.WindowCompat.getInsetsController(window, frame).isAppearanceLightStatusBars = false
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            infoLp.topMargin = bars.top + dp(10); info.layoutParams = infoLp
            closeLp.bottomMargin = bars.bottom + dp(20); close.layoutParams = closeLp
            modeLp.bottomMargin = bars.bottom + dp(78); modeBtn.layoutParams = modeLp
            insets
        }

        analysisExecutor = Executors.newSingleThreadExecutor()
        gps = Gps(this) { loc -> heading.updateDeclination(loc); update() }
        heading = Heading(this, cameraMode = true) { update() }
        gps.start()
        detector = BikeDetector(this,
            onResult = { bikes, w, h, frame ->
                val scored = scoreBikes(bikes, frame)
                runOnUiThread { overlay.bikes = scored; overlay.frameW = w; overlay.frameH = h; overlay.invalidate() } },
            onError = { msg -> runOnUiThread { overlay.message = msg; overlay.invalidate() } })

        // registered bike photos -> compare every bike the camera sees with them
        val bikeStore = BikeStore(this)
        myBike = bikeStore.embeddings()
        mySaddle = bikeStore.saddleEmbeddings()
        words = bikeStore.words
        if (words.isNotEmpty()) textCue = TextCue()
        this.bikeStore = bikeStore
        overlay.onBikeTapped = { b -> confirmMine(b) }
        overlay.bikeName = bikeStore.name
        if (myBike.isNotEmpty() || mySaddle.isNotEmpty()) {
            matcher = BikeMatcher(this).also { if (!it.ready) { overlay.message = it.error } }
        }
        // without registered photos there is no "best match": show all bikes, hide the switch
        val canMatch = ((myBike.isNotEmpty() || mySaddle.isNotEmpty()) && matcher?.ready == true) || bikeStore.hasColours || words.isNotEmpty()
        if (!canMatch) { overlay.showAll = true; modeSwitch?.visibility = android.view.View.GONE }

        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() { super.onResume(); if (::heading.isInitialized) heading.start() }
    override fun onPause() { if (::heading.isInitialized) heading.stop(); super.onPause() }
    override fun onDestroy() {
        if (::gps.isInitialized) gps.stop()
        if (::analysisExecutor.isInitialized) analysisExecutor.shutdown()
        detector?.close()
        matcher?.close()
        textCue?.close()
        super.onDestroy()
    }

    /**
     * Adds a look-alike score (0..1) to each detected bike. Fingerprints are computed at most twice a
     * second for the 4 most confident boxes; in between, scores are carried over to the box that
     * overlaps most with last time's.
     */
    private fun scoreBikes(bikes: List<Bike>, frame: Bitmap?): List<Bike> {
        val m = matcher
        val usePhotos = m != null && m.ready && myBike.isNotEmpty()
        val useSaddle = m != null && m.ready && mySaddle.isNotEmpty()
        val store = bikeStore
        val main = store?.mainColour; val second = store?.secondColour; val seat = store?.seatColour
        val useColours = main != null || second != null || seat != null
        val useText = words.isNotEmpty() && textCue != null
        if ((!usePhotos && !useColours && !useSaddle && !useText) || bikes.isEmpty()) return bikes
        // text read in the last 2.5 s -> the bike whose outline it lies on
        val textOwner = HashMap<Bike, String>()
        if (useText) for (h in textCue!!.recent()) bikes.ownerOf(h.box.centerX(), h.box.centerY())?.let { textOwner[it] = h.word }
        val now = android.os.SystemClock.uptimeMillis()
        val out = if (frame != null && now - lastMatchMs >= 500) {
            lastMatchMs = now
            val top = (bikes.sortedByDescending { it.score }.take(4) + textOwner.keys).toSet()
            bikes.map { b ->
                if (b !in top) b
                else {
                    val crop = BikeMatcher.crop(frame, b.box)
                    val alone = BikeMatcher.maskedCrop(frame, b)          // outline only, neighbours greyed out
                    val emb = if (usePhotos && alone != null) m!!.embed(alone) else null
                    // shape: image fingerprint vs registered photos (neutral 0.2 if there are no photos)
                    val shape = if (emb != null) myBike.maxOf { r -> BikeMatcher.cosine(emb, r) } else if (usePhotos) null else 0.2f
                    if (shape == null) b
                    else {
                        // colour answers: bonus for the right main / second / saddle colour
                        val (bonus, note) = if (useColours) ColourCue.bonus(ColourCue.shares(frame, b.box), main, second, seat) else (0f to "")
                        // saddle close-up: only when the bike fills >= 40 % of the frame width (else the saddle is too small)
                        var sBonus = 0f; var sNote = ""
                        if (useSaddle && crop != null && b.box.width() >= 0.4f * frame.width) {
                            val top = Bitmap.createBitmap(crop, 0, 0, crop.width, (crop.height * 0.38f).toInt().coerceAtLeast(1))
                            m!!.embed(top)?.let { e ->
                                val sim = mySaddle.maxOf { r -> BikeMatcher.cosine(e, r) }
                                sBonus = ((sim - 0.35f) / 0.3f).coerceIn(0f, 1f) * 0.10f
                                if (sBonus >= 0.04f) sNote = "saddle shape ✓"
                            }
                        }
                        // text on the bike (e.g. the brand) read inside this bike's outline: a strong clue
                        val word = textOwner[b]
                        val tBonus = if (word != null) 0.20f else 0f
                        val tNote = word?.let { "\u201C${it.uppercase()}\u201D \u2713" } ?: ""
                        val notes = listOf(tNote, note, sNote).filter { it.isNotEmpty() }.joinToString(" · ")
                        var score = (shape + bonus + sBonus + tBonus).coerceIn(0f, 1f)
                        // smooth over time (same bike = overlapping box last time): one odd frame can't flip the pick
                        val prev = lastScored.filter { it.match != null }.maxByOrNull { iou(it.box, b.box) }
                        if (prev != null && iou(prev.box, b.box) > 0.3f) score = 0.5f * score + 0.5f * prev.match!!
                        b.copy(match = score, crop = crop, emb = emb, cue = notes.ifEmpty { null }, sure = word != null)
                    }
                }
            }
        } else bikes.map { b ->
            val prev = lastScored.filter { it.match != null }.maxByOrNull { iou(it.box, b.box) }
            if (prev != null && iou(prev.box, b.box) > 0.3f) b.copy(match = prev.match, crop = prev.crop, emb = prev.emb, cue = prev.cue, sure = prev.sure) else b
        }
        lastScored = out
        out.mapNotNull { it.match }.maxOrNull()?.let { if (it > sessionBest) sessionBest = it }
        overlay.sessionBest = sessionBest
        return out
    }

    /** Tap on a box: "this one is mine" -> its picture becomes another My bike photo. */
    private fun confirmMine(b: Bike) {
        val crop = b.crop; val emb = b.emb; val store = bikeStore
        if (crop == null || emb == null || store == null) {
            toast(if (myBike.isEmpty()) "Add photos in My bike first; then a tap can add this view" else "Hold still a moment so the box gets a look-alike score, then tap again"); return
        }
        android.app.AlertDialog.Builder(this).setTitle("Is this your bike?")
            .setMessage("Its picture is added to My bike, so it's recognised better next time.")
            .setPositiveButton("Yes, mine") { _, _ ->
                store.add(crop, emb); myBike = store.embeddings(); sessionBest = 0f
                toast("Added. Look-alike scores now use ${myBike.size} photos.")
            }.setNegativeButton("No", null).show()
    }

    private fun iou(a: android.graphics.RectF, b: android.graphics.RectF): Float {
        val l = maxOf(a.left, b.left); val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right); val btm = minOf(a.bottom, b.bottom)
        val inter = maxOf(0f, r - l) * maxOf(0f, btm - t)
        val uni = a.width() * a.height() + b.width() * b.height() - inter
        return if (uni <= 0f) 0f else inter / uni
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            // Same 4:3 frame for preview and analysis, so boxes line up with what you see.
            val res = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
            val preview = Preview.Builder().setResolutionSelector(res).build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            // analysis frames ~1280x960 (more pixels for reading text); same 4:3 shape as the preview
            val analysisRes = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(android.util.Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRes)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy ->
                val rotation = proxy.imageInfo.rotationDegrees
                val bmp = proxy.toBitmap()
                proxy.close()
                val upright = if (rotation == 0) bmp else
                    Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
                detector?.detect(upright)
                textCue?.maybeRead(upright, words)
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                toast("Camera could not start: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun update() {
        val p = pin ?: return
        val loc = gps.last
        if (loc == null) {
            info.setTextColor(gps.signal().first.color)
            info.text = "● " + gps.signal().second + "\n(hold the phone upright)"
            overlay.relDeg = null; overlay.invalidate(); return
        }
        val (d, bearing) = Geo.distanceAndBearing(loc.latitude, loc.longitude, p.lat, p.lon)
        val radius = Geo.searchRadius(p.accM, loc.accuracy)
        overlay.relDeg = Geo.angleDiff(bearing, heading.degrees)
        overlay.distanceM = d
        overlay.inSearchArea = d <= radius
        overlay.radiusM = radius
        // Bikes count as "likely" if they're within the angle the search circle covers from here.
        overlay.searchAngleDeg = if (d <= radius) 90f
            else Math.toDegrees(atan((radius / d).toDouble())).toFloat().coerceIn(8f, 45f)
        val (level, gpsText) = gps.signal()
        info.setTextColor(if (level == GpsLevel.GOOD || level == GpsLevel.OK) android.graphics.Color.WHITE else level.color)
        info.text = "● $gpsText\n${p.name} · search area ~%.0f m".format(radius) +
            if (d <= radius) "\nYou're in the search area: look around for your bike." else ""
        overlay.invalidate()
    }

    /** Horizontal field of view of the back camera with the phone upright (portrait). */
    private fun backCameraHfovPortrait(ctx: Context): Float = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val ch = cm.getCameraCharacteristics(id)
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!!.first()
        val orientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        // Sensors are mounted sideways: in portrait, the screen's width matches the sensor's short side.
        val across = if (orientation % 180 == 90) size.height else size.width
        Math.toDegrees(2 * atan((across / (2 * f)).toDouble())).toFloat().let { if (it in 30f..100f) it else 55f }
    } catch (e: Exception) { 55f }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
