package com.bookscanner.app.camera

import androidx.camera.core.ImageProxy

/** Shrinks a camera frame to a small grid of average brightness values (mean removed). */
object LumaGrid {
    const val COLS = 40
    const val ROWS = 30

    fun from(image: ImageProxy): FloatArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val limit = buffer.limit()
        val grid = FloatArray(COLS * ROWS)

        for (gy in 0 until ROWS) {
            val y0 = gy * h / ROWS
            val y1 = (gy + 1) * h / ROWS
            for (gx in 0 until COLS) {
                val x0 = gx * w / COLS
                val x1 = (gx + 1) * w / COLS
                var sum = 0L
                var n = 0
                var y = y0
                while (y < y1) {
                    var x = x0
                    val rowBase = y * rowStride
                    while (x < x1) {
                        val idx = rowBase + x * pixelStride
                        if (idx < limit) {
                            sum += (buffer.get(idx).toInt() and 0xFF)
                            n++
                        }
                        x += 3
                    }
                    y += 3
                }
                grid[gy * COLS + gx] = if (n > 0) sum.toFloat() / n else 0f
            }
        }

        // remove overall brightness so auto-exposure changes don't look like motion
        var mean = 0f
        for (v in grid) mean += v
        mean /= grid.size
        for (i in grid.indices) grid[i] -= mean
        return grid
    }
}
