package com.example.perfmonitor

object SurfaceFlingerFpsReader {

    fun parseAverageFps(dumpText: String, selfPackageName: String = "com.example.perfmonitor"): Float? {
        if (dumpText.isBlank()) return null

        val lines = dumpText.lines()
        var currentLayerName: String? = null
        var currentTotalFrames = 0L
        var currentAverageFps: Float? = null
        var bestFps: Float? = null
        var bestFrames = 0L

        fun commitBlock() {
            val layer = currentLayerName ?: return
            val frames = currentTotalFrames
            val fps = currentAverageFps
            val isSelfOverlay = layer.contains(selfPackageName, ignoreCase = true) ||
                layer.contains("OverlayMonitorService", ignoreCase = true)

            if (!isSelfOverlay && frames > 0L && fps != null && fps > 0f && fps <= 240f) {
                if (frames >= bestFrames) {
                    bestFrames = frames
                    bestFps = fps
                }
            }
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("name =")) {
                commitBlock()
                currentLayerName = line.substringAfter("name =").trim()
                currentTotalFrames = 0L
                currentAverageFps = null
            } else if (line.startsWith("totalFrames =")) {
                currentTotalFrames = line.substringAfter("totalFrames =")
                    .trim()
                    .toLongOrNull() ?: 0L
            } else if (line.startsWith("averageFPS =")) {
                currentAverageFps = line.substringAfter("averageFPS =")
                    .trim()
                    .toFloatOrNull()
            }
        }
        commitBlock()

        return bestFps
    }
}
