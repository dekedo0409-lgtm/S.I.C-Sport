package com.ridereel.cycling

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.content.Context
import android.location.LocationManager
import android.provider.Settings
import com.google.android.gms.location.Priority
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.ridereel.cycling.databinding.ActivityRecordBinding

class RecordActivity : AppCompatActivity(), BleSensorManager.Listener {
    companion object { const val EXTRA_ACTIVITY_TYPE = "activityType" }
    private lateinit var binding: ActivityRecordBinding
    private var activityType = RideRecord.ACTIVITY_CYCLING
    private var pendingStart = false
    private var gpsPreviewReady = false
    private val readinessHandler = Handler(Looper.getMainLooper())

    private val requestPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) {
            if (pendingStart) { pendingStart = false; openTracker() } else locatePreview()
        } else {
            pendingStart = false
            binding.gpsHint.text = "Izin lokasi presisi ditolak — GPS tidak bisa aktif"
            Toast.makeText(this, "Izinkan lokasi presisi agar GPS aktif", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecordBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTop(binding.recordScroll, 2)
        UiInsets.applyBottom(binding.bottomNav)
        activityType = intent.getStringExtra(EXTRA_ACTIVITY_TYPE) ?: RideRecord.ACTIVITY_CYCLING


        binding.tabCycling.setOnClickListener { setActivity(RideRecord.ACTIVITY_CYCLING) }
        binding.tabRunning.setOnClickListener { setActivity(RideRecord.ACTIVITY_RUNNING) }

        val autoButtons = listOf(
            binding.apAuto to TrackingPreferences.AUTO_PAUSE_SMART,
            binding.ap10 to 10,
            binding.ap15 to 15,
            binding.ap20 to 20,
            binding.apOff to TrackingPreferences.AUTO_PAUSE_OFF
        )
        autoButtons.forEach { (view, value) -> view.setOnClickListener { selectAutoPause(value) } }

        binding.btnStartRecording.setOnClickListener { ensurePermissionsAndStart() }
        binding.btnDevices.setOnClickListener { startActivity(Intent(this, DeviceHubActivity::class.java)) }
        // The map-side button is a real GPS recenter action; route/settings live in the menu beside Record.
        binding.btnOpenRoute.setOnClickListener {
            binding.mapPreview.recenter()
            Toast.makeText(this, "Map kembali ke posisi GPS", Toast.LENGTH_SHORT).show()
        }
        binding.btnRecordMenu.setOnClickListener { showRecordMenu(it) }
        binding.btnClearPlannedRoute.setOnClickListener {
            PlannedRouteStore.clear(this)
            renderPlannedRoute()
            Toast.makeText(this, "Rute panduan dihapus", Toast.LENGTH_SHORT).show()
        }
        binding.navHome.setOnClickListener { startActivity(Intent(this, MainActivity::class.java)); finish() }
        binding.navActivities.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        binding.navGoals.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }
        binding.navProfile.setOnClickListener { startActivity(Intent(this, ProfileActivity::class.java)) }

        setActivity(activityType)
        renderAutoPause()
        ensurePreviewPermission()
        renderPlannedRoute()
    }


    private fun showRecordMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add("Rencana rute")
            menu.add("Perangkat sensor")
            menu.add("Pengaturan")
            setOnMenuItemClickListener { item ->
                when (item.title.toString()) {
                    "Rencana rute" -> startActivity(Intent(this@RecordActivity, RoutePlannerActivity::class.java))
                    "Perangkat sensor" -> startActivity(Intent(this@RecordActivity, DeviceHubActivity::class.java))
                    "Pengaturan" -> startActivity(Intent(this@RecordActivity, SettingsActivity::class.java))
                }
                true
            }
            show()
        }
    }

    private fun setActivity(type: String) {
        activityType = type
        val cycling = type == RideRecord.ACTIVITY_CYCLING
        binding.tabCycling.setBackgroundResource(if (cycling) R.drawable.card_ember_active else R.drawable.card_ember)
        binding.tabRunning.setBackgroundResource(if (!cycling) R.drawable.card_ember_active else R.drawable.card_ember)
        binding.metricCenterLabel.text = if (cycling) "KECEPATAN" else "PACE"
        binding.metricCenterValue.text = if (cycling) "0,0 km/j" else "--:-- min/km"
    }

    private fun selectAutoPause(value: Int) {
        TrackingPreferences.setAutoPauseDelaySec(this, value)
        renderAutoPause()
    }

    private fun renderAutoPause() {
        val value = TrackingPreferences.getAutoPauseDelaySec(this)
        val views = listOf(binding.apAuto to TrackingPreferences.AUTO_PAUSE_SMART, binding.ap10 to 10, binding.ap15 to 15, binding.ap20 to 20, binding.apOff to TrackingPreferences.AUTO_PAUSE_OFF)
        views.forEach { (v, x) -> v.setBackgroundResource(if (value == x) R.drawable.card_ember_active else R.drawable.card_dark_soft) }
    }

    private fun renderPlannedRoute() {
        val p = PlannedRouteStore.load(this)
        val hasRoute = p.size >= 2
        binding.routeState.visibility = if (hasRoute) View.VISIBLE else View.GONE
        binding.routeState.text = if (hasRoute) "Rute panduan • ${p.size} titik" else ""
        binding.btnClearPlannedRoute.visibility = if (hasRoute) View.VISIBLE else View.GONE
        binding.btnClearPlannedRoute.isEnabled = hasRoute
        binding.mapPreview.setGuidePoints(p.map { it.latitude to it.longitude })
    }

    private fun ensurePreviewPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            locatePreview()
        } else {
            // Minta izin runtime LANGSUNG saat Rekam dibuka. Dulu hanya
            // menulis "GPS belum diizinkan" tanpa pernah meminta, sehingga
            // setelah install ulang (izin ter-reset) GPS tidak akan pernah
            // aktif sampai tombol Start ditekan.
            binding.gpsHint.text = "GPS belum diizinkan — ketuk untuk mengizinkan"
            binding.gpsHint.setOnClickListener { requestLocationPermission() }
            requestLocationPermission()
        }
    }

    private fun requestLocationPermission() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions.launch(perms.toTypedArray())
    }

    private fun locatePreview() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        // GPS perangkat mati = tidak akan ada fix sama sekali. Beri tahu user
        // dan arahkan ke pengaturan, jangan diam-diam "Mencari GPS…".
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val gpsOn = lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
            lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        if (!gpsOn) {
            gpsPreviewReady = false
            binding.gpsHint.text = "GPS HP mati — ketuk untuk menyalakan"
            binding.gpsHint.setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
            return
        }
        binding.gpsHint.setOnClickListener(null)
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fun show(loc: android.location.Location?) {
            if (isDestroyed || isFinishing) return
            if (loc != null) {
                binding.mapPreview.setCurrentLocation(loc.latitude, loc.longitude)
                gpsPreviewReady = loc.accuracy in 0f..80f
                binding.gpsHint.text = "GPS siap ±%.0fm".format(loc.accuracy)
            } else {
                gpsPreviewReady = false
                binding.gpsHint.text = "Mencari GPS…"
            }
        }
        // lastLocation sering null (baru install / GPS baru nyala): minta fix
        // aktif akurasi tinggi, bukan hanya menunggu cache.
        fused.lastLocation.addOnSuccessListener { loc ->
            if (loc != null) show(loc) else {
                binding.gpsHint.text = "Mencari GPS…"
                runCatching {
                    fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                        .addOnSuccessListener { fresh -> show(fresh) }
                        .addOnFailureListener { binding.gpsHint.text = "GPS gagal — cek izin & lokasi HP" }
                }
            }
        }.addOnFailureListener { binding.gpsHint.text = "GPS gagal — cek izin & lokasi HP" }
    }

    private fun ensurePermissionsAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            openTracker(); return
        }
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        if (activityType == RideRecord.ACTIVITY_RUNNING && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms += Manifest.permission.ACTIVITY_RECOGNITION
        }
        pendingStart = true
        requestPermissions.launch(perms.toTypedArray())
    }

    private fun openTracker() {
        prepareDevicesAndStart()
    }

    private fun prepareDevicesAndStart() {
        BleSensorManager.autoReconnectLast(this)
        val hasSavedSensor = BleSensorManager.hasSavedDevice(this)
        val startedWaiting = System.currentTimeMillis()
        binding.btnStartRecording.isEnabled = false
        binding.btnStartRecording.alpha = 0.55f

        fun launch() {
            readinessHandler.removeCallbacksAndMessages(null)
            binding.btnStartRecording.isEnabled = true
            binding.btnStartRecording.alpha = 1f
            startActivity(Intent(this, TrackingActivity::class.java).putExtra(EXTRA_ACTIVITY_TYPE, activityType))
        }

        val check = object : Runnable {
            override fun run() {
                val sensorReady = !hasSavedSensor || BleSensorManager.currentState().connected
                val timedOut = System.currentTimeMillis() - startedWaiting >= 6_000L
                if ((gpsPreviewReady && sensorReady) || timedOut) {
                    launch()
                } else {
                    binding.gpsHint.text = when {
                        !gpsPreviewReady && !sensorReady -> "Menunggu GPS + sensor…"
                        !gpsPreviewReady -> "Menunggu GPS…"
                        else -> "GPS siap • menghubungkan sensor…"
                    }
                    readinessHandler.postDelayed(this, 400L)
                }
            }
        }
        readinessHandler.post(check)
    }

    override fun onStart() {
        super.onStart()
        BleSensorManager.addListener(this, this)
        BleSensorManager.autoReconnectLast(this)
    }

    override fun onStop() {
        BleSensorManager.removeListener(this)
        super.onStop()
    }

    override fun onSensorState(state: BleSensorManager.SensorState) {
        if (!::binding.isInitialized || isDestroyed) return
        binding.sensorState.text = if (state.connected) {
            val hr = if (state.heartRateBpm > 0) " • ♥ ${state.heartRateBpm} BPM" else ""
            val bat = state.batteryPercent?.let { " • $it%" } ?: ""
            "🟢 ${state.deviceName ?: "Device"}$hr$bat"
        } else if (BleSensorManager.hasSavedDevice(this)) {
            "🟠 ${BleSensorManager.savedDeviceLabel(this) ?: "Device tersimpan"} • auto reconnect"
        } else "🔴 No device connected"
    }

    override fun onResume() {
        super.onResume()
        binding.mapPreview.onResume()
        renderPlannedRoute()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            binding.gpsHint.setOnClickListener(null)
            locatePreview()
        }
    }

    override fun onPause() {
        binding.mapPreview.onPause()
        super.onPause()
    }
    // B3: MapView.onDetach() — hentikan tile thread + lepas tile provider
    // (lihat TrackingActivity.onDestroy untuk penjelasan).
    override fun onDestroy() {
        readinessHandler.removeCallbacksAndMessages(null)
        if (::binding.isInitialized) binding.mapPreview.onDetach()
        super.onDestroy()
    }
}
