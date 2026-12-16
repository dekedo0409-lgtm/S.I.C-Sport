package com.ridereel.cycling

import android.content.Context

object TrackingPreferences {
    private const val PREFS_NAME = "sic_tracking_settings"
    private const val KEY_AUTO_PAUSE_DELAY_SEC = "auto_pause_delay_sec"

    // -1 = Smart/Auto mode. It chooses a short delay based on current GPS quality.
    const val AUTO_PAUSE_SMART = -1
    const val AUTO_PAUSE_OFF = 0
    const val AUTO_PAUSE_10_SEC = 10
    const val AUTO_PAUSE_15_SEC = 15
    const val AUTO_PAUSE_20_SEC = 20
    const val DEFAULT_AUTO_PAUSE_SEC = AUTO_PAUSE_SMART

    // Keep this exact order for the dialog: AUTO -> 10s -> 15s -> 20s -> OFF.
    val allowedAutoPauseValues = intArrayOf(
        AUTO_PAUSE_SMART,
        AUTO_PAUSE_10_SEC,
        AUTO_PAUSE_15_SEC,
        AUTO_PAUSE_20_SEC,
        AUTO_PAUSE_OFF
    )

    fun getAutoPauseDelaySec(context: Context): Int {
        val stored = context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_AUTO_PAUSE_DELAY_SEC, DEFAULT_AUTO_PAUSE_SEC)

        return if (stored in allowedAutoPauseValues) stored else DEFAULT_AUTO_PAUSE_SEC
    }

    fun setAutoPauseDelaySec(context: Context, seconds: Int) {
        val safeValue = if (seconds in allowedAutoPauseValues) seconds else DEFAULT_AUTO_PAUSE_SEC
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_AUTO_PAUSE_DELAY_SEC, safeValue)
            .apply()
    }

    fun autoPauseButtonText(seconds: Int): String = when (seconds) {
        AUTO_PAUSE_SMART -> "AUTO"
        AUTO_PAUSE_OFF -> "OFF"
        else -> "${seconds}s"
    }

    fun autoPauseStatusText(seconds: Int): String = when (seconds) {
        AUTO_PAUSE_SMART -> "Auto jeda pintar"
        AUTO_PAUSE_OFF -> "Auto jeda mati"
        else -> "Auto jeda ${seconds} detik"
    }
}
