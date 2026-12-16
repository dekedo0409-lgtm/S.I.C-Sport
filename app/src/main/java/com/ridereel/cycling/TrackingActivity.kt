package com.ridereel.cycling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Context.SENSOR_SERVICE
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.ridereel.cycling.databinding.ActivityTrackingBinding

class TrackingActivity : AppCompatActivity(), SensorEventListener {
    private lateinit var binding: ActivityTrackingBinding
    private var paused = false
    private var pauseMode = TrackingService.PAUSE_NONE
    private var autoPauseDelaySec = TrackingPreferences.DEFAULT_AUTO_PAUSE_SEC
    private var activityType = RideRecord.ACTIVITY_CYCLING
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private var headingUp = false
    private var azimuthDeg = 0f

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                TrackingService.ACTION_UPDATE -> renderUpdate(intent)
                TrackingService.ACTION_FINISHED -> {
                    startActivity(Intent(this@TrackingActivity, SummaryActivity::class.java))
                    finish()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityTrackingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        activityType = intent.getStringExtra(RecordActivity.EXTRA_ACTIVITY_TYPE) ?: RideRecord.ACTIVITY_CYCLING
        val isRunning = activityType == RideRecord.ACTIVITY_RUNNING
        binding.txtActivityTitle.text = if (isRunning) "LARI" else "BERSEPEDA"
        binding.txtSpeedLabel.text = if (isRunning) "Pace (min/km)" else "Kecepatan (km/j)"

        autoPauseDelaySec = TrackingPreferences.getAutoPauseDelaySec(this)
        renderAutoPauseButton()

        binding.mapView.clearLiveRoute()
        val guide = PlannedRouteStore.load(this)
        binding.mapView.setGuidePoints(guide.map { it.latitude to it.longitude })

        binding.btnAutoPauseMode.setOnClickListener {
            showAutoPauseDialog()
        }

        binding.btnPauseResume.setOnClickListener {
            val action = if (paused) TrackingService.ACTION_RESUME else TrackingService.ACTION_PAUSE
            startService(Intent(this, TrackingService::class.java).apply { this.action = action })
        }

        binding.btnFinish.setOnClickListener {
            startService(Intent(this, TrackingService::class.java).apply {
                action = TrackingService.ACTION_STOP
            })
        }

        binding.btnRecenter.setOnClickListener {
            binding.mapView.recenter()
        }

        binding.btnCompass.setOnClickListener {
            headingUp = !headingUp
            binding.txtCompassMode.text = if (headingUp) "Heading" else "North"
            binding.btnCompass.text = if (headingUp) "↑" else "N"
        }

        ContextCompat.startForegroundService(
            this,
            Intent(this, TrackingService::class.java).apply {
                action = TrackingService.ACTION_START
                putExtra(TrackingService.EXTRA_ACTIVITY_TYPE, activityType)
            }
        )
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter().apply {
                addAction(TrackingService.ACTION_UPDATE)
                addAction(TrackingService.ACTION_FINISHED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        runCatching { unregisterReceiver(receiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onPause() {
        sensorManager.unregisterListener(this)
        binding.mapView.onPause()
        super.onPause()
    }

    // B3 — osmdroid mengharuskan MapView.onDetach() saat destroy untuk
    // menghentikan tile-loading thread + melepas tile provider; tanpa itu
    // thread tile terus berjalan dan menahan Context Activity yang sudah
    // hancur. (MapView 6.1.20 juga memanggil onDetach() sendiri saat
    // lepas dari window, tapi panggilan eksplisit di sini adalah pola
    // yang didokumentasikan osmdroid dan menjamin pelepasan sedini
    // mungkin; onDetach ganda aman — detach() provider idempotent.)
    override fun onDestroy() {
        if (::binding.isInitialized) binding.mapView.onDetach()
        super.onDestroy()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ROTATION_VECTOR) return
        val rot = FloatArray(9)
        val ori = FloatArray(3)
        SensorManager.getRotationMatrixFromVector(rot, event.values)
        SensorManager.getOrientation(rot, ori)
        azimuthDeg = ((Math.toDegrees(ori[0].toDouble()).toFloat() + 360f) % 360f)
        binding.compassArrow.rotation = -azimuthDeg
        binding.txtBearing.text = "%03d°".format(azimuthDeg.toInt())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun showAutoPauseDialog() {
        val labels = arrayOf(
            "Auto",
            "10 detik",
            "15 detik",
            "20 detik",
            "Mati"
        )
        val values = TrackingPreferences.allowedAutoPauseValues
        val checkedIndex = values.indexOf(autoPauseDelaySec).let { if (it >= 0) it else 0 }

        AlertDialog.Builder(this)
            .setTitle("Auto Jeda")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = values[which]
                autoPauseDelaySec = selected
                TrackingPreferences.setAutoPauseDelaySec(this, selected)
                renderAutoPauseButton()

                startService(Intent(this, TrackingService::class.java).apply {
                    action = TrackingService.ACTION_SET_AUTO_PAUSE
                    putExtra(TrackingService.EXTRA_AUTO_PAUSE_DELAY_SEC, selected)
                })

                dialog.dismiss()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun renderAutoPauseButton() {
        binding.btnAutoPauseMode.text = TrackingPreferences.autoPauseButtonText(autoPauseDelaySec)
        binding.txtAutoPauseLabel.text = when (autoPauseDelaySec) {
            TrackingPreferences.AUTO_PAUSE_OFF -> "Auto Jeda Mati"
            TrackingPreferences.AUTO_PAUSE_SMART -> "Auto Jeda"
            else -> "Auto Jeda"
        }
    }

    private fun paceText(speedKmh: Double): String {
        if (speedKmh < 0.5) return "--:--"
        val totalSec = (3600.0 / speedKmh).toInt().coerceAtMost(59 * 60 + 59)
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }

    private fun renderUpdate(i: Intent) {
        val speed = i.getDoubleExtra("speedKmh", 0.0)
        val distanceM = i.getDoubleExtra("distanceM", 0.0)
        val activeMs = i.getLongExtra("activeMs", 0L)
        val accuracy = i.getFloatExtra("gpsAccuracy", -1f)
        val elevationGain = i.getDoubleExtra("elevationGainM", 0.0)
        val heartRate = i.getIntExtra("heartRateBpm", 0)
        val cadence = i.getIntExtra("cadenceRpm", 0)
        val sensorSpeed = i.getDoubleExtra("sensorSpeedKmh", 0.0)
        val calories = i.getDoubleExtra("caloriesKcal", 0.0)
        val steps = i.getLongExtra("steps", 0L)
        val sensorConnected = i.getBooleanExtra("sensorConnected", false)
        val sensorBattery = i.getIntExtra("sensorBattery", -1)
        val sensorName = i.getStringExtra("sensorName").orEmpty()
        paused = i.getBooleanExtra("paused", false)
        pauseMode = i.getStringExtra("pauseMode") ?: TrackingService.PAUSE_NONE
        autoPauseDelaySec = i.getIntExtra(
            TrackingService.EXTRA_AUTO_PAUSE_DELAY_SEC,
            autoPauseDelaySec
        )
        val autoPauseCountdownSec = i.getIntExtra(
            TrackingService.EXTRA_AUTO_PAUSE_COUNTDOWN_SEC,
            -1
        )
        renderAutoPauseButton()

        binding.txtSpeed.text = if (accuracy > 0) {
            if (activityType == RideRecord.ACTIVITY_RUNNING) paceText(speed) else "%.1f".format(speed)
        } else "--"
        binding.txtDistance.text = "%.2f".format(distanceM / 1000.0)
        binding.txtTime.text = Formatters.duration(activeMs)
        val zone = HeartRateZones.zoneFor(heartRate, SensorPreferences.getMaxHeartRate(this))
        binding.txtHeartRate.text = if (heartRate > 0) "♥ $heartRate BPM${zone?.let { " • ${it.label}" } ?: ""}" else "♥ -- BPM"
        binding.txtHeartRate.setTextColor(if (heartRate > 0) Color.rgb(255, 112, 104) else Color.WHITE)
        binding.txtCadence.text = if (activityType == RideRecord.ACTIVITY_RUNNING) {
            if (cadence > 0) "👟 $cadence SPM" else "👟 -- SPM"
        } else {
            if (cadence > 0) "⚡ $cadence RPM" else "⚡ -- RPM"
        }
        binding.txtElevationLive.text = "↗ +%.0f m".format(elevationGain)
        binding.txtSensorState.text = if (activityType == RideRecord.ACTIVITY_RUNNING) {
            val stepText = if (steps > 0) "👟 $steps langkah" else "👟 -- langkah"
            val kcalText = if (calories > 0.0) "🔥 %.0f kcal".format(calories) else "🔥 -- kcal"
            val device = if (sensorConnected) {
                val battery = if (sensorBattery >= 0) " • $sensorBattery%" else ""
                " • ${sensorName.ifBlank { "Sensor" }}$battery"
            } else ""
            "$stepText   •   $kcalText$device"
        } else if (sensorConnected) {
            val battery = if (sensorBattery >= 0) " • $sensorBattery%" else ""
            val ss = if (sensorSpeed > 0.0) " • %.1f sensor km/j".format(sensorSpeed) else ""
            val kcal = if (calories > 0.0) " • 🔥 %.0f kcal".format(calories) else ""
            "Sensor: ${sensorName.ifBlank { "Connected" }}$battery$ss$kcal"
        } else "Sensor tidak terhubung"
        binding.txtGps.text = when {
            accuracy <= 0 -> "Mencari GPS…"
            accuracy <= 15f -> "GPS bagus ±%.0fm".format(accuracy)
            accuracy <= 35f -> "GPS ±%.0fm".format(accuracy)
            else -> "GPS lemah ±%.0fm".format(accuracy)
        }

        when (pauseMode) {
            TrackingService.PAUSE_MANUAL -> {
                binding.txtStatus.text = "JEDA MANUAL"
                binding.txtPauseLabel.text = "LANJUT"
                binding.btnPauseResume.text = "▶"
            }
            TrackingService.PAUSE_AUTO -> {
                binding.txtStatus.text = "AUTO JEDA"
                binding.txtPauseLabel.text = "LANJUT"
                binding.btnPauseResume.text = "▶"
            }
            else -> {
                binding.txtStatus.text = if (autoPauseCountdownSec >= 0) {
                    "AUTO JEDA ${autoPauseCountdownSec}s"
                } else {
                    "MEREKAM"
                }
                binding.txtPauseLabel.text = "JEDA"
                binding.btnPauseResume.text = "Ⅱ"
            }
        }

        // The map uses every good GPS fix for a continuous visible trail. Distance/statistics still
        // use TrackingService's stricter filter, so a prettier map cannot inflate the recorded KM.
        if (i.getBooleanExtra("hasLocation", false)) {
            val lat = i.getDoubleExtra("lat", 0.0)
            val lng = i.getDoubleExtra("lng", 0.0)
            if (!paused && accuracy in 0f..55f) {
                binding.mapView.appendLivePoint(lat, lng)
            } else {
                binding.mapView.setCurrentLocation(lat, lng)
            }
        }
    }
}
