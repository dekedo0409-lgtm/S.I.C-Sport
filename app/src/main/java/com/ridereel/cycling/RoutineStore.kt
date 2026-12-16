package com.ridereel.cycling

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object RoutineStore {
    data class Item(val id: String, val title: String, val subtitle: String)

    val defaults = listOf(
        Item("stretch", "Stretching", "5–10 menit"),
        Item("water", "Minum air", "Target 2–3 liter"),
        Item("workout", "Workout / Run / Cycling", "Minimal 30 menit"),
        Item("recovery", "Recovery", "Mobility / foam roll")
    )

    private fun prefs(context: Context) = context.getSharedPreferences("sic_daily_routine", Context.MODE_PRIVATE)
    fun dayKey(timeMs: Long = System.currentTimeMillis()): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs))
    fun isDone(context: Context, itemId: String, day: String = dayKey()): Boolean = prefs(context).getBoolean("$day:$itemId", false)
    fun setDone(context: Context, itemId: String, done: Boolean, day: String = dayKey()) {
        prefs(context).edit().putBoolean("$day:$itemId", done).apply()
    }
    fun doneCount(context: Context, day: String = dayKey()): Int = defaults.count { isDone(context, it.id, day) }
}
