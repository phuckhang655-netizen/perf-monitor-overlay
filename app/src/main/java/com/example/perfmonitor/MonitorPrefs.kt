package com.example.perfmonitor

import android.content.Context

object MonitorPrefs {
    private const val PREFS_NAME = "perf_monitor_prefs"

    const val KEY_FPS = "key_fps"
    const val KEY_CPU = "key_cpu"
    const val KEY_GPU = "key_gpu"
    const val KEY_RAM = "key_ram"
    const val KEY_TEMP = "key_temp"
    const val KEY_POLL_INTERVAL_MS = "key_poll_interval_ms"
    const val KEY_COMPACT_HUD = "key_compact_hud"
    const val KEY_ADB_PAIR_PORT = "key_adb_pair_port"
    const val KEY_ADB_DEBUG_PORT = "key_adb_debug_port"
    const val KEY_ADB_CONNECTED = "key_adb_connected"
    
    const val DEFAULT_POLL_INTERVAL_MS = 1000L

    val POLL_INTERVAL_OPTIONS_MS: List<Long> = listOf(
        50L,
        100L,
        150L,
        250L,
        500L,
        1000L,
        1500L,
        2000L
    )

    fun isEnabled(context: Context, key: String, defaultValue: Boolean = true): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(key, defaultValue)
    }

    fun setEnabled(context: Context, key: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(key, enabled).apply()
    }

    fun getPollIntervalMs(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getLong(KEY_POLL_INTERVAL_MS, DEFAULT_POLL_INTERVAL_MS)
        return if (saved in POLL_INTERVAL_OPTIONS_MS) saved else DEFAULT_POLL_INTERVAL_MS
    }

    fun setPollIntervalMs(context: Context, intervalMs: Long) {
        val valid = if (intervalMs in POLL_INTERVAL_OPTIONS_MS) intervalMs else DEFAULT_POLL_INTERVAL_MS
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_POLL_INTERVAL_MS, valid).apply()
    }
}
