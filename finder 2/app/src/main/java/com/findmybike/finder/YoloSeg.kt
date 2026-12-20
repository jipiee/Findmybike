package com.findmybike.finder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bicycle outlines with YOLOv8n-seg (COCO, class 1 = bicycle), run with LiteRT on the phone.
 * Unlike a box, every bike gets its own mask, so bikes that touch in a rack stay separate.
 *
 * Model: input [1,3,480,480] RGB 0..1 (letterboxed, grey 114 padding);
 * outputs [1,116,N] (cx,cy,w,h normalised, 80 class scores, 32 mask coefficients) and
 * [1,32,120,120] mask prototypes. Mask = coefficients · prototypes > 0, cropped to the box.
 */
class YoloSeg(context: Context) {
    companion object {
        const val MODEL = "yolov8n_seg.tflite"
        private const val S = 480            // model input size
        private const val P = 120            // prototype size (S / 4)
        private const val BICYCLE = 1
        private const val CONF = 0.45f        // 0.30 let patches of pavement through as "bicycles"
        private const val NMS_IOU = 0.5f
        private const val MAX_BIKES = 15
        private const val GRID = 160         // longest side of each bike's mask grid
    }

    private var interp: Interpreter? = null
    var error = ""; private set
    val ready get() = interp != null

    private val input = ByteBuffer.allocateDirect(4 * 3 * S * S).order(ByteOrder.nativeOrder())
    private val inArr = FloatArray(3 * S * S)
    private val pixels = IntArray(S * S)
    private var n = 0
    private var detIdx = 0; private var protoIdx = 1
    private lateinit var detBuf: ByteBuffer
    private lateinit var protoBuf: ByteBuffer
    private lateinit var det: FloatArray
    private val proto = FloatArray(32 * P * P)
    private val letterbox = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
    private val lbCanvas = Canvas(letterbox)
    private val lbPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        try {
            val fd = context.assets.openFd(MODEL)
            val model = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            val ip = Interpreter(model, Interpreter.Options().setNumThreads(4))
            // find which output is which by shape
            for (i in 0 until ip.outputTensorCount) {
                val sh = ip.getOutputTensor(i).shape()
                if (sh.size == 3) { detIdx = i; n = sh[2] } else protoIdx = i
            }
            detBuf = ByteBuffer.allocateDirect(4 * 116 * n).order(ByteOrder.nativeOrder())
            protoBuf = ByteBuffer.allocateDirect(4 * 32 * P * P).order(ByteOrder.nativeOrder())
            det = FloatArray(116 * n)
            interp = ip
        } catch (e: Exception) {
            error = "Outlines off: '$MODEL' not in app/src/main/assets (${e.message})"
        }
    }

    /** Bicycles in an upright frame, with outline masks, in frame pixels. */
    @Synchronized
    fun detect(frame: Bitmap): List<Bike> {
        val ip = interp ?: return emptyList()
        val fw = frame.width; val fh = frame.height
        val sc = S.toFloat() / max(fw, fh)
        val nw = (fw * sc).roundToInt(); val nh = (fh * sc).roundToInt()
        val px = (S - nw) / 2; val py = (S - nh) / 2

        // letterbox -> planar RGB floats
        lbCanvas.drawColor(Color.rgb(114, 114, 114))
        lbCanvas.drawBitmap(frame, null, RectF(px.toFloat(), py.toFloat(), (px + nw).toFloat(), (py + nh).toFloat()), lbPaint)
        letterbox.getPixels(pixels, 0, S, 0, 0, S, S)
        val plane = S * S
        for (i in 0 until plane) {
            val c = pixels[i]
            inArr[i] = ((c shr 16) and 0xFF) / 255f
            inArr[plane + i] = ((c shr 8) and 0xFF) / 255f
            inArr[2 * plane + i] = (c and 0xFF) / 255f
        }
        input.rewind(); input.asFloatBuffer().put(inArr)
        detBuf.rewind(); protoBuf.rewind()
        val outs = HashMap<Int, Any>(); outs[detIdx] = detBuf; outs[protoIdx] = protoBuf
        ip.runForMultipleInputsOutputs(arrayOf<Any>(input), outs)
        detBuf.rewind(); detBuf.asFloatBuffer().get(det)
        protoBuf.rewind(); protoBuf.asFloatBuffer().get(proto)

        // candidates: bicycle score >= CONF, then greedy NMS
        val scoreRow = (4 + BICYCLE) * n
        val cand = (0 until n).filter { j -> det[scoreRow + j] >= CONF }.sortedByDescending { j -> det[scoreRow + j] }
        val kept = ArrayList<Pair<Int, RectF>>()
        for (j in cand) {
            val cx = det[j] * S; val cy = det[n + j] * S; val w = det[2 * n + j] * S; val h = det[3 * n + j] * S
            val b = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
            if (kept.all { iou(it.second, b) < NMS_IOU }) kept.add(j to b)
            if (kept.size >= MAX_BIKES) break
        }

        val out = ArrayList<Bike>()
        for ((j, b) in kept) {
            val box = RectF(max(0f, (b.left - px) / sc), max(0f, (b.top - py) / sc),
                min(fw.toFloat(), (b.right - px) / sc), min(fh.toFloat(), (b.bottom - py) / sc))
            if (box.width() < 8 || box.height() < 8) continue
            // mask logits on the prototype grid around the box (1 cell margin)
            val x0 = max(0, floor(b.left / 4).toInt() - 1); val y0 = max(0, floor(b.top / 4).toInt() - 1)
            val x1 = min(P, ceil(b.right / 4).toInt() + 1); val y1 = min(P, ceil(b.bottom / 4).toInt() + 1)
            val rw = x1 - x0; val rh = y1 - y0
            if (rw < 2 || rh < 2) continue
            val L = FloatArray(rw * rh)
            for (k in 0 until 32) {
                val c = det[(84 + k) * n + j]
                val base = k * P * P
                for (y in y0 until y1) {
                    val row = base + y * P; val lr = (y - y0) * rw - x0
                    for (x in x0 until x1) L[lr + x] += c * proto[row + x]
                }
            }
            // sample the logits (bilinear) on a grid covering the box
            val k = GRID / max(box.width(), box.height())
            val gw = max(2, (box.width() * k).roundToInt()); val gh = max(2, (box.height() * k).roundToInt())
            val xa = IntArray(gw); val xb = IntArray(gw); val fx = FloatArray(gw)
            for (u in 0 until gw) {
                val ix = (box.left + (u + 0.5f) * box.width() / gw) * sc + px
                val q = (ix / 4f - 0.5f - x0).coerceIn(0f, (rw - 1).toFloat())
                xa[u] = q.toInt(); xb[u] = min(xa[u] + 1, rw - 1); fx[u] = q - xa[u]
            }
            val grid = BooleanArray(gw * gh)
            for (v in 0 until gh) {
                val iy = (box.top + (v + 0.5f) * box.height() / gh) * sc + py
                val q = (iy / 4f - 0.5f - y0).coerceIn(0f, (rh - 1).toFloat())
                val ya = q.toInt(); val yb = min(ya + 1, rh - 1); val fy = q - ya
                for (u in 0 until gw) {
                    val top = L[ya * rw + xa[u]] * (1 - fx[u]) + L[ya * rw + xb[u]] * fx[u]
                    val bot = L[yb * rw + xa[u]] * (1 - fx[u]) + L[yb * rw + xb[u]] * fx[u]
                    grid[v * gw + u] = top * (1 - fy) + bot * fy > 0f
                }
            }
            val (edge, fill) = maskBitmaps(grid, gw, gh)
            out.add(Bike(box, det[scoreRow + j], grid = grid, gw = gw, gh = gh, edge = edge, fill = fill))
        }
        return out
    }

    /** Two alpha masks: the outline (mask pixels next to a non-mask pixel) and the filled shape. */
    private fun maskBitmaps(grid: BooleanArray, gw: Int, gh: Int): Pair<Bitmap, Bitmap> {
        val e = IntArray(gw * gh); val f = IntArray(gw * gh)
        val on = Color.argb(255, 0, 0, 0)
        for (v in 0 until gh) for (u in 0 until gw) {
            val i = v * gw + u
            if (!grid[i]) continue
            f[i] = on
            var border = u == 0 || v == 0 || u == gw - 1 || v == gh - 1
            if (!border) loop@ for (dv in -1..1) for (du in -1..1) if (!grid[(v + dv) * gw + u + du]) { border = true; break@loop }
            if (border) e[i] = on
        }
        val edge = Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8).apply { setPixels(e, 0, gw, 0, 0, gw, gh) }
        val fill = Bitmap.createBitmap(gw, gh, Bitmap.Config.ALPHA_8).apply { setPixels(f, 0, gw, 0, 0, gw, gh) }
        return edge to fill
    }

    private fun iou(a: RectF, b: RectF): Float {
        val l = max(a.left, b.left); val t = max(a.top, b.top); val r = min(a.right, b.right); val bt = min(a.bottom, b.bottom)
        val inter = max(0f, r - l) * max(0f, bt - t)
        val uni = a.width() * a.height() + b.width() * b.height() - inter
        return if (uni <= 0f) 0f else inter / uni
    }

    @Synchronized
    fun close() { interp?.close(); interp = null }
}
