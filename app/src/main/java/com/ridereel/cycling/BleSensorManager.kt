package com.ridereel.cycling

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

/**
 * BLE-first Device Hub for S.I.C.
 * Supports standard Heart Rate, Cycling Speed/Cadence, Running Speed/Cadence, and Battery services.
 * Vendor smartwatches that do not broadcast these standard GATT services may need a dedicated adapter later.
 */
object BleSensorManager {
    data class SensorState(
        val connected: Boolean = false,
        val connecting: Boolean = false,
        val scanning: Boolean = false,
        val deviceName: String? = null,
        val address: String? = null,
        val batteryPercent: Int? = null,
        val heartRateBpm: Int = 0,
        val cadenceRpm: Int = 0,
        val sensorSpeedKmh: Double = 0.0,
        val caloriesKcal: Double = 0.0,
        val supportedServices: Set<String> = emptySet(),
        val message: String = "Tidak ada perangkat terhubung"
    )

    data class ScannedDevice(
        val name: String,
        val address: String,
        val rssi: Int,
        val serviceHint: String
    )

    interface Listener {
        fun onSensorState(state: SensorState) {}
        fun onScanResults(devices: List<ScannedDevice>) {}
    }

    private const val PREF = "sic_ble_device"
    private const val KEY_ADDRESS = "last_address"
    private const val KEY_NAME = "last_name"
    private const val SCAN_MS = 12_000L

    // D8 (FASE 3 Kelompok 6) — reconnect dibatasi + data basi jadi 0.
    // Reconnect: maks 5 percobaan dengan backoff eksponensial 3 dtk → 6 →
    // 12 → 24 → 48 dtk (total ±93 dtk) lalu berhenti dengan pesan — dulu
    // reconnect dijadwalkan ulang tanpa batas setiap kali putus. 5× bukan
    // angka magis: cukup untuk gangguan sesaat (sensor lewat tubuh/ponsel
    // di saku), tidak sampai menguras baterai semalaman bila sensor memang
    // mati/hilang. Penghitung di-reset saat terhubung / connect manual /
    // putus manual / perangkat dilupakan.
    private const val MAX_RECONNECT_ATTEMPTS = 5
    private const val RECONNECT_BASE_DELAY_MS = 3_000L
    private const val RECONNECT_MAX_DELAY_MS = 60_000L
    // Staleness: sensor CSC/RSC memberi notifikasi ~1 Hz saat bergerak; bila
    // tidak ada update kecepatan/kadens selama 5 detik (= 5 notifikasi
    // hilang — jauh di atas jitter, cukup cepat supaya angka basi tidak
    // menempel di layar), keduanya turun ke 0. Heart rate tidak di-nol-kan:
    // HR boleh bertahan dari notifikasi terakhir; yang diminta tugas ini
    // hanya kecepatan/kadens.
    private const val SENSOR_STALE_MS = 5_000L

    private val HR_SERVICE = uuid16(0x180D)
    private val HR_MEASUREMENT = uuid16(0x2A37)
    private val CSC_SERVICE = uuid16(0x1816)
    private val CSC_MEASUREMENT = uuid16(0x2A5B)
    private val RSC_SERVICE = uuid16(0x1814)
    private val RSC_MEASUREMENT = uuid16(0x2A53)
    private val BATTERY_SERVICE = uuid16(0x180F)
    private val BATTERY_LEVEL = uuid16(0x2A19)
    private val CCCD = uuid16(0x2902)

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val scanned = linkedMapOf<String, ScannedDevice>()
    private var appContext: Context? = null
    private var gatt: BluetoothGatt? = null
    private var state = SensorState()
    private var scanCallback: ScanCallback? = null
    private var autoReconnectAttempted = false
    private var manualDisconnect = false

    // D8 — SEMUA callback terjadwal disimpan sebagai Runnable bernama supaya
    // bisa dibatalkan (`removeCallbacks`) di stopScan()/disconnect()/
    // cancelPendingCallbacks(). Dulu semuanya lambda anonim di
    // postDelayed — tidak pernah dibatalkan (grep removeCallbacks = 0):
    // timeout scan tetap menembak setelah stopScan, reconnect tetap
    // menembak setelah service mati, enable-notify menembak pada gatt lama
    // setelah reconnect ke perangkat lain.
    private var scanTimeoutRunnable: Runnable? = null
    private var reconnectRunnable: Runnable? = null
    private var enableCscRunnable: Runnable? = null
    private var enableRscRunnable: Runnable? = null
    private var readBatteryRunnable: Runnable? = null
    private val stalenessRunnable = Runnable { checkMotionStaleness() }
    private var reconnectAttempts = 0
    private var lastMotionUpdateElapsedMs = 0L

    private var prevWheelRevs: Long? = null
    private var prevWheelEvent: Int? = null
    private var prevCrankRevs: Int? = null
    private var prevCrankEvent: Int? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun currentState(): SensorState = state

    fun addListener(context: Context, listener: Listener) {
        init(context)
        listeners += listener
        listener.onSensorState(state)
        listener.onScanResults(scanned.values.toList())
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun hasSavedDevice(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ADDRESS, null) != null

    fun savedDeviceLabel(context: Context): String? {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val address = p.getString(KEY_ADDRESS, null) ?: return null
        return p.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: address
    }

    fun clearSavedDevice(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
        autoReconnectAttempted = false
        manualDisconnect = false
        // D8: perangkat dilupakan = loop reconnect ikut berhenti.
        reconnectAttempts = 0
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    fun canScan(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun canConnect(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun startScan(context: Context) {
        init(context)
        if (!canScan(context)) {
            updateState(state.copy(message = "Izin Bluetooth belum diberikan"))
            return
        }
        val adapter = adapter(context)
        if (adapter == null || !adapter.isEnabled) {
            updateState(state.copy(message = "Bluetooth mati"))
            return
        }
        stopScan()
        scanned.clear()
        val scanner = adapter.bluetoothLeScanner ?: run {
            updateState(state.copy(message = "BLE scanner tidak tersedia")); return
        }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = handleScanResult(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach(::handleScanResult) }
            override fun onScanFailed(errorCode: Int) {
                updateState(state.copy(scanning = false, message = "Scan gagal ($errorCode)"))
            }
        }
        scanCallback = cb
        updateState(state.copy(scanning = true, message = "Mencari smartwatch & sensor BLE…"))
        scanner.startScan(cb)
        scanTimeoutRunnable = Runnable { stopScan() }
        handler.postDelayed(scanTimeoutRunnable!!, SCAN_MS)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        // D8: batalkan timeout scan — dulu lambda anonimnya tetap menembak
        // setelah stopScan() manual dan memanggil stopScan() kedua kalinya.
        scanTimeoutRunnable?.let { handler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        val ctx = appContext ?: return
        val cb = scanCallback ?: return
        if (canScan(ctx)) runCatching { adapter(ctx)?.bluetoothLeScanner?.stopScan(cb) }
        scanCallback = null
        if (state.scanning) updateState(state.copy(scanning = false, message = if (state.connected) "Terhubung" else "Scan selesai"))
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        val ctx = appContext ?: return
        if (!canConnect(ctx)) return
        val advertised = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
        val hint = when {
            HR_SERVICE in advertised && RSC_SERVICE in advertised -> "HR + Running Cadence"
            HR_SERVICE in advertised && CSC_SERVICE in advertised -> "HR + Cadence/Speed"
            RSC_SERVICE in advertised -> "Running Speed/Cadence"
            HR_SERVICE in advertised -> "Heart Rate"
            CSC_SERVICE in advertised -> "Cadence/Speed"
            else -> "BLE Device"
        }
        val name = result.device.name?.takeIf { it.isNotBlank() }
            ?: result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
            ?: "Perangkat BLE"
        scanned[result.device.address] = ScannedDevice(name, result.device.address, result.rssi, hint)
        listeners.forEach { it.onScanResults(scanned.values.sortedByDescending { d -> d.rssi }) }
    }

    fun autoReconnectLast(context: Context) {
        init(context)
        if (state.connected || state.connecting || manualDisconnect || autoReconnectAttempted || !canConnect(context)) return
        val address = savedAddress(context) ?: return
        autoReconnectAttempted = true
        connectInternal(context, address, isAutoReconnect = true)
    }

    /**
     * D8 — batalkan SEMUA callback BLE yang terjadwal (scan timeout,
     * reconnect, enable-notify, baca baterai, cek staleness) TANPA memutus
     * koneksi GATT yang masih hidup. Dipanggil dari disconnect() dan dari
     * TrackingService.onDestroy() (D5) supaya tidak ada runnable BLE yang
     * menembak setelah pemiliknya mati. Aman dipanggil berulang kali.
     */
    fun cancelPendingCallbacks() {
        scanTimeoutRunnable?.let { handler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        enableCscRunnable?.let { handler.removeCallbacks(it) }
        enableCscRunnable = null
        enableRscRunnable?.let { handler.removeCallbacks(it) }
        enableRscRunnable = null
        readBatteryRunnable?.let { handler.removeCallbacks(it) }
        readBatteryRunnable = null
        handler.removeCallbacks(stalenessRunnable)
    }

    private fun savedAddress(context: Context): String? =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_ADDRESS, null)

    /**
     * D8 — jadwalkan reconnect berikutnya SETELAH putus tak terduga, dengan
     * batas percobaan + backoff eksponensial. Bila batas habis, berhenti dan
     * beri pesan (dulu: dijadwalkan ulang selamanya tiap 3 detik).
     * Juga mereset `autoReconnectAttempted` bila batas habis, supaya pintu
     * masuk lain (RecordActivity/DeviceHub → autoReconnectLast) masih bisa
     * mencoba lagi nanti.
     */
    private fun scheduleReconnect(context: Context) {
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            autoReconnectAttempted = false
            updateState(state.copy(message = "Tidak bisa terhubung kembali — hubungkan manual dari Device Hub"))
            return
        }
        val delayMs = minOf(
            RECONNECT_BASE_DELAY_MS * (1L shl reconnectAttempts),
            RECONNECT_MAX_DELAY_MS
        )
        reconnectAttempts++
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        val ctx = context.applicationContext
        reconnectRunnable = Runnable {
            if (state.connected || state.connecting || manualDisconnect) return@Runnable
            val address = savedAddress(ctx) ?: return@Runnable
            connectInternal(ctx, address, isAutoReconnect = true)
        }
        handler.postDelayed(reconnectRunnable!!, delayMs)
    }

    @SuppressLint("MissingPermission")
    fun connect(context: Context, address: String) {
        // Connect manual (pengguna mengetuk perangkat): ambil alih dari
        // loop reconnect otomatis — batalkan jadwalnya, reset penghitung.
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        reconnectAttempts = 0
        connectInternal(context, address, isAutoReconnect = false)
    }

    @SuppressLint("MissingPermission")
    private fun connectInternal(context: Context, address: String, isAutoReconnect: Boolean) {
        init(context)
        // D8: kegagalan AWAL (sebelum connectGatt) dulu membiarkan
        // `autoReconnectAttempted=true` sehingga autoReconnectLast berikutnya
        // (mis. RecordActivity onResume) terblokir selamanya. Sekarang flag
        // di-reset di semua jalur gagal awal; bila dari loop reconnect,
        // jadwalkan percobaan berikutnya (tetap dalam batas).
        fun failEarly(message: String) {
            autoReconnectAttempted = false
            updateState(state.copy(message = message))
            if (isAutoReconnect) scheduleReconnect(context)
        }
        if (!canConnect(context)) {
            failEarly("Izin Bluetooth Connect belum diberikan"); return
        }
        val adapter = adapter(context)
        if (adapter == null || !adapter.isEnabled) {
            failEarly("Bluetooth mati"); return
        }
        stopScan()
        manualDisconnect = false
        runCatching { gatt?.close() }
        gatt = null
        resetCscCounters()
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: run {
            failEarly("Alamat perangkat tidak valid"); return
        }
        val deviceName = runCatching { device.name }.getOrNull() ?: scanned[address]?.name ?: address
        updateState(SensorState(connecting = true, deviceName = deviceName, address = address, message = "Menghubungkan $deviceName…"))
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context.applicationContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context.applicationContext, false, gattCallback)
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(forgetDevice: Boolean = false) {
        val ctx = appContext
        manualDisconnect = true
        // D8: batalkan semua callback terjadwal (reconnect/enable-notify/
        // staleness) supaya tidak ada yang menembak setelah putus manual.
        // Putus manual juga mereset penghitung reconnect.
        cancelPendingCallbacks()
        reconnectAttempts = 0
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        resetCscCounters()
        if (forgetDevice && ctx != null) clearSavedDevice(ctx)
        updateState(SensorState(message = if (forgetDevice) "Perangkat dilupakan" else "Terputus"))
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val ctx = appContext ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // D8: terhubung = loop reconnect selesai; reset penghitung
                // supaya putus berikutnya mendapat jatah percobaan penuh lagi.
                reconnectAttempts = 0
                reconnectRunnable?.let { handler.removeCallbacks(it) }
                reconnectRunnable = null
                lastMotionUpdateElapsedMs = SystemClock.elapsedRealtime()
                val name = if (canConnect(ctx)) runCatching { gatt.device.name }.getOrNull() else null
                val address = gatt.device.address
                ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putString(KEY_ADDRESS, address)
                    .putString(KEY_NAME, name ?: state.deviceName ?: address)
                    .apply()
                updateState(state.copy(connected = true, connecting = false, deviceName = name ?: state.deviceName, address = address, message = "Terhubung • membaca sensor…"))
                runCatching { gatt.discoverServices() }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runCatching { gatt.close() }
                this@BleSensorManager.gatt = null
                resetCscCounters()
                // D8: kecepatan/kadens basi langsung 0 saat putus (bukan
                // menempel di nilai terakhir) + batalkan cek staleness.
                handler.removeCallbacks(stalenessRunnable)
                updateState(state.copy(connected = false, connecting = false, heartRateBpm = 0, cadenceRpm = 0, sensorSpeedKmh = 0.0, message = "Koneksi terputus"))
                // D8: reconnect DIBATASI (maks 5, backoff) — dulu
                // `autoReconnectAttempted=false` + postDelayed 3 dtk tanpa
                // batas, selamanya, setiap kali putus.
                if (!manualDisconnect && savedAddress(ctx) != null) {
                    scheduleReconnect(ctx)
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val found = mutableSetOf<String>()
            if (gatt.getService(HR_SERVICE) != null) found += "Heart Rate"
            if (gatt.getService(CSC_SERVICE) != null) found += "Cadence/Speed"
            if (gatt.getService(RSC_SERVICE) != null) found += "Running Speed/Cadence"
            if (gatt.getService(BATTERY_SERVICE) != null) found += "Battery"
            updateState(state.copy(supportedServices = found, message = if (found.isEmpty()) "Terhubung, tapi sensor standar belum ditemukan" else "Aktif • ${found.joinToString()}"))

            gatt.getService(HR_SERVICE)?.getCharacteristic(HR_MEASUREMENT)?.let { enableNotify(gatt, it) }
            // D8: dulu 3 lambda anonim postDelayed (350/700/1050 ms) tanpa
            // removeCallbacks dan tanpa cek gatt — setelah disconnect +
            // reconnect ke perangkat lain, runnable lama tetap menembak dan
            // mengaktifkan notify pada gatt yang sudah ditutup. Sekarang
            // Runnable bernama (bisa dibatalkan di disconnect()) + guard
            // identitas gatt (batal bila gatt sudah berganti).
            val currentGatt = gatt
            enableCscRunnable = Runnable {
                if (this@BleSensorManager.gatt === currentGatt) {
                    currentGatt.getService(CSC_SERVICE)?.getCharacteristic(CSC_MEASUREMENT)?.let { enableNotify(currentGatt, it) }
                }
            }
            enableRscRunnable = Runnable {
                if (this@BleSensorManager.gatt === currentGatt) {
                    currentGatt.getService(RSC_SERVICE)?.getCharacteristic(RSC_MEASUREMENT)?.let { enableNotify(currentGatt, it) }
                }
            }
            readBatteryRunnable = Runnable {
                if (this@BleSensorManager.gatt === currentGatt) {
                    currentGatt.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)?.let { runCatching { currentGatt.readCharacteristic(it) } }
                }
            }
            handler.postDelayed(enableCscRunnable!!, 350L)
            handler.postDelayed(enableRscRunnable!!, 700L)
            handler.postDelayed(readBatteryRunnable!!, 1050L)
        }

        @Deprecated("Deprecated by Android; retained for API 26 compatibility")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            parseCharacteristic(characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            parseCharacteristic(characteristic.uuid, value)
        }

        @Deprecated("Deprecated by Android; retained for API 26 compatibility")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) parseCharacteristic(characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) parseCharacteristic(characteristic.uuid, value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotify(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        runCatching {
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(CCCD) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                run {
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(descriptor)
                }
            }
        }
    }

    private fun parseCharacteristic(uuid: UUID, value: ByteArray) {
        when (uuid) {
            HR_MEASUREMENT -> parseHeartRate(value)
            CSC_MEASUREMENT -> parseCsc(value)
            RSC_MEASUREMENT -> parseRsc(value)
            BATTERY_LEVEL -> if (value.isNotEmpty()) updateState(state.copy(batteryPercent = value[0].toInt() and 0xFF))
        }
    }

    private fun parseHeartRate(value: ByteArray) {
        if (value.size < 2) return
        val flags = value[0].toInt() and 0xFF
        val is16Bit = flags and 0x01 != 0
        val bpm = if (is16Bit && value.size >= 3) {
            (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
        } else value[1].toInt() and 0xFF
        var offset = if (is16Bit) 3 else 2
        var calories = state.caloriesKcal
        if (flags and 0x08 != 0 && value.size >= offset + 2) {
            val energyKj = uint16(value, offset)
            calories = energyKj / 4.184
            offset += 2
        }
        if (bpm in 25..240) updateState(state.copy(heartRateBpm = bpm, caloriesKcal = calories))
    }

    private fun parseCsc(value: ByteArray) {
        if (value.isEmpty()) return
        val flags = value[0].toInt() and 0xFF
        var offset = 1
        var speed = state.sensorSpeedKmh
        var cadence = state.cadenceRpm

        if (flags and 0x01 != 0 && value.size >= offset + 6) {
            val wheelRevs = uint32(value, offset); offset += 4
            val wheelEvent = uint16(value, offset); offset += 2
            val oldRevs = prevWheelRevs
            val oldEvent = prevWheelEvent
            if (oldRevs != null && oldEvent != null) {
                val revDelta = (wheelRevs - oldRevs).coerceAtLeast(0L)
                val ticks = unsigned16Delta(wheelEvent, oldEvent)
                if (ticks > 0 && revDelta in 0..50) {
                    val seconds = ticks / 1024.0
                    val mm = appContext?.let { SensorPreferences.getWheelCircumferenceMm(it) } ?: SensorPreferences.DEFAULT_WHEEL_MM
                    speed = (revDelta * (mm / 1000.0) / seconds * 3.6).coerceIn(0.0, 120.0)
                }
            }
            prevWheelRevs = wheelRevs
            prevWheelEvent = wheelEvent
        }

        if (flags and 0x02 != 0 && value.size >= offset + 4) {
            val crankRevs = uint16(value, offset); offset += 2
            val crankEvent = uint16(value, offset)
            val oldRevs = prevCrankRevs
            val oldEvent = prevCrankEvent
            if (oldRevs != null && oldEvent != null) {
                val revDelta = unsigned16Delta(crankRevs, oldRevs)
                val ticks = unsigned16Delta(crankEvent, oldEvent)
                if (ticks > 0 && revDelta in 0..30) {
                    val seconds = ticks / 1024.0
                    cadence = (revDelta / seconds * 60.0).roundToInt().coerceIn(0, 250)
                }
            }
            prevCrankRevs = crankRevs
            prevCrankEvent = crankEvent
        }
        updateState(state.copy(cadenceRpm = cadence, sensorSpeedKmh = speed))
        noteMotionUpdate()
    }

    private fun parseRsc(value: ByteArray) {
        // Bluetooth SIG Running Speed and Cadence Measurement (0x2A53).
        // Byte 0 flags, bytes 1-2 instantaneous speed (1/256 m/s), byte 3 cadence (steps/min).
        if (value.size < 4) return
        val rawSpeed = uint16(value, 1)
        val speedKmh = (rawSpeed / 256.0 * 3.6).coerceIn(0.0, 50.0)
        val cadenceSpm = value[3].toInt() and 0xFF
        updateState(state.copy(
            cadenceRpm = cadenceSpm.coerceIn(0, 255),
            sensorSpeedKmh = speedKmh
        ))
        noteMotionUpdate()
    }

    /**
     * D8 — staleness kecepatan/kadens. Setiap notifikasi CSC/RSC yang masuk
     * memperbarui stempel + mempersenjatai ulang cek satu-tembakan 5 detik
     * (bukan ticker permanen). Bila cek menembak — artinya tidak ada data
     * gerak selama 5 detik padahal masih terhubung (sensor diam/mati/
     * notifikasi berhenti) — kecepatan + kadens turun ke 0 supaya layar
     * tidak menampilkan angka basi. Dipakai jam monotonik
     * (elapsedRealtime), bukan wall clock.
     */
    private fun noteMotionUpdate() {
        lastMotionUpdateElapsedMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(stalenessRunnable)
        handler.postDelayed(stalenessRunnable, SENSOR_STALE_MS)
    }

    private fun checkMotionStaleness() {
        if (!state.connected) return
        if (SystemClock.elapsedRealtime() - lastMotionUpdateElapsedMs < SENSOR_STALE_MS) return
        if (state.sensorSpeedKmh == 0.0 && state.cadenceRpm == 0) return
        updateState(state.copy(sensorSpeedKmh = 0.0, cadenceRpm = 0))
    }

    private fun resetCscCounters() {
        prevWheelRevs = null; prevWheelEvent = null; prevCrankRevs = null; prevCrankEvent = null
    }

    private fun updateState(newState: SensorState) {
        state = newState
        handler.post { listeners.forEach { it.onSensorState(state) } }
    }

    private fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun uint16(v: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(v, offset, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    private fun uint32(v: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(v, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

    private fun unsigned16Delta(now: Int, before: Int): Int = if (now >= before) now - before else 65536 - before + now

    private fun uuid16(short: Int): UUID = UUID.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(short))

}
