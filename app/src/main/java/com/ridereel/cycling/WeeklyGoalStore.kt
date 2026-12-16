package com.ridereel.cycling

import android.content.Context

object WeeklyGoalStore {
    data class Goals(
        val distanceKm: Float = 100f,
        val activityCount: Int = 4,
        val elevationM: Int = 1200,
        val activeMinutes: Int = 360
    )

    private fun prefs(context: Context) = context.getSharedPreferences("sic_weekly_goals", Context.MODE_PRIVATE)
    fun load(context: Context): Goals {
        val p = prefs(context)
        return Goals(
            distanceKm = p.getFloat("distance_km", 100f),
            activityCount = p.getInt("activity_count", 4),
            elevationM = p.getInt("elevation_m", 1200),
            activeMinutes = p.getInt("active_minutes", 360)
        )
    }
    fun save(context: Context, goals: Goals) {
        prefs(context).edit()
            .putFloat("distance_km", goals.distanceKm.coerceAtLeast(1f))
            .putInt("activity_count", goals.activityCount.coerceAtLeast(1))
            .putInt("elevation_m", goals.elevationM.coerceAtLeast(1))
            .putInt("active_minutes", goals.activeMinutes.coerceAtLeast(1))
            .apply()
    }
}
