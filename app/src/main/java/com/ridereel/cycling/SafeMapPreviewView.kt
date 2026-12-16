package com.ridereel.cycling

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline

/**
 * Real interactive OSM map used by Record, Tracking, Route Planner and Summary.
 *
 * This class deliberately keeps the old SafeMapPreviewView API so the UI rebuild can
 * switch from the old fake canvas preview to a real map without rewriting every screen.
 */
class SafeMapPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : MapView(context, attrs) {

    private var basemapMode: SicBasemap.Mode = SicBasemap.Mode.STANDARD
    private val livePoints = mutableListOf<GeoPoint>()
    private val guidePoints = mutableListOf<GeoPoint>()
    private var currentPoint: GeoPoint? = null
    private var hasCenteredOnce = false
    // B2 — animateTo per fix GPS (1 Hz) me-restart animasi kamera terus-menerus.
    // Kamera hanya dianimasikan ulang bila sudah lewat interval ini sejak
    // animasi terakhir (fix pertama selalu langsung). Di antaranya, marker
    // tetap bergerak tiap fix lewat invalidate() di bawah.
    private var lastCameraAnimateMs = 0L
    private var followUser = true
    private var movedByUser = false
    private var downX = 0f
    private var downY = 0f
    private var mapTapListener: ((Double, Double) -> Unit)? = null

    private val guideShadow = Polyline().apply {
        outlinePaint.color = Color.WHITE
        outlinePaint.strokeWidth = dp(8f)
        setPoints(emptyList())
    }
    private val guideLine = Polyline().apply {
        outlinePaint.color = Color.rgb(70, 130, 200)
        outlinePaint.strokeWidth = dp(4.5f)
        setPoints(emptyList())
    }
    // Pola Strava: outline putih lebar di bawah, inti oranye #FC4C02 di atas.
    private val liveShadow = Polyline().apply {
        outlinePaint.color = Color.WHITE
        outlinePaint.strokeWidth = dp(11f)
        setPoints(emptyList())
    }
    private val liveLine = Polyline().apply {
        outlinePaint.color = SicBasemap.ROUTE_ORANGE
        outlinePaint.strokeWidth = dp(6.5f)
        setPoints(emptyList())
    }

    private val locationMarker = Marker(this).apply {
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        icon = AppCompatResources.getDrawable(context, R.drawable.location_dot)
        title = "Posisi"
    }

    private val mapEventsOverlay = MapEventsOverlay(object : MapEventsReceiver {
        override fun singleTapConfirmedHelper(point: GeoPoint): Boolean {
            mapTapListener?.invoke(point.latitude, point.longitude)
            return mapTapListener != null
        }

        override fun longPressHelper(p: GeoPoint): Boolean = false
    })

    init {
        Configuration.getInstance().userAgentValue = context.packageName
        basemapMode = SicBasemap.loadMode(context)
        applyBasemap()
        setMultiTouchControls(true)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        setMinZoomLevel(3.0)
        setMaxZoomLevel(20.0)
        setUseDataConnection(true)
        setTilesScaledToDpi(true)
        setBackgroundColor(Color.rgb(238, 242, 236))
        controller.setZoom(16.5)

        overlays.add(guideShadow)
        overlays.add(guideLine)
        overlays.add(liveShadow)
        overlays.add(liveLine)
        overlays.add(locationMarker)
        overlays.add(mapEventsOverlay)
        // Kontrol layer/atribusi TIDAK boleh jadi child MapView: osmdroid
        // mengonversi LayoutParams asing menjadi MapView.LayoutParams
        // dengan geoPoint=null, lalu MapView.onLayout memanggil
        // Projection.toPixels(null) -> NullPointerException (crash 3.4.1
        // saat tombol Rekam ditekan). Kontrol dipasang ke parent peta
        // setelah attach (lihat onAttachedToWindow).
    }

    private var basemapControlsAttached = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!basemapControlsAttached) {
            basemapControlsAttached = runCatching { addBasemapControls() }
                .getOrDefault(false)
        }
    }

    private lateinit var layerButton: TextView
    private lateinit var attributionLabel: TextView

    /** Standar = OSM muted terang ala Strava; Satelit = EOX Sentinel-2. */
    private fun applyBasemap() {
        if (basemapMode == SicBasemap.Mode.SATELLITE) {
            setTileSource(SicBasemap.satelliteTileSource())
            overlayManager.tilesOverlay.setColorFilter(null)
            setMaxZoomLevel(19.0)
        } else {
            setTileSource(TileSourceFactory.MAPNIK)
            overlayManager.tilesOverlay.setColorFilter(SicBasemap.mutedTileFilter())
            setMaxZoomLevel(20.0)
        }
        if (::attributionLabel.isInitialized) {
            attributionLabel.text = SicBasemap.attribution(basemapMode)
        }
        if (::layerButton.isInitialized) {
            layerButton.text = if (basemapMode == SicBasemap.Mode.SATELLITE) "Standar" else "Satelit"
        }
        invalidate()
    }

    fun toggleBasemap() {
        basemapMode = if (basemapMode == SicBasemap.Mode.SATELLITE)
            SicBasemap.Mode.STANDARD else SicBasemap.Mode.SATELLITE
        SicBasemap.saveMode(context, basemapMode)
        applyBasemap()
    }

    private fun addBasemapControls(): Boolean {
        layerButton = TextView(context).apply {
            textSize = 12f
            setTextColor(Color.rgb(17, 17, 17))
            setPadding(dp(12f).toInt(), dp(7f).toInt(), dp(12f).toInt(), dp(7f).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18f)
                setColor(Color.argb(235, 255, 255, 255))
            }
            elevation = dp(4f)
            setOnClickListener { toggleBasemap() }
        }
        attributionLabel = TextView(context).apply {
            textSize = 9f
            setTextColor(Color.argb(200, 40, 40, 40))
            setPadding(dp(6f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(2f).toInt())
            setBackgroundColor(Color.argb(140, 255, 255, 255))
        }
        // Pasang ke PARENT peta (bukan child MapView — lihat catatan crash
        // di init). Parent FrameLayout (Rekam/Tracking/Detail) memakai
        // gravity; ConstraintLayout (Route Planner) memakai constraint ke
        // peta ini. Parent lain: lewati kontrol, peta tetap jalan.
        val host = parent as? android.view.ViewGroup ?: return false
        when (host) {
            is FrameLayout -> {
                // Di bawah baris tombol atas peta: Rekam punya tombol perangkat
                // dan Tracking tombol recenter di kanan-atas (44dp, margin
                // 12dp). Tombol layer di margin 10dp akan menimpa dan
                // memblokir klik keduanya, jadi turunkan ke 64dp.
                host.addView(layerButton, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { topMargin = dp(64f).toInt(); marginEnd = dp(10f).toInt() })
                host.addView(attributionLabel, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ))
            }
            is androidx.constraintlayout.widget.ConstraintLayout -> {
                if (id == android.view.View.NO_ID) return false
                host.addView(layerButton,
                    androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topToTop = this@SafeMapPreviewView.id
                        endToEnd = this@SafeMapPreviewView.id
                        topMargin = dp(10f).toInt(); marginEnd = dp(10f).toInt()
                    })
                host.addView(attributionLabel,
                    androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomToBottom = this@SafeMapPreviewView.id
                        startToStart = this@SafeMapPreviewView.id
                    })
            }
            else -> return false
        }
        applyBasemap()
        return true
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    fun setOnMapTapListener(listener: ((Double, Double) -> Unit)?) {
        mapTapListener = listener
    }

    fun setRide(value: RideRecord?) {
        if (value == null || value.points.size < 2) {
            clearLiveRoute()
            return
        }
        setCustomPoints(value.points.map { it.lat to it.lng })
        fitRoute(value.points.map { GeoPoint(it.lat, it.lng) })
    }

    fun setCurrentLocation(lat: Double, lng: Double) {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return
        val point = GeoPoint(lat, lng)
        currentPoint = point
        locationMarker.position = point
        locationMarker.setEnabled(true)
        if (!hasCenteredOnce || followUser) {
            val now = SystemClock.uptimeMillis()
            if (!hasCenteredOnce) {
                controller.setZoom(17.2)
                controller.animateTo(point)
                hasCenteredOnce = true
                lastCameraAnimateMs = now
            } else if (now - lastCameraAnimateMs >= CAMERA_ANIMATE_MIN_INTERVAL_MS) {
                // B2: throttle animateTo (dulu tiap fix 1 Hz). Jeda 2 detik
                // memberi animasi sebelumnya waktu selesai; kamera tetap
                // mengikuti karena target tiap animasi adalah fix terbaru.
                controller.animateTo(point)
                lastCameraAnimateMs = now
            }
        }
        invalidate()
    }

    fun appendLivePoint(lat: Double, lng: Double) {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return
        val point = GeoPoint(lat, lng)
        val previous = livePoints.lastOrNull()
        if (previous == null || previous.distanceToAsDouble(point) >= 1.8) {
            livePoints += point
            // B2: append inkremental O(1) — Polyline.addPoint() sudah
            // menandai ulang proyeksi (osmdroid 6.1.20, LinearRing).
            // Dulu setPoints(livePoints.toList()) menyalin SELURUH list
            // (dua polyline) tiap fix → O(n²) selama ride.
            liveShadow.addPoint(point)
            liveLine.addPoint(point)
        }
        setCurrentLocation(lat, lng)
        invalidate()
    }

    /** Route selected in the planner. It is shown thinner behind the ridden track. */
    fun setGuidePoints(points: List<Pair<Double, Double>>) {
        guidePoints.clear()
        guidePoints += points.mapNotNull { (lat, lng) ->
            if (lat in -90.0..90.0 && lng in -180.0..180.0) GeoPoint(lat, lng) else null
        }
        guideShadow.setPoints(guidePoints.toList())
        guideLine.setPoints(guidePoints.toList())
        invalidate()
    }

    /** Kept for RoutePlanner/Summary compatibility. */
    fun setCustomPoints(points: List<Pair<Double, Double>>) {
        livePoints.clear()
        livePoints += points.mapNotNull { (lat, lng) ->
            if (lat in -90.0..90.0 && lng in -180.0..180.0) GeoPoint(lat, lng) else null
        }
        liveShadow.setPoints(livePoints.toList())
        liveLine.setPoints(livePoints.toList())
        if (livePoints.isNotEmpty()) {
            currentPoint = livePoints.last()
            locationMarker.position = livePoints.last()
            locationMarker.setEnabled(true)
        }
        invalidate()
    }

    fun clearLiveRoute() {
        livePoints.clear()
        liveShadow.setPoints(emptyList())
        liveLine.setPoints(emptyList())
        invalidate()
    }

    fun clearGuideRoute() {
        guidePoints.clear()
        guideShadow.setPoints(emptyList())
        guideLine.setPoints(emptyList())
        invalidate()
    }

    fun clearCurrentLocation() {
        currentPoint = null
        locationMarker.setEnabled(false)
        invalidate()
    }

    fun recenter(zoom: Double = 17.4) {
        followUser = true
        movedByUser = false
        currentPoint?.let {
            controller.setZoom(zoom)
            controller.animateTo(it)
        }
    }

    fun fitRoute(points: List<GeoPoint>) {
        if (points.isEmpty()) return
        if (points.size == 1) {
            controller.setZoom(17.0)
            controller.animateTo(points.first())
            return
        }
        post {
            runCatching {
                val north = points.maxOf { it.latitude }
                val south = points.minOf { it.latitude }
                val east = points.maxOf { it.longitude }
                val west = points.minOf { it.longitude }
                zoomToBoundingBox(org.osmdroid.util.BoundingBox(north, east, south, west), true, dp(44f).toInt())
            }.onFailure {
                controller.setZoom(15.5)
                controller.animateTo(points[points.size / 2])
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Map sits inside a vertical ScrollView on the Record screen. Keep the parent
                // from stealing the gesture so pinch/zoom/pan works like a real map.
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = ev.x
                downY = ev.y
                movedByUser = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!movedByUser && dx * dx + dy * dy > dp(8f) * dp(8f)) {
                    movedByUser = true
                    followUser = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    companion object {
        // B2: jeda minimum antar animasi kamera follow (lihat setCurrentLocation).
        private const val CAMERA_ANIMATE_MIN_INTERVAL_MS = 2_000L
    }
}
