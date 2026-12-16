package com.ridereel.cycling

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.ridereel.cycling.databinding.ActivityDeviceHubBinding

class DeviceHubActivity : AppCompatActivity(), BleSensorManager.Listener {
    private lateinit var binding: ActivityDeviceHubBinding

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshState(BleSensorManager.currentState())
        if (BleSensorManager.canScan(this)) BleSensorManager.startScan(this)
    }

    private val bluetoothEnableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (BleSensorManager.canScan(this)) BleSensorManager.startScan(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDeviceHubBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.deviceHubScroll, 2)
        BleSensorManager.init(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnScan.setOnClickListener { ensurePermissionsThenScan() }
        binding.btnDisconnect.setOnClickListener { BleSensorManager.disconnect(false) }
        binding.btnForget.setOnClickListener { BleSensorManager.disconnect(true) }
        binding.btnReconnect.setOnClickListener { BleSensorManager.autoReconnectLast(this) }

        binding.btnMaxHr.setOnClickListener { showNumberDialog(true) }
        binding.btnWheelSize.setOnClickListener { showNumberDialog(false) }
        renderPreferences()
    }

    override fun onStart() {
        super.onStart()
        BleSensorManager.addListener(this, this)
        BleSensorManager.autoReconnectLast(this)
    }

    override fun onStop() {
        BleSensorManager.removeListener(this)
        BleSensorManager.stopScan()
        super.onStop()
    }

    override fun onSensorState(state: BleSensorManager.SensorState) = refreshState(state)

    override fun onScanResults(devices: List<BleSensorManager.ScannedDevice>) {
        binding.deviceList.removeAllViews()
        if (devices.isEmpty()) {
            binding.emptyDevices.visibility = View.VISIBLE
            return
        }
        binding.emptyDevices.visibility = View.GONE
        devices.forEach { d ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(18.dp, 14.dp, 18.dp, 14.dp)
                background = GradientDrawable().apply {
                    setColor(Color.rgb(20, 20, 20)); cornerRadius = 24f
                    setStroke(1, Color.rgb(58, 58, 60))
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 10.dp }
                isClickable = true
                isFocusable = true
                setOnClickListener { BleSensorManager.connect(this@DeviceHubActivity, d.address) }
            }
            card.addView(TextView(this).apply {
                text = d.name
                setTextColor(Color.WHITE); textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = "${d.serviceHint}  •  ${d.rssi} dBm\n${d.address}"
                setTextColor(Color.rgb(170, 170, 175)); textSize = 12f; setPadding(0, 5.dp, 0, 0)
            })
            binding.deviceList.addView(card)
        }
    }

    private fun refreshState(s: BleSensorManager.SensorState) {
        binding.connectionDot.setTextColor(if (s.connected) Color.rgb(82, 210, 120) else Color.rgb(232, 82, 42))
        binding.connectionTitle.text = when {
            s.connected -> s.deviceName ?: "Sensor terhubung"
            s.connecting -> "Menghubungkan…"
            else -> "No device connected"
        }
        val extras = buildList {
            if (s.batteryPercent != null) add("Baterai ${s.batteryPercent}%")
            if (s.supportedServices.isNotEmpty()) add(s.supportedServices.joinToString(" + "))
        }
        binding.connectionSubtitle.text = if (extras.isNotEmpty()) extras.joinToString(" • ") else s.message
        binding.liveHr.text = if (s.heartRateBpm > 0) "${s.heartRateBpm} BPM" else "-- BPM"
        binding.liveCadence.text = if (s.cadenceRpm > 0) "${s.cadenceRpm} CAD" else "-- CAD"
        binding.liveSensorSpeed.text = if (s.sensorSpeedKmh > 0) "%.1f KM/J".format(s.sensorSpeedKmh) else "-- KM/J"
        binding.liveCalories.text = if (s.caloriesKcal > 0.0) "Energy: %.0f kcal".format(s.caloriesKcal) else "Energy: -- kcal"
        binding.sensorCapabilityHint.text = if (!s.connected) {
            "Connect device untuk cek data yang benar-benar dibroadcast."
        } else {
            buildString {
                append(if ("Heart Rate" in s.supportedServices) "♥ Heart Rate: tersedia" else "♥ Heart Rate: tidak dibroadcast via BLE")
                append("\n")
                append(if ("Cadence/Speed" in s.supportedServices) "⚡ Cycling cadence/speed: tersedia" else "⚡ Cycling cadence/speed: tidak tersedia")
                append("\n")
                append(if ("Running Speed/Cadence" in s.supportedServices) "👟 Running cadence: tersedia • steps bisa dihitung" else "👟 Running steps: pakai sensor langkah HP jika jam tidak broadcast")
                append("\n")
                append(if (s.caloriesKcal > 0.0) "🔥 Kcal: diterima dari device" else "🔥 Kcal: device belum mengirim Energy Expended")
            }
        }
        binding.btnDisconnect.isEnabled = s.connected || s.connecting
        binding.btnForget.isEnabled = BleSensorManager.hasSavedDevice(this)
        binding.btnReconnect.isEnabled = !s.connected && BleSensorManager.hasSavedDevice(this)
        binding.btnScan.text = if (s.scanning) "MENCARI…" else "+ CONNECT DEVICE"
    }

    private fun ensurePermissionsThenScan() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            bluetoothEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        BleSensorManager.startScan(this)
    }

    private fun renderPreferences() {
        val maxHr = SensorPreferences.getMaxHeartRate(this)
        binding.btnMaxHr.text = "Max HR  $maxHr BPM"
        binding.btnWheelSize.text = "Lingkar roda  ${SensorPreferences.getWheelCircumferenceMm(this)} mm"
        binding.zoneLegend.text = HeartRateZones.zones(maxHr).joinToString("   ") { "${it.label} ${it.minBpm}-${it.maxBpm}" }
    }

    private fun showNumberDialog(maxHr: Boolean) {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(if (maxHr) SensorPreferences.getMaxHeartRate(this@DeviceHubActivity).toString() else SensorPreferences.getWheelCircumferenceMm(this@DeviceHubActivity).toString())
            selectAll()
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (maxHr) "Max Heart Rate" else "Lingkar roda (mm)")
            .setMessage(if (maxHr) "Dipakai untuk zona Z1–Z5." else "Dipakai jika sensor CSC mengirim wheel revolutions. Contoh 700x25C sekitar 2105 mm.")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                input.text.toString().toIntOrNull()?.let {
                    if (maxHr) SensorPreferences.setMaxHeartRate(this, it) else SensorPreferences.setWheelCircumferenceMm(this, it)
                }
                renderPreferences()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()
}
