package com.ridereel.cycling

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlin.math.max

/**
 * Phone step-counter fallback for running sessions.
 * If a BLE Running Speed/Cadence sensor is available, TrackingService prefers that cadence.
 */
object StepCounterTracker : SensorEventListener {
    private var manager: SensorManager? = null
    private var baseline: Float? = null
    private var latest: Float? = null
    private var active = false

    fun start(context: Context) {
        stop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
        ) return
        val m = context.getSystemService(SensorManager::class.java) ?: return
        val sensor = m.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        baseline = null
        latest = null
        active = m.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        manager = m
    }

    fun steps(): Long {
        val b = baseline ?: return 0L
        val l = latest ?: return 0L
        return max(0f, l - b).toLong()
    }

    fun stop() {
        manager?.unregisterListener(this)
        manager = null
        active = false
        baseline = null
        latest = null
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val v = event?.values?.firstOrNull() ?: return
        if (baseline == null) baseline = v
        latest = v
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
