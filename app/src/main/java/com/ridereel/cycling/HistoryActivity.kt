package com.ridereel.cycling

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class HistoryActivity : AppCompatActivity() {
    private lateinit var binding: ActivityHistoryBinding
    private var filter = Filter.ALL
    private var rides: List<RideRecord> = emptyList()

    // D3/D4 (FASE 3 Kelompok 6): daftar dimuat di background thread — pemulihan
    // autosave + baca header adalah I/O file dan tidak boleh memblokir main
    // thread saat History dibuka. Single-thread executor: satu muat dalam
    // satu waktu, urutan terjaga. `historyLoadGeneration` membuang hasil muat
    // yang sudah kedaluwarsa (refresh kedua sebelum yang pertama selesai,
    // atau Activity sudah dihancurkan) supaya tidak me-render daftar basi.
    private val historyIoExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var historyLoadGeneration = 0

    private enum class Filter { ALL, CYCLING, RUNNING }

    companion object {
        private const val TAG = "HistoryActivity"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTop(binding.root, 0)
        UiInsets.applyBottom(binding.bottomNav)

        binding.navHome.setOnClickListener { startActivity(Intent(this, MainActivity::class.java)); finish() }
        binding.navRecord.setOnClickListener { startActivity(Intent(this, RecordActivity::class.java)) }
        binding.navGoals.setOnClickListener { startActivity(Intent(this, WeeklyTargetActivity::class.java)) }
        binding.navProfile.setOnClickListener { startActivity(Intent(this, ProfileActivity::class.java)) }

        binding.filterAll.setOnClickListener { setFilter(Filter.ALL) }
        binding.filterCycling.setOnClickListener { setFilter(Filter.CYCLING) }
        binding.filterRunning.setOnClickListener { setFilter(Filter.RUNNING) }
        binding.btnActivitySearch.setOnClickListener { showFilterDialog() }
        // refresh hanya dari onResume — refresh ganda onCreate+onResume
        // menjalankan dua muat executor bersamaan tanpa guna.
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) refresh()
    }

    override fun onDestroy() {
        // D3: batalkan muat yang tertunda + matikan executor; hasil muat yang
        // terlanjur berjalan dibuang oleh cek generasi di runOnUiThread.
        historyLoadGeneration++
        historyIoExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refresh() {
        // D3/D4: JANGAN panggil RideStore di main thread lagi (D4 lama:
        // onResume → RideStore.all() = parse penuh SEMUA ride di main thread).
        // Pemulihan autosave yatim + baca header jalan di executor; hanya
        // renderList() yang kembali ke main thread. `rides` berisi HEADER
        // (titik = sampel thumbnail); klik kartu memuat ride lengkap lewat
        // SummaryActivity → RideStore.byId() (parse penuh, satu ride).
        if (isFinishing || isDestroyed || historyIoExecutor.isShutdown) return
        val generation = ++historyLoadGeneration
        try {
        historyIoExecutor.execute {
            runCatching { RideStore.recoverOrphanedAutosaves(this@HistoryActivity) }
                .onFailure { t -> Log.w(TAG, "recoverOrphanedAutosaves gagal", t) }
            val headers = runCatching { RideStore.allHeaders(this@HistoryActivity) }
                .onFailure { t -> Log.e(TAG, "allHeaders gagal", t) }
                .getOrDefault(emptyList())
            runOnUiThread {
                if (generation != historyLoadGeneration || isFinishing || isDestroyed) return@runOnUiThread
                rides = headers
                runCatching { renderList() }
                    .onFailure { t -> Log.e(TAG, "renderList gagal", t) }
            }
        }
        } catch (t: Throwable) {
            // Executor bisa shutdown di antara cek dan execute (activity
            // dihancurkan) -> RejectedExecutionException tidak boleh crash.
            Log.e(TAG, "refresh gagal dijadwalkan", t)
        }
    }

    private fun setFilter(value: Filter) {
        filter = value
        runCatching { renderList() }
            .onFailure { t -> Log.e(TAG, "renderList filter gagal", t) }
    }

    private fun showFilterDialog() {
        val items = arrayOf("Semua aktivitas", "Bersepeda", "Lari")
        val checked = when (filter) { Filter.ALL -> 0; Filter.CYCLING -> 1; Filter.RUNNING -> 2 }
        AlertDialog.Builder(this)
            .setTitle("Filter Aktivitas")
            .setSingleChoiceItems(items, checked) { dialog, which ->
                setFilter(when (which) { 1 -> Filter.CYCLING; 2 -> Filter.RUNNING; else -> Filter.ALL })
                dialog.dismiss()
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun renderList() {
        binding.historyContainer.removeAllViews()
        renderTabs()
        val filtered = when (filter) {
            Filter.ALL -> rides
            Filter.CYCLING -> rides.filter { it.activityType == RideRecord.ACTIVITY_CYCLING }
            Filter.RUNNING -> rides.filter { it.activityType == RideRecord.ACTIVITY_RUNNING }
        }
        if (filtered.isEmpty()) {
            addEmpty()
            return
        }
        val df = SimpleDateFormat("dd MMM yyyy • HH:mm", Locale.getDefault())
        filtered.forEachIndexed { index, ride -> addRideCard(ride, df, index) }
    }

    private fun renderTabs() {
        val pairs = listOf(
            binding.filterAll to Filter.ALL,
            binding.filterCycling to Filter.CYCLING,
            binding.filterRunning to Filter.RUNNING
        )
        pairs.forEach { (view, value) ->
            val active = filter == value
            view.setBackgroundResource(if (active) R.drawable.card_ember_active else R.drawable.card_dark_soft)
            view.setTextColor(if (active) Color.WHITE else Color.rgb(160, 160, 166))
        }
    }

    private fun addEmpty() {
        val label = when (filter) {
            Filter.ALL -> "Belum ada aktivitas. Buka Rekam untuk memulai."
            Filter.CYCLING -> "Belum ada aktivitas bersepeda."
            Filter.RUNNING -> "Belum ada aktivitas lari."
        }
        binding.historyContainer.addView(TextView(this).apply {
            text = label
            setTextColor(Color.LTGRAY)
            textSize = 15f
            setPadding(18, 24, 18, 24)
        })
    }

    private fun addRideCard(ride: RideRecord, df: SimpleDateFormat, index: Int) {
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(8.dp, 8.dp, 12.dp, 8.dp)
            background = GradientDrawable().apply {
                setColor(Color.rgb(18, 18, 18))
                cornerRadius = 26f
                setStroke(1, Color.rgb(50, 50, 54))
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 112.dp).apply { bottomMargin = 10.dp }
            alpha = 0f
            translationY = 18f
            animate().alpha(1f).translationY(0f).setStartDelay((index * 45L).coerceAtMost(300L)).setDuration(220L).start()
        }
        card.addView(RouteThumbnailView(this).apply {
            layoutParams = LinearLayout.LayoutParams(126.dp, ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = 12.dp }
            setRide(ride)
        })
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(TextView(this@HistoryActivity).apply {
                text = if (running) "Lari" else "Bersepeda"
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(this@HistoryActivity).apply {
                text = df.format(Date(ride.startedAtMs))
                setTextColor(Color.rgb(150, 150, 155))
                textSize = 10f
                setPadding(0, 2, 0, 6)
            })
            addView(TextView(this@HistoryActivity).apply {
                text = "%.1f km   •   %s".format(ride.distanceM / 1000.0, Formatters.duration(ride.activeDurationMs))
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(this@HistoryActivity).apply {
                text = "+%.0f m elevasi${if (ride.avgHeartRateBpm > 0) "   •   ♥ ${ride.avgHeartRateBpm}" else ""}".format(ride.elevationGainM)
                setTextColor(Color.rgb(185, 185, 190))
                textSize = 10f
                setPadding(0, 4, 0, 0)
            })
        })
        card.setOnClickListener {
            startActivity(Intent(this, SummaryActivity::class.java).putExtra(SummaryActivity.EXTRA_RIDE_ID, ride.id))
        }
        binding.historyContainer.addView(card)
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()
}
