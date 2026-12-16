package com.ridereel.cycling

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import java.io.File
import java.util.concurrent.CancellationException

object Mp4RideExporter {
    private const val FPS = 60
    private const val BITRATE_VERTICAL = 7_500_000
    private const val BITRATE_HORIZONTAL = 8_500_000

    fun export(
        context: Context,
        output: File,
        ride: RideRecord,
        logo: Bitmap,
        options: ReplayExportOptions,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Int) -> Unit
    ) {
        require(ride.points.size >= 2) { "Route belum cukup untuk replay" }
        // C12 — pertahanan kedua (yang pertama di ExportActivity): ride
        // durasi 0 / < 1 detik ditolak, bukan diekspor jadi video beku.
        require(ride.isPlayableForReplay()) { "Ride terlalu pendek untuk diekspor (durasi < 1 detik)" }
        val (width, height, bitrate) = when (options.aspect) {
            ReplayExportOptions.Aspect.VERTICAL_9_16 -> Triple(720, 1280, BITRATE_VERTICAL)
            ReplayExportOptions.Aspect.HORIZONTAL_16_9 -> Triple(1280, 720, BITRATE_HORIZONTAL)
        }

        // v3.4.0 (desain §2): durasi export = pilihan tetap 15/30/60 detik
        // (options.targetDurationSec), bukan lagi 1x waktu asli (C9) yang
        // membuat ride 2 jam jadi render 2 jam. Mode lama tetap tersedia
        // bila targetDurationSec=0 (outputDurationMs jatuh ke
        // realTimeDurationMs ride/kecepatan, sumber yang sama dengan
        // fullscreen preview). Seluruh ride tetap terpetakan penuh ke
        // durasi pilihan lewat progress di bawah.
        val outputDuration = options.outputDurationMs(ride.activeDurationMs)

        require(!logo.isRecycled) { "Logo sudah tidak valid" }

        // Cek ruang kosong SEBELUM rendering berjam-jam: file temp +
        // salinan Gallery hidup bersamaan, jadi kebutuhan ≈ 2x ukuran
        // video (bitrate x durasi). Tanpa cek ini, ride panjang 1x bisa
        // gagal ENOSPC di tengah/di akhir encode setelah menunggu lama,
        // atau file temp di cache dibersihkan sistem. Gagal cepat dengan
        // pesan yang menyebut solusinya (naikkan kecepatan replay).
        val estimatedBytes = bitrate.toLong() / 8L * (outputDuration / 1000L + 1L)
        val neededBytes = estimatedBytes * 2L + 50L * 1024L * 1024L
        val usableBytes = output.parentFile?.usableSpace ?: 0L
        require(usableBytes >= neededBytes) {
            "Ruang kosong tidak cukup: butuh ±${neededBytes / (1024 * 1024)} MB, " +
                "tersedia ±${usableBytes / (1024 * 1024)} MB. " +
                "Pilih durasi lebih pendek atau kosongkan storage."
        }

        // 2D stays on the deterministic stable renderer (v1.6-style behavior).
        // Cinematic/3D use cached real OSM tiles when available, with a deterministic
        // fallback if the device is offline. This keeps a failed tile request from
        // breaking the export path.
        val useRealMap = options.mapStyle != ReplayExportOptions.MapStyle.MAP_2D
        val realMap = if (useRealMap) {
            RealMapTileRenderer(context.cacheDir, context.packageName, shouldCancel, SicBasemap.loadMode(context))
        } else {
            null
        }
        try {
            // B4 — prefetch tile di sepanjang rute SEBELUM encoding, supaya
            // unduhan sinkron tidak terjadi di dalam frame. Kotak peta sama
            // dengan yang dipakai ExportFrameRenderer.drawAtTime
            // (mapBottom 0.905 portrait / 0.88 landscape). Berjalan di
            // thread worker export; bisa dibatalkan lewat shouldCancel.
            if (realMap != null) {
                val mapBottom = if (height > width) height * 0.905f else height * 0.88f
                realMap.prefetch(ride, options, RectF(0f, 0f, width.toFloat(), mapBottom), shouldCancel)
                // Cancel saat prefetch: berhenti di sini, jangan tetap
                // membuat codec/muxer lalu gagal di frame pertama.
                if (shouldCancel()) throw CancellationException("Export dibatalkan")
            }
            NativeVideoEncoder.encode(
                output = output,
                width = width,
                height = height,
                fps = FPS,
                bitrate = bitrate,
                durationMs = outputDuration,
                onProgress = onProgress,
                shouldCancel = shouldCancel
            ) { canvas, _, _, outputTimeMs ->
                val progress = (outputTimeMs.toDouble() / outputDuration.toDouble()).coerceIn(0.0, 1.0)
                // Easing kamera flyover: awal & akhir melambat halus
                // (easeInOutSine dicampur 35% ke linear supaya kecepatan
                // tengah tidak melonjak dan statistik tetap masuk akal).
                // Monoton naik, ujung tetap tepat 0 dan 1.
                val eased = progress * 0.65 + (1.0 - kotlin.math.cos(Math.PI * progress)) / 2.0 * 0.35
                val sourceMs = (ride.activeDurationMs * eased).toLong().coerceIn(0L, ride.activeDurationMs)
                if (realMap == null) {
                    StableExportFrameRenderer.drawAtTime(
                        canvas = canvas,
                        width = width,
                        height = height,
                        ride = ride,
                        logo = logo,
                        sourceMs = sourceMs,
                        options = options
                    )
                } else {
                    ExportFrameRenderer.drawAtTime(
                        canvas = canvas,
                        width = width,
                        height = height,
                        ride = ride,
                        logo = logo,
                        sourceMs = sourceMs,
                        options = options,
                        realMap = realMap
                    )
                }
            }
        } finally {
            realMap?.close()
        }
    }
}
