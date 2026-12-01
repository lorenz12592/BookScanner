package com.bookscanner.app.camera

import kotlin.math.abs

/**
 * Auto-capture logic, fed with small brightness grids of the live camera frames.
 *
 *  WAITING_FOR_STEADY: frames must stay nearly identical for [steadyMillis] -> CAPTURE
 *  WAITING_FOR_TURN:   ignore everything until a big change (page turn / hand) happens,
 *                      then go back to WAITING_FOR_STEADY.
 *
 * So each page is captured once; holding still on the same page never fires again.
 * (A text-based duplicate check after OCR is the second safety net.)
 */
class PageTurnDetector(
    private val steadyMillis: Long = 800,
    private val steadyThreshold: Float = 4.0f,
    private val motionThreshold: Float = 10.0f,
    private val driftThreshold: Float = 16.0f,
) {
    enum class State { WAITING_FOR_STEADY, WAITING_FOR_TURN }

    sealed class Signal {
        data object Moving : Signal()
        data class Steadying(val progress: Float) : Signal()
        data object Capture : Signal()
        data object WaitingForTurn : Signal()
    }

    @Volatile
    var state: State = State.WAITING_FOR_STEADY
        private set

    private var previous: FloatArray? = null
    private var reference: FloatArray? = null
    private var steadySince = -1L

    @Synchronized
    fun onFrame(grid: FloatArray, timeMillis: Long): Signal {
        val prev = previous
        previous = grid
        if (prev == null || prev.size != grid.size) return Signal.Moving
        val change = meanAbsDiff(prev, grid)

        return when (state) {
            State.WAITING_FOR_STEADY -> {
                if (change < steadyThreshold) {
                    if (steadySince < 0) steadySince = timeMillis
                    val held = timeMillis - steadySince
                    if (held >= steadyMillis) {
                        state = State.WAITING_FOR_TURN
                        reference = grid
                        steadySince = -1
                        Signal.Capture
                    } else {
                        Signal.Steadying(held.toFloat() / steadyMillis)
                    }
                } else {
                    steadySince = -1
                    Signal.Moving
                }
            }
            State.WAITING_FOR_TURN -> {
                val ref = reference
                val drift = if (ref != null && ref.size == grid.size) meanAbsDiff(ref, grid) else 0f
                if (change > motionThreshold || drift > driftThreshold) {
                    state = State.WAITING_FOR_STEADY
                    steadySince = -1
                    Signal.Moving
                } else {
                    Signal.WaitingForTurn
                }
            }
        }
    }

    /** Allow a new capture of what is in front of the camera now (after Undo or a failed capture). */
    @Synchronized
    fun rearm() {
        state = State.WAITING_FOR_STEADY
        steadySince = -1
    }

    /** A manual capture happened: wait for the next page turn. */
    @Synchronized
    fun markCaptured() {
        state = State.WAITING_FOR_TURN
        reference = previous
        steadySince = -1
    }

    private fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size
    }
}
