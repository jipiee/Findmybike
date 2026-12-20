package com.findmybike.finder

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * "My bike": take 2–5 photos of your bike. Each photo is cropped to the bike (bicycle detector)
 * and turned into a fingerprint (image embedder). The AR view compares bikes it sees with these.
 */
class RegisterBikeActivity : ComponentActivity() {
    companion object { const val MAX_PHOTOS = 12 }

    private lateinit var store: BikeStore
    private lateinit var matcher: BikeMatcher
    private lateinit var work: ExecutorService
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var thumbs: LinearLayout
    private lateinit var shoot: TextView
    private var capture: ImageCapture? = null
    private var saddleMode = false
    private lateinit var wordsBox: EditText
    private var yolo: YoloSeg? = null; private var yoloTried = false        // outline model, loaded on first use (work thread)
    private var textCue: TextCue? = null
    private val galleryQueue = ArrayDeque<android.net.Uri>()
    private val foundWords = LinkedHashSet<String>()                          // text read on photos of your bike, to suggest

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        if (uris.isNotEmpty()) { galleryQueue.addAll(uris); nextGalleryPhoto() }
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else { toast("Camera permission is needed to photograph the bike"); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = BikeStore(this)
        matcher = BikeMatcher(this)
        work = Executors.newSingleThreadExecutor()
        buildUi()
        if (!matcher.ready) status.text = matcher.error + "\nSee README: download the embedder model."
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onDestroy() {
        work.execute { yolo?.close(); textCue?.close() }
        work.shutdown(); matcher.close(); super.onDestroy()
    }

    private fun yolo(): YoloSeg? { if (!yoloTried) { yoloTried = true; yolo = YoloSeg(this).takeIf { it.ready } }; return yolo }
    private fun textCue(): TextCue = textCue ?: TextCue().also { textCue = it }

    private fun buildUi() {
        val c = this
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG)
            setPadding(dp(18), 0, dp(18), 0)
        }
        val form = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        root.addView(android.widget.ScrollView(c).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; addView(form) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        form.addView(Ui.title(c, "My bike"))
        form.addView(Ui.text(c, "Type the text on your bike (brand), answer the colour questions and add 2–12 photos of the whole bike: take them here or pick photos of your rack from the gallery and tap your bike.",
            14f, Ui.MUTED).apply { setPadding(0, dp(4), 0, dp(12)) })

        val nameBox = EditText(c).apply {
            setText(store.name); hint = "Name, e.g. Jip's bike"; setSingleLine(); textSize = 16f
            setTextColor(Ui.INK); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(c, Ui.SURFACE, 14f, Ui.LINE); setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        form.addView(nameBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // text printed on the bike (brand, sticker): the camera reads it and boosts the bike it is on
        wordsBox = EditText(c).apply {
            setText(store.wordsText); hint = "Text on your bike, e.g. Cello (brand, sticker)"; setSingleLine(); textSize = 16f
            setTextColor(Ui.INK); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(c, Ui.SURFACE, 14f, Ui.LINE); setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        wordsBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) { store.wordsText = e?.toString() ?: "" }
        })
        form.addView(wordsBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        // three quick questions: they help the camera tell similar bikes apart
        val q = Ui.card(c, 14)
        q.addView(colourQuestion("Main colour of the frame", store.mainColour) { store.mainColour = it })
        q.addView(colourQuestion("Second colour (stripes, accents) · optional", store.secondColour) { store.secondColour = it })
        q.addView(colourQuestion("Saddle (seat) colour", store.seatColour) { store.seatColour = it })
        form.addView(q, Ui.cardParams(c, 10))

        // camera in a rounded frame
        val camFrame = android.widget.FrameLayout(c).apply {
            background = Ui.rounded(c, Color.BLACK, 22f); clipToOutline = true
        }
        preview = PreviewView(c).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
        camFrame.addView(preview)
        // fixed-height camera (the page scrolls if the phone is short)
        val dm = resources.displayMetrics
        val camH = minOf((dm.widthPixels - dp(36)) * 4 / 3, (dm.heightPixels * 0.42f).toInt()).coerceAtLeast(dp(200))
        form.addView(camFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, camH).apply { topMargin = dp(12) })

        status = Ui.text(c, "", 14f, Ui.MUTED).apply { setPadding(dp(2), dp(10), 0, dp(8)) }
        form.addView(status)
        thumbs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        form.addView(HorizontalScrollView(c).apply { addView(thumbs); isHorizontalScrollBarEnabled = false },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76)))

        // what the next photo is of: the whole bike, or a close-up of the saddle
        val modeBtn = Ui.tonal(c, "") { }
        fun showMode() {
            modeBtn.text = if (saddleMode) "Photographing: saddle close-up  ⇄" else "Photographing: whole bike  ⇄"
            modeBtn.setTextColor(if (saddleMode) Ui.BIKE else Ui.PRIMARY)
            modeBtn.background = Ui.pressable(c, if (saddleMode) Ui.BIKE_SOFT else Ui.PRIMARY_SOFT, 16f)
        }
        modeBtn.setOnClickListener { saddleMode = !saddleMode; showMode(); showThumbs() }
        showMode()
        val modeRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        modeRow.addView(modeBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply { rightMargin = dp(8) })
        modeRow.addView(Ui.tonal(c, "From gallery") {
            if (!matcher.ready) { toast(matcher.error); return@tonal }
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(modeRow)

        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
        val shootBtn = Ui.primary(c, "Take photo", Ui.BIKE) { takePhoto() }
        shoot = shootBtn
        row.addView(shootBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply { rightMargin = dp(8) })
        row.addView(Ui.tonal(c, "Clear", Ui.MUTED, Color.rgb(234, 232, 224)) {
            AlertDialog.Builder(this).setTitle("Delete all bike photos?")
                .setPositiveButton("Delete") { _, _ -> store.clear(); showThumbs() }
                .setNegativeButton("Cancel", null).show()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row.addView(Ui.tonal(c, "Done") {
            store.name = nameBox.text.toString().ifBlank { "My bike" }; store.wordsText = wordsBox.text.toString(); finish()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)
        setContentView(root)
        Ui.edgeToEdge(this, root)
        showThumbs()
    }

    /** One question: a label and a row of colour swatches. Tapping the chosen one again clears it. */
    private fun colourQuestion(label: String, initial: Int?, onPick: (Int?) -> Unit): android.view.View {
        val c = this
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(2), 0, dp(6)) }
        val title = Ui.text(c, "", 13f, Ui.MUTED, true)
        box.addView(title)
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, 0) }
        var chosen = initial
        val dots = ArrayList<android.view.View>()
        fun paint() {
            title.text = label + (chosen?.let { ": " + ColourCue.NAMES[it] } ?: "")
            dots.forEachIndexed { i, v ->
                v.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(ColourCue.SWATCH[i])
                    if (i == chosen) setStroke(dp(3), Ui.PRIMARY) else setStroke(dp(1), Ui.LINE)
                }
                v.scaleX = if (i == chosen) 1.12f else 1f; v.scaleY = v.scaleX
            }
        }
        ColourCue.NAMES.indices.forEach { i ->
            val dot = android.view.View(c).apply {
                contentDescription = ColourCue.NAMES[i]; isClickable = true
                setOnClickListener { chosen = if (chosen == i) null else i; onPick(chosen); paint() }
            }
            dots.add(dot)
            row.addView(dot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) })
        }
        box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        paint()
        return box
    }

    private fun showThumbs() {
        thumbs.removeAllViews()
        (if (saddleMode) store.saddlePhotos() else store.photos()).forEach { f ->
            thumbs.addView(ImageView(this).apply {
                setImageBitmap(store.thumbnail(f)); scaleType = ImageView.ScaleType.CENTER_CROP
                background = Ui.rounded(this@RegisterBikeActivity, Ui.LINE, 14f); clipToOutline = true
            }, LinearLayout.LayoutParams(dp(72), dp(72)).apply { rightMargin = dp(8) })
        }
        val n = store.embeddings().size
        val ns = store.saddleEmbeddings().size
        if (matcher.ready) status.text = if (saddleMode) when (ns) {
            0 -> "No saddle photos yet. Take 2–4 close-ups of the saddle from the side and from behind, about 50 cm away."
            else -> "$ns saddle photo${if (ns == 1) "" else "s"}. Used as a close-up check when you are near a bike."
        } else when (n) {
            0 -> "No photos yet."
            1 -> "1 photo. Take at least one more from another side."
            else -> "$n photos saved · $ns saddle close-up${if (ns == 1) "" else "s"}."
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val res = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
            val pv = Preview.Builder().setResolutionSelector(res).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val cap = ImageCapture.Builder().setResolutionSelector(res)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, cap)
                capture = cap
            } catch (e: Exception) { toast("Camera could not start: ${e.message}") }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val cap = capture ?: return
        if (!matcher.ready) { toast(matcher.error); return }
        if (!saddleMode && store.embeddings().size >= MAX_PHOTOS) { toast("$MAX_PHOTOS photos is enough. Clear to start again."); return }
        if (saddleMode && store.saddleEmbeddings().size >= 4) { toast("4 saddle photos is enough. Clear to start again."); return }
        val saddle = saddleMode
        shoot.isEnabled = false; status.text = if (saddle) "Saving the saddle…" else "Looking for the bike in the photo…"
        cap.takePicture(work, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val raw = image.toBitmap(); image.close()
                var bmp = if (rot == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
                if (bmp.width > 1024) bmp = Bitmap.createScaledBitmap(bmp, 1024, bmp.height * 1024 / bmp.width, true)
                if (saddle) {
                    // close-up: keep the middle 70 % of the picture, where the saddle should be
                    val w = (bmp.width * 0.7f).toInt(); val h = (bmp.height * 0.7f).toInt()
                    val crop = Bitmap.createBitmap(bmp, (bmp.width - w) / 2, (bmp.height - h) / 2, w, h)
                    val emb = matcher.embed(crop)
                    if (emb != null) store.addSaddle(crop, emb)
                    runOnUiThread { shoot.isEnabled = true; if (emb == null) toast("Could not read the photo, try again"); showThumbs() }
                    return
                }
                // largest bike: with its outline if the outline model is there (fingerprint of the bike alone)
                val yb = yolo()?.detect(bmp)?.maxByOrNull { it.box.width() * it.box.height() }
                val box = yb?.box ?: matcher.findBike(this@RegisterBikeActivity, bmp)
                val crop = box?.let { BikeMatcher.crop(bmp, it) }
                val alone = if (yb != null) BikeMatcher.maskedCrop(bmp, yb) else crop
                val emb = alone?.let { matcher.embed(it) }
                if (alone != null && emb != null) { store.add(alone, emb); crop?.let { collectWords(it) } }
                runOnUiThread {
                    shoot.isEnabled = true
                    if (box == null) toast("No bike found in that photo. Step back so the whole bike is in view.")
                    else if (emb == null) toast("Could not read the photo, try again")
                    showThumbs(); suggestWords()
                }
            }
            override fun onError(e: ImageCaptureException) {
                runOnUiThread { shoot.isEnabled = true; toast("Photo failed: ${e.message}") }
            }
        })
    }

    // ---- photos from the gallery: pick photos (e.g. of your rack), tap your bike in each ----

    private fun nextGalleryPhoto() {
        val uri = galleryQueue.removeFirstOrNull() ?: run { suggestWords(); return }
        if (store.embeddings().size >= MAX_PHOTOS) { galleryQueue.clear(); toast("$MAX_PHOTOS photos is enough. Clear to start again."); return }
        status.text = "Finding the bikes in the photo…"
        work.execute {
            val photo = try {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, uri)) { dec, info, _ ->
                    dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val sz = info.size; val k = 1280f / maxOf(sz.width, sz.height)
                    if (k < 1f) dec.setTargetSize((sz.width * k).toInt(), (sz.height * k).toInt())
                }
            } catch (e: Exception) { null }
            val bikes = if (photo == null) emptyList() else
                yolo()?.detect(photo) ?: matcher.findBikes(this, photo).map { Bike(it, 1f) }
            runOnUiThread {
                showThumbs()
                when {
                    photo == null -> { toast("Could not open that photo"); nextGalleryPhoto() }
                    bikes.isEmpty() -> { toast("No bike found in that photo"); nextGalleryPhoto() }
                    else -> chooseBike(photo, bikes)
                }
            }
        }
    }

    /** Shows the photo with every bike outlined and numbered; a tap on your bike saves it. */
    private fun chooseBike(photo: Bitmap, bikes: List<Bike>) {
        val shown = photo.copy(Bitmap.Config.ARGB_8888, true)
        val cv = android.graphics.Canvas(shown)
        val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
            color = Color.WHITE; style = android.graphics.Paint.Style.STROKE; strokeWidth = shown.width / 220f
        }
        val badge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BIKE }
        val num = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = shown.width / 22f; textAlign = android.graphics.Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
        }
        bikes.forEachIndexed { i, b ->
            val e = b.edge
            if (e != null) cv.drawBitmap(e, null, b.box, line) else cv.drawRect(b.box, line)
            val r = num.textSize * 0.75f; val x = b.box.left + r; val y = b.box.top + r
            cv.drawCircle(x, y, r, badge); cv.drawText("${i + 1}", x, y + num.textSize * 0.35f, num)
        }
        val iv = ImageView(this).apply { setImageBitmap(shown); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        var picked = false
        val dlg = AlertDialog.Builder(this).setTitle("Tap your bike")
            .setMessage("Every bike found is outlined. Tap the one that is yours.")
            .setView(iv)
            .setNegativeButton("Skip photo", null)
            .setOnDismissListener { if (!picked) nextGalleryPhoto() }
            .create()
        iv.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_UP) {
                val inv = Matrix(); iv.imageMatrix.invert(inv)
                val p = floatArrayOf(ev.x - iv.paddingLeft, ev.y - iv.paddingTop); inv.mapPoints(p)
                val b = bikes.ownerOf(p[0], p[1])
                if (b == null) toast("Tap inside one of the outlined bikes")
                else {
                    picked = true; dlg.dismiss(); v.performClick()
                    saveFromPhoto(photo, b)
                }
            }
            true
        }
        dlg.show()
    }

    private fun saveFromPhoto(photo: Bitmap, b: Bike) {
        status.text = "Saving…"
        work.execute {
            val crop = BikeMatcher.crop(photo, b.box)
            val alone = BikeMatcher.maskedCrop(photo, b)          // neighbours greyed out (same as the camera view)
            val emb = alone?.let { matcher.embed(it) }
            if (alone != null && emb != null) { store.add(alone, emb); crop?.let { collectWords(it) } }
            runOnUiThread {
                if (emb == null) toast("Could not read that bike, try another photo")
                showThumbs(); nextGalleryPhoto()
            }
        }
    }

    /** Reads text on a picture of your bike (work thread); new words are offered afterwards. */
    private fun collectWords(crop: Bitmap) {
        val have = store.words.map { TextCue.norm(it) }.toSet()
        textCue().readWords(crop).filter { TextCue.norm(it) !in have }.forEach { foundWords.add(it) }
    }

    /** "Text seen on your bike: …" -> tick the ones that are really on your bike. */
    private fun suggestWords() {
        if (foundWords.isEmpty()) return
        val list = foundWords.toList(); foundWords.clear()
        val ticked = BooleanArray(list.size)
        AlertDialog.Builder(this).setTitle("Text seen on your bike")
            .setMultiChoiceItems(list.toTypedArray(), ticked) { _, i, on -> ticked[i] = on }
            .setPositiveButton("Add ticked") { _, _ ->
                val add = list.filterIndexed { i, _ -> ticked[i] }
                if (add.isNotEmpty()) {
                    val cur = wordsBox.text.toString().trim()
                    wordsBox.setText((listOf(cur).filter { it.isNotEmpty() } + add).joinToString(", "))
                }
            }
            .setNegativeButton("None of these", null).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun coloured(t: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 16f; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(color); setOnClickListener { onClick() }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
