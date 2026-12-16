package com.ridereel.cycling

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityProfileBinding
import java.util.Calendar

class ProfileActivity : AppCompatActivity(), BleSensorManager.Listener {
    private lateinit var binding: ActivityProfileBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTop(binding.profileScroll, 2)
        UiInsets.applyBottom(binding.bottomNav)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        val openEditProfile = View.OnClickListener {
            runCatching { startActivity(Intent(this, EditProfileActivity::class.java)) }
                .onFailure { android.util.Log.e("ProfileActivity", "buka edit profil gagal", it) }
        }
        binding.avatarContainer.setOnClickListener(openEditProfile)
        binding.profileName.setOnClickListener(openEditProfile)
        binding.btnEditProfile.setOnClickListener(openEditProfile)
        binding.navHome.setOnClickListener { startActivity(Intent(this, MainActivity::class.java)); finish() }
        binding.navRecord.setOnClickListener { startActivity(Intent(this, RecordActivity::class.java)) }
        binding.navActivities.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        binding.navGoals.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }

        applyCardStyle(binding.cardGear)
        binding.cardGear.setOnClickListener {
            runCatching { showGearDialog() }.onFailure {
                android.util.Log.e("ProfileActivity", "dialog gear gagal", it)
            }
        }
        binding.cardDevices.setOnClickListener { startActivity(Intent(this, DeviceHubActivity::class.java)) }
        binding.cardRoutine.setOnClickListener { startActivity(Intent(this, RoutineActivity::class.java)) }
        binding.cardGoals.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        // Profil custom (foto/nama/bio) dirender terpisah dari statistik:
        // kegagalan satu bagian tidak boleh menjatuhkan bagian lain.
        runCatching { renderProfile() }.onFailure {
            android.util.Log.e("ProfileActivity", "renderProfile gagal", it)
        }
        // Statistik tidak boleh menjatuhkan layar Profil (crash di HP Edo
        // 3.3.2): kegagalan data lama dicatat, layar tetap tampil.
        runCatching { renderStats() }.onFailure {
            android.util.Log.e("ProfileActivity", "renderStats gagal", it)
        }
    }

    /** Foto lingkaran ring oranye, atau inisial nama bila belum ada foto. */
    private fun renderProfile() {
        val profile = ProfileStore.load(this)
        binding.profileName.text = profile.name
        binding.profileSubtitle.text = profile.bio
        binding.profileSubtitle.visibility =
            if (profile.bio.isBlank()) View.GONE else View.VISIBLE
        ProfileStore.bindAvatar(
            this, binding.imgAvatar, binding.txtAvatarInitial, profile.name
        )
    }

    override fun onStart() {
        super.onStart()
        runCatching {
            BleSensorManager.addListener(this, this)
            BleSensorManager.autoReconnectLast(this)
        }.onFailure { android.util.Log.e("ProfileActivity", "BLE listener gagal", it) }
    }

    override fun onStop() {
        BleSensorManager.removeListener(this)
        super.onStop()
    }

    override fun onSensorState(state: BleSensorManager.SensorState) {
        binding.deviceStatus.text = if (state.connected) {
            "🟢 ${state.deviceName ?: "Sensor"}${state.batteryPercent?.let { " • $it%" } ?: ""}"
        } else {
            "🔴 Belum ada sensor terhubung"
        }
    }

    private fun renderStats() {
        // D4 (Kelompok 6): hanya butuh field skalar — header sudah cukup.
        val rides = RideStore.allHeaders(this)
        val totalDistanceKm = rides.sumOf { it.distanceM } / 1000.0
        val totalMs = rides.sumOf { it.activeDurationMs }
        val totalElevation = rides.sumOf { it.elevationGainM }
        binding.totalDistance.text = "%.0f km".format(totalDistanceKm)
        val hours = totalMs / 3_600_000
        binding.totalTime.text = "${hours}j"
        binding.totalElevation.text = "%.0f m".format(totalElevation)
        binding.totalActivities.text = rides.size.toString()
        binding.txtGearName.text = GearStore.bikeName(this)
        binding.txtGearDistance.text =
            "%.1f km total • ketuk untuk ubah nama".format(GearStore.cyclingDistanceKm(rides))
        binding.routineStatus.text = "${RoutineStore.doneCount(this)}/${RoutineStore.defaults.size}"

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
        }
        val week = rides.filter { it.startedAtMs >= cal.timeInMillis }
        val goals = WeeklyGoalStore.load(this)
        val km = week.sumOf { it.distanceM } / 1000.0
        val progress = if (goals.distanceKm > 0) ((km / goals.distanceKm) * 100).toInt().coerceIn(0, 999) else 0
        // S.I.C SPORT v3.3.0 — grafik batang jarak 7 hari terakhir (gaya Strava)
        val dayMs = 86_400_000L
        val todayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val bars = (6 downTo 0).joinToString(" ") { back ->
            val start = todayStart - back * dayMs
            val kmDay = rides.filter { it.startedAtMs in start until start + dayMs }
                .sumOf { it.distanceM } / 1000.0
            val level = when {
                kmDay <= 0.0 -> "▁"
                kmDay < 5 -> "▂"; kmDay < 10 -> "▃"; kmDay < 20 -> "▅"
                kmDay < 40 -> "▆"; else -> "█"
            }
            level
        }
        val monthStart = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1); set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val monthKm = rides.filter { it.startedAtMs >= monthStart }.sumOf { it.distanceM } / 1000.0
        binding.goalStatus.text = "$progress%  •  $bars  •  Bulan ini %.0f km".format(monthKm)
    }

    /** Ubah nama sepeda (gear); tersimpan lokal via GearStore. */
    private fun showGearDialog() {
        val input = EditText(this).apply {
            setText(GearStore.bikeName(this@ProfileActivity))
            setSelection(text.length)
            hint = "Nama sepeda"
            isSingleLine = true
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Gear Sepeda")
            .setMessage("Nama sepeda untuk total jarak bersepeda kamu.")
            .setView(container)
            .setPositiveButton("Simpan") { _, _ ->
                val saved = GearStore.saveBikeName(this, input.text.toString())
                binding.txtGearName.text = saved
                Toast.makeText(this, "Gear disimpan: $saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Kartu design v2: #1b1b1e, radius 24dp (drawable bersama tidak diubah). */
    private fun applyCardStyle(view: View) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#1B1B1E"))
            cornerRadius = 24f * resources.displayMetrics.density
        }
    }
}
