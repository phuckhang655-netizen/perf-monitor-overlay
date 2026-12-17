package com.example.perfmonitor

object SurfaceFlingerFpsReader {

    fun parseAverageFps(
        dumpText: String,
        selfPackageName: String = "com.example.perfmonitor"
    ): Float? {
        if (dumpText.isBlank()) return null

        var currentLayerName: String? = null
        var currentTotalFrames = 0L
        var currentAverageFps: Float? = null

        var bestFps: Float? = null
        var bestFrames = 0L

        fun commitBlock() {
            val layer = currentLayerName?.trim().orEmpty()
            val frames = currentTotalFrames
            val fps = currentAverageFps

            if (layer.isEmpty() || fps == null || !fps.isFinite()) return

            val isSelfOverlay = layer.contains(selfPackageName, ignoreCase = true) ||
                layer.contains("OverlayMonitorService", ignoreCase = true)

            val isValidFps = fps > 0f && fps <= 240f
            if (!isSelfOverlay && isValidFps && frames > 0L) {
                if (frames >= bestFrames) {
                    bestFrames = frames
                    bestFps = fps
                }
            }
        }

        for (rawLine in dumpText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("name") && line.contains("=") -> {
                    commitBlock()
                    currentLayerName = line.substringAfter("=").trim()
                    currentTotalFrames = 0L
                    currentAverageFps = null
                }
                line.startsWith("totalFrames") && line.contains("=") -> {
                    val valueStr = line.substringAfter("=").trim()
                    currentTotalFrames = valueStr.toLongOrNull() ?: 0L
                }
                line.startsWith("averageFPS") && line.contains("=") -> {
                    val valueStr = line.substringAfter("=").trim()
                    currentAverageFps = valueStr.toFloatOrNull()
                }
            }
        }
        commitBlock()

        return bestFps
    }
}
