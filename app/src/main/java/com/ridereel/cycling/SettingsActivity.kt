package com.ridereel.cycling

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity(), BleSensorManager.Listener {
    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.settingsScroll, 2)
        binding.btnBack.setOnClickListener { finish() }
        binding.cardDevices.setOnClickListener { startActivity(Intent(this, DeviceHubActivity::class.java)) }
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
        binding.deviceStatus.text = if (state.connected) {
            "🟢 ${state.deviceName ?: "Connected"}${state.batteryPercent?.let { " • $it%" } ?: ""}"
        } else {
            "🔴 No device connected"
        }
    }
}
