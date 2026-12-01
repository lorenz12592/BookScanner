package com.bookscanner.app.ocr

import kotlin.math.min

/** Box of one recognised word, in pixels. */
data class WordBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val centerX: Float get() = (left + right) / 2f
}

sealed class SplitDecision {
    /** One page fills the photo. */
    data object Single : SplitDecision()

    /** Open book: left page is x < gutterX, right page is x >= gutterX. */
    data class Spread(val gutterX: Float) : SplitDecision()

    /** One page plus a sliver of the neighbouring page: keep only [keepFrom, keepTo). */
    data class SingleTrimmed(val keepFrom: Float, val keepTo: Float) : SplitDecision()
}

/**
 * Decides whether a photo shows one page or a two-page spread by looking for a
 * vertical strip that no word crosses (the gutter between the pages).
 */
object SpreadSplitter {

    private const val BINS = 160

    fun decide(words: List<WordBox>, imageWidth: Float): SplitDecision {
        if (words.size < 20 || imageWidth <= 0f) return SplitDecision.Single

        val cover = IntArray(BINS)
        for (w in words) {
            val a = ((w.left / imageWidth) * BINS).toInt().coerceIn(0, BINS - 1)
            val b = ((w.right / imageWidth) * BINS).toInt().coerceIn(0, BINS - 1)
            for (i in a..b) cover[i]++
        }

        // only look between the outermost words, so page margins don't count
        val first = cover.indexOfFirst { it > 0 }
        val last = cover.indexOfLast { it > 0 }
        if (first < 0 || last - first < 10) return SplitDecision.Single

        // a few stray boxes may cross the gutter (OCR noise, a page fold)
        val tolerance = maxOf(0, words.size / 300)

        var bestStart = -1
        var bestLen = 0
        var runStart = -1
        for (i in first..last) {
            if (cover[i] <= tolerance) {
                if (runStart < 0) runStart = i
                val len = i - runStart + 1
                if (len > bestLen) {
                    bestLen = len
                    bestStart = runStart
                }
            } else {
                runStart = -1
            }
        }
        // the gutter must be at least ~1.5 % of the photo width
        if (bestStart < 0 || bestLen < 3) return SplitDecision.Single

        val gutterX = (bestStart + bestLen / 2f) / BINS * imageWidth
        val leftCount = words.count { it.centerX < gutterX }
        val rightCount = words.size - leftCount
        val minorShare = min(leftCount, rightCount).toFloat() / words.size
        val gutterPos = gutterX / imageWidth

        return when {
            // both sides carry a real page of text, gutter roughly in the middle
            minorShare >= 0.2f && gutterPos in 0.25f..0.75f -> SplitDecision.Spread(gutterX)
            // tiny piece of the other page at the edge: drop it
            // (needs a few words, so a lone page number in the margin is kept)
            minorShare < 0.12f && min(leftCount, rightCount) >= 3 ->
                if (leftCount < rightCount) SplitDecision.SingleTrimmed(gutterX, imageWidth)
                else SplitDecision.SingleTrimmed(0f, gutterX)
            else -> SplitDecision.Single
        }
    }
}
