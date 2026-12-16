package com.ridereel.cycling

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), BleSensorManager.Listener {
    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTop(binding.homeScroll, 2)
        UiInsets.applyBottom(binding.bottomNav)

        // D1 (FASE 3 Kelompok 1): pulihkan ride yang terputus (crash/OS kill)
        // dari autosave yatim menjadi ride final, sebelum statistik dirender.
        RideStore.recoverOrphanedAutosaves(this)

        binding.cardCycling.setOnClickListener { openRecord(RideRecord.ACTIVITY_CYCLING) }
        binding.cardRunning.setOnClickListener { openRecord(RideRecord.ACTIVITY_RUNNING) }
        binding.navRecord.setOnClickListener { openRecord(RideRecord.ACTIVITY_CYCLING) }
        binding.navActivities.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        binding.navGoals.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }
        binding.navProfile.setOnClickListener { startActivity(Intent(this, ProfileActivity::class.java)) }
        binding.sensorStatusCard.setOnClickListener { startActivity(Intent(this, DeviceHubActivity::class.java)) }
        binding.btnSeeActivity.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        // Avatar pojok kanan atas = Profil (lock Edo). Settings tetap bisa
        // diakses dari ikon ⚙ di layar Profil.
        binding.btnSettings.setOnClickListener { startActivity(Intent(this, ProfileActivity::class.java)) }
        binding.btnRoutineCard.setOnClickListener { startActivity(Intent(this, RoutineActivity::class.java)) }
        binding.btnWeeklyTargetCard.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }
        BleSensorManager.init(this)
        BleSensorManager.autoReconnectLast(this)
    }

    override fun onResume() {
        super.onResume()
        // Avatar profil tidak boleh menjatuhkan Beranda bila data foto rusak.
        runCatching { renderHomeAvatar() }.onFailure {
            android.util.Log.e("MainActivity", "renderHomeAvatar gagal", it)
        }
        renderStats()
    }

    /** Avatar pojok kanan: foto kecil lingkaran, atau inisial nama di lingkaran oranye. */
    private fun renderHomeAvatar() {
        val profile = ProfileStore.load(this)
        val hasPhoto = ProfileStore.bindAvatar(
            this, binding.imgAvatarHome, binding.txtAvatarInitialHome, profile.name,
            maxPx = 256
        )
        binding.btnSettings.setBackgroundResource(
            if (hasPhoto) R.drawable.avatar_ring else R.drawable.circle_orange
        )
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
        binding.sensorGpsStatus.text = "GPS\nSiap"
        if (state.connected) {
            binding.sensorOverallStatus.text = state.deviceName ?: "Sensor terhubung"
            binding.sensorOverallStatus.setTextColor(Color.rgb(68, 210, 126))
            binding.sensorHrStatus.text = if ("Heart Rate" in state.supportedServices || state.heartRateBpm > 0) {
                "Heart Rate\n${if (state.heartRateBpm > 0) "${state.heartRateBpm} BPM" else "Terhubung"}"
            } else "Heart Rate\nTidak tersedia"
            binding.sensorCadenceStatus.text = if (state.supportedServices.any { it.contains("Cadence") } || state.cadenceRpm > 0) {
                "Cadence\n${if (state.cadenceRpm > 0) "${state.cadenceRpm} RPM" else "Terhubung"}"
            } else "Cadence\nTidak tersedia"
        } else {
            binding.sensorOverallStatus.text = "Hubungkan sensor"
            binding.sensorOverallStatus.setTextColor(Color.rgb(232, 82, 42))
            binding.sensorHrStatus.text = "Heart Rate\nBelum terhubung"
            binding.sensorCadenceStatus.text = "Cadence\nBelum terhubung"
        }
    }

    private fun openRecord(type: String) {
        startActivity(Intent(this, RecordActivity::class.java).putExtra(RecordActivity.EXTRA_ACTIVITY_TYPE, type))
    }

    private fun renderStats() {
        // D4 (Kelompok 6): hanya butuh field skalar + thumbnail ride terbaru —
        // header sudah cukup, jangan parse penuh semua ride di main thread.
        val rides = RideStore.allHeaders(this)
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
        }
        val weekStart = cal.timeInMillis
        val week = rides.filter { it.startedAtMs >= weekStart }
        binding.weekDistance.text = "%.1f km".format(week.sumOf { it.distanceM } / 1000.0)
        binding.weekElevation.text = "%.0f m".format(week.sumOf { it.elevationGainM })
        binding.weekCount.text = week.size.toString()
        val totalMs = week.sumOf { it.activeDurationMs }
        val hours = totalMs / 3_600_000
        val mins = (totalMs / 60_000) % 60
        binding.weekTime.text = if (hours > 0) "${hours}j ${mins}m" else "${mins}m"

        val routineDone = RoutineStore.doneCount(this)
        binding.routineSummary.text = "$routineDone dari ${RoutineStore.defaults.size} selesai"
        val goals = WeeklyGoalStore.load(this)
        val weekKm = week.sumOf { it.distanceM } / 1000.0
        binding.weeklyGoalSummary.text = "%.1f / %.0f km".format(weekKm, goals.distanceKm)
        val weekCalories = week.sumOf { it.totalCaloriesKcal }
        binding.kaloriMingguValue.text = "%.0f Kcal".format(weekCalories)
        binding.pusatKaloriValue.text = "%.0f Kcal".format(weekCalories)
        val hrValues = week.map { it.avgHeartRateBpm }.filter { it > 0 }
        binding.pusatHrValue.text = if (hrValues.isEmpty()) "— BPM" else "${hrValues.average().toInt()} BPM"
        binding.pusatLangkahValue.text = "%,d".format(week.sumOf { it.totalSteps })

        renderRecent(rides.take(20))
    }

    // S.I.C SPORT v3.3.0 — feed aktivitas gaya Strava (lokal): kartu per
    // aktivitas dengan peta rute, statistik, dan kudos lokal.
    private fun renderRecent(rides: List<RideRecord>) {
        binding.recentContainer.removeAllViews()
        if (rides.isEmpty()) {
            binding.recentContainer.addView(TextView(this).apply {
                text = "Belum ada aktivitas. Ketuk Rekam untuk mulai aktivitas pertamamu."
                setTextColor(Color.rgb(155, 155, 160)); textSize = 13f
                setPadding(8, 18, 8, 18)
            })
            return
        }
        val df = SimpleDateFormat("EEEE, dd MMM yyyy • HH:mm", Locale("id", "ID"))
        val prefs = getSharedPreferences("sic_kudos", MODE_PRIVATE)
        rides.forEach { ride ->
            val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14.dp, 14.dp, 14.dp, 12.dp)
                background = GradientDrawable().apply {
                    setColor(Color.rgb(18, 18, 18)); cornerRadius = 36f
                    setStroke(1, Color.rgb(54, 54, 58))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 14.dp }
            }
            card.addView(TextView(this).apply {
                text = if (running) "🏃 Lari" else "🚲 Bersepeda"
                setTextColor(Color.rgb(252, 76, 2)); textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = if (running) "Lari %.1f km".format(ride.distanceM / 1000.0) else "Bersepeda %.1f km".format(ride.distanceM / 1000.0)
                setTextColor(Color.WHITE); textSize = 19f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 4, 0, 2)
            })
            card.addView(TextView(this).apply {
                text = df.format(Date(ride.startedAtMs))
                setTextColor(Color.rgb(145, 145, 150)); textSize = 11f
            })
            card.addView(RouteThumbnailView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 170.dp
                ).apply { topMargin = 12.dp }
                setRide(ride)
            })
            val stats = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 12.dp, 0, 4.dp)
            }
            fun stat(label: String, value: String) = TextView(this).apply {
                text = "$label\n$value"
                setTextColor(Color.rgb(235, 235, 238)); textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            stats.addView(stat("Jarak", "%.2f km".format(ride.distanceM / 1000.0)))
            stats.addView(stat("Waktu", Formatters.duration(ride.activeDurationMs)))
            stats.addView(stat(
                if (running) "Pace" else "Rata-rata",
                if (running) pace(ride.avgSpeedKmh) else "%.1f km/j".format(ride.avgSpeedKmh)
            ))
            stats.addView(stat("Elevasi", "%.0f m".format(ride.elevationGainM)))
            card.addView(stats)
            val kudosBtn = Button(this).apply {
                val liked = prefs.getBoolean(ride.id, false)
                text = if (liked) "🧡 Kudos diberikan" else "🤍 Beri Kudos"
                textSize = 12f; isAllCaps = false
                setTextColor(Color.WHITE)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (liked) Color.rgb(252, 76, 2) else Color.rgb(38, 38, 40)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, 42.dp
                ).apply { topMargin = 8.dp }
                setOnClickListener {
                    val now = !prefs.getBoolean(ride.id, false)
                    prefs.edit().putBoolean(ride.id, now).apply()
                    text = if (now) "🧡 Kudos diberikan" else "🤍 Beri Kudos"
                    backgroundTintList = android.content.res.ColorStateList.valueOf(
                        if (now) Color.rgb(252, 76, 2) else Color.rgb(38, 38, 40)
                    )
                }
            }
            card.addView(kudosBtn)
            card.setOnClickListener {
                startActivity(Intent(this, SummaryActivity::class.java)
                    .putExtra(SummaryActivity.EXTRA_RIDE_ID, ride.id))
            }
            binding.recentContainer.addView(card)
        }
    }

    private fun actionButton(label: String, accent: Boolean, click: () -> Unit): Button = Button(this).apply {
        text = label; textSize = 11f; isAllCaps = false
        setTextColor(if (accent) Color.WHITE else Color.rgb(225,225,225))
        backgroundTintList = android.content.res.ColorStateList.valueOf(if (accent) Color.rgb(232,82,42) else Color.rgb(38,38,40))
        layoutParams = LinearLayout.LayoutParams(0, 46.dp, 1f).apply { marginEnd = 6 }
        setOnClickListener { click() }
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

    private fun pace(speed: Double): String {
        if (speed < .5) return "--:--/km"
        val s = (3600.0/speed).toInt()
        return "%d:%02d/km".format(s/60,s%60)
    }
}
