package com.ridereel.cycling

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.ridereel.cycling.databinding.ActivityExportBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

class ExportActivity : AppCompatActivity() {
    private lateinit var binding: ActivityExportBinding
    private var ride: RideRecord? = null
    private val worker = Executors.newSingleThreadExecutor()
    private var pendingAction: (() -> Unit)? = null
    private val cancelRequested = AtomicBoolean(false)
    private var currentTask: Future<*>? = null
    private var sharePhotoBitmap: Bitmap? = null
    private var previewLogo: Bitmap? = null
    private var selectedStickerLayout = TransparentShareRenderer.StickerLayout.ROUTE_STATS
    private val stickerPreviewViews = mutableListOf<Pair<TransparentShareRenderer.StickerLayout, LinearLayout>>()
    private var stickerPreviews: List<Bitmap> = emptyList()

    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        // Sama seperti editor: sampling maks ~2048px + rotasi EXIF di
        // background. Dulu decode ukuran penuh di UI thread (foto 50MP =
        // OOM/freeze, orientasi EXIF diabaikan).
        worker.execute {
            val bitmap = runCatching { decodePhotoSampled(uri) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmap?.takeIf { !it.isRecycled }?.recycle()
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    toast("Foto tidak bisa dibuka")
                    return@runOnUiThread
                }
                sharePhotoBitmap?.takeIf { !it.isRecycled }?.recycle()
                sharePhotoBitmap = bitmap
                binding.sharePhotoPreview.setImageBitmap(bitmap)
                binding.sharePhotoPreview.visibility = View.VISIBLE
                binding.btnAddSharePhoto.text = "GANTI FOTO"
                binding.exportStatus.text = "Foto siap — Stiker Transparan jadi mode Di Atas Foto"
            }
        }
    }

    private fun decodePhotoSampled(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val orientation = runCatching {
            contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return decoded
        }
        return try {
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } catch (_: Throwable) {
            decoded
        }
    }

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingAction?.invoke() else toast("Izin storage dibutuhkan untuk Android 8/9")
        pendingAction = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)

        val selectedId = intent.getStringExtra(EXTRA_RIDE_ID)
        ride = if (selectedId.isNullOrBlank()) RideStore.latest(this)
        else RideStore.byId(this, selectedId) ?: RideStore.latest(this)

        setupStaticControls()

        val r = ride
        if (r == null) {
            setNoRide()
            return
        }

        previewLogo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_share)
        renderRideInfo(r)
        setupStickerLayoutPicker(r)
        setupReplayPreview(r)
        setupInteractiveControls(r)
        updateRouteActions(r)
    }

    private fun setupStaticControls() {
        binding.btnBackExport.setOnClickListener { finish() }
        binding.btnAddSharePhoto.setOnClickListener { photoPicker.launch("image/*") }
        binding.btnOpenPngEditor.setOnClickListener {
            val id = ride?.id
            startActivity(Intent(this, ShareCardEditorActivity::class.java).apply {
                if (id != null) putExtra(ShareCardEditorActivity.EXTRA_RIDE_ID, id)
            })
        }
    }


    /** Pemilih varian stiker overlay: geser (swipe) + ketuk, preview asli renderer. */
    private fun setupStickerLayoutPicker(r: RideRecord) {
        val row = binding.stickerLayoutRow
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        TransparentShareRenderer.StickerLayout.values().forEach { layout ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = dp(8) }
                setBackgroundColor(0xFF232327.toInt())
                setOnClickListener {
                    selectedStickerLayout = layout
                    refreshStickerPickerHighlight()
                    binding.exportStatus.text = "Varian stiker: ${layout.label}"
                }
            }
            val img = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(84), dp(150))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF111111.toInt())
                contentDescription = layout.label
            }
            val label = TextView(this).apply {
                text = layout.label; textSize = 10f
                setTextColor(0xFFFFFFFF.toInt()); gravity = android.view.Gravity.CENTER
                setPadding(0, dp(4), 0, dp(2))
            }
            cell.addView(img); cell.addView(label); row.addView(cell)
            stickerPreviewViews += layout to cell
        }
        refreshStickerPickerHighlight()
        worker.execute {
            val logo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_share)
            val previews = if (logo == null) emptyList() else
                TransparentShareRenderer.StickerLayout.values().map { layout ->
                    runCatching {
                        TransparentShareRenderer.render(
                            TransparentShareRenderer.Mode.TRANSPARENT, 270, 480, r, logo, null, layout
                        )
                    }.getOrNull()
                }
            logo?.recycle()
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    previews.forEach { it?.takeIf { b -> !b.isRecycled }?.recycle() }
                    return@runOnUiThread
                }
                stickerPreviews = previews.filterNotNull()
                previews.forEachIndexed { i, bmp ->
                    if (bmp != null) {
                        (stickerPreviewViews[i].second.getChildAt(0) as ImageView).setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private fun refreshStickerPickerHighlight() {
        stickerPreviewViews.forEach { (layout, cell) ->
            cell.setBackgroundColor(
                if (layout == selectedStickerLayout) 0xFFFC4C02.toInt() else 0xFF232327.toInt()
            )
        }
    }

    private fun setupReplayPreview(r: RideRecord) {
        val logo = previewLogo ?: return
        binding.exportReplayPreview.setReplay(r, logo, exportOptions())
        binding.exportReplayPreview.setProgress(0.12f)
        binding.exportReplayPreview.onPlayingChanged = { playing ->
            binding.btnPreviewReplay.setImageResource(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            )
            binding.exportStatus.text = if (playing) "Preview berjalan…" else "Preview dijeda"
        }
        binding.exportReplayPreview.onProgressChanged = { p ->
            if (p >= 0.999f) binding.exportStatus.text = "Preview selesai • tekan Play untuk mengulang"
        }
        binding.exportReplayPreview.onSampleChanged = { sample, sourceMs ->
            val o = exportOptions()
            val parts = mutableListOf<String>()
            if (o.showSpeed) parts += "%.1f km/j".format(sample.speedKmh)
            parts += "%.1f km".format(sample.distanceM / 1000.0)
            // C10 — altitude SAAT INI (dari sample), bukan total gain.
            if (o.showElevation) parts += "%.0f m".format(sample.altitudeM)
            parts += Formatters.duration(sourceMs)
            binding.exportStats.text = parts.joinToString("  •  ")
        }
        binding.btnPreviewReplay.setOnClickListener { binding.exportReplayPreview.toggle() }
        // Tap langsung pada map membuka fullscreen. Tombol bulat tetap khusus Play/Pause.
        binding.exportReplayPreview.onMapTap = { openFullPreview(r) }
        updateLivePreview()
    }

    private fun setupInteractiveControls(r: RideRecord) {
        binding.btnPngNoMap.setOnClickListener { withLegacyStoragePermission { exportMapPng(r) } }
        binding.btnPngRoute.setOnClickListener { withLegacyStoragePermission { exportRoutePng(r) } }
        binding.btnExportMp4.setOnClickListener { withLegacyStoragePermission { exportReplayMp4(r) } }
        binding.btnCancelExport.setOnClickListener { cancelExport() }
        binding.btnFullPreview.setOnClickListener { openFullPreview(r) }

        binding.formatGroup.setOnCheckedChangeListener { _, _ ->
            binding.exportStatus.text = if (selectedAspect() == ReplayExportOptions.Aspect.VERTICAL_9_16)
                "Format 9:16 • Reels / Story" else "Format 16:9 • Horizontal"
            updateLivePreview()
        }
        binding.durationGroup.setOnCheckedChangeListener { _, _ ->
            binding.previewSpeed.text = "${targetDurationSec()}d"
            binding.exportStatus.text = "Durasi video ${targetDurationSec()} detik"
            updateLivePreview()
        }
        binding.mapStyleGroup.setOnCheckedChangeListener { _, _ ->
            val name = when (selectedMapStyle()) {
                ReplayExportOptions.MapStyle.MAP_2D -> "Peta 2D"
                ReplayExportOptions.MapStyle.CINEMATIC -> "Cinematic"
                ReplayExportOptions.MapStyle.FLYOVER_3D -> "Flyover 3D"
            }
            binding.exportStatus.text = "Gaya peta: $name"
            updateLivePreview()
        }

        listOf(
            binding.toggleStats,
            binding.toggleRoute,
            binding.toggleSpeed,
            binding.toggleElevation,
            binding.toggleLogo
        ).forEach { toggle ->
            toggle.setOnCheckedChangeListener { _, _ -> updateLivePreview() }
        }

        binding.previewSpeed.text = "${targetDurationSec()}d"
    }

    private fun updateLivePreview() {
        if (!::binding.isInitialized) return
        val options = exportOptions()
        binding.exportReplayPreview.updateOptions(options)
        binding.exportPreviewLogo.visibility = if (options.showLogo) View.VISIBLE else View.GONE
        binding.exportTitle.visibility = if (options.showStats) View.VISIBLE else View.GONE
        binding.exportStats.visibility = if (options.showStats) View.VISIBLE else View.GONE
    }

    private fun openFullPreview(r: RideRecord) {
        if (!hasUsableRoute(r)) {
            toast("Replay membutuhkan rute minimal ±10 m")
            return
        }
        // C12 — ride durasi 0 / < 1 detik: tolak dengan pesan jelas.
        if (!r.isPlayableForReplay()) {
            toast("Ride ini tidak bisa diputar: durasi terlalu pendek atau rute tidak valid")
            return
        }
        val o = exportOptions()
        startActivity(Intent(this, ReplayPreviewActivity::class.java).apply {
            putExtra(ReplayPreviewActivity.EXTRA_RIDE_ID, r.id)
            putExtra(ReplayPreviewActivity.EXTRA_HORIZONTAL, o.aspect == ReplayExportOptions.Aspect.HORIZONTAL_16_9)
            putExtra(ReplayPreviewActivity.EXTRA_STYLE, o.mapStyle.ordinal)
            putExtra(ReplayPreviewActivity.EXTRA_SPEED, o.speedMultiplier)
            putExtra(ReplayPreviewActivity.EXTRA_STATS, o.showStats)
            putExtra(ReplayPreviewActivity.EXTRA_ROUTE, o.showRoute)
            putExtra(ReplayPreviewActivity.EXTRA_SHOW_SPEED, o.showSpeed)
            putExtra(ReplayPreviewActivity.EXTRA_ELEVATION, o.showElevation)
            putExtra(ReplayPreviewActivity.EXTRA_LOGO, o.showLogo)
        })
    }

    private fun setNoRide() {
        binding.exportStatus.text = "Belum ada aktivitas. Rekam aktivitas dulu."
        binding.btnPngNoMap.isEnabled = false
        binding.btnPngRoute.isEnabled = false
        binding.btnPreviewReplay.isEnabled = false
        binding.btnFullPreview.isEnabled = false
        binding.btnExportMp4.isEnabled = false
    }

    private fun hasUsableRoute(r: RideRecord): Boolean = r.points.size >= 2 && r.distanceM >= 10.0

    private fun updateRouteActions(r: RideRecord) {
        val route = hasUsableRoute(r)
        // C12 — tombol replay/export hanya aktif bila ride benar-benar bisa
        // diputar (durasi ≥ 1 detik, ≥ 2 titik valid). PNG statistik/route
        // tetap bisa untuk ride pendek.
        val playable = route && r.isPlayableForReplay()
        binding.btnPngRoute.isEnabled = route
        binding.btnPreviewReplay.isEnabled = playable
        binding.btnFullPreview.isEnabled = playable
        binding.btnExportMp4.isEnabled = playable
        if (!route) binding.exportStatus.text = "PNG statistik siap • replay membutuhkan rute minimal ±10 m"
        else if (!playable) binding.exportStatus.text = "Ride ini terlalu pendek untuk replay (durasi < 1 detik)"
    }

    private fun renderRideInfo(ride: RideRecord) {
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        val hour = java.util.Calendar.getInstance().apply { timeInMillis = ride.startedAtMs }
            .get(java.util.Calendar.HOUR_OF_DAY)
        val waktu = when (hour) {
            in 4..10 -> "Pagi"
            in 11..14 -> "Siang"
            in 15..18 -> "Sore"
            else -> "Malam"
        }
        binding.exportTitle.text = if (running) "Lari $waktu" else "Bersepeda $waktu"
        binding.exportStats.text = "%.1f km  •  %.1f km/j  •  %.0f m".format(
            ride.distanceM / 1000.0,
            ride.avgSpeedKmh,
            ride.elevationGainM
        )
    }

    /** Durasi video pilihan: 15/30/60 detik (desain §2), default 30. */
    private fun targetDurationSec(): Int {
        val checkedId = binding.durationGroup.checkedRadioButtonId
        val rb = if (checkedId != View.NO_ID) binding.root.findViewById<RadioButton>(checkedId) else null
        return rb?.tag?.toString()?.toIntOrNull()?.takeIf { it in ReplayExportOptions.DURATION_CHOICES_SEC } ?: 30
    }

    private fun selectedAspect(): ReplayExportOptions.Aspect =
        if (binding.format16x9.isChecked) ReplayExportOptions.Aspect.HORIZONTAL_16_9
        else ReplayExportOptions.Aspect.VERTICAL_9_16

    private fun selectedMapStyle(): ReplayExportOptions.MapStyle = when (binding.mapStyleGroup.checkedRadioButtonId) {
        binding.style2d.id -> ReplayExportOptions.MapStyle.MAP_2D
        binding.styleCinematic.id -> ReplayExportOptions.MapStyle.CINEMATIC
        else -> ReplayExportOptions.MapStyle.FLYOVER_3D
    }

    private fun exportOptions() = ReplayExportOptions(
        aspect = selectedAspect(),
        mapStyle = selectedMapStyle(),
        // Preview/fullscreen masih berbasis speedMultiplier: pakai setara
        // durasi pilihan (mentok 10x). Export MP4 tepat targetDurationSec.
        speedMultiplier = ReplayExportOptions(targetDurationSec = targetDurationSec())
            .previewSpeedMultiplier(ride?.activeDurationMs ?: 0L),
        targetDurationSec = targetDurationSec(),
        showStats = binding.toggleStats.isChecked,
        showRoute = binding.toggleRoute.isChecked,
        showSpeed = binding.toggleSpeed.isChecked,
        showElevation = binding.toggleElevation.isChecked,
        showLogo = binding.toggleLogo.isChecked
    )

    private fun exportMapPng(ride: RideRecord) {
        setBusy(true, "Membuat PNG peta…")
        worker.execute {
            var logo: Bitmap? = null
            try {
                logo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_share)
                    ?: error("Logo SIC tidak ditemukan")
                val bitmap = TransparentShareRenderer.render(
                    TransparentShareRenderer.Mode.MAP, 1080, 1920, ride, logo
                )
                val savedUri = MediaGallerySaver.savePng(this, bitmap, "SIC_MAP_${stamp(ride)}.png")
                bitmap.recycle()
                runOnUiThread {
                    setBusy(false, "PNG peta tersimpan • Pictures/SIC_CYCLING")
                    toast("PNG masuk Gallery")
                    startActivity(Intent(this, ExportResultActivity::class.java).apply {
                        putExtra(ExportResultActivity.EXTRA_RIDE_ID, ride.id)
                        putExtra(ExportResultActivity.EXTRA_IS_VIDEO, false)
                        putExtra(ExportResultActivity.EXTRA_MEDIA_URI, savedUri.toString())
                    })
                }
            } catch (t: Throwable) {
                runOnUiThread { exportError("PNG", t) }
            } finally {
                logo?.recycle()
            }
        }
    }

    private fun exportRoutePng(ride: RideRecord) {
        if (!hasUsableRoute(ride)) return
        val photoMode = sharePhotoBitmap?.takeIf { !it.isRecycled } != null
        setBusy(true, if (photoMode) "Membuat stiker di atas foto…" else "Membuat stiker transparan…")
        worker.execute {
            var logo: Bitmap? = null
            try {
                logo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_share)
                    ?: error("Logo SIC tidak ditemukan")
                val bitmap = TransparentShareRenderer.renderWithRoute(1080, 1920, ride, logo, sharePhotoBitmap, selectedStickerLayout)
                val savedUri = MediaGallerySaver.savePng(this, bitmap, "SIC_STICKER_${selectedStickerLayout.name}_${stamp(ride)}.png")
                bitmap.recycle()
                runOnUiThread {
                    setBusy(false, "Stiker PNG tersimpan")
                    toast("Stiker masuk Gallery")
                    startActivity(Intent(this, ExportResultActivity::class.java).apply {
                        putExtra(ExportResultActivity.EXTRA_RIDE_ID, ride.id)
                        putExtra(ExportResultActivity.EXTRA_IS_VIDEO, false)
                        putExtra(ExportResultActivity.EXTRA_MEDIA_URI, savedUri.toString())
                    })
                }
            } catch (t: Throwable) {
                runOnUiThread { exportError("Stiker PNG", t) }
            } finally {
                logo?.recycle()
            }
        }
    }

    private fun exportReplayMp4(ride: RideRecord) {
        if (!hasUsableRoute(ride)) return
        // C12 — tolak export ride yang tidak bisa diputar (pesan jelas,
        // bukan video beku). Pertahanan kedua ada di Mp4RideExporter
        // (require) bila jalur ini dilewati dari tempat lain.
        if (!ride.isPlayableForReplay()) {
            toast("Ride ini tidak bisa diekspor: durasi terlalu pendek atau rute tidak valid")
            return
        }
        val options = exportOptions()
        setBusy(true, "Rendering ${styleLabel(options.mapStyle)} • ${aspectLabel(options.aspect)} • ${options.targetDurationSec} detik • 60 FPS…", true)
        currentTask = worker.submit {
            // C15 — flag cancel di-reset DI SINI (awal body worker), bukan di
            // UI thread sebelum submit. Executor single-thread menjamin body
            // ini baru jalan setelah task sebelumnya SELESAI (termasuk
            // finally-nya), jadi reset di sini tidak mungkin "menghidupkan"
            // lagi export lama yang sedang dibatalkan — berbeda dengan reset
            // di UI thread yang dulu bisa terjadi sebelum worker lama sempat
            // membaca flag.
            cancelRequested.set(false)
            // Temp di filesDir, BUKAN cacheDir: cache bisa dibersihkan
            // sistem di tengah export panjang (storage menipis), lalu
            // saveMp4 gagal "file sementara tidak ditemukan" setelah
            // rendering lama. Sisa temp export yang terputus (app
            // dibunuh) dibersihkan di sini; worker single-thread
            // menjamin tidak ada export lain yang sedang memakainya.
            filesDir.listFiles { f -> f.name.startsWith("sic_replay_") && f.name.endsWith(".mp4") }
                ?.forEach { it.delete() }
            val temp = File(filesDir, "sic_replay_${ride.id}.mp4")
            var logo: Bitmap? = null
            try {
                logo = BitmapFactory.decodeResource(resources, R.drawable.sic_logo_v2)
                    ?: error("Logo SIC tidak ditemukan")
                Mp4RideExporter.export(
                    context = this,
                    output = temp,
                    ride = ride,
                    logo = logo,
                    options = options,
                    shouldCancel = { cancelRequested.get() || Thread.currentThread().isInterrupted }
                ) { progress ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        // Tahan di 99%: 100% encoder belum termasuk
                        // finalisasi muxer + salin ke Gallery, yang untuk
                        // file besar terasa lama dan terlihat macet di 100%.
                        val shown = progress.coerceAtMost(99)
                        binding.exportProgress.progress = shown
                        binding.exportStatus.text = "Rendering video • $shown%"
                    }
                }
                if (cancelRequested.get() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("Export dibatalkan")
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        binding.exportStatus.text = "Menyimpan video ke Gallery…"
                    }
                }
                val suffix = if (options.aspect == ReplayExportOptions.Aspect.VERTICAL_9_16) "9X16" else "16X9"
                val savedUri = MediaGallerySaver.saveMp4(
                    this,
                    temp,
                    "SIC_FLYOVER_${suffix}_${options.mapStyle.name}_${options.targetDurationSec}S_${stamp(ride)}.mp4"
                )
                // Cancel yang ditekan selama penyalinan ke Gallery dulu
                // diabaikan (copy tidak bisa di-interrupt) dan export
                // tetap dilaporkan sukses. Hormati cancel: hapus entri
                // Gallery yang baru dibuat, lalu jalur batal biasa.
                if (cancelRequested.get()) {
                    runCatching { contentResolver.delete(savedUri, null, null) }
                    throw CancellationException("Export dibatalkan")
                }
                runOnUiThread {
                    // User sudah keluar (back) selama export: jangan
                    // memunculkan layar hasil dari activity yang mati.
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false, "Video berhasil diekspor • Movies/SIC_CYCLING")
                    toast("Replay masuk Gallery")
                    startActivity(Intent(this, ExportResultActivity::class.java).apply {
                        putExtra(ExportResultActivity.EXTRA_RIDE_ID, ride.id)
                        putExtra(ExportResultActivity.EXTRA_IS_VIDEO, true)
                        putExtra(ExportResultActivity.EXTRA_MEDIA_URI, savedUri.toString())
                    })
                }
            } catch (_: CancellationException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) setBusy(false, "Export replay dibatalkan")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) exportError("MP4 replay", t)
                }
            } finally {
                temp.delete()
                logo?.recycle()
                // currentTask SENGAJA tidak dikosongkan di sini: UI bisa
                // memulai export berikutnya (tombol aktif lagi lewat
                // runOnUiThread sukses) sebelum finally ini jalan, dan
                // pengosongan di sini akan menghapus referensi task BARU
                // sehingga tombol Batal tidak bisa meng-interrupt-nya.
                // Referensi basi aman: cancel() pada Future yang sudah
                // selesai tidak berpengaruh, dan submit berikutnya
                // menimpanya.
                // C15 — flag cancel HANYA di-reset di sini (finally worker),
                // setelah export benar-benar selesai/dibatalkan/gagal.
                // Dulu reset dilakukan setBusy(false) — dipanggil juga dari
                // cancelExport() — sehingga flag bisa terhapus sebelum worker
                // sempat membacanya dan cancel "hilang".
                cancelRequested.set(false)
            }
        }
    }

    private fun aspectLabel(a: ReplayExportOptions.Aspect): String =
        if (a == ReplayExportOptions.Aspect.VERTICAL_9_16) "9:16" else "16:9"

    private fun styleLabel(s: ReplayExportOptions.MapStyle): String = when (s) {
        ReplayExportOptions.MapStyle.MAP_2D -> "Peta 2D"
        ReplayExportOptions.MapStyle.CINEMATIC -> "Cinematic"
        ReplayExportOptions.MapStyle.FLYOVER_3D -> "Flyover 3D"
    }

    private fun cancelExport() {
        // C15 — cancel HANYA menandai flag + interrupt worker. TIDAK lagi
        // memanggil setBusy(false) atau mengosongkan currentTask di sini:
        // keduanya dulu berjalan SEBELUM worker selesai, sehingga
        // setBusy(false) me-reset flag (cancel "hilang") dan mengaktifkan
        // lagi tombol export sementara thread lama masih jalan. UI kembali
        // idle lewat jalur worker sendiri (catch CancellationException →
        // setBusy(false, "Export replay dibatalkan")). Menekan Batal berulang aman
        // (idempotent: flag sudah true, cancel() kedua tidak berpengaruh).
        cancelRequested.set(true)
        currentTask?.cancel(true)
    }

    private fun exportError(type: String, t: Throwable) {
        setBusy(false, "$type gagal")
        toast(t.message ?: "$type gagal")
    }

    private fun setBusy(busy: Boolean, message: String, cancellable: Boolean = false) {
        binding.exportStatus.text = message
        binding.btnPngNoMap.isEnabled = !busy
        binding.btnPngRoute.isEnabled = !busy && ride?.let(::hasUsableRoute) == true
        binding.btnPreviewReplay.isEnabled = !busy && ride?.let(::hasUsableRoute) == true
        binding.btnFullPreview.isEnabled = !busy && ride?.let(::hasUsableRoute) == true
        binding.btnExportMp4.isEnabled = !busy && ride?.let(::hasUsableRoute) == true
        binding.btnAddSharePhoto.isEnabled = !busy
        binding.durationGroup.isEnabled = !busy
        binding.mapStyleGroup.isEnabled = !busy
        binding.formatGroup.isEnabled = !busy
        // Back saat export berjalan dulu meninggalkan worker yang tetap
        // menulis Gallery / memunculkan layar hasil. Kunci selama busy;
        // tombol Batal adalah jalan keluar yang benar. (Back sistem
        // tetap bisa; callback UI dijaga isFinishing/isDestroyed.)
        binding.btnBackExport.isEnabled = !busy
        binding.exportProgress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnCancelExport.visibility = if (busy && cancellable) View.VISIBLE else View.GONE
        if (busy) binding.exportReplayPreview.pause()
        // C15 — setBusy(false) TIDAK lagi me-reset cancelRequested: reset
        // flag hanya di finally worker export MP4 (lihat exportReplayMp4).
        // Dulu baris ini menghapus flag cancel yang baru dipasang
        // cancelExport(), sehingga worker tidak pernah melihatnya.
        if (!busy) {
            binding.exportProgress.progress = 0
        }
    }

    private fun withLegacyStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            action()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun stamp(ride: RideRecord): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ride.startedAtMs))

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) binding.exportReplayPreview.resumeMap()
    }

    override fun onPause() {
        binding.exportReplayPreview.pause()
        binding.exportReplayPreview.pauseMap()
        super.onPause()
    }

    override fun onDestroy() {
        stickerPreviews.forEach { if (!it.isRecycled) it.recycle() }
        // Tandai cancel juga, bukan hanya interrupt: jalur yang tidak
        // peka interrupt (salin ke Gallery, unduhan tile) memeriksa flag
        // ini dan berhenti / membatalkan hasil.
        cancelRequested.set(true)
        worker.shutdownNow()
        binding.exportReplayPreview.pause()
        binding.exportReplayPreview.pauseMap()
        previewLogo?.takeIf { !it.isRecycled }?.recycle()
        previewLogo = null
        sharePhotoBitmap?.takeIf { !it.isRecycled }?.recycle()
        sharePhotoBitmap = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RIDE_ID = "ride_id"
    }
}
