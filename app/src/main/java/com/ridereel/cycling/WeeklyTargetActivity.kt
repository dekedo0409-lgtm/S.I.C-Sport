package com.ridereel.cycling

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityWeeklyTargetBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class WeeklyTargetActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWeeklyTargetBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWeeklyTargetBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)
        applyCardStyle(binding.cardCalendar)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSaveTargets.setOnClickListener { saveTargets() }
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        val goals = WeeklyGoalStore.load(this)
        binding.inputDistance.setText(goals.distanceKm.toInt().toString())
        binding.inputActivities.setText(goals.activityCount.toString())
        binding.inputElevation.setText(goals.elevationM.toString())
        binding.inputMinutes.setText(goals.activeMinutes.toString())

        // D4 (Kelompok 6): hanya butuh field skalar — header sudah cukup.
        // Satu kali baca untuk target mingguan + kalender + streak.
        val allRides = RideStore.allHeaders(this)
        val weekStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
        }.timeInMillis
        val rides = allRides.filter { it.startedAtMs >= weekStart }
        val distance = rides.sumOf { it.distanceM } / 1000.0
        val elev = rides.sumOf { it.elevationGainM }
        val minutes = rides.sumOf { it.activeDurationMs } / 60_000L
        binding.progressDistance.max = 100
        binding.progressDistance.progress = ((distance / goals.distanceKm) * 100).toInt().coerceIn(0,100)
        binding.progressActivities.max = 100
        binding.progressActivities.progress = ((rides.size.toDouble() / goals.activityCount) * 100).toInt().coerceIn(0,100)
        binding.progressElevation.max = 100
        binding.progressElevation.progress = ((elev / goals.elevationM) * 100).toInt().coerceIn(0,100)
        binding.progressMinutes.max = 100
        binding.progressMinutes.progress = ((minutes.toDouble() / goals.activeMinutes) * 100).toInt().coerceIn(0,100)
        binding.txtDistanceProgress.text = "%.1f / %.0f km".format(distance, goals.distanceKm)
        binding.txtActivityProgress.text = "${rides.size} / ${goals.activityCount} aktivitas"
        binding.txtElevationProgress.text = "%.0f / %d m".format(elev, goals.elevationM)
        binding.txtMinutesProgress.text = "$minutes / ${goals.activeMinutes} menit"

        // Kalender/streak tidak boleh menjatuhkan layar Target.
        runCatching { renderCalendar(allRides) }.onFailure {
            android.util.Log.e("WeeklyTargetActivity", "renderCalendar gagal", it)
        }
    }

    /** Kunci hari lokal yyyyMMdd agar perbandingan hari tidak kena zona/DST. */
    private fun dayKey(cal: Calendar): Int =
        cal.get(Calendar.YEAR) * 10_000 +
            (cal.get(Calendar.MONTH) + 1) * 100 +
            cal.get(Calendar.DAY_OF_MONTH)

    private fun dayKey(timeMs: Long): Int =
        dayKey(Calendar.getInstance().apply { timeInMillis = timeMs })

    /**
     * Kalender Olahraga bulan berjalan (Senin–Minggu): hari ini lingkaran
     * oranye, hari aktif ditandai highlight + titik oranye, pill ★ = jumlah
     * hari aktif bulan ini, streak = hari aktif beruntun berakhir hari ini
     * (atau kemarin bila hari ini belum aktif).
     */
    private fun renderCalendar(rides: List<RideRecord>) {
        val activeKeys = rides.mapTo(HashSet()) { dayKey(it.startedAtMs) }
        val today = Calendar.getInstance()
        val year = today.get(Calendar.YEAR)
        val month = today.get(Calendar.MONTH)
        val todayDay = today.get(Calendar.DAY_OF_MONTH)

        val monthName = SimpleDateFormat("MMMM yyyy", Locale("id", "ID"))
            .format(today.time)
            .replaceFirstChar { it.uppercaseChar() }
        binding.txtCalendarMonth.text = monthName

        val activeThisMonth = rides.asSequence()
            .map { Calendar.getInstance().apply { timeInMillis = it.startedAtMs } }
            .filter { it.get(Calendar.YEAR) == year && it.get(Calendar.MONTH) == month }
            .map { it.get(Calendar.DAY_OF_MONTH) }
            .toSet()
        binding.txtActiveDaysPill.text = "★ ${activeThisMonth.size} hari aktif"

        val firstOfMonth = Calendar.getInstance().apply {
            clear()
            set(year, month, 1)
        }
        // Senin = kolom 0 … Minggu = kolom 6.
        val leadingBlanks = (firstOfMonth.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val daysInMonth = firstOfMonth.getActualMaximum(Calendar.DAY_OF_MONTH)

        val grid = binding.calendarGrid
        grid.removeAllViews()
        var day = 1
        while (day <= daysInMonth) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            for (column in 0..6) {
                val cellDay = when {
                    day == 1 && column < leadingBlanks -> null
                    day > daysInMonth -> null
                    else -> day++
                }
                row.addView(calendarCell(cellDay, todayDay, activeThisMonth))
            }
            grid.addView(row)
        }

        // Streak: mulai hari ini, atau kemarin bila hari ini belum aktif.
        val cursor = Calendar.getInstance()
        if (dayKey(cursor) !in activeKeys) cursor.add(Calendar.DAY_OF_YEAR, -1)
        var streak = 0
        while (dayKey(cursor) in activeKeys) {
            streak++
            cursor.add(Calendar.DAY_OF_YEAR, -1)
        }
        val activeToday = dayKey(today) in activeKeys
        binding.txtStreak.text = "🔥 Streak $streak hari"
        binding.txtStreakHint.text = when {
            streak == 0 -> "Aktif hari ini untuk memulai streak."
            activeToday -> "Sudah aktif hari ini. Pertahankan!"
            else -> "Aktif hari ini agar streak tidak putus."
        }
    }

    private fun calendarCell(day: Int?, todayDay: Int, activeDays: Set<Int>): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        }
        if (day == null) return cell
        val isToday = day == todayDay
        val isActive = day in activeDays
        val number = TextView(this).apply {
            text = day.toString()
            gravity = Gravity.CENTER
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            when {
                isToday -> {
                    background = oval(Color.parseColor("#FC4C02"))
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                }
                isActive -> {
                    background = oval(Color.argb(51, 252, 76, 2)) // oranye 20%
                    setTextColor(Color.parseColor("#FC4C02"))
                    setTypeface(typeface, Typeface.BOLD)
                }
                day > todayDay -> setTextColor(Color.parseColor("#6E6E73"))
                else -> setTextColor(Color.parseColor("#A3A3A3"))
            }
        }
        val dot = TextView(this).apply {
            text = if (isActive) "●" else " "
            gravity = Gravity.CENTER
            textSize = 6f
            setTextColor(Color.parseColor("#FC4C02"))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(10))
        }
        cell.addView(number)
        cell.addView(dot)
        cell.contentDescription = when {
            isToday && isActive -> "Tanggal $day, hari ini, aktif"
            isToday -> "Tanggal $day, hari ini"
            isActive -> "Tanggal $day, aktif"
            else -> "Tanggal $day"
        }
        return cell
    }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** Kartu design v2: #1b1b1e, radius 24dp (drawable bersama tidak diubah). */
    private fun applyCardStyle(view: View) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#1B1B1E"))
            cornerRadius = dp(24).toFloat()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun saveTargets() {
        val d = binding.inputDistance.text.toString().toFloatOrNull()
        val a = binding.inputActivities.text.toString().toIntOrNull()
        val e = binding.inputElevation.text.toString().toIntOrNull()
        val m = binding.inputMinutes.text.toString().toIntOrNull()
        if (d == null || a == null || e == null || m == null) {
            Toast.makeText(this, "Isi semua target dengan angka yang valid", Toast.LENGTH_SHORT).show(); return
        }
        WeeklyGoalStore.save(this, WeeklyGoalStore.Goals(d, a, e, m))
        Toast.makeText(this, "Target mingguan disimpan", Toast.LENGTH_SHORT).show()
        render()
    }
}
