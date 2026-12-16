package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object StableExportFrameRenderer {
    // C14 — Paint per thread, bukan satu instance bersama: renderer ini
    // dipanggil dari DUA thread — UI thread (StableReplayPreviewView.onDraw,
    // menggambar preview kecil) DAN worker thread export (Mp4RideExporter).
    // Paint lama (satu instance di object, dimutasi per panggilan: color,
    // style, shader, isFakeBoldText, textSize) bisa ditimpa di tengah
    // gambar bila onDraw yang sedang berjalan tumpang tindih dengan awal
    // export. ThreadLocal memberi tiap thread instancenya sendiri.
    private val paintHolder: ThreadLocal<Paint> =
        ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val paint: Paint get() = paintHolder.get()!!

    fun drawAtTime(
        canvas: Canvas,
        width: Int,
        height: Int,
        ride: RideRecord,
        logo: Bitmap,
        sourceMs: Long,
        options: ReplayExportOptions = ReplayExportOptions()
    ) {
        val sample = TelemetrySampler.sample(ride, sourceMs)
        canvas.drawColor(Color.rgb(7, 10, 13))

        val portrait = height > width
        val headerBottom = if (portrait) height * 0.31f else height * 0.27f
        val mapBottom = if (portrait) height * 0.89f else height * 0.86f

        drawSky(canvas, width, height, options.mapStyle, headerBottom)
        drawMapBackground(canvas, width, height, ride, sample, headerBottom, mapBottom, options.mapStyle)
        if (options.showRoute) {
            drawRoute(canvas, width, height, ride, sample, RectF(width * 0.03f, headerBottom, width * 0.97f, mapBottom), options.mapStyle, sourceMs)
        }
        drawHeader(canvas, width, height, ride, sample, logo, options, headerBottom)
        drawProgressBar(canvas, width, height, ride, sample)
    }

    private fun drawSky(canvas: Canvas, width: Int, height: Int, style: ReplayExportOptions.MapStyle, bottom: Float) {
        val colors = when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> intArrayOf(Color.rgb(10, 15, 19), Color.rgb(15, 23, 28))
            ReplayExportOptions.MapStyle.CINEMATIC -> intArrayOf(Color.rgb(8, 40, 78), Color.rgb(53, 116, 176), Color.rgb(184, 215, 235))
            ReplayExportOptions.MapStyle.FLYOVER_3D -> intArrayOf(Color.rgb(6, 32, 63), Color.rgb(31, 91, 149), Color.rgb(137, 188, 219))
        }
        paint.shader = LinearGradient(0f, 0f, 0f, bottom, colors, null, Shader.TileMode.CLAMP)
        paint.style = Paint.Style.FILL
        canvas.drawRect(0f, 0f, width.toFloat(), bottom, paint)
        paint.shader = null
    }

    private fun currentLatLng(ride: RideRecord, s: TelemetrySampler.Sample): Pair<Double, Double> {
        val pts = ride.points
        if (pts.isEmpty()) return 0.0 to 0.0
        val i = s.index.coerceIn(0, pts.lastIndex)
        val n = s.nextIndex.coerceIn(0, pts.lastIndex)
        val a = pts[i]
        val b = pts[n]
        return (a.lat + (b.lat - a.lat) * s.fraction) to (a.lng + (b.lng - a.lng) * s.fraction)
    }

    private fun drawMapBackground(
        canvas: Canvas,
        width: Int,
        height: Int,
        ride: RideRecord,
        s: TelemetrySampler.Sample,
        top: Float,
        bottom: Float,
        style: ReplayExportOptions.MapStyle
    ) {
        val (lat, lng) = currentLatLng(ride, s)
        paint.style = Paint.Style.FILL
        val ground = when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> Color.rgb(35, 42, 39)
            ReplayExportOptions.MapStyle.CINEMATIC -> Color.rgb(77, 104, 63)
            ReplayExportOptions.MapStyle.FLYOVER_3D -> Color.rgb(43, 67, 49)
        }
        paint.color = ground
        canvas.drawRect(0f, top, width.toFloat(), bottom, paint)

        if (style != ReplayExportOptions.MapStyle.MAP_2D) {
            paint.color = if (style == ReplayExportOptions.MapStyle.FLYOVER_3D) Color.rgb(85, 111, 76) else Color.rgb(93, 119, 79)
            val horizon = Path().apply {
                moveTo(0f, top + height * 0.08f)
                cubicTo(width * 0.14f, top + height * 0.015f, width * 0.27f, top + height * 0.09f, width * 0.43f, top + height * 0.035f)
                cubicTo(width * 0.58f, top - height * 0.055f, width * 0.76f, top + height * 0.07f, width.toFloat(), top + height * 0.025f)
                lineTo(width.toFloat(), bottom)
                lineTo(0f, bottom)
                close()
            }
            canvas.drawPath(horizon, paint)
        }

        val spacing = width * if (style == ReplayExportOptions.MapStyle.MAP_2D) 0.14f else 0.075f
        val offsetX = (((lng * 100000.0) % 1.0) * spacing).toFloat()
        val offsetY = (((lat * 100000.0) % 1.0) * spacing).toFloat()
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = max(1.0f, width * 0.0018f)
        paint.color = Color.argb(if (style == ReplayExportOptions.MapStyle.MAP_2D) 45 else 58, 255, 255, 255)

        var y = top + height * 0.09f + offsetY
        while (y < bottom) {
            val p = Path()
            p.moveTo(-30f, y)
            if (style == ReplayExportOptions.MapStyle.MAP_2D) {
                p.lineTo(width + 30f, y)
            } else {
                p.cubicTo(width * 0.22f, y - spacing * 0.45f, width * 0.62f, y + spacing * 0.35f, width + 30f, y - spacing * 0.25f)
            }
            canvas.drawPath(p, paint)
            y += spacing
        }
        var x = -spacing + offsetX
        while (x < width + spacing) {
            if (style == ReplayExportOptions.MapStyle.MAP_2D) {
                canvas.drawLine(x, top, x, bottom, paint)
            } else {
                canvas.drawLine(x, top + height * 0.09f, x + width * 0.11f, bottom, paint)
            }
            x += spacing * 1.15f
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(28, 0, 0, 0)
        canvas.drawRect(0f, top, width.toFloat(), bottom, paint)
    }

    private fun drawRoute(
        canvas: Canvas,
        width: Int,
        height: Int,
        ride: RideRecord,
        s: TelemetrySampler.Sample,
        box: RectF,
        style: ReplayExportOptions.MapStyle,
        sourceMs: Long = 0L
    ) {
        val pts = ride.points
        if (pts.size < 2) return
        val currentIndex = s.index.coerceIn(0, pts.lastIndex)
        val nextIndex = s.nextIndex.coerceIn(0, pts.lastIndex)
        val a = pts[currentIndex]
        val b = pts[nextIndex]
        val currentLat = a.lat + (b.lat - a.lat) * s.fraction
        val currentLng = a.lng + (b.lng - a.lng) * s.fraction

        val latRad = Math.toRadians(currentLat)
        val metersPerDegLat = 111_320.0
        val metersPerDegLng = 111_320.0 * cos(latRad).coerceAtLeast(0.15)

        // Heading dihaluskan: vektor belakang-jauh ke depan-jauh supaya
        // kamera tidak bergetar mengikuti noise GPS per titik.
        val behind = pts[(currentIndex - 25).coerceAtLeast(0)]
        val look = pts[(currentIndex + 25).coerceAtMost(pts.lastIndex)]
        val lookDx = (look.lng - behind.lng) * metersPerDegLng
        val lookDy = (look.lat - behind.lat) * metersPerDegLat
        val heading = if (abs(lookDx) + abs(lookDy) > 0.5) atan2(lookDx, lookDy) else 0.0
        val rotation = if (style == ReplayExportOptions.MapStyle.MAP_2D) 0.0 else -heading
        val cosH = cos(rotation)
        val sinH = sin(rotation)

        val centerX = box.centerX()
        val centerY = when (style) {
            ReplayExportOptions.MapStyle.MAP_2D -> box.centerY()
            ReplayExportOptions.MapStyle.CINEMATIC -> box.top + box.height() * 0.64f
            ReplayExportOptions.MapStyle.FLYOVER_3D -> box.top + box.height() * 0.76f
        }
        // Zoom halus: interpolasi linear 2,15 (20 km/j) -> 3,3 (35 km/j).
        // Rumus sebelumnya mulai dari 2,7 tepat di atas 20 km/j padahal
        // di 20 km/j nilainya 2,15 — lompatan diskontinu yang justru
        // membuat zoom "pop" di ambang 20, kebalikan dari maksudnya.
        val speedZoom = when {
            s.speedKmh <= 20.0 -> 2.15f
            s.speedKmh >= 35.0 -> 3.3f
            else -> (2.15f + (3.3f - 2.15f) * ((s.speedKmh - 20.0) / 15.0)).toFloat()
        }
        val metersPerPx = if (style == ReplayExportOptions.MapStyle.MAP_2D) speedZoom * 1.4f else speedZoom

        fun project(lat: Double, lng: Double): Pair<Float, Float> {
            val dx = (lng - currentLng) * metersPerDegLng
            val dy = (lat - currentLat) * metersPerDegLat
            val rx = dx * cosH - dy * sinH
            val ry = dx * sinH + dy * cosH
            val perspective = if (style == ReplayExportOptions.MapStyle.FLYOVER_3D) 0.58f else 1f
            return (centerX + (rx / metersPerPx).toFloat()) to (centerY - (ry / metersPerPx * perspective).toFloat())
        }

        val firstVisible = (currentIndex - 180).coerceAtLeast(0)
        val lastVisible = (currentIndex + 280).coerceAtMost(pts.lastIndex)
        // Rute di depan tetap terlihat: outline putih + oranye transparan.
        val aheadPath = Path()
        var aheadStarted = false
        for (i in firstVisible until firstVisible) { // rute depan belum digambar (flyover Strava)
            val (x, y) = project(pts[i].lat, pts[i].lng)
            if (!aheadStarted) { aheadPath.moveTo(x, y); aheadStarted = true } else aheadPath.lineTo(x, y)
        }
        val path = Path()
        var started = false
        for (i in firstVisible..currentIndex) {
            val (x, y) = project(pts[i].lat, pts[i].lng)
            if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
        }
        if (nextIndex > currentIndex) {
            val (x, y) = project(currentLat, currentLng)
            if (!started) path.moveTo(x, y) else path.lineTo(x, y)
        }

        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = width * 0.016f
        paint.color = Color.argb(195, 255, 255, 255)
        canvas.drawPath(aheadPath, paint)
        paint.strokeWidth = width * 0.009f
        paint.color = Color.argb(145, 252, 76, 2)
        canvas.drawPath(aheadPath, paint)
        // Jejak dilewati menyala: glow + outline putih + inti oranye #FC4C02.
        paint.strokeWidth = width * 0.042f
        paint.color = Color.argb(80, 252, 76, 2)
        canvas.drawPath(path, paint)
        paint.strokeWidth = width * 0.028f
        paint.color = Color.WHITE
        canvas.drawPath(path, paint)
        paint.strokeWidth = width * 0.018f
        paint.color = Color.rgb(252, 76, 2)
        canvas.drawPath(path, paint)

        // Titik posisi berdenyut (fase waktu sumber, deterministik).
        val pulse = 0.5f + 0.5f * sin(sourceMs / 280.0).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((60 + 70 * pulse).toInt(), 252, 76, 2)
        canvas.drawCircle(centerX, centerY, width * (0.036f + 0.018f * pulse), paint)
        paint.color = Color.WHITE
        canvas.drawCircle(centerX, centerY, width * 0.026f, paint)
        paint.color = Color.rgb(252, 76, 2)
        canvas.drawCircle(centerX, centerY, width * 0.017f, paint)
    }

    private fun drawHeader(
        canvas: Canvas,
        width: Int,
        height: Int,
        ride: RideRecord,
        s: TelemetrySampler.Sample,
        logo: Bitmap,
        options: ReplayExportOptions,
        headerBottom: Float
    ) {
        // HUD kartu kaca gelap (desain §2), sama seperti ExportFrameRenderer.
        val card = RectF(width * 0.035f, height * 0.018f, width * 0.965f, headerBottom)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(196, 17, 17, 17)
        canvas.drawRoundRect(card, width * 0.038f, width * 0.038f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, width * 0.002f)
        paint.color = Color.argb(70, 255, 255, 255)
        canvas.drawRoundRect(card, width * 0.038f, width * 0.038f, paint)
        paint.style = Paint.Style.FILL

        val portrait = height > width
        if (options.showLogo) {
            val maxW = width * if (portrait) 0.36f else 0.24f
            val maxH = headerBottom * 0.28f
            val scale = min(maxW / logo.width, maxH / logo.height)
            val w = logo.width * scale
            val h = logo.height * scale
            val top = if (portrait) headerBottom * 0.10f else headerBottom * 0.08f
            // Alpha paint sisa gambar sebelumnya memodulasi bitmap;
            // paksa opak supaya logo tidak berubah transparansi antar-frame.
            paint.color = Color.WHITE
            canvas.drawBitmap(logo, null, RectF((width - w) / 2f, top, (width + w) / 2f, top + h), paint)
        }

        val hour = java.util.Calendar.getInstance().apply { timeInMillis = ride.startedAtMs }.get(java.util.Calendar.HOUR_OF_DAY)
        val dayPart = when (hour) {
            in 4..10 -> "Pagi"
            in 11..14 -> "Siang"
            in 15..18 -> "Sore"
            else -> "Malam"
        }
        val title = if (ride.activityType == RideRecord.ACTIVITY_RUNNING) "Lari $dayPart" else "Bersepeda $dayPart"
        paint.color = Color.WHITE
        paint.isFakeBoldText = true
        paint.textSize = width * if (portrait) 0.040f else 0.030f
        drawCentered(canvas, title, width / 2f, headerBottom * if (portrait) 0.47f else 0.48f)

        if (!options.showStats) return
        // Overlay atas gaya Strava: 3 statistik. Di awal tampil ringkasan
        // (rata-rata kecepatan / jarak total / elevasi gain), saat jalan
        // berubah hidup (kecepatan / jarak berjalan / elevasi saat itu).
        val y = headerBottom * 0.61f
        val valueSize = width * if (portrait) 0.062f else 0.044f
        val labelSize = width * if (portrait) 0.021f else 0.016f
        val unitSize = width * if (portrait) 0.020f else 0.015f
        val opening = s.elapsedMs < 1_200L
        if (options.showSpeed) drawStat(canvas, width * 0.20f, y,
            if (opening) "Rata-rata" else "Kecepatan",
            "%.0f".format(if (opening) ride.avgSpeedKmh else s.speedKmh), "km/j", valueSize, labelSize, unitSize)
        drawStat(canvas, width * 0.50f, y,
            if (opening) "Jarak total" else "Jarak",
            "%.1f".format((if (opening) ride.distanceM else s.distanceM) / 1000.0).replace('.', ','), "km", valueSize, labelSize, unitSize)
        if (options.showElevation) drawStat(canvas, width * 0.80f, y,
            if (opening) "Elevasi gain" else "Elevasi",
            "%.0f".format(if (opening) ride.elevationGainM else s.altitudeM), "m", valueSize, labelSize, unitSize)
    }

    private fun drawStat(canvas: Canvas, x: Float, y: Float, label: String, value: String, unit: String, valueSize: Float, labelSize: Float, unitSize: Float) {
        paint.color = Color.WHITE
        paint.isFakeBoldText = true
        paint.textSize = labelSize
        drawCentered(canvas, label, x, y)
        paint.color = Color.rgb(252, 76, 2)
        paint.textSize = valueSize
        drawCentered(canvas, value, x, y + valueSize * 0.78f)
        paint.color = Color.WHITE
        paint.textSize = unitSize
        drawCentered(canvas, unit, x, y + valueSize * 1.18f)
    }

    /** C16 — progress bar disamakan dengan ExportFrameRenderer: waktu yang
     * sudah berjalan (kiri) dan total durasi (kanan). Dulu di sini ada teks
     * "II" (ikon pause) + kecepatan "Nx" yang dibakar ke MP4 — tidak
     * konsisten dengan varian Cinematic yang SENGAJA tidak membakar kontrol
     * playback ("Playback controls are NOT burned into the MP4").
     * Kecepatan tetap tampil di header (bila showSpeed aktif). Geometri
     * kotak, warna, dan dot putih dipertahankan dari varian ini. */
    private fun drawProgressBar(canvas: Canvas, width: Int, height: Int, ride: RideRecord, s: TelemetrySampler.Sample) {
        val portrait = height > width
        val box = if (portrait) {
            RectF(width * 0.05f, height * 0.89f, width * 0.95f, height * 0.965f)
        } else {
            RectF(width * 0.12f, height * 0.86f, width * 0.88f, height * 0.96f)
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(225, 8, 8, 8)
        canvas.drawRoundRect(box, width * 0.03f, width * 0.03f, paint)

        val textSize = width * if (portrait) 0.024f else 0.017f
        paint.textSize = textSize
        paint.isFakeBoldText = false
        paint.color = Color.argb(220, 255, 255, 255)
        val leftText = formatDuration(s.elapsedMs)
        val rightText = formatDuration(ride.activeDurationMs)
        canvas.drawText(leftText, box.left + width * 0.025f, box.centerY() + textSize * 0.35f, paint)
        canvas.drawText(rightText, box.right - width * 0.025f - paint.measureText(rightText), box.centerY() + textSize * 0.35f, paint)

        val lineLeft = box.left + width * 0.18f
        val lineRight = box.right - width * 0.18f
        val lineY = box.centerY()
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = max(4f, width * 0.007f)
        paint.color = Color.argb(120, 255, 255, 255)
        canvas.drawLine(lineLeft, lineY, lineRight, lineY, paint)
        val progress = (s.elapsedMs.toFloat() / ride.activeDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        val px = lineLeft + (lineRight - lineLeft) * progress
        paint.color = Color.rgb(252, 76, 2)
        canvas.drawLine(lineLeft, lineY, px, lineY, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(px, lineY, width * if (portrait) 0.016f else 0.011f, paint)
    }

    // C16 — format durasi yang sama seperti ExportFrameRenderer (MM:SS bila
    // < 1 jam, HH:MM:SS bila lebih), supaya teks di frame kedua varian sama.
    private fun formatDuration(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        return if (h > 0) "%02d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun drawCentered(canvas: Canvas, text: String, x: Float, baseline: Float) {
        canvas.drawText(text, x - paint.measureText(text) / 2f, baseline, paint)
    }
}
