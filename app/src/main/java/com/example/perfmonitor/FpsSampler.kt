package com.example.perfmonitor

import android.view.Choreographer
import kotlin.math.roundToInt

class FpsSampler(private val onFpsUpdate: (Int) -> Unit) : Choreographer.FrameCallback {

    private var isRunning = false
    private var frameCount = 0
    private var startTimeNs = 0L

    fun start() {
        if (isRunning) return
        isRunning = true
        frameCount = 0
        startTimeNs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        isRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isRunning) return

        if (startTimeNs == 0L) {
            startTimeNs = frameTimeNanos
        }
        frameCount++

        val elapsedNs = frameTimeNanos - startTimeNs
        if (elapsedNs >= 500_000_000L) {
            val fps = ((frameCount.toDouble() * 1_000_000_000.0) / elapsedNs.toDouble())
                .roundToInt()
                .coerceIn(1, 240)
            onFpsUpdate(fps)
            frameCount = 0
            startTimeNs = frameTimeNanos
        }

        Choreographer.getInstance().postFrameCallback(this)
    }
}
