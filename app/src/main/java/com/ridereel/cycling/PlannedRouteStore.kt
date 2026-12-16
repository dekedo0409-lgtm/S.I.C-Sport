package com.ridereel.cycling

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.GeoPoint

object PlannedRouteStore {
    private const val PREF = "sic_planned_route"
    private const val KEY = "points"

    fun save(context: Context, points: List<GeoPoint>) {
        val a = JSONArray()
        points.forEach { p ->
            a.put(JSONObject().put("lat", p.latitude).put("lng", p.longitude))
        }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, a.toString()).apply()
    }

    fun load(context: Context): List<GeoPoint> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                GeoPoint(o.getDouble("lat"), o.getDouble("lng"))
            }
        }.getOrDefault(emptyList())
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}
