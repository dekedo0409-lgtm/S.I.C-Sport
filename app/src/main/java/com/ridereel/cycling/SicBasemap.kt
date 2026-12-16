package com.ridereel.cycling

import android.content.Context
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import org.osmdroid.tileprovider.tilesource.XYTileSource

/**
 * Gaya peta S.I.C SPORT — mirip pola Strava, sumber legal tanpa API key.
 *
 * Standar: basemap terang muted (jalan putih, lahan pucat, air biru muda).
 *  - Replay 3D (MapLibre): style vektor OpenFreeMap "positron"
 *    (https://tiles.openfreemap.org/styles/positron) — gratis tanpa key,
 *    atribusi © OpenFreeMap © OpenMapTiles, data © OpenStreetMap.
 *  - Layar raster osmdroid + export video: tile OpenStreetMap standard
 *    dengan filter warna muted (desaturasi + cerah) supaya tampilannya
 *    pucat seperti basemap Strava, bukan OSM warna-warni mentah.
 *    Atribusi © OpenStreetMap contributors.
 * Satelit: EOX Sentinel-2 cloudless 2016 (CC BY 4.0, maks zoom 14 —
 * di zoom lebih dalam tile diperbesar, jadi lebih lembut dari satelit
 * Strava; ini batas legal tanpa lisensi berbayar).
 * Atribusi: Sentinel-2 cloudless by EOX IT Services GmbH
 * (Contains modified Copernicus Sentinel data 2016 & 2017).
 *
 * TIDAK dipakai: CARTO basemaps (sejak Sep 2026 wajib API key) dan
 * Esri World Imagery (syarat pakai di luar produk Esri tidak jelas /
 * butuh langganan ArcGIS). Aset Strava/Mapbox tidak disalin.
 */
object SicBasemap {
    enum class Mode { STANDARD, SATELLITE }

    const val ROUTE_ORANGE = 0xFFFC4C02.toInt()
    const val MAPLIBRE_STANDARD_STYLE = "https://tiles.openfreemap.org/styles/positron"
    const val SATELLITE_TILE_URL =
        "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless_3857/default/g/{z}/{y}/{x}.jpg"
    const val SATELLITE_MAX_ZOOM = 14
    const val ATTRIBUTION_STANDARD = "© OpenStreetMap contributors"
    const val ATTRIBUTION_SATELLITE =
        "Sentinel-2 cloudless by EOX (Copernicus Sentinel data 2016 & 2017)"

    private const val PREFS = "sic_map"
    private const val KEY_MODE = "basemap_mode"

    fun loadMode(context: Context): Mode =
        if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null) == Mode.SATELLITE.name
        ) Mode.SATELLITE else Mode.STANDARD

    fun saveMode(context: Context, mode: Mode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.name).apply()
    }

    /** Tile satelit EOX untuk osmdroid (urutan path WMTS: z/y/x). */
    fun satelliteTileSource(): XYTileSource = object : XYTileSource(
        "EOX-S2Cloudless-2016", 0, SATELLITE_MAX_ZOOM, 256, ".jpg",
        arrayOf("https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless_3857/default/g/")
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            val z = org.osmdroid.util.MapTileIndex.getZoom(pMapTileIndex)
            val x = org.osmdroid.util.MapTileIndex.getX(pMapTileIndex)
            val y = org.osmdroid.util.MapTileIndex.getY(pMapTileIndex)
            return baseUrl + z + "/" + y + "/" + x + mImageFilenameEnding
        }
    }

    /**
     * Filter muted ala basemap terang Strava untuk tile raster OSM:
     * saturasi turun drastis + sedikit lebih cerah/kontras lembut,
     * sehingga jalan jadi putih, lahan pucat kehijauan, air biru muda.
     */
    fun mutedTileFilter(): ColorMatrixColorFilter {
        val saturation = ColorMatrix().apply { setSaturation(0.32f) }
        // brightness +14, contrast 0.94 di sekitar abu tengah
        val tone = ColorMatrix(
            floatArrayOf(
                0.94f, 0f, 0f, 0f, 22f,
                0f, 0.94f, 0f, 0f, 22f,
                0f, 0f, 0.94f, 0f, 24f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        tone.postConcat(saturation)
        return ColorMatrixColorFilter(tone)
    }

    fun attribution(mode: Mode): String =
        if (mode == Mode.SATELLITE) ATTRIBUTION_SATELLITE else ATTRIBUTION_STANDARD

    val routeCasingColor: Int = Color.WHITE
}
