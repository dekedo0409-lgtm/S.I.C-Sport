package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.util.concurrent.CancellationException

object NativeVideoEncoder {
    private const val MIME = "video/avc"

    /**
     * BUG UTAMA (diperbaiki): timeout `dequeueInputBuffer` /
     * `dequeueOutputBuffer` satuannya MIKRODETIK, bukan milidetik. Kode
     * lama memakai 10_000 (= 10 ms) sambil mengira itu 10 detik, jadi
     * drain EOS hanya diberi 6 x 10 ms = 60 ms total sebelum export
     * dinyatakan gagal — encoder hardware yang masih menguras frame
     * terakhir hampir pasti melewati 60 ms, sehingga export bisa gagal
     * di ujung (dekat 100%) dan file temp dibuang, video tidak pernah
     * masuk Gallery.
     *
     * Sekarang tiap dequeue menunggu 100 ms (100_000 us) — cukup singkat
     * supaya cancel tetap responsif (interrupt tidak membangunkan
     * dequeue native), dan batasnya 600 kali TANPA kemajuan = 60 detik
     * benar-benar tanpa output. Penghitung di-reset tiap buffer/format
     * diterima, jadi drain yang lambat tapi maju tidak ikut terhitung.
     */
    private const val DEQUEUE_TIMEOUT_US = 100_000L
    private const val MAX_DRAIN_END_ATTEMPTS = 600
    /** Batas yang sama untuk antrean EOS (`queueInputBuffer` EOS). */
    private const val MAX_EOS_QUEUE_ATTEMPTS = 600

    // C7 — tabel koefisien BT.601 (limited range) untuk konversi ARGB→YUV420.
    // Dihitung sekali saat class dimuat; loop per piksel tinggal lookup +
    // tambah, bukan perkalian. Nilai tabel SAMA PERSIS dengan perkalian di
    // rumus lama (mis. Y_R[r] == 66 * r), jadi byte hasil tidak berubah.
    private val Y_R = IntArray(256) { 66 * it }
    private val Y_G = IntArray(256) { 129 * it }
    private val Y_B = IntArray(256) { 25 * it }
    private val U_R = IntArray(256) { -38 * it }
    private val U_G = IntArray(256) { -74 * it }
    private val U_B = IntArray(256) { 112 * it }
    private val V_R = IntArray(256) { 112 * it }
    private val V_G = IntArray(256) { -94 * it }
    private val V_B = IntArray(256) { -18 * it }

    fun encode(
        output: File,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        durationMs: Long,
        onProgress: (Int) -> Unit,
        shouldCancel: () -> Boolean = { false },
        drawFrame: (canvas: Canvas, frameIndex: Int, frameCount: Int, outputTimeMs: Long) -> Unit
    ) {
        require(durationMs > 0L) { "Durasi video tidak valid" }
        // YUV420 subsampling 2x2: dimensi ganjil membuat layout chroma
        // tidak utuh dan banyak encoder menolak configure(). Pemanggil
        // saat ini memakai 720x1280 / 1280x720 (genap), ini penjaga agar
        // perubahan resolusi kelak gagal dengan pesan jelas, bukan crash
        // configure yang membingungkan.
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
            "Dimensi video harus genap: ${width}x$height"
        }
        require(fps > 0 && bitrate > 0) { "FPS/bitrate tidak valid" }
        output.parentFile?.mkdirs()
        if (output.exists()) output.delete()

        // C14 — SEMUA sumber daya dibuat di DALAM try, supaya kegagalan di
        // titik mana pun (termasuk configure() dan alokasi bitmap/OOM) tetap
        // sampai ke finally: codec di-stop/release, muxer di-release, bitmap
        // di-recycle. Dulu codec.start() + MediaMuxer + Bitmap.createBitmap
        // dibuat SEBELUM try, jadi OOM di createBitmap membocorkan codec
        // yang sudah start. File setengah jadi dibersihkan pemanggil
        // (ExportActivity: temp.delete() di finally task export).
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var bitmap: Bitmap? = null
        var muxerStarted = false
        var track = -1
        // EOS diterima + minimal satu sample tertulis. Hanya bila true,
        // muxer.stop() di finally WAJIB berhasil (lihat finally): stop
        // yang gagal berarti moov tidak tertulis = MP4 rusak, dan itu
        // tidak boleh ditelan lalu dilaporkan sukses ke Gallery.
        var completed = false
        var samplesWritten = 0
        try {
            val c = MediaCodec.createEncoderByType(MIME)
            codec = c
            val caps = c.codecInfo.getCapabilitiesForType(MIME).colorFormats.toSet()
            val semiPlanar = caps.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            val planar = caps.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
            val flexible = caps.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)

            val colorFormat = when {
                semiPlanar -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                planar -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                flexible -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                else -> error("Encoder H.264 HP ini tidak menyediakan YUV420")
            }
            val useNv12 = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            // COLOR_FormatYUV420Flexible layout-nya ditentukan encoder
            // (stride/pixelStride per plane), BUKAN I420 rapat. Kode lama
            // menulis I420 rapat ke format flexible (useNv12=false) —
            // hasilnya bisa hijau/acak atau bergeser di HP yang encodernya
            // hanya menyediakan flexible. Jalur flexible sekarang menulis
            // lewat getInputImage() yang menghormati stride plane.
            val useInputImage =
                colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            // CBR bila encoder mendukung: ukuran file jadi bisa diprediksi
            // (cek ruang kosong di Mp4RideExporter) dan bitrate tidak
            // melonjak di adegan peta bergerak. Bila tidak didukung, mode
            // default encoder dipakai seperti sebelumnya.
            val cbrSupported = runCatching {
                c.codecInfo.getCapabilitiesForType(MIME).encoderCapabilities
                    ?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    ) == true
            }.getOrDefault(false)

            c.configure(
                MediaFormat.createVideoFormat(MIME, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
                    if (cbrSupported) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        )
                    }
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            c.start()

            val m = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val info = MediaCodec.BufferInfo()

            val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = b
            val canvas = Canvas(b)
            val argb = IntArray(width * height)
            val yuv = ByteArray(width * height * 3 / 2)

            val frameCount = ((durationMs / 1000.0) * fps).toInt().coerceAtLeast(2)

            fun drain(end: Boolean) {
                var endAttempts = 0
                while (true) {
                    // C8 — cek cancel di tiap iterasi drain (dulu tidak ada);
                    // drain akhir yang menggantung tetap bisa dibatalkan.
                    if (shouldCancel() || Thread.currentThread().isInterrupted) throw CancellationException("Export dibatalkan")
                    val index = c.dequeueOutputBuffer(info, if (end) DEQUEUE_TIMEOUT_US else 0L)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!end) return
                            // Drain EOS berbatas: 600 x 100 ms TANPA output
                            // sama sekali = 60 detik, lalu gagal dengan
                            // pesan (bukan menggantung, bukan 60 ms).
                            if (++endAttempts >= MAX_DRAIN_END_ATTEMPTS) {
                                error("Encoder tidak mengirim end-of-stream setelah 60 detik tanpa output")
                            }
                        }
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            endAttempts = 0
                            check(!muxerStarted) { "Encoder format berubah dua kali" }
                            track = m.addTrack(c.outputFormat)
                            m.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            endAttempts = 0
                            val buffer = c.getOutputBuffer(index) ?: error("Output buffer hilang")
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0) {
                                check(muxerStarted) { "Muxer belum start" }
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                m.writeSampleData(track, buffer, info)
                                samplesWritten++
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            c.releaseOutputBuffer(index, false)
                            if (eos) return
                        }
                        // INFO_OUTPUT_BUFFERS_CHANGED (deprecated) dan kode
                        // negatif lain: abaikan, dequeue lagi.
                        else -> Unit
                    }
                }
            }

            for (frame in 0 until frameCount) {
                if (shouldCancel() || Thread.currentThread().isInterrupted) throw CancellationException("Export dibatalkan")
                val outputTimeMs = frame * 1000L / fps
                drawFrame(canvas, frame, frameCount, outputTimeMs)

                b.getPixels(argb, 0, width, 0, 0, width, height)
                argbToYuv420(argb, yuv, width, height, useNv12)

                var queued = false
                while (!queued) {
                    if (shouldCancel() || Thread.currentThread().isInterrupted) throw CancellationException("Export dibatalkan")
                    // 100 ms (bukan 10 ms): tidak busy-spin membakar CPU
                    // selama encoder penuh, cancel tetap cepat terdeteksi.
                    val inputIndex = c.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val ptsUs = frame * 1_000_000L / fps
                        if (useInputImage) {
                            val image = c.getInputImage(inputIndex)
                                ?: error("Input image encoder tidak tersedia")
                            copyYuv420ToImage(yuv, image, width, height)
                            // Untuk input Image, ukuran diabaikan encoder
                            // (isi dibaca dari plane); kirim 0.
                            c.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                        } else {
                            val input = c.getInputBuffer(inputIndex) ?: error("Input buffer hilang")
                            check(input.capacity() >= yuv.size) {
                                "Input buffer encoder terlalu kecil: ${input.capacity()} < ${yuv.size}"
                            }
                            input.clear()
                            input.put(yuv)
                            c.queueInputBuffer(inputIndex, 0, yuv.size, ptsUs, 0)
                        }
                        queued = true
                    }
                    drain(false)
                }

                if (frame % 30 == 0 || frame == frameCount - 1) {
                    onProgress(((frame + 1) * 100 / frameCount).coerceIn(0, 100))
                }
            }

            var eosQueued = false
            var eosAttempts = 0
            while (!eosQueued) {
                // C8 — antrean EOS dulu tanpa cek cancel dan tanpa batas
                // (pola menggantung yang sama seperti drain).
                if (shouldCancel() || Thread.currentThread().isInterrupted) throw CancellationException("Export dibatalkan")
                val inputIndex = c.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inputIndex >= 0) {
                    c.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        frameCount * 1_000_000L / fps,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    eosQueued = true
                } else if (++eosAttempts >= MAX_EOS_QUEUE_ATTEMPTS) {
                    error("Encoder tidak menerima end-of-stream setelah 60 detik")
                }
                drain(false)
            }
            drain(true)
            check(samplesWritten > 0) { "Encoder tidak menghasilkan frame video" }
            completed = true
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            try {
                if (muxerStarted) {
                    if (completed) {
                        // Sukses: stop() menulis moov. Kegagalannya TIDAK
                        // boleh ditelan — dulu runCatching di sini membuat
                        // MP4 tanpa moov (tidak bisa diputar) tetap
                        // dilaporkan "berhasil" dan masuk Gallery.
                        muxer?.stop()
                    } else {
                        // Cancel/gagal: file setengah jadi dibuang
                        // pemanggil; stop() boleh gagal (mis. belum ada
                        // sample) tanpa menutupi error aslinya.
                        runCatching { muxer?.stop() }
                    }
                }
            } finally {
                muxer?.release()
                bitmap?.recycle()
            }
        }
    }

    /**
     * Salin I420 rapat (hasil [argbToYuv420] dengan nv12=false) ke plane
     * input Image format flexible, menghormati rowStride/pixelStride tiap
     * plane. Plane: 0=Y, 1=U, 2=V. Chroma pixelStride bisa 1 (planar)
     * atau 2 (interleaved NV12/NV21 — urutan U/V tetap dibedakan oleh
     * buffer plane masing-masing, jadi penulisan per-plane ini benar
     * untuk keduanya).
     */
    private fun copyYuv420ToImage(yuv: ByteArray, image: Image, width: Int, height: Int) {
        val planes = image.planes
        check(planes.size >= 3) { "Input image encoder tidak punya 3 plane YUV" }
        val frameSize = width * height
        val chromaWidth = width / 2
        val chromaHeight = height / 2

        val yPlane = planes[0]
        val yBuffer = yPlane.buffer
        if (yPlane.pixelStride == 1 && yPlane.rowStride == width) {
            yBuffer.position(0)
            yBuffer.put(yuv, 0, frameSize)
        } else {
            for (row in 0 until height) {
                val rowStart = row * yPlane.rowStride
                if (yPlane.pixelStride == 1) {
                    yBuffer.position(rowStart)
                    yBuffer.put(yuv, row * width, width)
                } else {
                    for (col in 0 until width) {
                        yBuffer.put(rowStart + col * yPlane.pixelStride, yuv[row * width + col])
                    }
                }
            }
        }

        // U di yuv[frameSize ..], V sesudahnya (layout I420).
        val chromaSize = chromaWidth * chromaHeight
        for (planeIndex in 1..2) {
            val plane = planes[planeIndex]
            val buffer = plane.buffer
            val srcBase = frameSize + (planeIndex - 1) * chromaSize
            if (plane.pixelStride == 1 && plane.rowStride == chromaWidth) {
                buffer.position(0)
                buffer.put(yuv, srcBase, chromaSize)
            } else if (plane.pixelStride == 1) {
                for (row in 0 until chromaHeight) {
                    buffer.position(row * plane.rowStride)
                    buffer.put(yuv, srcBase + row * chromaWidth, chromaWidth)
                }
            } else {
                for (row in 0 until chromaHeight) {
                    val rowStart = row * plane.rowStride
                    val srcRow = srcBase + row * chromaWidth
                    for (col in 0 until chromaWidth) {
                        buffer.put(rowStart + col * plane.pixelStride, yuv[srcRow + col])
                    }
                }
            }
        }
    }

    private fun argbToYuv420(
        argb: IntArray,
        out: ByteArray,
        width: Int,
        height: Int,
        nv12: Boolean
    ) {
        // C7 — perbaikan aman (BUKAN jalur Surface; alasannya di
        // PERUBAHAN_FASE3.md Kelompok 5). Tiga perubahan, semuanya
        // mempertahankan byte hasil yang SAMA PERSIS:
        // 1) U/V HANYA dihitung untuk piksel yang chroma-nya disimpan
        //    (baris genap + kolom genap). Kode lama menghitung U/V untuk
        //    SETIAP piksel lalu membuang 3/4-nya — hanya 1/4 kerja yang
        //    terpakai. U/V yang disimpan berasal dari piksel yang sama
        //    (kiri-atas tiap blok 2x2) dengan rumus yang sama.
        // 2) Perkalian koefisien diganti tabel lookup (Y_R/Y_G/... di atas).
        // 3) coerceIn dihapus — terbukti no-op untuk rumus BT.601 limited
        //    range ini: Y selalu 16..235 (maks (66+129+25)*255>>8+16 = 235),
        //    U dan V selalu 16..240 (maks (112*255+128)>>8+128 = 240, min
        //    (-38*255-74*255+128)>>8+128 = 16) — semuanya di dalam 0..255.
        val frameSize = width * height
        var yIndex = 0
        var uIndex = frameSize
        var vIndex = frameSize + frameSize / 4
        var uvIndex = frameSize
        var index = 0

        for (j in 0 until height) {
            val evenRow = j % 2 == 0
            for (i in 0 until width) {
                val c = argb[index++]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff

                out[yIndex++] = (((Y_R[r] + Y_G[g] + Y_B[b] + 128) shr 8) + 16).toByte()

                if (evenRow && i % 2 == 0) {
                    val u = (((U_R[r] + U_G[g] + U_B[b] + 128) shr 8) + 128).toByte()
                    val v = (((V_R[r] + V_G[g] + V_B[b] + 128) shr 8) + 128).toByte()
                    if (nv12) {
                        out[uvIndex++] = u
                        out[uvIndex++] = v
                    } else {
                        out[uIndex++] = u
                        out[vIndex++] = v
                    }
                }
            }
        }
    }
}
