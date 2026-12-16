package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.content.Intent
import androidx.appcompat.widget.PopupMenu
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.view.View
import android.widget.Toast
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import androidx.appcompat.app.AppCompatActivity

class ReplayPreviewActivity : AppCompatActivity() {
    private lateinit var preview: ReplayPreviewView
    private lateinit var buildingMapView: MapView
    private var building3d: BuildingReplayMapController? = null
    private lateinit var playPause: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var timeText: TextView
    private lateinit var rideTitle: TextView
    private lateinit var telemetryText: TextView
    // A1: indikator "Memuat peta 3D…" — hanya dipakai di mode FLYOVER_3D.
    private lateinit var buildingMapLoading: View
    private lateinit var speedButtons: Map<Int, TextView>
    private var logo: Bitmap? = null
    private var ride: RideRecord? = null
    private lateinit var options: ReplayExportOptions
    private var scrubbing = false
    // Kontrol kapsul bawah menghilang otomatis saat replay jalan (gaya
    // Strava); ketuk layar untuk memunculkan lagi.
    private lateinit var replayControls: View
    private val controlsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideControls = Runnable {
        if (::replayControls.isInitialized && !scrubbing) {
            replayControls.animate().alpha(0f).setDuration(350)
                .withEndAction { replayControls.visibility = View.INVISIBLE }.start()
        }
    }
    private fun showControls(autoHide: Boolean = true) {
        if (!::replayControls.isInitialized) return
        controlsHandler.removeCallbacks(hideControls)
        replayControls.visibility = View.VISIBLE
        replayControls.animate().alpha(1f).setDuration(200).start()
        if (autoHide) controlsHandler.postDelayed(hideControls, 3_500)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        setContentView(R.layout.activity_replay_preview)
        UiInsets.applyTop(findViewById(R.id.previewRoot), 0)

        preview = findViewById(R.id.fullReplayPreview)
        buildingMapView = findViewById(R.id.buildingReplayMap)
        buildingMapLoading = findViewById(R.id.buildingMapLoading)
        buildingMapView.onCreate(savedInstanceState)
        playPause = findViewById(R.id.btnPreviewPlayPause)
        seek = findViewById(R.id.previewSeek)
        timeText = findViewById(R.id.previewTime)
        rideTitle = findViewById(R.id.previewRideTitle)
        telemetryText = findViewById(R.id.previewTelemetry)
        replayControls = findViewById(R.id.replayControls)
        speedButtons = mapOf(
            1 to findViewById(R.id.previewSpeed1x),
            2 to findViewById(R.id.previewSpeed2x),
            5 to findViewById(R.id.previewSpeed5x),
            10 to findViewById(R.id.previewSpeed10x)
        )

        findViewById<ImageButton>(R.id.btnPreviewBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnPreviewShare).setOnClickListener { shareReplaySummary() }
        findViewById<ImageButton>(R.id.btnPreviewMore).setOnClickListener { anchor -> showReplayMenu(anchor) }
        findViewById<ImageButton>(R.id.btnPreviewRecenter).setOnClickListener {
            building3d?.recenter()
            preview.enableFollowCamera()
        }

        val id = intent.getStringExtra(EXTRA_RIDE_ID)
        ride = if (id.isNullOrBlank()) RideStore.latest(this) else RideStore.byId(this, id) ?: RideStore.latest(this)
        options = ReplayExportOptions(
            aspect = if (intent.getBooleanExtra(EXTRA_HORIZONTAL, false)) ReplayExportOptions.Aspect.HORIZONTAL_16_9 else ReplayExportOptions.Aspect.VERTICAL_9_16,
            mapStyle = ReplayExportOptions.MapStyle.values().getOrElse(intent.getIntExtra(EXTRA_STYLE, 1)) { ReplayExportOptions.MapStyle.CINEMATIC },
            speedMultiplier = intent.getIntExtra(EXTRA_SPEED, 1).let(::normalizeSpeed),
            showStats = intent.getBooleanExtra(EXTRA_STATS, true),
            showRoute = intent.getBooleanExtra(EXTRA_ROUTE, true),
            showSpeed = intent.getBooleanExtra(EXTRA_SHOW_SPEED, true),
            showElevation = intent.getBooleanExtra(EXTRA_ELEVATION, true),
            showLogo = intent.getBooleanExtra(EXTRA_LOGO, true)
        )

        val r = ride
        if (r == null || r.points.size < 2) {
            playPause.isEnabled = false
            speedButtons.values.forEach { it.isEnabled = false }
            return
        }
        // C12 — ride durasi 0 / < 1 detik: tolak masuk replay dengan pesan
        // jelas, bukan layar kosong atau playback beku di titik pertama.
        // (Ride null / tanpa titik di atas tetap ditangani seperti dulu:
        // tombol dimatikan.)
        if (!r.isPlayableForReplay()) {
            Toast.makeText(this, "Ride ini tidak bisa diputar: durasi terlalu pendek atau rute tidak valid", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val hour = java.util.Calendar.getInstance().apply { timeInMillis = r.startedAtMs }.get(java.util.Calendar.HOUR_OF_DAY)
        val dayPart = when (hour) { in 4..10 -> "Pagi"; in 11..14 -> "Siang"; in 15..18 -> "Sore"; else -> "Malam" }
        rideTitle.text = if (r.activityType == RideRecord.ACTIVITY_RUNNING) "Lari $dayPart" else "Bersepeda $dayPart"
        logo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_v2)
        val l = logo ?: return
        findViewById<android.widget.ImageView>(R.id.previewLogo).visibility = if (options.showLogo) View.VISIBLE else View.GONE
        rideTitle.visibility = if (options.showStats) View.VISIBLE else View.GONE
        telemetryText.visibility = if (options.showStats) View.VISIBLE else View.GONE
        preview.setReplay(r, l, options)
        if (options.mapStyle == ReplayExportOptions.MapStyle.FLYOVER_3D) {
            preview.visibility = View.GONE
            // C4 — view osmdroid tersembunyi: jeda update peta 2D-nya, tapi
            // ticker + sampler tetap jalan untuk controller 3D (lihat
            // ReplayPreviewView.setMapUpdatesPaused).
            preview.setMapUpdatesPaused(true)
            building3d = BuildingReplayMapController(buildingMapView).also {
                // A1: indikator loading + fallback 2D bila style 3D gagal.
                it.onStyleLoadingChanged = { loading ->
                    buildingMapLoading.visibility = if (loading) View.VISIBLE else View.GONE
                }
                it.onStyleLoadFailed = { fallBackTo2DReplay() }
                // A4: tombol Recenter (btnPreviewRecenter) sudah ada dan
                // memanggil building3d.recenter() — tidak perlu tombol baru.
                // Beri tahu pengguna kenapa kamera berhenti mengikuti.
                it.onFollowPaused = {
                    Toast.makeText(this, "Kamera tidak lagi mengikuti — ketuk tombol lokasi untuk mengikuti lagi", Toast.LENGTH_SHORT).show()
                }
                it.bind(r)
                it.setVisible(true)
            }
        } else {
            buildingMapView.visibility = View.GONE
            preview.visibility = View.VISIBLE
        }
        // C2 — fullscreen memakai waktu nyata (keputusan Edo yang mengikat):
        // 1x = waktu aktivitas asli, 2x = setengah durasi ride, dst.
        // Dulu `false` → klip 1x selalu 30 detik berapa pun durasi ride
        // (bug C2: marker "melompat" pada ride panjang).
        preview.setRealTimePlayback(true)

        preview.onPlayingChanged = { playing ->
            playPause.setImageResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        }
        preview.onProgressChanged = { p ->
            if (!scrubbing) seek.progress = (p * 1000).toInt()
            val sourceMs = (r.activeDurationMs * p.toDouble()).toLong().coerceIn(0L, r.activeDurationMs)
            timeText.text = "${Formatters.duration(sourceMs)} / ${Formatters.duration(r.activeDurationMs)}"
        }
        preview.onSampleChanged = { sample, sourceMs ->
            building3d?.update(sample)
            timeText.text = "${Formatters.duration(sourceMs)} / ${Formatters.duration(r.activeDurationMs)}"
            // Overlay atas gaya Strava: 3 statistik. Awal = ringkasan
            // (rata-rata / jarak total / elevasi gain), jalan = hidup
            // (kecepatan / jarak berjalan / elevasi saat itu).
            val opening = sourceMs < 1_200L
            val parts = mutableListOf<String>()
            if (options.showSpeed) parts += if (opening)
                "Rata-rata %.0f km/j".format(r.avgSpeedKmh)
            else "%.0f km/j".format(sample.speedKmh)
            parts += if (opening) "%.1f km total".format(r.distanceM / 1000.0)
            else "%.1f km".format(sample.distanceM / 1000.0)
            if (options.showElevation) parts += if (opening)
                "+%.0f m gain".format(r.elevationGainM)
            else "%.0f m".format(sample.altitudeM)
            telemetryText.text = parts.joinToString("   •   ")
        }

        playPause.setOnClickListener { preview.toggle(); showControls() }
        speedButtons.forEach { (speed, button) ->
            button.setOnClickListener {
                options = options.copy(speedMultiplier = speed)
                preview.updateOptions(options)
                renderSpeedSelection(speed)
                showControls()
            }
        }
        renderSpeedSelection(options.speedMultiplier)

        seek.max = 1000
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) preview.setProgress(progress / 1000f)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { scrubbing = true; preview.pause(); showControls(autoHide = false) }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { scrubbing = false; showControls() }
        })
        preview.play()
        showControls()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.action == android.view.MotionEvent.ACTION_DOWN) showControls()
        return super.dispatchTouchEvent(ev)
    }

    /**
     * A1 — fallback: style 3D gagal dimuat (offline / OpenFreeMap tidak
     * terjangkau) meski sudah dicoba ulang sekali. Kembalikan preview
     * osmdroid 2D yang sudah dikonfigurasi lewat setReplay() di onCreate
     * (dengan tampilan flyover 2D), supaya pengguna tidak menatap layar
     * hitam. Replay tetap berjalan — preview.play() sudah dipanggil.
     */
    private fun fallBackTo2DReplay() {
        if (isFinishing || isDestroyed) return
        building3d?.cancel()
        building3d = null
        buildingMapView.visibility = View.GONE
        buildingMapLoading.visibility = View.GONE
        preview.visibility = View.VISIBLE
        // C4 — fallback 3D→2D: nyalakan lagi update peta 2D (rute/marker/
        // kamera langsung mengejar posisi saat ini; sampler tidak pernah
        // berhenti, jadi tidak ada lompatan progres).
        preview.setMapUpdatesPaused(false)
        preview.enableFollowCamera()
        Toast.makeText(this, "Peta 3D gagal dimuat (periksa koneksi internet). Menampilkan peta 2D.", Toast.LENGTH_LONG).show()
    }

    private fun shareReplaySummary() {
        val r = ride ?: return
        val text = buildString {
            append(if (r.activityType == RideRecord.ACTIVITY_RUNNING) "Lari" else "Bersepeda")
            append(" • ")
            append("%.2f km".format(r.distanceM / 1000.0))
            append(" • ")
            append(Formatters.duration(r.activeDurationMs))
            append(" • ")
            // C10 — ringkasan statis (bukan live): yang ditampilkan memang
            // total, jadi labelnya diperjelas "total kenaikan", bukan
            // "elevasi" yang menyesatkan.
            append("%.0f m total kenaikan".format(r.elevationGainM))
        }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Bagikan aktivitas"))
    }

    private fun showReplayMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(if (building3d?.isSatelliteOn() == true) "Peta: Standar" else "Peta: Satelit")
            menu.add("Mulai dari awal")
            menu.add("Ikuti posisi")
            menu.add("Keluar replay")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Peta: Satelit" -> { building3d?.setSatellite(true); SicBasemap.saveMode(this@ReplayPreviewActivity, SicBasemap.Mode.SATELLITE); true }
                    "Peta: Standar" -> { building3d?.setSatellite(false); SicBasemap.saveMode(this@ReplayPreviewActivity, SicBasemap.Mode.STANDARD); true }
                    "Mulai dari awal" -> { preview.setProgress(0f); preview.play(); building3d?.recenter(); true }
                    "Ikuti posisi" -> { preview.enableFollowCamera(); building3d?.recenter(); true }
                    "Keluar replay" -> { finish(); true }
                    else -> false
                }
            }
            show()
        }
    }

    private fun normalizeSpeed(value: Int): Int = when {
        value <= 1 -> 1
        value <= 2 -> 2
        value <= 5 -> 5
        else -> 10
    }

    private fun renderSpeedSelection(selected: Int) {
        speedButtons.forEach { (speed, view) ->
            view.setBackgroundResource(if (speed == selected) R.drawable.replay_speed_selected else R.drawable.replay_speed_idle)
            view.alpha = if (speed == selected) 1f else .82f
        }
    }

    override fun onStart() {
        super.onStart()
        if (::buildingMapView.isInitialized) buildingMapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        if (::buildingMapView.isInitialized) buildingMapView.onResume()
        if (::preview.isInitialized) preview.resumeMap()
    }

    override fun onPause() {
        controlsHandler.removeCallbacks(hideControls)
        preview.pause()
        preview.pauseMap()
        if (::buildingMapView.isInitialized) buildingMapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        if (::buildingMapView.isInitialized) buildingMapView.onStop()
        super.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::buildingMapView.isInitialized) buildingMapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::buildingMapView.isInitialized) buildingMapView.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        // B3: MapView.onDetach() untuk preview osmdroid — hentikan tile
        // thread + lepas tile provider (lihat TrackingActivity.onDestroy).
        // Dipanggil setelah pauseMap() dan sebelum MapLibre onDestroy().
        if (::preview.isInitialized) {
            preview.pauseMap()
            preview.onDetach()
        }
        // Batalkan callback async controller 3D dulu (C17-seperlunya) supaya
        // tidak ada callback yang menyentuh Activity setelah ini.
        building3d?.cancel()
        building3d = null
        if (::buildingMapView.isInitialized) buildingMapView.onDestroy()
        logo?.takeIf { !it.isRecycled }?.recycle()
        logo = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RIDE_ID = "replay_ride_id"
        const val EXTRA_HORIZONTAL = "replay_horizontal"
        const val EXTRA_STYLE = "replay_style"
        const val EXTRA_SPEED = "replay_speed"
        const val EXTRA_STATS = "replay_stats"
        const val EXTRA_ROUTE = "replay_route"
        const val EXTRA_SHOW_SPEED = "replay_show_speed"
        const val EXTRA_ELEVATION = "replay_elevation"
        const val EXTRA_LOGO = "replay_logo"
    }
}
