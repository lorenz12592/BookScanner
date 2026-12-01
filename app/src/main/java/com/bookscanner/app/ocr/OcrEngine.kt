package com.bookscanner.app.ocr

import android.graphics.Bitmap
import android.graphics.Matrix
import com.bookscanner.app.text.OcrLine
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

/** Result for one book page found in a photo. */
class PageScan(
    val lines: List<OcrLine>,
    val width: Float,
    val height: Float,
    val thumbnail: Bitmap,
)

/**
 * On-device OCR with Google ML Kit (bundled Latin model, works offline, handles č š ž).
 * Detects a two-page spread and returns the pages left first.
 */
class OcrEngine {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun close() = recognizer.close()

    suspend fun scan(photo: Bitmap): List<PageScan> {
        var image = photo
        var text = recognize(image)

        // Phone held sideways / flat with wrong orientation: try the other rotations.
        if (wordCount(text) < 15) {
            var bestText = text
            var bestImage = image
            for (deg in intArrayOf(90, 270, 180)) {
                val rotated = rotate(photo, deg)
                val t = recognize(rotated)
                if (wordCount(t) > wordCount(bestText) * 1.5 + 5) {
                    if (bestImage !== photo) bestImage.recycle()
                    bestText = t
                    bestImage = rotated
                } else {
                    rotated.recycle()
                }
            }
            text = bestText
            image = bestImage
        }

        val w = image.width.toFloat()
        val words = text.textBlocks.flatMap { b -> b.lines.flatMap { it.elements } }
            .mapNotNull { e ->
                e.boundingBox?.let {
                    WordBox(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
                }
            }

        val result = when (val d = SpreadSplitter.decide(words, w)) {
            is SplitDecision.Spread -> {
                val gx = d.gutterX.roundToInt().coerceIn(1, image.width - 1)
                val left = Bitmap.createBitmap(image, 0, 0, gx, image.height)
                val right = Bitmap.createBitmap(image, gx, 0, image.width - gx, image.height)
                val pages = listOf(pageFromCrop(left), pageFromCrop(right))
                left.recycle()
                right.recycle()
                pages
            }
            is SplitDecision.SingleTrimmed -> {
                val lines = toLines(text).filter { it.centerX >= d.keepFrom && it.centerX < d.keepTo }
                val x0 = d.keepFrom.roundToInt().coerceIn(0, image.width - 1)
                val x1 = d.keepTo.roundToInt().coerceIn(x0 + 1, image.width)
                val crop = Bitmap.createBitmap(image, x0, 0, x1 - x0, image.height)
                val shifted = lines.map { it.copy(left = it.left - x0, right = it.right - x0) }
                val page = PageScan(shifted, crop.width.toFloat(), crop.height.toFloat(), thumbnail(crop))
                crop.recycle()
                listOf(page)
            }
            SplitDecision.Single ->
                listOf(PageScan(toLines(text), w, image.height.toFloat(), thumbnail(image)))
        }
        if (image !== photo) image.recycle()
        return result
    }

    private suspend fun pageFromCrop(crop: Bitmap): PageScan {
        val t = recognize(crop)
        return PageScan(toLines(t), crop.width.toFloat(), crop.height.toFloat(), thumbnail(crop))
    }

    private suspend fun recognize(bitmap: Bitmap): Text = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
    }

    private fun toLines(text: Text): List<OcrLine> =
        text.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            line.boundingBox?.let {
                OcrLine(line.text, it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
            }
        }

    private fun wordCount(text: Text): Int =
        text.textBlocks.sumOf { b -> b.lines.sumOf { it.elements.size } }

    companion object {
        fun rotate(src: Bitmap, degrees: Int): Bitmap {
            val m = Matrix()
            m.postRotate(degrees.toFloat())
            return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }

        fun thumbnail(src: Bitmap, maxSide: Int = 360): Bitmap {
            val scale = maxSide.toFloat() / max(src.width, src.height)
            if (scale >= 1f) return src.copy(Bitmap.Config.ARGB_8888, false)
            val tw = max(1, (src.width * scale).roundToInt())
            val th = max(1, (src.height * scale).roundToInt())
            return Bitmap.createScaledBitmap(src, tw, th, true)
        }
    }
}
