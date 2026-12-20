package com.findmybike.finder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapExtractor
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector

/**
 * One detected bicycle, in pixels of the (upright) camera frame. With the outline model it also has
 * a mask: [grid] (gw x gh cells over [box], true = bike) and alpha bitmaps of its [edge] and [fill].
 */
data class Bike(val box: RectF, val score: Float, val match: Float? = null,
                val crop: Bitmap? = null, val emb: FloatArray? = null, val cue: String? = null,   // kept so a tap can add it to My bike
                val grid: BooleanArray? = null, val gw: Int = 0, val gh: Int = 0,
                val edge: Bitmap? = null, val fill: Bitmap? = null,
                val sure: Boolean = false)          // true: your text (e.g. "CELLO") was read on this bike

/** Is frame point (x, y) on this bike? Uses the outline if there is one (1 cell of slack), else the box. */
fun Bike.covers(x: Float, y: Float): Boolean {
    if (!box.contains(x, y)) return false
    val g = grid ?: return true
    val u = ((x - box.left) / box.width() * gw).toInt().coerceIn(0, gw - 1)
    val v = ((y - box.top) / box.height() * gh).toInt().coerceIn(0, gh - 1)
    for (dv in -1..1) for (du in -1..1) {
        val uu = u + du; val vv = v + dv
        if (uu in 0 until gw && vv in 0 until gh && g[vv * gw + uu]) return true
    }
    return false
}

/** The bike a frame point belongs to: on its outline first, else inside its box; smallest box wins. */
fun List<Bike>.ownerOf(x: Float, y: Float): Bike? =
    filter { it.covers(x, y) }.minByOrNull { it.box.width() * it.box.height() }
        ?: filter { it.box.contains(x, y) }.minByOrNull { it.box.width() * it.box.height() }

/**
 * Finds bicycles in camera frames. Preferred: YOLOv8n-seg outlines ([YoloSeg], keeps touching bikes
 * apart). Fallback if that model is missing: MediaPipe's EfficientDet-Lite0 boxes.
 * Runs on the phone, no internet. Results arrive through [onResult].
 */
class BikeDetector(
    context: Context,
    private val onResult: (bikes: List<Bike>, frameW: Int, frameH: Int, frame: Bitmap?) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object { const val MODEL = "efficientdet_lite0_int8.tflite" }

    private var detector: ObjectDetector? = null
    private var yolo: YoloSeg? = null
    private var lastTs = 0L
    val ready get() = detector != null || yolo != null
    val tracing get() = yolo != null

    init {
        yolo = YoloSeg(context).takeIf { it.ready }
        if (yolo == null) try {
            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setScoreThreshold(0.30f)
                .setMaxResults(15)
                .setCategoryAllowlist(listOf("bicycle"))
                .setResultListener { result, image ->
                    val bikes = result.detections().map { d ->
                        Bike(RectF(d.boundingBox()), d.categories().firstOrNull()?.score() ?: 0f)
                    }
                    val frame = if (bikes.isEmpty()) null else try { BitmapExtractor.extract(image) } catch (e: Exception) { null }
                    onResult(bikes, image.width, image.height, frame)
                }
                .setErrorListener { e -> onError(e.message ?: "detector error") }
                .build()
            detector = ObjectDetector.createFromOptions(context, options)
        } catch (e: Exception) {
            onError("Bike detection off: model '$MODEL' not found in app/src/main/assets (${e.message})")
        }
    }

    /** Frame must already be rotated upright. Drops the call if the detector isn't ready. */
    fun detect(upright: Bitmap) {
        yolo?.let { y ->                          // synchronous, on the caller's (analysis) thread
            val bikes = try { y.detect(upright) } catch (e: Exception) { onError("Outline model error: ${e.message}"); emptyList() }
            onResult(bikes, upright.width, upright.height, if (bikes.isEmpty()) null else upright)
            return
        }
        val d = detector ?: return
        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1        // LIVE_STREAM needs strictly increasing timestamps
        lastTs = ts
        d.detectAsync(BitmapImageBuilder(upright).build(), ts)
    }

    fun close() { detector?.close(); detector = null; yolo?.close(); yolo = null }
}
