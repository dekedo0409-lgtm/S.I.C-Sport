package com.ridereel.cycling

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.location.Location
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * GPS + AUTO PAUSE FIX v1.5
 *
 * Changes from v1.4:
 * - Auto-pause choices: AUTO / 10s / 15s / 20s / OFF.
 * - Fixed-delay countdown starts from a real stop signal, instead of waiting for the long
 *   speed smoothing window to decay first. A 10-second setting now behaves much closer to 10s.
 * - A 1-second ticker can complete the countdown even between GPS callbacks.
 * - AUTO mode uses a short smart delay based on GPS accuracy.
 * - Auto-resume is more responsive and does not throw away the first metres after resuming.
 * - Distance plausibility uses ACTIVE ride time, not wall-clock time. This fixes an important
 *   bug where a long auto-pause made the first resumed segment look impossibly slow and it was
 *   rejected, making KM appear stuck after an auto pause.
 * - Distance sampling is less aggressive than v1.4 while still requiring confident movement,
 *   reducing under-counting on normal cycling speeds and curved roads.
 */
class TrackingService : Service(), BleSensorManager.Listener {

    companion object {
        const val ACTION_START = "com.ridereel.cycling.START"
        const val ACTION_STOP = "com.ridereel.cycling.STOP"
        const val ACTION_PAUSE = "com.ridereel.cycling.PAUSE"
        const val ACTION_RESUME = "com.ridereel.cycling.RESUME"
        const val ACTION_SET_AUTO_PAUSE = "com.ridereel.cycling.SET_AUTO_PAUSE"
        const val ACTION_UPDATE = "com.ridereel.cycling.UPDATE"
        const val ACTION_FINISHED = "com.ridereel.cycling.FINISHED"

        const val EXTRA_AUTO_PAUSE_DELAY_SEC = "autoPauseDelaySec"
        const val EXTRA_ACTIVITY_TYPE = "activityType"
        const val EXTRA_AUTO_PAUSE_COUNTDOWN_SEC = "autoPauseCountdownSec"

        const val PAUSE_NONE = "RIDING"
        const val PAUSE_AUTO = "AUTO"
        const val PAUSE_MANUAL = "MANUAL"

        private const val CHANNEL_ID = "ride_tracking"
        private const val NOTIFICATION_ID = 1001

        // Stop / resume thresholds. Stop detection intentionally uses quicker evidence than
        // live-speed smoothing, so a selected 10s delay does not secretly become ~18s.
        private const val AUTO_PAUSE_SPEED_KMH = 2.0
        private const val PROVIDER_STOP_SPEED_KMH = 1.6
        private const val AUTO_RESUME_SPEED_KMH = 3.0
        private const val AUTO_RESUME_DELAY_MS = 1_500L
        private const val SHORT_STOP_WINDOW_MS = 3_000L
        private const val MIN_SHORT_STOP_WINDOW_MS = 1_500L
        private const val GOOD_FIX_STALE_MS = 3_500L

        // Smart AUTO delay. Better GPS can safely pause sooner; weaker GPS gets more time.
        private const val SMART_PAUSE_GOOD_MS = 5_000L
        private const val SMART_PAUSE_MEDIUM_MS = 7_000L
        private const val SMART_PAUSE_WEAK_MS = 10_000L

        // A point can be shown on the map with weaker accuracy than we allow for statistics.
        private const val MAX_UI_ACCURACY_M = 100f
        private const val MAX_TRACKING_ACCURACY_M = 50f

        private const val SPEED_WINDOW_MS = 6_000L
        private const val MIN_SPEED_WINDOW_MS = 2_500L
        private const val MIN_CONFIDENT_MOVING_SPEED_KMH = 2.3
        private const val MIN_DISTANCE_SPEED_KMH = 1.6
        private const val MAX_CYCLING_SPEED_KMH = 90.0
        private const val MAX_DISTANCE_STEP_M = 180.0

        // D1 — Autosave inkremental (FASE 3 Kelompok 1). Murah: tulis seluruh JSON
        // hanya tiap 30 detik ATAU tiap 50 titik baru, di background thread.
        private const val TAG = "TrackingService"
        private const val AUTOSAVE_INTERVAL_MS = 30_000L
        private const val AUTOSAVE_POINT_STEP = 50

        // D6 — Smoothing elevasi (FASE 3 Kelompok 6). GPS vertikal berisik
        // (±3–5 m per fix pada 1 Hz) sehingga gain mentah per langkah membengkak
        // oleh noise bila ambang terlalu kecil, dan tanjakan landai hilang bila
        // ambang terlalu besar (lantai lama 1,5 m/langkah). Kombinasi yang
        // dipakai: low-pass α=0,2 (jendela efektif ~5 fix ≈ 5 detik — cukup
        // meredam noise 1 Hz, cukup cepat mengikuti tanjakan nyata) +
        // deadband 0,5 m (perubahan kumulatif < 0,5 m diabaikan — di bawah
        // noise GPS yang sudah dihaluskan, di atas nol sehingga tanjakan
        // landai tetap terhitung begitu total naiknya melewati 0,5 m).
        // Lonjakan > 12 m dalam satu langkah tetap mustahil secara fisik
        // (12 m/s vertikal) → outlier, referensi TIDAK dimajukan.
        private const val ELEVATION_SMOOTHING_ALPHA = 0.2
        private const val ELEVATION_GAIN_MIN_STEP_M = 0.5
        private const val ELEVATION_GAIN_MAX_STEP_M = 12.0
        // Bila 3 fix berturut-turut sepakat pada ketinggian baru (selisih
        // antar-fix ≤ 5 m — mis. GPS re-converge setelah terowongan), re-base
        // filter ke ketinggian baru supaya tidak menolak selamanya.
        private const val ELEVATION_OUTLIER_STREAK_TO_REBASE = 3
        private const val ELEVATION_OUTLIER_AGREE_M = 5.0
    }

    private lateinit var fused: FusedLocationProviderClient
    private val handler = Handler(Looper.getMainLooper())

    // D7 (Kelompok 6): SATU dasar waktu untuk semua durasi/interval =
    // SystemClock.elapsedRealtime() (jam monotonik, kebal lompatan jam/NTP).
    // `startedAtMs` (wall clock) dipertahankan HANYA untuk tampilan tanggal
    // dan nama file — bukan untuk menghitung durasi. `runningStartedMs`
    // (wall clock) dihapus, diganti `runningStartedElapsedMs`.
    private var startedAtMs = 0L
    private var runningStartedElapsedMs = 0L
    private var activeAccumulatedMs = 0L

    // D1: id ride dibuat SEKALI di startRide() dan dipakai juga oleh finishRide(),
    // supaya nama file autosave `<startedAtMs>_<id>.autosave.json` cocok dengan
    // nama file final `<startedAtMs>_<id>.json` (sebelumnya finishRide() membuat
    // UUID baru, sehingga autosave tidak bisa dipasangkan dengan ride final).
    private var rideId = ""
    private var rideFinished = false

    // D3: finishRide() yang sedang berjalan (save final di executor).
    // Menahan lokasi/ticker/autosave baru sampai save selesai.
    private var finishingRide = false

    // D5: onDestroy() hanya membersihkan sekali, dan aman dipanggil dua kali
    // atau saat service tidak pernah start dengan benar.
    private var destroyed = false

    // D1: autosave jalan di single-thread executor (proyek ini tanpa coroutines).
    // D3 (Kelompok 6): executor YANG SAMA dipakai juga untuk save final di
    // finishRide() — satu penulis file dalam satu waktu, urutan tulis
    // (autosave → final → hapus autosave) tetap terjaga. Lihat KDoc D3 di
    // bawah ("PETA THREAD").
    private val autosaveExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val autosaveInFlight = AtomicBoolean(false)
    private var lastAutosaveElapsedMs = 0L
    private var lastAutosavePointCount = 0

    private var manualPaused = false
    private var autoPaused = false

    // Monotonic timers for pause/resume detection.
    // D7: timer wall-clock (`stationarySinceWallMs`/`fastSinceWallMs`) dihapus —
    // semua memakai elapsedRealtime; wall clock tidak pernah dipakai untuk
    // mengukur jeda/interval lagi.
    private var stationarySinceElapsedMs: Long? = null
    private var fastSinceElapsedMs: Long? = null
    private var lastGoodFixElapsedMs = 0L

    private var autoPauseDelaySec = TrackingPreferences.DEFAULT_AUTO_PAUSE_SEC
    private var activityType = RideRecord.ACTIVITY_CYCLING
    private val autoPauseEnabled: Boolean
        get() = autoPauseDelaySec != TrackingPreferences.AUTO_PAUSE_OFF

    private var distanceM = 0.0
    private var maxSpeedKmh = 0.0
    private var elevationGainM = 0.0
    private var currentSpeedKmh = 0.0

    private val recentLocations = ArrayDeque<Location>()
    private var distanceAnchor: Location? = null
    private var distanceAnchorActiveMs = 0L
    private var lastAcceptedAltitude: Double? = null

    // D6 — state smoothing elevasi. `lastAcceptedAltitude` = altitude mentah
    // terakhir yang tepercaya (dipakai sebagai fallback isi titik bila fix
    // tidak membawa altitude); `smoothedAltitude` = hasil low-pass;
    // `gainReferenceAltitude` = patokan akumulasi gain (hanya bergerak bila
    // perubahan kumulatif ≥ 0,5 m atau turun ≥ 0,5 m — deadband).
    private var smoothedAltitude: Double? = null
    private var gainReferenceAltitude: Double? = null
    private var altitudeOutlierStreak = 0
    private var outlierMinAltitude = 0.0
    private var outlierMaxAltitude = 0.0
    private var movementConfidence = 0
    private var smoothedMovingSpeedKmh = 0.0
    private var lastLocationForUi: Location? = null
    private var lastTrackingAccuracyM = -1f
    private var rideHasMoved = false
    private val points = mutableListOf<TelemetryPoint>()
    private val sensorSamples = mutableListOf<SensorSample>()
    private var sensorState = BleSensorManager.SensorState()
    private var bleEstimatedSteps = 0.0
    private var lastBleStepActiveMs = 0L

    private val isPaused: Boolean
        get() = manualPaused || autoPaused

    private val ticker = object : Runnable {
        override fun run() {
            checkAutoPauseTimer()
            recordSensorSample()
            maybeAutosave()
            broadcastState(newPoint = false)
            handler.postDelayed(this, 1_000L)
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach(::handleLocation)
        }
    }

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        autoPauseDelaySec = TrackingPreferences.getAutoPauseDelaySec(this)
        BleSensorManager.addListener(this, this)
        BleSensorManager.autoReconnectLast(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> finishRide()
            ACTION_PAUSE -> manualPause()
            ACTION_RESUME -> manualResume()
            ACTION_SET_AUTO_PAUSE -> {
                val seconds = intent.getIntExtra(
                    EXTRA_AUTO_PAUSE_DELAY_SEC,
                    TrackingPreferences.getAutoPauseDelaySec(this)
                )
                setAutoPauseSetting(seconds)
            }
            ACTION_START -> if (startedAtMs == 0L) {
                activityType = intent.getStringExtra(EXTRA_ACTIVITY_TYPE)
                    ?.takeIf { it == RideRecord.ACTIVITY_RUNNING || it == RideRecord.ACTIVITY_CYCLING }
                    ?: RideRecord.ACTIVITY_CYCLING
                startRide()
            }
            else -> if (startedAtMs == 0L) startRide()
        }
        // D1: sengaja PERTAHANKAN START_NOT_STICKY (bukan START_STICKY). Restart
        // otomatis oleh OS akan memanggil onStartCommand(intent=null) dan memulai
        // ride BARU yang kosong — memecah satu ride menjadi dua record dan
        // membingungkan pengguna. Pemulihan ride yang terputus tetap terjadi
        // lewat autosave saat app dibuka lagi (RideStore.recoverOrphanedAutosaves),
        // tanpa perlu restart service. Resume penuh di dalam service (memulihkan
        // points/distance/anchor ke state berjalan) dinilai terlalu berisiko
        // tanpa uji runtime dan TIDAK dikerjakan di kelompok ini.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onSensorState(state: BleSensorManager.SensorState) {
        sensorState = state
        if (startedAtMs != 0L) broadcastState(newPoint = false)
    }

    /**
     * D5 (Kelompok 6) — onDestroy() membersihkan SEMUA sumber daya service
     * sebagai pengaman (sebelumnya hanya finishRide() yang membersihkan; bila
     * service mati tanpa finishRide — OS kill, crash, user menggeser app —
     * update lokasi, ticker, dan executor bisa tertinggal).
     *
     * Idempotent: guard `destroyed` + tiap langkah dibungkus runCatching dan
     * dijaga `::fused.isInitialized`, sehingga aman dipanggil dua kali atau
     * saat service tidak pernah start dengan benar (mis. izin lokasi ditolak
     * di startRide → stopSelf → onDestroy). Urutan: (1) hentikan sumber
     * kerja baru (GPS + Handler), (2) batalkan callback BLE yang tertunda +
     * lepas listener, (3) matikan executor, (4) simpan best-effort sinkron
     * (D1 — proses bisa mati segera setelah ini kembali), (5) lepas
     * foreground/notifikasi.
     *
     * KEPUTUSAN SADAR — koneksi BLE TIDAK diputus paksa di sini:
     * `BleSensorManager` adalah singleton yang dipakai bersama
     * `DeviceHubActivity`/`RecordActivity`; koneksi GATT yang masih hidup
     * bisa milik layar Device Hub, bukan service ini. Memutusnya di sini
     * berarti sensor putus setiap kali ride selesai normal (finishRide →
     * stopSelf → onDestroy) dan harus pairing ulang — regresi UX. Yang
     * dibersihkan di sini adalah milik service: listener + semua callback
     * BLE tertunda (`cancelPendingCallbacks()`, D8). Bila Edo memutuskan
     * service harus memutus BLE saat mati, itu satu baris
     * `BleSensorManager.disconnect()` di `cleanupServiceResources()`.
     */
    override fun onDestroy() {
        if (!destroyed) {
            destroyed = true
            cleanupServiceResources()
        }
        super.onDestroy()
    }

    private fun cleanupServiceResources() {
        // (1) Hentikan update lokasi + semua callback Handler.
        if (::fused.isInitialized) {
            runCatching { fused.removeLocationUpdates(locationCallback) }
                .onFailure { t -> Log.w(TAG, "removeLocationUpdates gagal", t) }
        }
        runCatching { handler.removeCallbacksAndMessages(null) }
            .onFailure { t -> Log.w(TAG, "removeCallbacks gagal", t) }
        // (2) BLE: batalkan reconnect/scan/enable-notify yang tertunda (D8)
        // + lepas listener service. Koneksi GATT yang masih hidup sengaja
        // TIDAK diputus (lihat KDoc onDestroy di atas).
        runCatching { BleSensorManager.cancelPendingCallbacks() }
            .onFailure { t -> Log.w(TAG, "cancelPendingCallbacks BLE gagal", t) }
        runCatching { BleSensorManager.removeListener(this) }
            .onFailure { t -> Log.w(TAG, "removeListener BLE gagal", t) }
        // (3) Matikan executor penulis file (D1/D3) sebelum tulis sinkron
        // terakhir, supaya tidak ada tulis autosave yang mendarat sesudahnya.
        runCatching { autosaveExecutor.shutdownNow() }
            .onFailure { t -> Log.w(TAG, "shutdown executor gagal", t) }
        // (4) D1: simpan best-effort sebelum service mati. Tidak boleh crash.
        // Bila ride sudah selesai normal (finishRide), rideFinished=true dan
        // autosave sudah dihapus, jadi tidak ada yang disimpan ulang.
        bestEffortAutosave()
        // (5) Langkah + foreground.
        runCatching { StepCounterTracker.stop() }
            .onFailure { t -> Log.w(TAG, "StepCounterTracker.stop gagal", t) }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { t -> Log.w(TAG, "stopForeground gagal", t) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // D1: user menggeser app dari recent-apps — service bisa dimatikan OS
        // segera setelah ini. Simpan best-effort dulu.
        // D5: SENGAJA tidak menghentikan GPS/Handler di sini — service masih
        // bisa hidup setelah onTaskRemoved (START_NOT_STICKY) dan ride harus
        // tetap berjalan; pembersihan penuh terjadi di onDestroy().
        bestEffortAutosave()
        super.onTaskRemoved(rootIntent)
    }

    private fun startRide() {
        autoPauseDelaySec = TrackingPreferences.getAutoPauseDelaySec(this)
        rideId = UUID.randomUUID().toString()
        rideFinished = false
        finishingRide = false
        lastAutosaveElapsedMs = SystemClock.elapsedRealtime()
        lastAutosavePointCount = 0
        startedAtMs = System.currentTimeMillis()
        // D7: patokan durasi aktif = elapsedRealtime, BUKAN wall clock.
        runningStartedElapsedMs = SystemClock.elapsedRealtime()
        // D6: reset state smoothing elevasi untuk ride baru.
        smoothedAltitude = null
        gainReferenceAltitude = null
        lastAcceptedAltitude = null
        altitudeOutlierStreak = 0
        bleEstimatedSteps = 0.0
        lastBleStepActiveMs = 0L
        if (activityType == RideRecord.ACTIVITY_RUNNING) StepCounterTracker.start(this)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(if (activityType == RideRecord.ACTIVITY_RUNNING) "S.I.C SPORT — Lari" else "S.I.C SPORT — Bersepeda")
            .setContentText(TrackingPreferences.autoPauseStatusText(autoPauseDelaySec))
            .setOngoing(true)
            .build()
        // Android 14+ (targetSdk 35): tipe foreground service WAJIB disebut
        // eksplisit saat startForeground, kalau tidak service bisa ditolak OS
        // dan GPS tidak pernah aktif.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // D1: batalkan ride sebelum dimulai — jangan biarkan onDestroy()
            // menulis autosave kosong untuk ride yang tidak pernah berjalan.
            startedAtMs = 0L
            stopSelf()
            return
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(700L)
            .setMinUpdateDistanceMeters(0f)
            .build()

        fused.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
            .addOnFailureListener { e -> Log.e(TAG, "requestLocationUpdates gagal", e) }
        // Seed fix aktif: jangan hanya menunggu update berkala (di HP yang
        // baru install / lastLocation kosong, GPS terlihat tidak aktif).
        runCatching {
            fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { loc -> if (loc != null) handleLocation(loc) }
                .addOnFailureListener { e -> Log.w(TAG, "getCurrentLocation gagal", e) }
        }
        handler.post(ticker)
    }

    private fun setAutoPauseSetting(seconds: Int) {
        val safeSeconds = if (seconds in TrackingPreferences.allowedAutoPauseValues) {
            seconds
        } else {
            TrackingPreferences.DEFAULT_AUTO_PAUSE_SEC
        }

        TrackingPreferences.setAutoPauseDelaySec(this, safeSeconds)
        autoPauseDelaySec = safeSeconds
        clearStopTimer()
        clearResumeTimer()

        // If the rider switches Auto Jeda OFF while already auto-paused, continue immediately.
        if (!autoPauseEnabled && autoPaused && !manualPaused) {
            autoPaused = false
            runningStartedElapsedMs = SystemClock.elapsedRealtime()
            resetMovementFilter(keepDistanceAnchor = false)
        }

        updateNotification()
        broadcastState(newPoint = false)
    }

    private fun manualPause() {
        if (startedAtMs == 0L || manualPaused) return
        // D7: akumulasi durasi aktif dari selisih elapsedRealtime — kebal
        // terhadap perubahan jam sistem di tengah ride.
        if (!isPaused) activeAccumulatedMs +=
            (SystemClock.elapsedRealtime() - runningStartedElapsedMs).coerceAtLeast(0L)
        manualPaused = true
        autoPaused = false
        currentSpeedKmh = 0.0
        clearStopTimer()
        clearResumeTimer()
        resetMovementFilter(keepDistanceAnchor = false)
        broadcastState(newPoint = false)
    }

    private fun manualResume() {
        if (startedAtMs == 0L || !isPaused) return
        manualPaused = false
        autoPaused = false
        runningStartedElapsedMs = SystemClock.elapsedRealtime()
        clearStopTimer()
        clearResumeTimer()
        resetMovementFilter(keepDistanceAnchor = false)
        broadcastState(newPoint = false)
    }

    private fun handleLocation(location: Location) {
        // D3: abaikan fix yang datang setelah finishRide() dipanggil — record
        // final sudah di-snapshot dan save-nya sedang berjalan di executor.
        if (finishingRide || rideFinished) return
        // D7: `nowWall` hanya untuk stempel waktu titik (tampilan/ekspor);
        // SEMUA perhitungan durasi/interval memakai `nowElapsed`.
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()

        // Always retain a sane real-world fix for map centering, even if it is not good enough
        // to affect cycling statistics.
        val saneCoordinates =
            location.latitude in -90.0..90.0 &&
            location.longitude in -180.0..180.0 &&
            location.accuracy > 0f &&
            location.accuracy <= MAX_UI_ACCURACY_M

        if (saneCoordinates) lastLocationForUi = Location(location)

        val trackingQuality = saneCoordinates && location.accuracy <= MAX_TRACKING_ACCURACY_M
        if (!trackingQuality) {
            currentSpeedKmh = 0.0
            movementConfidence = max(0, movementConfidence - 1)
            // Do not start/finish an auto-pause from a bad GPS fix. Keep the previous timer only
            // briefly; ticker also refuses to pause when the last good fix is stale.
            broadcastState(newPoint = false)
            return
        }

        lastGoodFixElapsedMs = nowElapsed
        lastTrackingAccuracyM = location.accuracy
        addToSpeedWindow(location)

        // Establish an initial anchor immediately. It does NOT add distance by itself.
        if (distanceAnchor == null) {
            distanceAnchor = Location(location)
            distanceAnchorActiveMs = activeElapsedMs()
            lastAcceptedAltitude = if (location.hasAltitude()) location.altitude else null
        }

        val windowSpeed = calculateWindowSpeedKmh()
        val providerSpeed = reliableProviderSpeedKmh(location)
        val rawProviderSpeed = rawProviderSpeedKmh(location)
        val candidateSpeed = combineSpeed(windowSpeed, providerSpeed)

        if (candidateSpeed >= MIN_CONFIDENT_MOVING_SPEED_KMH) {
            movementConfidence = min(4, movementConfidence + 1)
        } else {
            movementConfidence = max(0, movementConfidence - 1)
        }

        val movingConfidently = movementConfidence >= 2
        val filteredSpeed = if (movingConfidently) {
            if (smoothedMovingSpeedKmh <= 0.0) candidateSpeed
            else smoothedMovingSpeedKmh * 0.55 + candidateSpeed * 0.45
        } else 0.0

        smoothedMovingSpeedKmh = if (movingConfidently) filteredSpeed else 0.0

        val shortSpeed = calculateShortMovementSpeedKmh()
        updateAutoPause(
            nowElapsed = nowElapsed,
            filteredSpeedKmh = filteredSpeed,
            providerSpeedKmh = providerSpeed,
            rawProviderSpeedKmh = rawProviderSpeed,
            shortSpeedKmh = shortSpeed
        )

        if (isPaused) {
            currentSpeedKmh = 0.0
            broadcastState(newPoint = false)
            return
        }

        currentSpeedKmh = filteredSpeed.coerceIn(0.0, MAX_CYCLING_SPEED_KMH)
        var acceptedNewPoint = false

        if (movingConfidently) {
            val anchor = distanceAnchor
            if (anchor != null) {
                val step = anchor.distanceTo(location).toDouble()

                // IMPORTANT v1.5: use ACTIVE ride time. Wall time contains the whole stop duration,
                // which made resumed segments look too slow and get rejected after auto pause.
                // D7: waktu aktif memakai elapsedRealtime (lihat activeElapsedMs()).
                val currentActiveMs = activeElapsedMs()
                val activeDeltaMs = (currentActiveMs - distanceAnchorActiveMs).coerceAtLeast(250L)
                val dtSec = activeDeltaMs / 1000.0
                val impliedSpeedKmh = if (dtSec > 0.0) step / dtSec * 3.6 else 0.0

                val combinedAccuracy = hypot(anchor.accuracy.toDouble(), location.accuracy.toDouble())

                // Once movement is confidently established, accept smaller steps than v1.4.
                // This reduces KM under-counting at 8-15 km/h and on bends, while the movement
                // confidence gate still blocks stationary GPS wandering.
                val distanceNoiseFloor = max(1.2, min(5.0, combinedAccuracy * 0.15))
                val expectedSpeedKmh = max(currentSpeedKmh, candidateSpeed)
                val expectedDistanceM = expectedSpeedKmh / 3.6 * dtSec
                val dynamicMaxStepM = min(
                    MAX_DISTANCE_STEP_M,
                    max(25.0, expectedDistanceM * 2.5 + combinedAccuracy * 0.75)
                )

                val plausibleStep =
                    step >= distanceNoiseFloor &&
                    step <= dynamicMaxStepM &&
                    impliedSpeedKmh in MIN_DISTANCE_SPEED_KMH..MAX_CYCLING_SPEED_KMH

                if (plausibleStep) {
                    // Put the actual segment start into the route the first time movement is real.
                    if (points.isEmpty()) {
                        points += TelemetryPoint(
                            lat = anchor.latitude,
                            lng = anchor.longitude,
                            altitude = altitudeForStorage(anchor),
                            speedKmh = 0.0,
                            cumulativeDistanceM = distanceM,
                            activeElapsedMs = distanceAnchorActiveMs,
                            timestampMs = anchor.time
                        )
                    }

                    distanceM += step
                    rideHasMoved = true
                    maxSpeedKmh = max(maxSpeedKmh, currentSpeedKmh)

                    // D6: gain elevasi dari altitude yang dihaluskan (low-pass +
                    // deadband + outlier) — lihat updateElevationGain(). Titik
                    // mentah (lat/lng/waktu/jarak) tidak diubah.
                    if (location.hasAltitude()) updateElevationGain(location.altitude)

                    distanceAnchor = Location(location)
                    distanceAnchorActiveMs = currentActiveMs
                    acceptedNewPoint = true

                    points += TelemetryPoint(
                        lat = location.latitude,
                        lng = location.longitude,
                        altitude = altitudeForStorage(location),
                        speedKmh = currentSpeedKmh,
                        cumulativeDistanceM = distanceM,
                        activeElapsedMs = currentActiveMs,
                        timestampMs = nowWall
                    )
                } else {
                    // D2: satu langkah yang ditolak (lompatan GPS, atau bergerak jauh
                    // saat auto-pause) TIDAK BOLEH membekukan jarak selamanya.
                    // Majukan anchor ke fix terbaru TANPA menambah jarak yang ditolak
                    // — jarak berikutnya dihitung dari sini, jadi tidak ada
                    // "jarak hantu" dan tidak ada anchor yang macet. Langkah yang
                    // ditolak tetap tidak masuk ke `points` maupun `distanceM`.
                    distanceAnchor = Location(location)
                    distanceAnchorActiveMs = currentActiveMs
                }
            }
        }

        if (acceptedNewPoint) maybeAutosaveAfterPoint()
        broadcastState(newPoint = acceptedNewPoint)
    }

    /**
     * D6 — akumulasi elevation gain dari altitude yang dihaluskan.
     *
     * Menggantikan logika lama (gain mentah 1,5–12 m/langkah, referensi
     * dimajukan meski gain ditolak):
     * 1. Low-pass: `smoothed += α · (raw − smoothed)`, α=0,2 → noise GPS
     *    vertikal (±3–5 m/fix) diredam tanpa menghilangkan tanjakan nyata.
     * 2. Outlier: lompatan mentah > 12 m dari smoothed ditolak SEPENUHNYA —
     *    smoothed DAN referensi tidak bergerak (bug lama: referensi meloncat
     *    ke outlier sehingga gain berikutnya hilang/berlebih). Bila 3 fix
     *    berturut-turut sepakat pada ketinggian baru (mis. GPS re-converge),
     *    filter di-re-base ke ketinggian itu.
     * 3. Deadband: referensi hanya bergerak bila perubahan kumulatif
     *    smoothed ≥ 0,5 m (naik → tambah gain; turun → ikuti tanpa gain).
     *    Tanjakan landai tetap terhitung karena smoothed terus naik selama
     *    mendaki dan gain dibukukan begitu totalnya melewati 0,5 m — tidak
     *    seperti lantai lama 1,5 m/langkah yang membuang tanjakan landai.
     * Hanya dipanggil bila `location.hasAltitude()`.
     */
    private fun updateElevationGain(rawAltitude: Double) {
        val smoothed = smoothedAltitude
        if (smoothed == null) {
            smoothedAltitude = rawAltitude
            gainReferenceAltitude = rawAltitude
            lastAcceptedAltitude = rawAltitude
            altitudeOutlierStreak = 0
            return
        }
        val jump = rawAltitude - smoothed
        if (abs(jump) > ELEVATION_GAIN_MAX_STEP_M) {
            if (altitudeOutlierStreak == 0) {
                outlierMinAltitude = rawAltitude
                outlierMaxAltitude = rawAltitude
            } else {
                outlierMinAltitude = min(outlierMinAltitude, rawAltitude)
                outlierMaxAltitude = max(outlierMaxAltitude, rawAltitude)
            }
            altitudeOutlierStreak++
            if (altitudeOutlierStreak >= ELEVATION_OUTLIER_STREAK_TO_REBASE &&
                outlierMaxAltitude - outlierMinAltitude <= ELEVATION_OUTLIER_AGREE_M
            ) {
                smoothedAltitude = rawAltitude
                gainReferenceAltitude = rawAltitude
                lastAcceptedAltitude = rawAltitude
                altitudeOutlierStreak = 0
            }
            return
        }
        altitudeOutlierStreak = 0
        lastAcceptedAltitude = rawAltitude
        val newSmoothed = smoothed + ELEVATION_SMOOTHING_ALPHA * jump
        smoothedAltitude = newSmoothed
        val reference = gainReferenceAltitude ?: newSmoothed
        val delta = newSmoothed - reference
        when {
            delta >= ELEVATION_GAIN_MIN_STEP_M -> {
                elevationGainM += delta
                gainReferenceAltitude = newSmoothed
            }
            delta <= -ELEVATION_GAIN_MIN_STEP_M -> {
                gainReferenceAltitude = newSmoothed
            }
            // |delta| < 0,5 m: deadband — referensi diam, noise tidak terhitung.
        }
    }

    /**
     * D6 — altitude yang disimpan di titik. Fix tanpa altitude (GPS belum
     * mengunci ketinggian) sebelumnya menyimpan 0,0 (= permukaan laut —
     * salah dan merusak grafik elevasi replay). Sekarang memakai altitude
     * tepercaya terakhir; 0,0 hanya bila belum pernah ada altitude sama
     * sekali. Lat/lng/waktu titik tidak diubah.
     */
    private fun altitudeForStorage(location: Location): Double =
        if (location.hasAltitude()) location.altitude else lastAcceptedAltitude ?: 0.0

    /**
     * D7 — jam monotonik satu fix, dalam milidetik. `Location.time` adalah
     * wall clock GPS (bisa lompat bila jam GPS/system berubah); pakai
     * `elapsedRealtimeNanos` (satu domain dengan `SystemClock
     * .elapsedRealtime()`). Fallback ke elapsedRealtime saat diterima bila
     * provider tidak mengisinya (nilai 0).
     */
    private fun locationElapsedMs(location: Location): Long {
        val nanos = location.elapsedRealtimeNanos
        return if (nanos > 0L) nanos / 1_000_000L else SystemClock.elapsedRealtime()
    }

    private fun addToSpeedWindow(location: Location) {
        recentLocations.addLast(Location(location))
        val newestTime = locationElapsedMs(location)
        while (recentLocations.isNotEmpty() &&
            newestTime - locationElapsedMs(recentLocations.first()) > SPEED_WINDOW_MS
        ) recentLocations.removeFirst()
        while (recentLocations.size > 10) recentLocations.removeFirst()
    }

    private fun calculateWindowSpeedKmh(): Double {
        if (recentLocations.size < 2) return 0.0

        val newest = recentLocations.last()
        val newestTime = locationElapsedMs(newest)
        var oldest: Location? = null
        for (loc in recentLocations) {
            if (newestTime - locationElapsedMs(loc) >= MIN_SPEED_WINDOW_MS) {
                oldest = loc
                break
            }
        }
        val start = oldest ?: return 0.0
        val dtSec = (newestTime - locationElapsedMs(start)) / 1000.0
        if (dtSec <= 0.0) return 0.0

        val displacement = start.distanceTo(newest).toDouble()
        val combinedAccuracy = hypot(start.accuracy.toDouble(), newest.accuracy.toDouble())

        val speedNoiseFloor = max(4.0, min(15.0, combinedAccuracy * 0.30))
        if (displacement <= speedNoiseFloor) return 0.0

        val speed = displacement / dtSec * 3.6
        return if (speed in 0.0..MAX_CYCLING_SPEED_KMH) speed else 0.0
    }

    /**
     * A quicker movement estimate for stop/resume state only. It is NOT used directly for distance.
     * Returns null until there is enough time separation to make a useful decision.
     */
    private fun calculateShortMovementSpeedKmh(): Double? {
        if (recentLocations.size < 2) return null
        val newest = recentLocations.last()
        val newestTime = locationElapsedMs(newest)

        var best: Location? = null
        for (loc in recentLocations) {
            val age = newestTime - locationElapsedMs(loc)
            if (age in MIN_SHORT_STOP_WINDOW_MS..SHORT_STOP_WINDOW_MS) {
                best = loc
                break
            }
        }
        val start = best ?: recentLocations.firstOrNull()?.takeIf {
            newestTime - locationElapsedMs(it) >= MIN_SHORT_STOP_WINDOW_MS
        } ?: return null

        val dtSec = (newestTime - locationElapsedMs(start)) / 1000.0
        if (dtSec <= 0.0) return null

        val displacement = start.distanceTo(newest).toDouble()
        val combinedAccuracy = hypot(start.accuracy.toDouble(), newest.accuracy.toDouble())
        val stopNoiseFloor = max(3.0, min(10.0, combinedAccuracy * 0.25))
        if (displacement <= stopNoiseFloor) return 0.0

        val speed = displacement / dtSec * 3.6
        return if (speed in 0.0..MAX_CYCLING_SPEED_KMH) speed else null
    }

    private fun rawProviderSpeedKmh(location: Location): Double? {
        if (!location.hasSpeed()) return null
        val speedKmh = location.speed.toDouble() * 3.6
        return speedKmh.takeIf { it in 0.0..MAX_CYCLING_SPEED_KMH }
    }

    private fun reliableProviderSpeedKmh(location: Location): Double? {
        if (!location.hasSpeed()) return null
        val speedKmh = location.speed.toDouble() * 3.6
        if (speedKmh !in 0.0..MAX_CYCLING_SPEED_KMH) return null

        if (location.hasSpeedAccuracy()) {
            val speedAccuracyKmh = location.speedAccuracyMetersPerSecond.toDouble() * 3.6
            if (speedAccuracyKmh > 5.0) return null
        }
        return speedKmh
    }

    private fun combineSpeed(windowSpeed: Double, providerSpeed: Double?): Double {
        // The multi-second displacement remains the primary guard against stationary GPS drift.
        if (windowSpeed <= 0.0) return 0.0
        if (providerSpeed == null) return windowSpeed
        if (abs(providerSpeed - windowSpeed) > 12.0) return windowSpeed
        return windowSpeed * 0.70 + providerSpeed * 0.30
    }

    private fun updateAutoPause(
        nowElapsed: Long,
        filteredSpeedKmh: Double,
        providerSpeedKmh: Double?,
        rawProviderSpeedKmh: Double?,
        shortSpeedKmh: Double?
    ) {
        if (manualPaused) return

        if (!autoPauseEnabled) {
            clearStopTimer()
            clearResumeTimer()
            return
        }

        if (!autoPaused) {
            if (!rideHasMoved) {
                clearStopTimer()
                return
            }

            // Use raw FusedLocation speed as an early stop hint, even on phones whose reported
            // speed-accuracy is too weak for live speed. It can NEVER override clear movement
            // from the short displacement window, so a broken provider speed=0 will not pause
            // the ride while the GPS path is visibly moving.
            val providerSaysStopped = rawProviderSpeedKmh != null &&
                rawProviderSpeedKmh <= PROVIDER_STOP_SPEED_KMH
            val shortWindowSaysStopped = shortSpeedKmh != null &&
                shortSpeedKmh <= AUTO_PAUSE_SPEED_KMH
            val likelyStopped = providerSaysStopped || shortWindowSaysStopped

            val clearlyMoving =
                (providerSpeedKmh != null && providerSpeedKmh >= AUTO_RESUME_SPEED_KMH) ||
                (rawProviderSpeedKmh != null && rawProviderSpeedKmh >= AUTO_RESUME_SPEED_KMH) ||
                (shortSpeedKmh != null && shortSpeedKmh >= AUTO_RESUME_SPEED_KMH) ||
                (rawProviderSpeedKmh == null && shortSpeedKmh == null &&
                    filteredSpeedKmh >= AUTO_RESUME_SPEED_KMH)

            // Clear movement wins over a weak stop hint. This prevents false auto-pause when a
            // phone reports provider speed=0 while displacement proves the bicycle is moving.
            if (clearlyMoving) {
                clearStopTimer()
            } else if (likelyStopped) {
                if (stationarySinceElapsedMs == null) {
                    // If stop was proven only by the short displacement window, that window already
                    // observed ~1.5s of stillness. Backdate the timer so 10s feels like 10s instead
                    // of 11.5–13s. Raw provider speed can start the timer immediately.
                    val backdateMs = if (!providerSaysStopped && shortWindowSaysStopped) {
                        MIN_SHORT_STOP_WINDOW_MS
                    } else 0L
                    stationarySinceElapsedMs = (nowElapsed - backdateMs).coerceAtLeast(0L)
                }
                checkAutoPauseTimer(nowElapsed)
            }
        } else {
            val resumeSpeed = max(
                rawProviderSpeedKmh ?: 0.0,
                max(providerSpeedKmh ?: 0.0, max(shortSpeedKmh ?: 0.0, filteredSpeedKmh))
            )

            if (resumeSpeed >= AUTO_RESUME_SPEED_KMH) {
                if (fastSinceElapsedMs == null) {
                    fastSinceElapsedMs = nowElapsed
                }

                if (nowElapsed - (fastSinceElapsedMs ?: nowElapsed) >= AUTO_RESUME_DELAY_MS) {
                    autoPaused = false

                    // Include the short movement-confirmation period in active time, so distance and
                    // moving time stay consistent after auto-resume.
                    // D7: patokan lanjut = elapsedRealtime saat gerakan cepat
                    // pertama terdeteksi (bukan wall clock).
                    runningStartedElapsedMs = fastSinceElapsedMs ?: nowElapsed
                    clearStopTimer()
                    clearResumeTimer()

                    // Keep distanceAnchor + distanceAnchorActiveMs. Active-time based plausibility
                    // makes this safe across a long stop and preserves the first resumed metres.
                }
            } else {
                clearResumeTimer()
            }
        }
    }

    private fun checkAutoPauseTimer(
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ) {
        if (!autoPauseEnabled || manualPaused || autoPaused || !rideHasMoved) return
        val stoppedAtElapsed = stationarySinceElapsedMs ?: return

        // Do not auto-pause from a stale last GPS decision.
        if (lastGoodFixElapsedMs <= 0L || nowElapsed - lastGoodFixElapsedMs > GOOD_FIX_STALE_MS) return

        if (nowElapsed - stoppedAtElapsed >= currentAutoPauseDelayMs()) {
            enterAutoPause(nowElapsed)
        }
    }

    private fun enterAutoPause(nowElapsed: Long) {
        if (autoPaused || manualPaused) return

        // Active time should stop at the detected stop moment, not after the user-selected waiting
        // delay. The delay only controls when the UI switches into AUTO JEDA.
        // D7: memakai elapsedRealtime (dulu wall clock — lompatan jam bisa
        // menambah/mengurangi durasi aktif secara salah).
        val effectiveStopElapsed = stationarySinceElapsedMs ?: nowElapsed
        activeAccumulatedMs += (effectiveStopElapsed - runningStartedElapsedMs).coerceAtLeast(0L)
        autoPaused = true
        currentSpeedKmh = 0.0
        clearResumeTimer()
        // Keep the stop timer until the next movement decision only for countdown calculation;
        // it will be cleared on resume. No distance is accepted while autoPaused.
    }

    private fun currentAutoPauseDelayMs(): Long = when (autoPauseDelaySec) {
        TrackingPreferences.AUTO_PAUSE_SMART -> when {
            lastTrackingAccuracyM in 0f..15f -> SMART_PAUSE_GOOD_MS
            lastTrackingAccuracyM in 0f..30f -> SMART_PAUSE_MEDIUM_MS
            else -> SMART_PAUSE_WEAK_MS
        }
        TrackingPreferences.AUTO_PAUSE_OFF -> Long.MAX_VALUE
        else -> autoPauseDelaySec.coerceAtLeast(1) * 1_000L
    }

    private fun autoPauseCountdownSec(): Int {
        if (!autoPauseEnabled || autoPaused || manualPaused) return -1
        val stoppedAt = stationarySinceElapsedMs ?: return -1
        if (lastGoodFixElapsedMs <= 0L) return -1
        val now = SystemClock.elapsedRealtime()
        if (now - lastGoodFixElapsedMs > GOOD_FIX_STALE_MS) return -1
        val remainingMs = (currentAutoPauseDelayMs() - (now - stoppedAt)).coerceAtLeast(0L)
        return ceil(remainingMs / 1000.0).toInt()
    }

    private fun clearStopTimer() {
        stationarySinceElapsedMs = null
    }

    private fun clearResumeTimer() {
        fastSinceElapsedMs = null
    }

    private fun resetMovementFilter(keepDistanceAnchor: Boolean) {
        recentLocations.clear()
        if (!keepDistanceAnchor) {
            distanceAnchor = lastLocationForUi?.let(::Location)
            distanceAnchorActiveMs = activeElapsedMs()
            lastAcceptedAltitude = distanceAnchor?.takeIf { it.hasAltitude() }?.altitude
        }
        movementConfidence = 0
        smoothedMovingSpeedKmh = 0.0
        currentSpeedKmh = 0.0
        clearStopTimer()
        clearResumeTimer()
    }

    // D7: SATU dasar waktu — elapsedRealtime. `activeElapsedMs()` tidak lagi
    // menerima wall clock; semua pemanggil (handleLocation, broadcastState,
    // recordSensorSample, autosave, finishRide) memakai versi tanpa argumen
    // ini. Wall clock tersisa HANYA di `startedAtMs`/`finishedAtMs`/
    // `timestampMs` (tanggal/jam tampilan + nama file) — dicatat eksplisit
    // di PERUBAHAN_FASE3.md Kelompok 6.
    private fun activeElapsedMs(): Long =
        if (isPaused) activeAccumulatedMs
        else activeAccumulatedMs +
            (SystemClock.elapsedRealtime() - runningStartedElapsedMs).coerceAtLeast(0L)

    private fun pauseMode(): String = when {
        manualPaused -> PAUSE_MANUAL
        autoPaused -> PAUSE_AUTO
        else -> PAUSE_NONE
    }

    private fun broadcastState(newPoint: Boolean) {
        if (startedAtMs == 0L) return
        val active = activeElapsedMs()
        val avg = if (active > 0) distanceM / (active / 1000.0) * 3.6 else 0.0
        val l = lastLocationForUi

        sendBroadcast(Intent(ACTION_UPDATE).apply {
            setPackage(packageName)
            putExtra("speedKmh", currentSpeedKmh)
            putExtra("distanceM", distanceM)
            putExtra("activeMs", active)
            putExtra("avgSpeedKmh", avg)
            putExtra("maxSpeedKmh", maxSpeedKmh)
            putExtra("elevationGainM", elevationGainM)
            putExtra("heartRateBpm", sensorState.heartRateBpm)
            putExtra("cadenceRpm", sensorState.cadenceRpm)
            putExtra("sensorSpeedKmh", sensorState.sensorSpeedKmh)
            putExtra("caloriesKcal", sensorState.caloriesKcal)
            putExtra("steps", currentRunningSteps())
            putExtra("sensorConnected", sensorState.connected)
            putExtra("sensorBattery", sensorState.batteryPercent ?: -1)
            putExtra("sensorName", sensorState.deviceName ?: "")
            putExtra("paused", isPaused)
            putExtra("pauseMode", pauseMode())
            putExtra("newPoint", newPoint)
            putExtra("gpsAccuracy", l?.accuracy ?: -1f)
            putExtra("hasLocation", l != null)
            putExtra(EXTRA_AUTO_PAUSE_DELAY_SEC, autoPauseDelaySec)
            putExtra(EXTRA_AUTO_PAUSE_COUNTDOWN_SEC, autoPauseCountdownSec())
            if (l != null) {
                // Map location is intentionally independent from route acceptance.
                putExtra("lat", l.latitude)
                putExtra("lng", l.longitude)
            }
        })
    }

    private fun currentRunningSteps(): Long {
        if (activityType != RideRecord.ACTIVITY_RUNNING) return 0L
        return max(bleEstimatedSteps.roundToLong(), StepCounterTracker.steps())
    }

    private fun recordSensorSample() {
        if (startedAtMs == 0L || isPaused) return
        val active = activeElapsedMs()
        val hr = sensorState.heartRateBpm
        val cadence = sensorState.cadenceRpm
        val sensorSpeed = sensorState.sensorSpeedKmh
        val calories = sensorState.caloriesKcal

        // If a watch/sensor exposes the standard Running Speed & Cadence profile,
        // integrate cadence over active time to create a live step count. Otherwise
        // fall back to Android's phone step counter.
        if (activityType == RideRecord.ACTIVITY_RUNNING &&
            "Running Speed/Cadence" in sensorState.supportedServices && cadence > 0
        ) {
            if (lastBleStepActiveMs > 0L && active >= lastBleStepActiveMs) {
                val deltaMs = active - lastBleStepActiveMs
                bleEstimatedSteps += cadence * (deltaMs / 60_000.0)
            }
            lastBleStepActiveMs = active
        }
        val steps = currentRunningSteps()

        if (hr <= 0 && cadence <= 0 && sensorSpeed <= 0.0 && calories <= 0.0 && steps <= 0L) return
        val last = sensorSamples.lastOrNull()
        if (last != null && active - last.activeElapsedMs < 700L) return
        sensorSamples += SensorSample(
            activeElapsedMs = active,
            // D7: timestampMs wall clock untuk tampilan/ekspor; durasi
            // memakai activeElapsedMs (elapsedRealtime) di atas.
            timestampMs = System.currentTimeMillis(),
            heartRateBpm = hr,
            cadenceRpm = cadence,
            sensorSpeedKmh = sensorSpeed,
            caloriesKcal = calories,
            steps = steps
        )
    }

    private fun List<Int>.averageOrZero(): Double = if (isEmpty()) 0.0 else average()

    /**
     * D1: autosave murah — dipanggil tiap detik dari ticker, tapi hanya menulis
     * bila sudah 30 detik sejak autosave terakhir. Ditambah pemicu tiap 50 titik
     * baru di handleLocation (maybeAutosaveAfterPoint). Penulisan jalan di
     * single-thread executor; bila satu tulis masih berjalan, pemicu berikutnya
     * dilewati dan dicoba lagi pada tick berikutnya.
     */
    private fun maybeAutosave() {
        if (startedAtMs == 0L || rideFinished || finishingRide) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutosaveElapsedMs < AUTOSAVE_INTERVAL_MS) return
        requestAutosave()
    }

    private fun maybeAutosaveAfterPoint() {
        if (startedAtMs == 0L || rideFinished || finishingRide) return
        if (points.size - lastAutosavePointCount < AUTOSAVE_POINT_STEP) return
        requestAutosave()
    }

    private fun requestAutosave() {
        if (!autosaveInFlight.compareAndSet(false, true)) return
        lastAutosaveElapsedMs = SystemClock.elapsedRealtime()
        lastAutosavePointCount = points.size
        // Snapshot disalin di main thread; tulis file di executor.
        val snapshot = buildCurrentRideRecord()
        autosaveExecutor.execute {
            try {
                if (RideStore.saveAutosave(this, snapshot) == null) {
                    Log.w(TAG, "Autosave gagal ditulis")
                }
            } finally {
                autosaveInFlight.set(false)
            }
        }
    }

    /**
     * D1: tulis autosave SINKRON sebagai upaya terakhir saat service dihancurkan
     * (onDestroy/onTaskRemoved). Sinkron karena proses bisa mati segera setelah
     * lifecycle kembali; try-catch penuh agar tidak pernah melempar dari lifecycle.
     * Catatan: satu tulis autosave yang sedang berjalan di executor bisa saja
     * mendarat sesudah tulis ini (snapshot paling lama 30 detik lebih tua) —
     * masih jauh lebih baik daripada kehilangan seluruh ride.
     */
    private fun bestEffortAutosave() {
        if (startedAtMs == 0L || rideFinished || rideId.isEmpty()) return
        runCatching {
            RideStore.saveAutosave(this, buildCurrentRideRecord())
        }.onFailure { t -> Log.e(TAG, "bestEffortAutosave gagal", t) }
    }

    /**
     * Snapshot ride yang sedang berjalan TANPA mengubah state akumulasi
     * (tidak seperti finishRide yang menutup activeAccumulatedMs). Dipakai
     * autosave dan finishRide agar keduanya menulis format yang sama.
     * `activeMsOverride` dipakai finishRide setelah menutup akumulator, supaya
     * durasi aktif tidak terhitung ganda.
     */
    private fun buildCurrentRideRecord(
        finishedAtMs: Long = System.currentTimeMillis(),
        activeMsOverride: Long? = null
    ): RideRecord {
        val active = activeMsOverride ?: activeElapsedMs()
        val avg = if (active > 0) distanceM / (active / 1000.0) * 3.6 else 0.0
        val totalSteps = currentRunningSteps()
        val measuredCadence = sensorSamples.map { it.cadenceRpm }.filter { it > 0 }
        val derivedRunningCadence =
            if (activityType == RideRecord.ACTIVITY_RUNNING && totalSteps > 0L && active > 0L) {
                (totalSteps / (active / 60_000.0)).toInt().coerceIn(0, 260)
            } else 0
        return RideRecord(
            id = rideId,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            activeDurationMs = active,
            distanceM = distanceM,
            avgSpeedKmh = avg,
            maxSpeedKmh = maxSpeedKmh,
            elevationGainM = elevationGainM,
            points = points.toList(),
            activityType = activityType,
            sensorSamples = sensorSamples.toList(),
            avgHeartRateBpm = sensorSamples.map { it.heartRateBpm }.filter { it > 0 }.averageOrZero().toInt(),
            maxHeartRateBpm = sensorSamples.maxOfOrNull { it.heartRateBpm } ?: 0,
            avgCadenceRpm = if (measuredCadence.isNotEmpty()) measuredCadence.average().toInt() else derivedRunningCadence,
            maxCadenceRpm = sensorSamples.map { it.cadenceRpm }.filter { it > 0 }.maxOrNull() ?: derivedRunningCadence,
            totalCaloriesKcal = sensorSamples.maxOfOrNull { it.caloriesKcal } ?: 0.0,
            totalSteps = totalSteps
        )
    }

    /**
     * D3 (Kelompok 6) — PETA THREAD TrackingService (baca ini sebelum mengubah):
     *
     * - MAIN THREAD (ringan saja): callback `FusedLocationProvider` 1 Hz
     *   (`handleLocation`: filter akurasi, jendela kecepatan, plausibility
     *   jarak, tambah titik — semua O(1)/O(10) per fix), ticker 1 detik
     *   (cek auto-pause, sampel sensor, pemicu autosave, broadcast UI),
     *   dan `sendBroadcast` state ke UI. TIDAK ADA serialisasi JSON, tulis
     *   file, atau loop atas seluruh `points`/`sensorSamples` di sini.
     * - `autosaveExecutor` (single-thread, Kelompok 1 — dipakai bersama):
     *   SEMUA kerja berat file — `RideStore.saveAutosave()` (autosave 30 dtk
     *   / 50 titik) dan `RideStore.save()` (save final di bawah). Satu thread
     *   = satu penulis file dalam satu waktu; urutan autosave → final →
     *   hapus-autosave terjaga tanpa lock tambahan. Yang disalin di main
     *   thread hanyalah snapshot ringan (`points.toList()` + agregat sensor
     *   O(samples) berisi operasi aritmetika sederhana — < 1 ms untuk ride
     *   3 jam); `toJson()` (membangun JSONObject per titik + string JSON
     *   beberapa MB) + `writeText` jalan di executor.
     * - PENGECUALIAN sinkron: `bestEffortAutosave()` di onDestroy/
     *   onTaskRemoved tetap sinkron (proses bisa mati segera setelah
     *   lifecycle kembali — tidak ada waktu menunggu executor).
     */
    private fun finishRide() {
        if (startedAtMs == 0L || finishingRide) return
        finishingRide = true
        runCatching { fused.removeLocationUpdates(locationCallback) }
        handler.removeCallbacksAndMessages(null)
        val finishedWallMs = System.currentTimeMillis()
        // D7: durasi aktif ditutup dari elapsedRealtime (bukan wall clock).
        if (!isPaused) activeAccumulatedMs +=
            (SystemClock.elapsedRealtime() - runningStartedElapsedMs).coerceAtLeast(0L)

        // D3: snapshot ringan di main thread, serialisasi + tulis file di
        // executor. Dulu `RideStore.save()` sinkron di sini — JSON ride 3 jam
        // (10.800 titik, beberapa MB) dibangun + ditulis di main thread
        // (risiko ANR, D3). Service tetap foreground sampai save selesai —
        // stopForeground/stopSelf BARU dipanggil di penyelesaian di bawah,
        // supaya OS tidak mematikan proses di tengah tulis.
        val record = buildCurrentRideRecord(
            finishedAtMs = finishedWallMs,
            activeMsOverride = activeAccumulatedMs
        )
        autosaveExecutor.execute {
            // D1/D9: tulis final atomik (RideStore.save). Bila gagal (disk
            // penuh/dll), JANGAN crash: autosave tetap ada sehingga ride masih
            // bisa dipulihkan saat app dibuka lagi
            // (recoverOrphanedAutosaves). Autosave hanya dihapus bila ride
            // final berhasil disimpan — supaya tidak ada duplikat dan tidak
            // ada ride yang hilang karena final gagal tapi autosave sudah
            // terhapus.
            val saved = runCatching { RideStore.save(this, record) }
                .onFailure { t -> Log.e(TAG, "finishRide: gagal menyimpan ride final", t) }
                .isSuccess
            if (saved) {
                rideFinished = true
                RideStore.deleteAutosave(this, startedAtMs, rideId)
            }
            handler.post {
                // Selalu sampai di sini (finally implisit: post di luar
                // runCatching di atas) — service tidak pernah nyangkut
                // foreground bila save gagal/terinterupsi.
                StepCounterTracker.stop()
                sendBroadcast(Intent(ACTION_FINISHED).apply { setPackage(packageName) })
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                // Executor tidak lagi dibutuhkan setelah ride ini; bila save
                // gagal, autosave yatim tetap bisa dipulihkan (D1) dan
                // onDestroy() menulis best-effort lagi bila perlu.
                autosaveExecutor.shutdown()
            }
        }
    }

    private fun updateNotification() {
        if (startedAtMs == 0L) return
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle(if (activityType == RideRecord.ACTIVITY_RUNNING) "S.I.C SPORT — Lari" else "S.I.C SPORT — Bersepeda")
                .setContentText(TrackingPreferences.autoPauseStatusText(autoPauseDelaySec))
                .setOngoing(true)
                .build()
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ride tracking",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
