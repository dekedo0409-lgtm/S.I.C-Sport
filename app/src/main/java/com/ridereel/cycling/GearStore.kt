package com.ridereel.cycling

import android.content.Context

/**
 * Gear sepeda (S.I.C SPORT v3.4.0, offline).
 *
 * Nama sepeda disimpan lokal di SharedPreferences; total jarak TIDAK
 * disimpan terpisah — selalu dihitung dari riwayat aktivitas bersepeda
 * ([RideStore.allHeaders], field skalar saja) supaya tidak pernah basi
 * atau dobel hitung bila riwayat berubah.
 */
object GearStore {
    private const val PREFS = "sic_gear"
    private const val KEY_BIKE_NAME = "bike_name"
    const val DEFAULT_BIKE_NAME = "Sepeda Saya"
    private const val MAX_NAME_LENGTH = 60

    fun bikeName(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BIKE_NAME, null)
            ?.trim()
            .orEmpty()
        return saved.ifBlank { DEFAULT_BIKE_NAME }
    }

    /** Simpan nama baru; kosong/blank kembali ke default. Mengembalikan nama final. */
    fun saveBikeName(context: Context, name: String): String {
        val cleaned = name.trim().take(MAX_NAME_LENGTH).ifBlank { DEFAULT_BIKE_NAME }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BIKE_NAME, cleaned)
            .apply()
        return cleaned
    }

    /** Total km hanya dari aktivitas bersepeda (lari tidak ikut gear sepeda). */
    fun cyclingDistanceKm(rides: List<RideRecord>): Double =
        rides.filter { it.activityType == RideRecord.ACTIVITY_CYCLING }
            .sumOf { it.distanceM } / 1000.0

    fun cyclingDistanceKm(context: Context): Double =
        cyclingDistanceKm(RideStore.allHeaders(context))
}
