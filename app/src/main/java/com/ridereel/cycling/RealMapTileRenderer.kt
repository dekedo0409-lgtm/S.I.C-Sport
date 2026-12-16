package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.LinkedHashMap
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * Small raster OSM renderer used only by MP4 export.
 *
 * Preview uses a real osmdroid MapView. MP4 cannot record that View directly, so this
 * renderer paints the same OpenStreetMap raster tiles onto the encoder Canvas. Tiles are
 * cached on disk and in memory so a long ride does not download the same tile every frame.
 */
class RealMapTileRenderer(
    cacheRoot: File,
    private val userAgent: String,
    // Cancel export: dicek sebelum tiap unduhan tile, termasuk unduhan
    // malas di dalam frame (draw). Tanpa ini, cancel tidak berpengaruh
    // selama tile diunduh sinkron di tengah encoding.
    private val shouldCancel: () -> Boolean = { false },
    private val basemapMode: SicBasemap.Mode = SicBasemap.Mode.STANDARD
) : AutoCloseable {

    data class Camera(
        val centerLat: Double,
        val centerLng: Double,
        val zoom: Int,
        val rotationDeg: Float,
        val box: RectF,
        val worldCenterX: Double,
        val worldCenterY: Double
    )

    private val tileDir = File(cacheRoot, "sic_osm_export_tiles").apply { mkdirs() }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        if (basemapMode == SicBasemap.Mode.STANDARD) colorFilter = SicBasemap.mutedTileFilter()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // B4 — DULU: HashSet<String> tanpa kedaluwarsa — tile yang sekali gagal
    // (mis. jaringan putus sesaat) berlubang di SEMUA frame berikutnya.
    // SEKARANG: tiap kegagalan dicatat jumlah percobaan + waktu terakhir;
    // tile boleh dicoba lagi setelah backoff 2 detik, maks 3 percobaan
    // per sesi export. Setelah itu tetap null (bukan retry tanpa batas —
    // server tile OSM tidak boleh dibanjiri).
    private data class FailedTile(val attempts: Int, val lastAttemptMs: Long)
    private val failedTiles = HashMap<String, FailedTile>()
    // Jaringan dianggap mati setelah beberapa unduhan beruntun gagal:
    // berhenti mengunduh untuk sisa sesi export (tile cache disk tetap
    // dipakai, sisanya fallback). Tanpa ini, export offline mencoba
    // ratusan tile satu-satu (connect timeout 5 dtk tiap tile) — di
    // prefetch terlihat macet di 0%, di dalam frame encoding macet
    // per frame, dan cancel terasa tidak bekerja.
    @Volatile private var networkDown = false
    private var consecutiveDownloadFailures = 0
    private val memory = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            val remove = size > 96
            if (remove) eldest?.value?.takeIf { !it.isRecycled }?.recycle()
            return remove
        }
    }

    fun cameraFor(
        ride: RideRecord,
        sample: TelemetrySampler.Sample,
        box: RectF,
        style: ReplayExportOptions.MapStyle
    ): Camera {
        val points = ride.points
        val idx = sample.index.coerceIn(0, points.lastIndex)
        val next = sample.nextIndex.coerceIn(0, points.lastIndex)
        val a = points[idx]
        val b = points[next]
        val curLat = a.lat + (b.lat - a.lat) * sample.fraction
        val curLng = a.lng + (b.lng - a.lng) * sample.fraction
        val lookIdx = (idx + when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> 4
            ReplayExportOptions.MapStyle.CINEMATIC -> 16
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 28
        }).coerceAtMost(points.lastIndex)
        val look = points[lookIdx]
        val mix = when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> 0.0
            ReplayExportOptions.MapStyle.CINEMATIC -> 0.36
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 0.62
        }
        val centerLat = curLat + (look.lat - curLat) * mix
        val centerLng = curLng + (look.lng - curLng) * mix
        val zoom = when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> if (sample.speedKmh > 35.0) 15 else 16
            ReplayExportOptions.MapStyle.CINEMATIC -> 16
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 17
        }
        val rotation = if (style == ReplayExportOptions.MapStyle.MAP_2D) 0f
        else (-bearingDegrees(curLat, curLng, look.lat, look.lng)).toFloat()
        val (wx, wy) = latLngToWorld(centerLat, centerLng, zoom)
        return Camera(centerLat, centerLng, zoom, rotation, box, wx, wy)
    }

    /** Satu tile yang terlihat di viewport kamera (posisi layar sudah dihitung). */
    private data class VisibleTile(val z: Int, val x: Int, val y: Int, val left: Float, val top: Float)

    /** Daftar tile yang menutupi viewport kamera (dipakai draw() dan prefetch()). */
    private fun visibleTiles(camera: Camera): List<VisibleTile> {
        val box = camera.box
        val radius = hypot(box.width().toDouble(), box.height().toDouble()) / 2.0 + TILE_SIZE * 1.5
        val minTileX = floor((camera.worldCenterX - radius) / TILE_SIZE).toInt()
        val maxTileX = floor((camera.worldCenterX + radius) / TILE_SIZE).toInt()
        val minTileY = floor((camera.worldCenterY - radius) / TILE_SIZE).toInt()
        val maxTileY = floor((camera.worldCenterY + radius) / TILE_SIZE).toInt()
        val tileCount = 1 shl camera.zoom
        val out = ArrayList<VisibleTile>()
        for (rawX in minTileX..maxTileX) {
            val wrappedX = ((rawX % tileCount) + tileCount) % tileCount
            for (y in minTileY..maxTileY) {
                if (y !in 0 until tileCount) continue
                val left = box.centerX() + (rawX * TILE_SIZE - camera.worldCenterX).toFloat()
                val top = box.centerY() + (y * TILE_SIZE - camera.worldCenterY).toFloat()
                out += VisibleTile(camera.zoom, wrappedX, y, left, top)
            }
        }
        return out
    }

    /**
     * B4 — Prefetch: unduh tile di sepanjang rute SEBELUM encoding dimulai,
     * supaya unduhan sinkron (connect 5 dtk / read 8 dtk) tidak terjadi di
     * dalam frame saat export berjalan. Hanya tile yang belum ada di cache
     * memori/disk yang diunduh; jumlah unduhan dibatasi (MAX_PREFETCH_DOWNLOADS)
     * dan bisa dibatalkan lewat shouldCancel — sisanya tetap dimuat malas
     * (lazy) saat draw() seperti dulu. Berjalan di thread worker export
     * (bukan main thread), jadi tidak memblokir UI. Tile yang gagal di sini
     * tetap bisa dicoba lagi saat draw() berkat retry berbatas di tile().
     */
    fun prefetch(
        ride: RideRecord,
        options: ReplayExportOptions,
        box: RectF,
        shouldCancel: () -> Boolean = { false }
    ) {
        val points = ride.points
        if (points.size < 2) return
        // Sampel sepanjang rute (maks ~400 posisi kamera): viewport yang
        // berdekatan tumpang tindih, jadi tidak perlu tiap titik.
        val step = max(1, points.size / MAX_PREFETCH_SAMPLES)
        var downloaded = 0
        var failed = 0
        var cached = 0
        // Batas waktu prefetch: dulu maks 800 unduhan sekuensial tanpa
        // batas waktu dan tanpa laporan progress — export terlihat macet
        // di 0% selama menit-menitan sebelum encoding bahkan mulai.
        // Lewat batas ini, encoding mulai dan tile sisanya dimuat malas
        // saat draw() (progress bergerak), bukan ditunggu di depan.
        val deadlineMs = SystemClock.uptimeMillis() + MAX_PREFETCH_TIME_MS
        for (i in points.indices step step) {
            if (shouldCancel()) {
                Log.i(TAG, "Prefetch tile dibatalkan: $downloaded diunduh, $failed gagal")
                return
            }
            if (networkDown) {
                Log.i(TAG, "Prefetch tile berhenti: jaringan tidak terjangkau, pakai cache/fallback")
                return
            }
            if (SystemClock.uptimeMillis() > deadlineMs) {
                Log.i(TAG, "Prefetch tile berhenti di batas waktu ${MAX_PREFETCH_TIME_MS / 1000} dtk " +
                    "(sisa tile dimuat malas saat export): $downloaded diunduh, $failed gagal, $cached dari cache")
                return
            }
            val sample = TelemetrySampler.sample(ride, points[i].activeElapsedMs)
            val camera = cameraFor(ride, sample, box, options.mapStyle)
            for (t in visibleTiles(camera)) {
                if (downloaded >= MAX_PREFETCH_DOWNLOADS) {
                    Log.i(TAG, "Prefetch tile berhenti di batas $MAX_PREFETCH_DOWNLOADS unduhan " +
                        "(sisa tile dimuat malas saat export): $downloaded diunduh, $failed gagal, $cached dari cache")
                    return
                }
                val key = "${basemapMode.name}_${t.z}_${t.x}_${t.y}"
                val inMemory = synchronized(memory) { memory[key]?.let { !it.isRecycled } ?: false }
                val disk = File(tileDir, "$key.png")
                if (inMemory || (disk.isFile && disk.length() > 100L)) {
                    cached++
                    continue
                }
                if (shouldCancel() || networkDown ||
                    SystemClock.uptimeMillis() > deadlineMs
                ) {
                    Log.i(TAG, "Prefetch tile berhenti (cancel/offline/batas waktu): " +
                        "$downloaded diunduh, $failed gagal, $cached dari cache")
                    return
                }
                if (tile(t.z, t.x, t.y) != null) downloaded++ else failed++
            }
        }
        Log.i(TAG, "Prefetch tile selesai: $downloaded diunduh, $failed gagal, $cached sudah ada di cache")
    }

    /** Returns true when at least one real tile was painted. */
    fun draw(canvas: Canvas, camera: Camera): Boolean {
        val box = camera.box
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = Color.rgb(27, 31, 30)
        canvas.drawRect(box, fillPaint)

        var painted = 0
        canvas.save()
        canvas.clipRect(box)
        if (camera.rotationDeg != 0f) canvas.rotate(camera.rotationDeg, box.centerX(), box.centerY())
        for (t in visibleTiles(camera)) {
            val bmp = tile(t.z, t.x, t.y)
            if (bmp != null && !bmp.isRecycled) {
                canvas.drawBitmap(bmp, t.left, t.top, bitmapPaint)
                painted++
            } else {
                fillPaint.color = Color.rgb(31, 35, 34)
                canvas.drawRect(t.left, t.top, t.left + TILE_SIZE.toFloat(), t.top + TILE_SIZE.toFloat(), fillPaint)
            }
        }
        canvas.restore()

        // Subtle darkening keeps the orange/red route readable without hiding the real map.
        fillPaint.color = Color.argb(24, 0, 0, 0)
        canvas.drawRect(box, fillPaint)
        return painted > 0
    }

    fun project(lat: Double, lng: Double, camera: Camera): Pair<Float, Float> {
        val (wx, wy) = latLngToWorld(lat, lng, camera.zoom)
        var dx = wx - camera.worldCenterX
        val worldSize = TILE_SIZE * (1 shl camera.zoom).toDouble()
        if (dx > worldSize / 2) dx -= worldSize
        if (dx < -worldSize / 2) dx += worldSize
        val dy = wy - camera.worldCenterY

        val rad = Math.toRadians(camera.rotationDeg.toDouble())
        val rx = dx * cos(rad) - dy * sin(rad)
        val ry = dx * sin(rad) + dy * cos(rad)
        return (camera.box.centerX() + rx.toFloat()) to (camera.box.centerY() + ry.toFloat())
    }

    private fun tile(z: Int, x: Int, y: Int): Bitmap? {
        val key = "${basemapMode.name}_${z}_${x}_${y}"
        val cached = synchronized(memory) { memory[key] }
        if (cached != null && !cached.isRecycled) return cached

        val disk = File(tileDir, "$key.png")
        var bmp: Bitmap? = if (disk.isFile && disk.length() > 100L) BitmapFactory.decodeFile(disk.absolutePath) else null
        if (bmp == null) {
            // B4: retry berbatas, bukan "sekali gagal = berlubang selamanya".
            // Disk dicek DULU (di atas) supaya tile yang sudah terunduh
            // tetap dipakai meski pernah tercatat gagal.
            val now = SystemClock.uptimeMillis()
            val failed = synchronized(failedTiles) { failedTiles[key] }
            if (failed != null &&
                (failed.attempts >= MAX_TILE_ATTEMPTS || now - failed.lastAttemptMs < TILE_RETRY_BACKOFF_MS)
            ) return null
            // Jangan mulai unduhan baru bila export dibatalkan atau
            // jaringan sudah dinyatakan mati sesi ini (lihat networkDown).
            if (networkDown || shouldCancel()) return null
            bmp = download(z, x, y)
            if (bmp == null) {
                synchronized(failedTiles) {
                    failedTiles[key] = FailedTile((failed?.attempts ?: 0) + 1, now)
                }
                if (++consecutiveDownloadFailures >= MAX_CONSECUTIVE_DOWNLOAD_FAILURES) {
                    networkDown = true
                    Log.i(TAG, "Unduhan tile dimatikan sesi ini: " +
                        "$consecutiveDownloadFailures kegagalan beruntun (offline?)")
                }
            } else {
                consecutiveDownloadFailures = 0
                synchronized(failedTiles) { failedTiles.remove(key) }
                bmp.let { downloaded ->
                    runCatching {
                        FileOutputStream(disk).use { out -> downloaded.compress(Bitmap.CompressFormat.PNG, 100, out) }
                    }
                }
            }
        }
        val finalBmp = bmp
        if (finalBmp != null) {
            synchronized(memory) { memory[key] = finalBmp }
        }
        return finalBmp
    }

    private fun download(z: Int, x: Int, y: Int): Bitmap? = runCatching {
        val tileUrl = if (basemapMode == SicBasemap.Mode.SATELLITE) {
            val zz = z.coerceAtMost(SicBasemap.SATELLITE_MAX_ZOOM)
            val shift = z - zz
            "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless_3857/default/g/$zz/${y shr shift}/${x shr shift}.jpg"
        } else "https://tile.openstreetmap.org/$z/$x/$y.png"
        val connection = (URL(tileUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("User-Agent", "$userAgent SIC-Cycling/3.1.0")
            setRequestProperty("Accept", "image/png,image/*;q=0.8")
            useCaches = true
        }
        try {
            if (connection.responseCode !in 200..299) return@runCatching null
            connection.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    private fun latLngToWorld(latRaw: Double, lng: Double, zoom: Int): Pair<Double, Double> {
        val lat = latRaw.coerceIn(-85.05112878, 85.05112878)
        val n = 2.0.pow(zoom.toDouble()) * TILE_SIZE
        val x = (lng + 180.0) / 360.0 * n
        val latRad = Math.toRadians(lat)
        val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        return x to y
    }

    private fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLon)
        if (kotlin.math.abs(x) + kotlin.math.abs(y) < 1e-10) return 0.0
        return Math.toDegrees(atan2(y, x))
    }

    override fun close() {
        synchronized(memory) {
            memory.values.forEach { if (!it.isRecycled) it.recycle() }
            memory.clear()
        }
        synchronized(failedTiles) { failedTiles.clear() }
    }

    companion object {
        private const val TAG = "RealMapTiles"
        private const val TILE_SIZE = 256.0
        // B4: retry tile gagal — maks 3 percobaan, jeda minimal 2 detik
        // antar percobaan (backoff; bukan retry tiap frame 16 ms).
        private const val MAX_TILE_ATTEMPTS = 3
        private const val TILE_RETRY_BACKOFF_MS = 2_000L
        // B4: prefetch — maks ~400 posisi kamera disampel dan maks 800
        // tile baru diunduh sebelum export; sisanya dimuat malas saat draw().
        private const val MAX_PREFETCH_SAMPLES = 400
        private const val MAX_PREFETCH_DOWNLOADS = 800
        // Prefetch tidak boleh menahan encoding lebih dari ini; tile
        // sisanya dimuat malas saat draw().
        private const val MAX_PREFETCH_TIME_MS = 20_000L
        // Kegagalan unduhan beruntun sebanyak ini = jaringan mati;
        // berhenti mengunduh untuk sisa sesi export.
        private const val MAX_CONSECUTIVE_DOWNLOAD_FAILURES = 8
    }
}
