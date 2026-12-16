package com.ridereel.cycling

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SummaryActivity : AppCompatActivity() {
    private lateinit var summaryMap: SafeMapPreviewView
    private lateinit var summaryMapEmpty: TextView
    private lateinit var sumActivityTitle: TextView
    private lateinit var sumDate: TextView
    private lateinit var sumDistance: TextView
    private lateinit var sumTime: TextView
    private lateinit var sumAvg: TextView
    private lateinit var sumMax: TextView
    private lateinit var sumElevation: TextView
    private lateinit var sumPoints: TextView
    private lateinit var sumInsight: TextView
    private lateinit var elevationCard: View
    private lateinit var elevationProfile: ElevationProfileView
    private lateinit var txtElevationRange: TextView
    private lateinit var hrCard: View
    private lateinit var sumHrStats: TextView
    private lateinit var hrChart: HeartRateChartView
    private lateinit var sumHrZones: TextView
    private lateinit var btnSummaryExport: Button
    private lateinit var btnSummaryHome: Button
    private lateinit var btnSummaryReplay: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_summary)
        UiInsets.applyTopAndBottom(findViewById(R.id.summaryRoot), 0)
        bindViews()

        val selectedId = intent.getStringExtra(EXTRA_RIDE_ID)
        val ride = if (selectedId.isNullOrBlank()) {
            RideStore.latest(this)
        } else {
            RideStore.byId(this, selectedId) ?: RideStore.latest(this)
        }
        ride?.let(::renderRide)

        btnSummaryReplay.setOnClickListener {
            ride?.let(::openReplay)
        }

        btnSummaryExport.setOnClickListener {
            startActivity(Intent(this, ExportActivity::class.java).apply {
                ride?.let { putExtra(ExportActivity.EXTRA_RIDE_ID, it.id) }
            })
        }
        btnSummaryHome.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
            finish()
        }
        // S.I.C SPORT v3.3.0 — tombol Export GPX (share teks GPX, tanpa server)
        (btnSummaryExport.parent as? android.view.ViewGroup)?.let { parent ->
            val gpxBtn = Button(this).apply {
                text = "Export GPX"
                setOnClickListener { ride?.let { shareGpx(it) } }
            }
            parent.addView(gpxBtn, parent.indexOfChild(btnSummaryExport) + 1)
        }
    }

    private fun bindViews() {
        summaryMap = findViewById(R.id.summaryMap)
        summaryMapEmpty = findViewById(R.id.summaryMapEmpty)
        sumActivityTitle = findViewById(R.id.sumActivityTitle)
        sumDate = findViewById(R.id.sumDate)
        sumDistance = findViewById(R.id.sumDistance)
        sumTime = findViewById(R.id.sumTime)
        sumAvg = findViewById(R.id.sumAvg)
        sumMax = findViewById(R.id.sumMax)
        sumElevation = findViewById(R.id.sumElevation)
        sumPoints = findViewById(R.id.sumPoints)
        sumInsight = findViewById(R.id.sumInsight)
        elevationCard = findViewById(R.id.elevationCard)
        elevationProfile = findViewById(R.id.elevationProfile)
        txtElevationRange = findViewById(R.id.txtElevationRange)
        applyCardStyle(elevationCard)
        hrCard = findViewById(R.id.hrCard)
        sumHrStats = findViewById(R.id.sumHrStats)
        hrChart = findViewById(R.id.hrChart)
        sumHrZones = findViewById(R.id.sumHrZones)
        btnSummaryExport = findViewById(R.id.btnSummaryExport)
        btnSummaryHome = findViewById(R.id.btnSummaryHome)
        btnSummaryReplay = findViewById(R.id.btnSummaryReplay)
    }

    private fun renderRide(ride: RideRecord) {
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        sumActivityTitle.text = if (running) "Lari Selesai" else "Bersepeda Selesai"
        sumDate.text = SimpleDateFormat("dd MMMM yyyy • HH:mm", Locale.getDefault()).format(Date(ride.startedAtMs))
        sumDistance.text = "JARAK\n%.2f km".format(ride.distanceM / 1000.0)
        sumTime.text = "WAKTU\n${Formatters.duration(ride.activeDurationMs)}"
        sumAvg.text = if (running) "PACE RATA2\n${pace(ride.avgSpeedKmh)}" else "RATA2\n%.1f km/j".format(ride.avgSpeedKmh)
        sumMax.text = if (running) "PACE TERBAIK\n${pace(ride.maxSpeedKmh)}" else "MAKS\n%.1f km/j".format(ride.maxSpeedKmh)
        sumElevation.text = "ELEVASI\n%.0f m".format(ride.elevationGainM)
        sumPoints.text = "SAMPEL\n${ride.points.size}"
        sumInsight.text = if (running) {
            "Lari tersimpan dengan %.2f km dan pace rata-rata %s. Kamu bisa membuka detail aktivitas atau membuat kartu share tanpa mengubah rekaman asli.".format(
                ride.distanceM / 1000.0, pace(ride.avgSpeedKmh)
            )
        } else {
            "Ride tersimpan dengan %.2f km, kecepatan rata-rata %.1f km/j dan elevasi +%.0f m. Data telemetry siap untuk analitik dan ekspor.".format(
                ride.distanceM / 1000.0, ride.avgSpeedKmh, ride.elevationGainM
            )
        }

        // S.I.C SPORT v3.3.0 — splits per km + personal record lokal (gaya Strava)
        sumInsight.text = sumInsight.text.toString() + "\n\n" + splitsText(ride) + "\n" + personalRecordText(ride)

        // S.I.C SPORT v3.4.0 — profil elevasi dari altitude trek (offline).
        // View menangani data kosong/datar; kegagalan tidak menjatuhkan detail.
        runCatching {
            elevationProfile.setPoints(ride.points)
            val altitudes = ride.points.map { it.altitude }.filter { it.isFinite() }
            txtElevationRange.text = if (altitudes.size >= 2) {
                "%.0f–%.0f m  •  +%.0f m".format(
                    altitudes.minOf { it }, altitudes.maxOf { it }, ride.elevationGainM
                )
            } else {
                "Data belum tersedia"
            }
        }.onFailure {
            android.util.Log.e("SummaryActivity", "profil elevasi gagal", it)
            txtElevationRange.text = "Data belum tersedia"
        }

        val hrSamples = ride.sensorSamples.filter { it.heartRateBpm > 0 }
        val hasSensorSummary = hrSamples.isNotEmpty() || ride.avgCadenceRpm > 0 || ride.totalCaloriesKcal > 0.0 || ride.totalSteps > 0L
        if (hasSensorSummary) {
            hrCard.visibility = View.VISIBLE
            val avgHr = ride.avgHeartRateBpm.takeIf { it > 0 }
                ?: hrSamples.map { it.heartRateBpm }.takeIf { it.isNotEmpty() }?.average()?.toInt()
                ?: 0
            val maxHr = ride.maxHeartRateBpm.takeIf { it > 0 }
                ?: hrSamples.maxOfOrNull { it.heartRateBpm }
                ?: 0
            val cadence = ride.avgCadenceRpm.takeIf { it > 0 }
            sumHrStats.text = buildString {
                if (avgHr > 0) append("AVG $avgHr BPM  •  MAX $maxHr BPM") else append("HR tidak tersedia")
                if (cadence != null) append(if (running) "  •  $cadence SPM" else "  •  $cadence RPM")
                if (running && ride.totalSteps > 0L) append("  •  ${ride.totalSteps} langkah")
                if (ride.totalCaloriesKcal > 0.0) append("  •  🔥 %.0f kcal".format(ride.totalCaloriesKcal))
            }
            if (hrSamples.isNotEmpty()) {
                hrChart.visibility = View.VISIBLE
                sumHrZones.visibility = View.VISIBLE
                hrChart.setSamples(hrSamples)
                val zones = HeartRateZones.durationByZone(hrSamples, SensorPreferences.getMaxHeartRate(this))
                sumHrZones.text = zones.mapIndexed { index, ms -> "Z${index + 1} ${shortZoneTime(ms)}" }.joinToString("   ")
            } else {
                hrChart.visibility = View.GONE
                sumHrZones.visibility = View.GONE
            }
        } else {
            hrCard.visibility = View.GONE
        }

        if (ride.points.size >= 2 && ride.distanceM >= 10.0) {
            summaryMap.visibility = View.VISIBLE
            summaryMapEmpty.visibility = View.GONE
            summaryMap.setRide(ride)
            btnSummaryReplay.visibility = View.VISIBLE
        } else {
            summaryMap.visibility = View.INVISIBLE
            summaryMapEmpty.visibility = View.VISIBLE
            summaryMap.setRide(null)
            btnSummaryReplay.visibility = View.GONE
        }
    }


    private fun splitsText(ride: RideRecord): String {
        if (ride.points.size < 2 || ride.distanceM < 1000.0) return "Splits: aktivitas di bawah 1 km."
        val sb = StringBuilder("Splits per km:\n")
        var km = 1
        var prevMs = 0L
        for (pt in ride.points) {
            if (pt.cumulativeDistanceM >= km * 1000.0) {
                val splitMs = pt.activeElapsedMs - prevMs
                val sec = (splitMs / 1000).toInt()
                sb.append("Km $km — %d:%02d".format(sec / 60, sec % 60))
                if (ride.activityType != RideRecord.ACTIVITY_RUNNING && splitMs > 0) {
                    sb.append("  (%.1f km/j)".format(3600000.0 / splitMs))
                }
                sb.append("\n")
                prevMs = pt.activeElapsedMs
                km++
                if (km > 50) break
            }
        }
        return sb.toString().trimEnd()
    }

    private fun personalRecordText(ride: RideRecord): String {
        val all = RideStore.allHeaders(this).filter { it.activityType == ride.activityType }
        val longest = all.maxOfOrNull { it.distanceM } ?: ride.distanceM
        val fastest = all.maxOfOrNull { it.avgSpeedKmh } ?: ride.avgSpeedKmh
        val tags = mutableListOf<String>()
        if (ride.distanceM >= longest) tags.add("🏆 PR jarak terjauh")
        if (ride.avgSpeedKmh >= fastest && ride.distanceM >= 1000.0) tags.add("🏆 PR rata-rata tercepat")
        return if (tags.isEmpty()) "Personal record: belum ada PR baru di aktivitas ini."
        else tags.joinToString("  •  ")
    }

    private fun shareGpx(ride: RideRecord) {
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"S.I.C SPORT\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("<trk><name>S.I.C SPORT ${if (ride.activityType == RideRecord.ACTIVITY_RUNNING) "Lari" else "Bersepeda"}</name><trkseg>\n")
        ride.points.forEach { pt ->
            sb.append("<trkpt lat=\"${pt.lat}\" lon=\"${pt.lng}\"><ele>${pt.altitude}</ele><time>${df.format(Date(pt.timestampMs))}</time></trkpt>\n")
        }
        sb.append("</trkseg></trk></gpx>")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/gpx+xml"
            putExtra(Intent.EXTRA_SUBJECT, "S.I.C SPORT — aktivitas GPX")
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        startActivity(Intent.createChooser(intent, "Bagikan GPX"))
    }

    private fun openReplay(ride: RideRecord) {
        if (ride.points.size < 2 || ride.distanceM < 10.0) return
        startActivity(Intent(this, ReplayPreviewActivity::class.java).apply {
            putExtra(ReplayPreviewActivity.EXTRA_RIDE_ID, ride.id)
            putExtra(ReplayPreviewActivity.EXTRA_STYLE, ReplayExportOptions.MapStyle.FLYOVER_3D.ordinal)
            putExtra(ReplayPreviewActivity.EXTRA_SPEED, 1)
            putExtra(ReplayPreviewActivity.EXTRA_STATS, true)
            putExtra(ReplayPreviewActivity.EXTRA_ROUTE, true)
            putExtra(ReplayPreviewActivity.EXTRA_SHOW_SPEED, true)
            putExtra(ReplayPreviewActivity.EXTRA_ELEVATION, true)
            putExtra(ReplayPreviewActivity.EXTRA_LOGO, true)
        })
    }

    private fun pace(speed: Double): String {
        if (speed < 0.5) return "--:-- /km"
        val sec = (3600.0 / speed).toInt().coerceAtMost(59 * 60 + 59)
        return "%d:%02d /km".format(sec / 60, sec % 60)
    }

    private fun shortZoneTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }

    override fun onResume() {
        super.onResume()
        summaryMap.onResume()
    }

    override fun onPause() {
        summaryMap.onPause()
        super.onPause()
    }

    // B3: MapView.onDetach() — hentikan tile thread + lepas tile provider
    // (lihat TrackingActivity.onDestroy untuk penjelasan).
    override fun onDestroy() {
        if (::summaryMap.isInitialized) summaryMap.onDetach()
        super.onDestroy()
    }

    /** Kartu design v2: #1b1b1e, radius 24dp (drawable bersama tidak diubah). */
    private fun applyCardStyle(view: View) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#1B1B1E"))
            cornerRadius = 24f * resources.displayMetrics.density
        }
    }

    companion object {
        const val EXTRA_RIDE_ID = "summary_ride_id"
    }
}
