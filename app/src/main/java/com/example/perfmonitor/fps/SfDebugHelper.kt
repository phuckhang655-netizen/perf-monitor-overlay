package com.example.perfmonitor.fps

import android.util.Log
import com.example.perfmonitor.ShizukuShellBridge

object SfDebugHelper {

    private const val TAG = "SF_DEBUG"

    fun runSafeSfCommand(
        rawCommand: String = "dumpsys SurfaceFlinger --latency",
        maxLines: Int = 25,
        maxCharsPerLine: Int = 120
    ): String {
        if (!ShizukuShellBridge.hasPermission()) {
            return "Chưa có quyền Shizuku hoặc dịch vụ chưa sẵn sàng."
        }
        val cmd = rawCommand.trim().ifEmpty { "dumpsys SurfaceFlinger --latency" }
        val output = ShizukuShellBridge.executeShellCommand(cmd)
            ?: return "Lỗi thực thi: ${ShizukuShellBridge.lastShellError ?: "không rõ"}"
        if (output.isBlank()) {
            return "Lệnh chạy xong nhưng trả về rỗng."
        }

        logLongOutput(output)

        val formattedLines = output.lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(maxLines)
            .map { line ->
                if (line.length > maxCharsPerLine) {
                    line.take(maxCharsPerLine) + "…"
                } else {
                    line
                }
            }
            .toList()

        return if (formattedLines.isEmpty()) {
            "Không có dòng dữ liệu hợp lệ."
        } else {
            formattedLines.joinToString("\n")
        }
    }

    fun listLayersCompact(maxLines: Int = 25): String {
        return runSafeSfCommand(
            rawCommand = "dumpsys SurfaceFlinger --list",
            maxLines = maxLines,
            maxCharsPerLine = 110
        )
    }

    private fun logLongOutput(text: String) {
        val chunkSize = 3000
        var index = 0
        var part = 1
        while (index < text.length) {
            val end = (index + chunkSize).coerceAtMost(text.length)
            Log.d(TAG, "[$part] ${text.substring(index, end)}")
            index = end
            part++
        }
    }
}
