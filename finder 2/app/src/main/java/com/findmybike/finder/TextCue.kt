package com.findmybike.finder

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.min

/**
 * "Text on your bike" (brand, sticker, name): ML Kit reads text in the camera frame on the phone
 * (no internet). A bike whose outline contains one of the user's words gets a bonus.
 * Text is only readable when that side of the bike faces the camera and you are close enough.
 */
class TextCue {
    class Hit(val word: String, val box: RectF, val t: Long)

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    @Volatile private var busy = false
    private var lastStart = 0L
    @Volatile var hits: List<Hit> = emptyList(); private set

    /** Starts a read of this frame if the last one is finished (at most ~1.4 times a second). */
    fun maybeRead(frame: Bitmap, words: List<String>) {
        val now = SystemClock.uptimeMillis()
        if (busy || words.isEmpty() || now - lastStart < 700) return
        busy = true; lastStart = now
        try {
            recognizer.process(InputImage.fromBitmap(frame, 0))
                .addOnSuccessListener { text ->
                    val t = SystemClock.uptimeMillis()
                    val found = ArrayList<Hit>()
                    fun check(s: String, r: Rect?) {
                        if (r == null) return
                        words.firstOrNull { w -> matches(s, w) }?.let { w -> found.add(Hit(w, RectF(r), t)) }
                    }
                    for (block in text.textBlocks) for (line in block.lines) {
                        check(line.text, line.boundingBox)
                        for (el in line.elements) check(el.text, el.boundingBox)
                    }
                    hits = hits.filter { t - it.t < 3000 } + found
                }
                .addOnCompleteListener { busy = false }
        } catch (e: Exception) { busy = false }
    }

    /** Recent hits (last 2.5 s). */
    fun recent(): List<Hit> { val now = SystemClock.uptimeMillis(); return hits.filter { now - it.t < 2500 } }

    /** All words readable in a still picture (for suggestions while registering). Not on the main thread. */
    fun readWords(bmp: Bitmap): List<String> = try {
        val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)))
        text.textBlocks.flatMap { b -> b.lines.flatMap { l -> l.elements.map { it.text } } }
            .map { it.trim().trim('.', ',', '-', '_', '"', '\'') }
            .filter { w -> norm(w).length >= 3 && w.count { it.isLetter() } >= 2 }
            .distinctBy { norm(it) }
    } catch (e: Exception) { emptyList() }

    fun close() = recognizer.close()

    companion object {
        /** Upper case, letters and digits only, common OCR confusions folded together. */
        fun norm(s: String): String = s.uppercase().filter { it.isLetterOrDigit() }
            .map { when (it) { '0' -> 'O'; '1', 'L' -> 'I'; '5' -> 'S'; '8' -> 'B'; else -> it } }.joinToString("")

        /** Does OCR text [s] contain the user's word [w] (allowing a misread letter in longer words)? */
        fun matches(s: String, w: String): Boolean {
            val a = norm(s); val b = norm(w)
            if (b.length < 3 || a.length < b.length - 1) return false
            if (a.contains(b)) return true
            val allowed = when { b.length >= 9 -> 2; b.length >= 5 -> 1; else -> 0 }
            if (allowed == 0) return false
            // best edit distance of b against any substring of a (approximate substring match)
            var prev = IntArray(a.length + 1)               // free start anywhere in a
            for (i in 1..b.length) {
                val cur = IntArray(a.length + 1); cur[0] = i
                for (j in 1..a.length) {
                    val cost = if (b[i - 1] == a[j - 1]) 0 else 1
                    cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                }
                prev = cur
            }
            return prev.min() <= allowed                    // free end anywhere in a
        }

        /** Parse the "text on your bike" field: comma / space separated words. */
        fun parse(s: String): List<String> = s.split(',', ';', '\n', ' ').map { it.trim() }.filter { norm(it).length >= 3 }.distinctBy { norm(it) }
    }
}
