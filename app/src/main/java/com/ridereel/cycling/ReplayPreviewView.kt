package com.ridereel.cycling

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import androidx.appcompat.content.res.AppCompatResources
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real OSM replay preview.
 *
 * Real OSM replay with a real-time fullscreen timeline and camera flyover modes.
 * 2D stays flat, Cinematic gets a mild perspective, and 3D uses a strong tilted flyover.
 * The completed route grows in red while telemetry follows activeElapsedMs exactly.
 */
class ReplayPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : MapView(context, attrs) {

    // C3 — ticker selaras vsync (Choreographer) + jam monotonik
    // (SystemClock.uptimeMillis), bukan Handler 16 ms + wall clock.
    private val choreographer = Choreographer.getInstance()
    private var ride: RideRecord? = null
    @Suppress("UNUSED_PARAMETER")
    private var logo: Bitmap? = null
    private var options = ReplayExportOptions()
    private var playing = false
    private var progress = 0f
    private var playbackStartMs = 0L
    private var playbackStartProgress = 0f
    private var lastRouteIndex = -1
    private var followCamera = true
    private var realTimePlayback = false
    private var downX = 0f
    private var downY = 0f
    private var dragged = false
    private var lastCameraUpdateMs = 0L
    // C1 — state smoothing kamera 2D (dicerminkan dari
    // BuildingReplayMapController — nilai α SAMA persis, lihat companion).
    private var smoothedTarget: GeoPoint? = null
    private var smoothedBearing: Double? = null
    // C4 — saat mode 3D aktif, view osmdroid tersembunyi (GONE): ticker +
    // sampler tetap jalan (controller 3D butuh sample), tapi semua kerja
    // peta 2D (rute, marker, kamera, invalidate) dijeda.
    private var mapUpdatesPaused = false
    // B1 — jumlah titik rute nyata yang sudah di-append ke completedGlow /
    // completedRoute. Dipakai untuk append inkremental (bukan rebuild O(n)
    // tiap update) dan untuk mendeteksi scrub mundur (perlu rebuild sekali).
    private var completedPointCount = 0

    var onProgressChanged: ((Float) -> Unit)? = null
    var onPlayingChanged: ((Boolean) -> Unit)? = null
    var onSampleChanged: ((TelemetrySampler.Sample, Long) -> Unit)? = null
    var onMapTap: (() -> Unit)? = null

    private val fullRoute = Polyline().apply {
        outlinePaint.color = Color.argb(170, 235, 238, 240)
        outlinePaint.strokeWidth = dp(3.2f)
        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val completedGlow = Polyline().apply {
        outlinePaint.color = Color.argb(88, 255, 118, 0)
        outlinePaint.strokeWidth = dp(13f)
        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val completedRoute = Polyline().apply {
        outlinePaint.color = SicBasemap.ROUTE_ORANGE
        outlinePaint.strokeWidth = dp(7.6f)
        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    }
    // B1 — ruas "ujung" dari titik rute terakhir ke posisi rider yang
    // terinterpolasi (fractional). Dulu ujung ini ikut dalam rebuild
    // setPoints() tiap update; sekarang ia polyline 2-titik sendiri yang
    // di-setPoints ulang dengan biaya O(1), sementara badan rute hanya
    // di-append (addPoint) saat indeks maju.
    private val completedTipGlow = Polyline().apply {
        outlinePaint.color = Color.argb(88, 255, 118, 0)
        outlinePaint.strokeWidth = dp(13f)
        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val completedTipRoute = Polyline().apply {
        outlinePaint.color = SicBasemap.ROUTE_ORANGE
        outlinePaint.strokeWidth = dp(7.6f)
        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
    }
    private val riderMarker = Marker(this).apply {
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        icon = AppCompatResources.getDrawable(context, R.drawable.location_dot)
        title = "Posisi replay"
    }
    private val mapEvents = MapEventsOverlay(object : MapEventsReceiver {
        // Tap handling is guaranteed in dispatchTouchEvent below so it also works on devices
        // where MapView consumes single-tap events before this overlay sees them.
        override fun singleTapConfirmedHelper(p: GeoPoint): Boolean = false
        override fun longPressHelper(p: GeoPoint): Boolean = false
    })

    // C3 — satu frame callback yang dipakai ulang (bukan Runnable baru
    // tiap tick). Dijadwalkan ulang di akhir tiap frame selama masih
    // playing; dilepas di pause()/stop()/onDetachedFromWindow() supaya
    // tidak bocor. frameTimeNanos hanya pemicu — progres dihitung dari
    // SystemClock.uptimeMillis() (jam monotonik, kebal lompatan jam).
    private val frameCallback: Choreographer.FrameCallback = Choreographer.FrameCallback {
        if (!playing) return@FrameCallback
        val elapsed = SystemClock.uptimeMillis() - playbackStartMs
        val duration = previewClipDurationMs()
        progress = (playbackStartProgress + elapsed.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        applyProgress(notify = true)
        if (progress >= 1f) {
            playing = false
            onPlayingChanged?.invoke(false)
        } else {
            choreographer.postFrameCallback(frameCallback)
        }
    }

    init {
        Configuration.getInstance().userAgentValue = context.packageName
        if (SicBasemap.loadMode(context) == SicBasemap.Mode.SATELLITE) {
            setTileSource(SicBasemap.satelliteTileSource())
        } else {
            setTileSource(TileSourceFactory.MAPNIK)
            overlayManager.tilesOverlay.setColorFilter(SicBasemap.mutedTileFilter())
        }
        setUseDataConnection(true)
        setMultiTouchControls(true)
        setTilesScaledToDpi(false)
        setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        setMinZoomLevel(3.0)
        setMaxZoomLevel(20.0)
        setBackgroundColor(Color.rgb(14, 17, 18))
        controller.setZoom(16.0)

        // Flyover gaya Strava: rute di depan penanda BELUM digambar;
        // hanya jejak selesai di belakang penanda yang tampil.
        overlays.add(completedGlow)
        overlays.add(completedRoute)
        overlays.add(completedTipGlow)
        overlays.add(completedTipRoute)
        overlays.add(riderMarker)
        overlays.add(mapEvents)
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density

    fun setReplay(ride: RideRecord, logo: Bitmap, options: ReplayExportOptions) {
        this.ride = ride
        this.logo = logo
        this.options = options
        progress = 0f
        lastRouteIndex = -1
        followCamera = true
        // C1 — ride baru = kamera mulai dari nol, jangan mengejar dari
        // posisi ride sebelumnya.
        resetCameraSmoothing()
        val pts = ride.points.filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
        fullRoute.setPoints(pts.map { GeoPoint(it.lat, it.lng) })
        fullRoute.setEnabled(false)
        completedGlow.setEnabled(options.showRoute)
        completedRoute.setEnabled(options.showRoute)
        completedGlow.setPoints(emptyList())
        completedRoute.setPoints(emptyList())
        completedTipGlow.setEnabled(options.showRoute)
        completedTipRoute.setEnabled(options.showRoute)
        completedTipGlow.setPoints(emptyList())
        completedTipRoute.setPoints(emptyList())
        completedPointCount = 0
        riderMarker.setEnabled(pts.isNotEmpty())
        applyStyleZoom()
        applyViewPerspective()
        applyProgress(notify = true)
    }

    fun updateOptions(options: ReplayExportOptions) {
        val speedChanged = this.options.speedMultiplier != options.speedMultiplier
        val styleChanged = this.options.mapStyle != options.mapStyle
        this.options = options
        // C1 — ganti gaya peta = framing kamera baru; jangan mengejar dari
        // target/bearing gaya lama.
        if (styleChanged) resetCameraSmoothing()
        if (playing && speedChanged) {
            // Keep the current frame fixed while changing speed; only the rate changes.
            playbackStartProgress = progress
            playbackStartMs = SystemClock.uptimeMillis()
        }
        fullRoute.setEnabled(false)
        completedGlow.setEnabled(options.showRoute)
        completedRoute.setEnabled(options.showRoute)
        completedTipGlow.setEnabled(options.showRoute)
        completedTipRoute.setEnabled(options.showRoute)
        applyStyleZoom()
        applyViewPerspective()
        applyProgress(notify = true)
    }

    fun setRealTimePlayback(enabled: Boolean) {
        realTimePlayback = enabled
        if (playing) {
            playbackStartProgress = progress
            playbackStartMs = SystemClock.uptimeMillis()
        }
    }

    fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        // C1 — scrub = lompatan posisi; kamera harus langsung ke posisi
        // baru, bukan mengejar (smoothing) dari posisi lama.
        resetCameraSmoothing()
        if (playing) {
            playbackStartProgress = progress
            playbackStartMs = SystemClock.uptimeMillis()
        }
        applyProgress(notify = true)
    }

    fun getProgress(): Float = progress
    fun isPlaying(): Boolean = playing
    fun enableFollowCamera() {
        followCamera = true
        lastCameraUpdateMs = 0L
        // C1 — Recenter/fallback = kamera langsung ke posisi rider,
        // seperti recenter() controller 3D (bukan mengejar dari jauh).
        resetCameraSmoothing()
        applyProgress(notify = false)
    }

    /**
     * C4 — jeda/lanjutkan update peta 2D tanpa menghentikan ticker/sampler.
     * Dipakai Activity saat mode FLYOVER_3D aktif: view osmdroid tersembunyi
     * tidak lagi mengerjakan rute/marker/kamera, tapi `onSampleChanged`
     * tetap mengalir ke controller 3D. Saat kembali ke 2D (fallback),
     * panggil dengan `false` — rute/marker/kamera langsung mengejar posisi
     * saat ini (state basi dari sebelum jeda dibuang).
     */
    fun setMapUpdatesPaused(paused: Boolean) {
        if (mapUpdatesPaused == paused) return
        mapUpdatesPaused = paused
        if (!paused) {
            lastRouteIndex = -1
            lastCameraUpdateMs = 0L
            applyProgress(notify = true)
        }
    }

    /** C1 — buang state smoothing supaya kamera berikutnya langsung ke target. */
    private fun resetCameraSmoothing() {
        smoothedTarget = null
        smoothedBearing = null
    }

    /**
     * Fullscreen preview honors the recorded ride clock: 1x = true activity time,
     * 2x/5x/10x are literal playback multipliers. The small export-card preview stays
     * share-friendly but is deliberately slower than v3.0.5.
     *
     * C2/C9 — bila `realTimePlayback=true` (fullscreen, keputusan Edo),
     * durasi = durasi ride / kecepatan dari SATU sumber yang sama dengan
     * export MP4 (`ReplayExportOptions.realTimeDurationMs`). Bila false,
     * klip tetap 30/15/6/3 detik (perilaku lama, dipertahankan sebagai
     * fallback bila ada pemanggil lain yang menginginkan klip pendek).
     */
    fun previewClipDurationMs(): Long {
        val speed = options.speedMultiplier.coerceIn(1, 10)
        val source = ride?.activeDurationMs ?: 60_000L
        return if (realTimePlayback) {
            ReplayExportOptions.realTimeDurationMs(source, speed)
        } else {
            when (speed) {
                1 -> 30_000L
                2 -> 15_000L
                5 -> 6_000L
                else -> 3_000L
            }
        }
    }

    fun sourceElapsedMs(): Long {
        val r = ride ?: return 0L
        return (r.activeDurationMs * progress.toDouble()).toLong().coerceIn(0L, r.activeDurationMs)
    }

    fun play() {
        // C12 — ride yang tidak bisa diputar (durasi < 1 detik / < 2 titik)
        // tidak dijalankan; penolakan + pesan ke pengguna ada di Activity.
        if (ride == null || ride?.isPlayableForReplay() == false) return
        if (progress >= 1f) progress = 0f
        followCamera = true
        playing = true
        playbackStartProgress = progress
        playbackStartMs = SystemClock.uptimeMillis()
        choreographer.removeFrameCallback(frameCallback)
        choreographer.postFrameCallback(frameCallback)
        onPlayingChanged?.invoke(true)
    }

    fun pause() {
        if (!playing) return
        playing = false
        choreographer.removeFrameCallback(frameCallback)
        onPlayingChanged?.invoke(false)
    }

    fun toggle() = if (playing) pause() else play()

    fun stop() {
        playing = false
        choreographer.removeFrameCallback(frameCallback)
        progress = 0f
        lastRouteIndex = -1
        resetCameraSmoothing()
        applyProgress(notify = true)
        onPlayingChanged?.invoke(false)
    }

    fun resumeMap() = super.onResume()
    fun pauseMap() = super.onPause()

    private fun applyStyleZoom() {
        val zoom = when (options.mapStyle) {
            ReplayExportOptions.MapStyle.MAP_2D -> 15.4
            ReplayExportOptions.MapStyle.CINEMATIC -> 16.4
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 17.1
        }
        controller.setZoom(zoom)
        if (options.mapStyle == ReplayExportOptions.MapStyle.MAP_2D) setMapOrientation(0f)
    }

    private fun applyViewPerspective() {
        if (width <= 0 || height <= 0) {
            post { applyViewPerspective() }
            return
        }
        // Keep the map filling the whole viewport while adding perspective. The previous
        // 3D transform pivoted too low and translated downward, which collapsed the map
        // into a small trapezoid at the bottom and exposed a huge black area above it.
        cameraDistance = resources.displayMetrics.density * 12_000f
        pivotX = width / 2f
        pivotY = height * 0.72f
        when (options.mapStyle) {
            ReplayExportOptions.MapStyle.MAP_2D -> {
                rotationX = 0f
                scaleX = 1f
                scaleY = 1f
                translationY = 0f
            }
            ReplayExportOptions.MapStyle.CINEMATIC -> {
                rotationX = 14f
                scaleX = 1.08f
                scaleY = 1.18f
                translationY = -height * 0.015f
            }
            ReplayExportOptions.MapStyle.FLYOVER_3D -> {
                // Full-screen flyover: strong enough to read as perspective, but the map
                // stays oversized so the viewport never collapses into a tiny trapezoid.
                rotationX = 42f
                scaleX = 1.46f
                scaleY = 1.90f
                translationY = -height * 0.105f
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyViewPerspective()
    }

    private fun applyProgress(notify: Boolean) {
        val r = ride ?: return
        if (r.points.isEmpty()) return
        val sourceMs = sourceElapsedMs()
        val sample = TelemetrySampler.sample(r, sourceMs)
        // C4 — mode 3D: sample tetap dihitung dan callback di bawah tetap
        // dipanggil (controller 3D butuh sample), tapi semua kerja peta 2D
        // (rute, marker, kamera, invalidate) dijeda selama view tersembunyi.
        if (!mapUpdatesPaused) {
            applyMapProgress(r, sample)
            invalidate()
        }
        if (notify) {
            onProgressChanged?.invoke(progress)
            onSampleChanged?.invoke(sample, sourceMs)
        }
    }

    /** Bagian applyProgress yang menyentuh peta osmdroid (dijeda saat C4). */
    private fun applyMapProgress(r: RideRecord, sample: TelemetrySampler.Sample) {
        val idx = sample.index.coerceIn(0, r.points.lastIndex)
        val next = sample.nextIndex.coerceIn(0, r.points.lastIndex)
        val a = r.points[idx]
        val b = r.points[next]
        val lat = a.lat + (b.lat - a.lat) * sample.fraction
        val lng = a.lng + (b.lng - a.lng) * sample.fraction
        val current = GeoPoint(lat, lng)
        riderMarker.position = current
        riderMarker.setEnabled(true)

        val now = SystemClock.uptimeMillis()
        // B1 — DULU: tiap ≥66 ms, ArrayList<GeoPoint>(idx+2) dibangun ulang
        // dari 0..idx lalu setPoints() pada DUA polyline → O(n) per update,
        // O(n²) total. SEKARANG: append inkremental O(1) per titik baru
        // (Polyline.addPoint, osmdroid 6.1.20) + polyline ujung 2-titik
        // untuk posisi terinterpolasi. Rebuild penuh hanya sekali saat
        // playback mundur (scrub / stop / setProgress ke awal). Throttle
        // 66 ms tidak lagi diperlukan untuk rute (append sudah murah);
        // throttle kamera di bawah tetap dipertahankan.
        if (idx != lastRouteIndex || progress <= 0f || progress >= 1f) {
            if (progress <= 0f || idx + 1 < completedPointCount) {
                // Mundur / mulai dari awal: bangun ulang sekali.
                val completed = ArrayList<GeoPoint>(idx + 2)
                for (i in 0..idx) {
                    val p = r.points[i]
                    completed += GeoPoint(p.lat, p.lng)
                }
                completedGlow.setPoints(completed)
                completedRoute.setPoints(completed)
                completedPointCount = idx + 1
            } else {
                for (i in completedPointCount..idx) {
                    val p = r.points[i]
                    val gp = GeoPoint(p.lat, p.lng)
                    completedGlow.addPoint(gp)
                    completedRoute.addPoint(gp)
                }
                completedPointCount = idx + 1
            }
            lastRouteIndex = idx
            // Ujung: titik rute terakhir → posisi rider terinterpolasi.
            if (next > idx) {
                val tip = listOf(GeoPoint(r.points[idx].lat, r.points[idx].lng), current)
                completedTipGlow.setPoints(tip)
                completedTipRoute.setPoints(tip)
            } else {
                completedTipGlow.setPoints(emptyList())
                completedTipRoute.setPoints(emptyList())
            }
        }

        if (followCamera && (now - lastCameraUpdateMs >= 66L || progress <= 0f || progress >= 1f)) {
            updateCamera(r, sample, current)
            lastCameraUpdateMs = now
        }
    }

    private fun updateCamera(r: RideRecord, sample: TelemetrySampler.Sample, current: GeoPoint) {
        val idx = sample.index.coerceIn(0, r.points.lastIndex)
        val lookIndex = (idx + when (options.mapStyle) {
            ReplayExportOptions.MapStyle.MAP_2D -> 4
            ReplayExportOptions.MapStyle.CINEMATIC -> 32
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 78
        }).coerceAtMost(r.points.lastIndex)
        val look = r.points[lookIndex]
        val mix = when (options.mapStyle) {
            ReplayExportOptions.MapStyle.MAP_2D -> 0.0
            ReplayExportOptions.MapStyle.CINEMATIC -> 0.54
            ReplayExportOptions.MapStyle.FLYOVER_3D -> 0.72
        }
        // C1 — low-pass target kamera, SAMA seperti controller 3D
        // (α=0,16). Tanpa ini setCenter melompat instan tiap 66 ms dan
        // peta terlihat "membentak" saat GPS berisik / di tikungan.
        val rawTarget = GeoPoint(
            current.latitude + (look.lat - current.latitude) * mix,
            current.longitude + (look.lng - current.longitude) * mix
        )
        val smoothed = smoothedTarget
        val target = if (smoothed == null) rawTarget else GeoPoint(
            smoothed.latitude + (rawTarget.latitude - smoothed.latitude) * CAMERA_TARGET_ALPHA,
            smoothed.longitude + (rawTarget.longitude - smoothed.longitude) * CAMERA_TARGET_ALPHA
        )
        smoothedTarget = target
        controller.setCenter(target)

        if (options.mapStyle == ReplayExportOptions.MapStyle.MAP_2D) {
            setMapOrientation(0f)
        } else {
            // C13 — bila look-ahead < 5 m (rider diam / akhir ride), jangan
            // hitung bearing dari dua titik yang hampir sama (hanya noise
            // GPS) — pertahankan bearing terakhir yang valid. Bila belum
            // ada bearing valid sama sekali, jangan putar peta.
            val lookDistanceM = distanceMeters(
                current.latitude, current.longitude, look.lat, look.lng
            )
            val rawBearing = if (lookDistanceM >= MIN_LOOKAHEAD_DISTANCE_M) {
                bearingDegrees(current.latitude, current.longitude, look.lat, look.lng)
            } else {
                null
            }
            // C1 — low-pass bearing, SAMA seperti controller 3D (α=0,13,
            // smoothAngle menangani lilitan 0°/360°).
            val previousBearing = smoothedBearing
            val bearing = when {
                rawBearing == null -> previousBearing
                previousBearing == null -> rawBearing
                else -> smoothAngle(previousBearing, rawBearing, CAMERA_BEARING_ALPHA)
            }
            if (bearing != null) {
                smoothedBearing = bearing
                // Keep direction of travel toward the top of the screen.
                setMapOrientation((-bearing).toFloat())
            }
        }
    }

    /** C1 — low-pass sudut dengan penanganan lilitan 0°/360° (sama persis
     *  seperti `BuildingReplayMapController.smoothAngle`). */
    private fun smoothAngle(current: Double, target: Double, alpha: Double): Double {
        var delta = (target - current + 540.0) % 360.0 - 180.0
        if (abs(delta) < 0.02) delta = 0.0
        return (current + delta * alpha + 360.0) % 360.0
    }

    /** C13 — perkiraan jarak equirectangular; cukup untuk ambang meteran. */
    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1) * 111_320.0
        val dLng = Math.toRadians(lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return sqrt(dLat * dLat + dLng * dLng)
    }

    private fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLon)
        if (abs(x) + abs(y) < 1e-9) return 0.0
        return Math.toDegrees(atan2(y, x))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragged = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragged && dx * dx + dy * dy > dp(7f) * dp(7f)) {
                    dragged = true
                    followCamera = false
                }
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!dragged) {
                    onMapTap?.invoke()
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        choreographer.removeFrameCallback(frameCallback)
        playing = false
        super.onDetachedFromWindow()
    }

    companion object {
        // C1 — nilai low-pass kamera 2D, SAMA PERSIS dengan
        // BuildingReplayMapController.update(): target α=0,16; bearing
        // α=0,13 (smoothAngle). Jangan ubah satu sisi saja — keduanya
        // harus tetap sama supaya rasa kamera 2D dan 3D konsisten.
        private const val CAMERA_TARGET_ALPHA = 0.16
        private const val CAMERA_BEARING_ALPHA = 0.13
        // C13 — look-ahead di bawah ini dianggap "rider diam / akhir
        // ride": bearing ditahan, bukan dihitung dari noise GPS.
        // Aman untuk rider bergerak: look-ahead 32 titik (Cinematic)
        // pada 1 Hz ≈ 27 m bahkan saat lari pelan 3 km/j, dan 78 titik
        // (flyover 2D) jauh lebih besar lagi.
        private const val MIN_LOOKAHEAD_DISTANCE_M = 5.0
    }
}
