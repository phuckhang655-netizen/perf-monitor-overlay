package com.example.perfmonitor

import android.content.Context

object MonitorPrefs {
    private const val PREF_NAME = "perf_monitor_prefs"

    const val KEY_CPU = "show_cpu"
    const val KEY_GPU = "show_gpu"
    const val KEY_RAM = "show_ram"
    const val KEY_TEMP = "show_temp"
    const val KEY_FPS = "show_fps"

    fun isEnabled(context: Context, key: String, defaultValue: Boolean = true): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(key, defaultValue)
    }

    fun setEnabled(context: Context, key: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(key, enabled).apply()
    }
}
