package com.ridereel.cycling

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.abs

/**
 * True vector-map 3D replay surface.
 *
 * Unlike the old osmdroid "tilt" trick, this uses MapLibre fill-extrusion layers
 * backed by OpenFreeMap/OpenMapTiles building-height data, so buildings are real
 * extruded geometry. It is intentionally isolated from recording/tracking so the
 * stable GPS path is untouched.
 */
class BuildingReplayMapController(
    private val mapView: MapView
) {
    private var map: MapLibreMap? = null
    private var ride: RideRecord? = null
    private var routeSource: GeoJsonSource? = null
    private var completedSource: GeoJsonSource? = null
    private var riderSource: GeoJsonSource? = null
    private var ready = false
    private var pendingSample: TelemetrySampler.Sample? = null
    private var smoothedTarget: LatLng? = null
    private var smoothedBearing: Double? = null
    private var lastCameraPushMs = 0L
    // B1 — layer rute-selesai dipegang agar progresnya bisa digerakkan
    // lewat line-gradient (bukan rebuild GeoJSON tiap update).
    private var completedGlowLayer: LineLayer? = null
    private var completedCasingLayer: LineLayer? = null
    private var satelliteOn = false
    private var currentStyle: Style? = null
    private var completedLayer: LineLayer? = null
    // Progres gradient terakhir yang dipasang; -1 = belum pernah dipasang.
    private var lastGradientProgress = -1f
    private var latestSample: TelemetrySampler.Sample? = null

    // A1 — style 3D dimuat dari server remote (OpenFreeMap) dan bisa gagal
    // (offline / server lambat/down). Tanpa listener + timeout + retry,
    // `ready` tetap false selamanya dan pengguna hanya melihat layar hitam.
    // Activity memakai callback ini untuk indikator loading dan fallback 2D.
    var onStyleLoadingChanged: ((Boolean) -> Unit)? = null
    var onStyleLoadFailed: ((String?) -> Unit)? = null
    // A4 — dipanggil sekali saat gesture pengguna menjeda follow kamera.
    var onFollowPaused: (() -> Unit)? = null
    private var followCamera = true
    private var cancelled = false
    private var styleLoadAttempts = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    // Hanya berlaku selama style BELUM siap: kegagalan setelah `ready`
    // (mis. satu tile gagal) bukan kegagalan total dan diabaikan.
    private val styleFailListener = MapView.OnDidFailLoadingMapListener { errorMessage ->
        if (!ready && !cancelled) onStyleLoadAttemptFailed(errorMessage)
    }
    private val styleLoadTimeoutRunnable = Runnable {
        if (!ready && !cancelled) onStyleLoadAttemptFailed("timeout")
    }
    private val cameraMoveStartedListener =
        MapLibreMap.OnCameraMoveStartedListener { reason ->
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE && followCamera) {
                followCamera = false
                Log.i(TAG, "Follow kamera 3D dijeda oleh gesture pengguna")
                onFollowPaused?.invoke()
            }
        }

    fun bind(ride: RideRecord) {
        this.ride = ride
        cancelled = false
        followCamera = true
        mapView.visibility = View.VISIBLE
        // Daftarkan SEBELUM getMapAsync/setStyle supaya kegagalan awal
        // (style JSON tidak terunduh) tidak lolos tanpa terpantau.
        mapView.addOnDidFailLoadingMapListener(styleFailListener)
        onStyleLoadingChanged?.invoke(true)
        mapView.getMapAsync { mapLibreMap ->
            if (cancelled) return@getMapAsync
            map = mapLibreMap
            mapLibreMap.uiSettings.apply {
                isCompassEnabled = false
                isAttributionEnabled = true
                isLogoEnabled = false
                isRotateGesturesEnabled = true
                isTiltGesturesEnabled = true
                isZoomGesturesEnabled = true
                isScrollGesturesEnabled = true
            }
            loadStyle(mapLibreMap, ride)
        }
    }

    private fun loadStyle(mapLibreMap: MapLibreMap, ride: RideRecord) {
        if (cancelled) return
        styleLoadAttempts++
        mainHandler.removeCallbacks(styleLoadTimeoutRunnable)
        mainHandler.postDelayed(styleLoadTimeoutRunnable, STYLE_LOAD_TIMEOUT_MS)
        mapLibreMap.setStyle(Style.Builder().fromUri(OPENFREE_STYLE)) { style ->
            if (cancelled) return@setStyle
            mainHandler.removeCallbacks(styleLoadTimeoutRunnable)
            mapView.removeOnDidFailLoadingMapListener(styleFailListener)
            currentStyle = style
            installBuildings(style)
            installRideLayers(style, ride)
            if (SicBasemap.loadMode(mapView.context) == SicBasemap.Mode.SATELLITE) {
                setSatellite(true)
            }
            ready = true
            val first = ride.points.firstOrNull()
            if (first != null) {
                mapLibreMap.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(first.lat, first.lng))
                    .zoom(16.7)
                    .tilt(58.0)
                    .bearing(0.0)
                    .padding(0.0, CAMERA_PADDING_TOP, 0.0, CAMERA_PADDING_BOTTOM)
                    .build()
            }
            // Daftarkan SETELAH kamera awal dipasang, supaya penempatan
            // awal itu sendiri tidak pernah ditafsir sebagai gesture.
            mapLibreMap.addOnCameraMoveStartedListener(cameraMoveStartedListener)
            onStyleLoadingChanged?.invoke(false)
            pendingSample?.let { update(it) }
            pendingSample = null
        }
    }

    /**
     * A1 — satu percobaan gagal-muat style (listener gagal ATAU timeout
     * 10 detik tanpa kabar). Dicoba ulang SATU kali (mis. jaringan sempat
     * putus sesaat); bila tetap gagal, beri tahu Activity lewat
     * [onStyleLoadFailed] agar ia jatuh kembali ke preview osmdroid 2D.
     */
    private fun onStyleLoadAttemptFailed(errorMessage: String?) {
        if (ready || cancelled) return
        Log.w(TAG, "Gagal memuat style 3D (percobaan $styleLoadAttempts): $errorMessage")
        mainHandler.removeCallbacks(styleLoadTimeoutRunnable)
        val mapLibreMap = map
        val currentRide = ride
        if (styleLoadAttempts < MAX_STYLE_LOAD_ATTEMPTS && mapLibreMap != null && currentRide != null) {
            Log.i(TAG, "Mencoba memuat ulang style 3D (percobaan ${styleLoadAttempts + 1})")
            loadStyle(mapLibreMap, currentRide)
        } else {
            mapView.removeOnDidFailLoadingMapListener(styleFailListener)
            onStyleLoadingChanged?.invoke(false)
            onStyleLoadFailed?.invoke(errorMessage)
        }
    }

    /**
     * Batalkan pekerjaan async yang tertunda (celah lifecycle C17, seperlunya
     * saja di sini): callback getMapAsync / setStyle / timeout tidak boleh
     * menyentuh Activity yang sudah hancur. Dipanggil Activity di onDestroy,
     * sebelum MapView.onDestroy().
     */
    fun cancel() {
        cancelled = true
        mainHandler.removeCallbacks(styleLoadTimeoutRunnable)
        mapView.removeOnDidFailLoadingMapListener(styleFailListener)
        map?.removeOnCameraMoveStartedListener(cameraMoveStartedListener)
        onStyleLoadingChanged = null
        onStyleLoadFailed = null
        onFollowPaused = null
    }

    fun update(sample: TelemetrySampler.Sample) {
        if (cancelled) return
        latestSample = sample
        if (!ready) {
            pendingSample = sample
            return
        }
        val r = ride ?: return
        if (r.points.isEmpty()) return
        val idx = sample.index.coerceIn(0, r.points.lastIndex)
        val nextIdx = sample.nextIndex.coerceIn(0, r.points.lastIndex)
        val a = r.points[idx]
        val b = r.points[nextIdx]
        val lat = a.lat + (b.lat - a.lat) * sample.fraction
        val lng = a.lng + (b.lng - a.lng) * sample.fraction

        val now = android.os.SystemClock.uptimeMillis()

        // B1 — DULU: tiap ≥48 ms, ArrayList<Point>(idx+2) dibangun ulang dari
        // 0..idx lalu completedSource.setGeoJson(LineString) → serialisasi
        // ulang SELURUH rute selesai tiap push (O(n) per update, O(n²)
        // total). SEKARANG: COMPLETED_SOURCE berisi SATU LineString statis
        // (rute penuh, dipasang sekali di installRideLayers) dan progres
        // digerakkan oleh line-gradient + line-progress — satu properti
        // O(1) per update, tanpa serialisasi GeoJSON sama sekali. Hanya
        // diperbarui bila progres bergerak ≥ 0,2% (atau mencapai akhir),
        // supaya setProperties tidak dipanggil tiap frame ticker 16 ms.
        val denom = r.points.lastIndex.coerceAtLeast(1)
        val routeProgress = ((idx + sample.fraction) / denom).toFloat().coerceIn(0f, 1f)
        if (lastGradientProgress < 0f ||
            abs(routeProgress - lastGradientProgress) >= ROUTE_PROGRESS_MIN_DELTA ||
            routeProgress >= 1f || routeProgress <= 0f
        ) {
            // abs() — progres bisa mundur (scrub / mulai dari awal),
            // gradient harus ikut mundur, bukan hanya maju.
            applyCompletedProgress(routeProgress)
            lastGradientProgress = routeProgress
        }
        riderSource?.setGeoJson(Point.fromLngLat(lng, lat))

        // Look farther ahead, then low-pass both target and bearing. This removes the
        // left/right snapping that happened when GPS samples were noisy or densely packed.
        val lookIndex = (idx + 72).coerceAtMost(r.points.lastIndex)
        val look = r.points[lookIndex]
        val rawBearing = bearingDegrees(lat, lng, look.lat, look.lng)
        val rawTarget = LatLng(
            lat + (look.lat - lat) * 0.54,
            lng + (look.lng - lng) * 0.54
        )
        val smooth = smoothedTarget
        val alpha = 0.16
        val target = if (smooth == null) rawTarget else LatLng(
            smooth.latitude + (rawTarget.latitude - smooth.latitude) * alpha,
            smooth.longitude + (rawTarget.longitude - smooth.longitude) * alpha
        )
        smoothedTarget = target

        val previousBearing = smoothedBearing
        val bearing = if (previousBearing == null) rawBearing else smoothAngle(previousBearing, rawBearing, 0.13)
        smoothedBearing = bearing

        val dynamicZoom = when {
            sample.speedKmh >= 38.0 -> 16.15
            sample.speedKmh >= 25.0 -> 16.35
            sample.speedKmh >= 14.0 -> 16.55
            else -> 16.72
        }

        // Do not enqueue a new camera animation every 16 ms. 80 ms cadence + a longer
        // ease duration overlaps smoothly and looks like a stabilized gimbal follow.
        // A4: saat pengguna mengambil alih kamera (gesture), rute + penanda
        // tetap diperbarui di atas, tapi kamera TIDAK ditarik kembali ke
        // target follow sampai Recenter ditekan.
        if (followCamera && (now - lastCameraPushMs >= 80L || idx >= r.points.lastIndex)) {
            map?.easeCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder()
                        .target(target)
                        .zoom(dynamicZoom)
                        .tilt(61.0)
                        .bearing(bearing)
                        .padding(0.0, CAMERA_PADDING_TOP, 0.0, CAMERA_PADDING_BOTTOM)
                        .build()
                ),
                340
            )
            lastCameraPushMs = now
        }
    }

    /** Layer satelit EOX di bawah label positron; rute tetap di atas. */
    fun setSatellite(on: Boolean) {
        satelliteOn = on
        val style = currentStyle ?: return
        if (on) {
            if (style.getSource(SATELLITE_SOURCE) == null) {
                style.addSource(
                    org.maplibre.android.style.sources.RasterSource(
                        SATELLITE_SOURCE,
                        org.maplibre.android.style.sources.TileSet(
                            "2.0.0", SicBasemap.SATELLITE_TILE_URL
                        ).apply {
                            attribution = SicBasemap.ATTRIBUTION_SATELLITE
                            maxZoom = SicBasemap.SATELLITE_MAX_ZOOM.toFloat()
                        },
                        256
                    )
                )
            }
            if (style.getLayer(SATELLITE_LAYER) == null) {
                val layer = org.maplibre.android.style.layers.RasterLayer(
                    SATELLITE_LAYER, SATELLITE_SOURCE
                )
                val firstSymbol = style.layers.firstOrNull {
                    it is org.maplibre.android.style.layers.SymbolLayer
                }?.id
                if (firstSymbol != null) style.addLayerBelow(layer, firstSymbol)
                else style.addLayer(layer)
            } else {
                style.getLayer(SATELLITE_LAYER)?.setProperties(
                    PropertyFactory.visibility(org.maplibre.android.style.layers.Property.VISIBLE)
                )
            }
        } else {
            style.getLayer(SATELLITE_LAYER)?.setProperties(
                PropertyFactory.visibility(org.maplibre.android.style.layers.Property.NONE)
            )
        }
    }

    fun isSatelliteOn(): Boolean = satelliteOn

    fun recenter() {
        val sample = latestSample ?: return
        // Kembalikan follow kamera 3D (A4) + reset smoothing supaya kamera
        // langsung melompat ke posisi ride, bukan mengejar dari posisi lama.
        followCamera = true
        smoothedTarget = null
        smoothedBearing = null
        lastCameraPushMs = 0L
        update(sample)
    }

    private fun smoothAngle(current: Double, target: Double, alpha: Double): Double {
        var delta = (target - current + 540.0) % 360.0 - 180.0
        if (abs(delta) < 0.02) delta = 0.0
        return (current + delta * alpha + 360.0) % 360.0
    }

    fun setVisible(visible: Boolean) {
        mapView.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun installBuildings(style: Style) {
        // OpenFreeMap's OpenMapTiles source contains render_height/render_min_height.
        // Buildings fade in from z15 and are fully extruded from z16 upward.
        if (style.getLayer(BUILDING_LAYER) != null) return
        // A5: style remote bisa berubah; tanpa source ini, layer extrusion
        // akan gagal. Lewati gedung (dengan log), jangan throw — peta 2D
        // + rute tetap tampil.
        if (style.getSource(BASE_SOURCE) == null) {
            Log.w(TAG, "Source \"$BASE_SOURCE\" tidak ada di style — gedung 3D dilewati")
            return
        }
        val buildings = FillExtrusionLayer(BUILDING_LAYER, BASE_SOURCE).apply {
            sourceLayer = "building"
            minZoom = 14.7f
            setFilter(
                Expression.all(
                    Expression.has("render_height"),
                    Expression.has("render_min_height")
                )
            )
            setProperties(
                PropertyFactory.fillExtrusionColor(Color.rgb(226, 228, 226)),
                PropertyFactory.fillExtrusionHeight(Expression.get("render_height")),
                PropertyFactory.fillExtrusionBase(Expression.get("render_min_height")),
                PropertyFactory.fillExtrusionOpacity(0.94f)
            )
        }
        // Put buildings below labels where possible; otherwise append safely.
        val firstSymbol = style.layers.firstOrNull { it is org.maplibre.android.style.layers.SymbolLayer }?.id
        if (firstSymbol != null) style.addLayerBelow(buildings, firstSymbol) else style.addLayer(buildings)
    }

    private fun installRideLayers(style: Style, ride: RideRecord) {
        val allPoints = ride.points.map { Point.fromLngLat(it.lng, it.lat) }
        routeSource = GeoJsonSource(ROUTE_SOURCE, LineString.fromLngLats(allPoints)).also(style::addSource)
        // B1 — COMPLETED_SOURCE berisi SATU LineString statis (rute penuh)
        // yang dipasang sekali di sini. Progres rute-selesai TIDAK lagi
        // dibangun ulang per update; ia digerakkan oleh line-gradient
        // (lihat applyCompletedProgress). Rute yang belum dilalui dibuat
        // transparan oleh gradient, jadi tampilannya sama seperti dulu
        // (hanya bagian selesai yang berwarna oranye).
        completedSource = GeoJsonSource(COMPLETED_SOURCE, LineString.fromLngLats(allPoints)).also(style::addSource)
        riderSource = GeoJsonSource(RIDER_SOURCE, allPoints.firstOrNull()).also(style::addSource)

        // Flyover gaya Strava: rute di depan penanda belum digambar;
        // hanya jejak selesai (gradient di bawah) yang tampil.
        completedCasingLayer = LineLayer(COMPLETED_CASING_LAYER, COMPLETED_SOURCE).withProperties(
            PropertyFactory.lineColor(Color.WHITE),
            PropertyFactory.lineWidth(10f),
            PropertyFactory.lineCap("round"),
            PropertyFactory.lineJoin("round"),
            PropertyFactory.lineGradient(completedGradient(0f, Color.WHITE))
        ).also { style.addLayer(it) }
        completedGlowLayer = LineLayer(COMPLETED_GLOW_LAYER, COMPLETED_SOURCE).withProperties(
            PropertyFactory.lineColor(SicBasemap.ROUTE_ORANGE),
            PropertyFactory.lineWidth(12f),
            PropertyFactory.lineBlur(3.2f),
            PropertyFactory.lineCap("round"),
            PropertyFactory.lineJoin("round"),
            PropertyFactory.lineGradient(completedGradient(0f, SicBasemap.ROUTE_ORANGE))
        ).also { style.addLayer(it) }
        completedLayer = LineLayer(COMPLETED_LAYER, COMPLETED_SOURCE).withProperties(
            PropertyFactory.lineColor(SicBasemap.ROUTE_ORANGE),
            PropertyFactory.lineWidth(6f),
            PropertyFactory.lineCap("round"),
            PropertyFactory.lineJoin("round"),
            PropertyFactory.lineGradient(completedGradient(0f, SicBasemap.ROUTE_ORANGE))
        ).also { style.addLayer(it) }
        style.addLayer(
            CircleLayer(RIDER_HALO_LAYER, RIDER_SOURCE).withProperties(
                PropertyFactory.circleRadius(12f),
                PropertyFactory.circleColor(Color.argb(105, 255, 120, 0)),
                PropertyFactory.circleBlur(.35f)
            )
        )
        style.addLayer(
            CircleLayer(RIDER_LAYER, RIDER_SOURCE).withProperties(
                PropertyFactory.circleRadius(6.5f),
                PropertyFactory.circleColor(Color.rgb(255, 92, 0)),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor(Color.WHITE)
            )
        )
    }

    /**
     * B1 — gerakkan progres rute-selesai tanpa menyentuh GeoJSON.
     * Gradient: oranye penuh dari 0 sampai [progress], transparan sesudahnya.
     * Dua stop yang sama di [progress] membuat transisi tajam (bukan luntur),
     * jadi ujung garis selesai tetap tegas seperti dulu. line-color yang
     * dipasang di installRideLayers dipertahankan sebagai fallback bila
     * gradient tidak dievaluasi — tampilannya saat itu rute penuh oranye,
     * yang langsung terlihat saat uji FASE 4 (bukan gagal diam-diam).
     * API terverifikasi dari AAR MapLibre 13.6.1: PropertyFactory.lineGradient,
     * Expression.interpolate/linear/lineProgress/stop/color.
     */
    private fun applyCompletedProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        completedCasingLayer?.setProperties(
            PropertyFactory.lineGradient(completedGradient(p, Color.WHITE))
        )
        completedGlowLayer?.setProperties(
            PropertyFactory.lineGradient(completedGradient(p, SicBasemap.ROUTE_ORANGE))
        )
        completedLayer?.setProperties(
            PropertyFactory.lineGradient(completedGradient(p, SicBasemap.ROUTE_ORANGE))
        )
    }

    private fun completedGradient(progress: Float, color: Int): Expression {
        val p = progress.coerceIn(0f, 1f)
        return Expression.interpolate(
            Expression.linear(),
            Expression.lineProgress(),
            Expression.stop(0f, Expression.color(color)),
            Expression.stop(p, Expression.color(color)),
            Expression.stop(p, Expression.color(Color.TRANSPARENT)),
            Expression.stop(1f, Expression.color(Color.TRANSPARENT))
        )
    }

    private fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    companion object {
        private const val TAG = "BuildingReplay3D"
        // A1: style remote dianggap gagal bila belum siap dalam 10 detik;
        // total maksimal 2 percobaan (awal + 1 ulangan) sebelum fallback 2D.
        private const val STYLE_LOAD_TIMEOUT_MS = 10_000L
        private const val MAX_STYLE_LOAD_ATTEMPTS = 2
        // A6: SATU padding kamera untuk posisi awal dan follow. Dipakai nilai
        // follow (top 92, bottom 330) karena itu framing steady-state selama
        // replay; kamera awal yang sama menghilangkan lompatan di update pertama.
        private const val CAMERA_PADDING_TOP = 92.0
        private const val CAMERA_PADDING_BOTTOM = 330.0
        // B1: progres gradient hanya diperbarui bila bergerak ≥ 0,2%
        // (atau mencapai 0/1) — setProperties tiap frame ticker 16 ms
        // tidak diperlukan karena perubahannya tidak terlihat.
        private const val ROUTE_PROGRESS_MIN_DELTA = 0.002f
        private const val OPENFREE_STYLE = SicBasemap.MAPLIBRE_STANDARD_STYLE
        private const val BASE_SOURCE = "openmaptiles"
        private const val BUILDING_LAYER = "sic-building-3d"
        private const val ROUTE_SOURCE = "sic-route-source"
        private const val COMPLETED_SOURCE = "sic-completed-source"
        private const val RIDER_SOURCE = "sic-rider-source"
        private const val ROUTE_GLOW_LAYER = "sic-route-glow"
        private const val ROUTE_LAYER = "sic-route"
        private const val COMPLETED_GLOW_LAYER = "sic-completed-glow"
        private const val COMPLETED_CASING_LAYER = "sic-completed-casing"
        private const val SATELLITE_SOURCE = "sic-satellite-source"
        private const val SATELLITE_LAYER = "sic-satellite"
        private const val COMPLETED_LAYER = "sic-completed"
        private const val RIDER_HALO_LAYER = "sic-rider-halo"
        private const val RIDER_LAYER = "sic-rider"
    }
}
