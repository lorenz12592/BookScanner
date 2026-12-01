package com.bookscanner.app.text

/** One text line found by OCR, with its box in pixels of the page image. */
data class OcrLine(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
}

/** A scanned book page as stored on the phone (raw OCR, before cleanup). */
data class RawPage(
    val id: String,
    val width: Float,
    val height: Float,
    val lines: List<OcrLine>,
    val thumbFile: String?,
)

/** A page after cleanup, ready for the Word document. */
data class CleanPage(
    val label: Int,
    val printedNumber: Int?,
    val paragraphs: List<String>,
)
