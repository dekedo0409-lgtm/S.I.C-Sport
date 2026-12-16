package com.ridereel.cycling

import android.content.Context

object SensorPreferences {
    private const val PREF = "sic_sensor_settings"
    private const val KEY_MAX_HR = "max_hr"
    private const val KEY_WHEEL_MM = "wheel_circumference_mm"

    const val DEFAULT_MAX_HR = 190
    const val DEFAULT_WHEEL_MM = 2105

    fun getMaxHeartRate(context: Context): Int =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY_MAX_HR, DEFAULT_MAX_HR).coerceIn(120, 230)

    fun setMaxHeartRate(context: Context, bpm: Int) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putInt(KEY_MAX_HR, bpm.coerceIn(120, 230)).apply()
    }

    fun getWheelCircumferenceMm(context: Context): Int =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getInt(KEY_WHEEL_MM, DEFAULT_WHEEL_MM).coerceIn(1000, 3000)

    fun setWheelCircumferenceMm(context: Context, mm: Int) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putInt(KEY_WHEEL_MM, mm.coerceIn(1000, 3000)).apply()
    }
}
