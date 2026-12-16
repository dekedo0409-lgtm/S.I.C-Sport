package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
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

private val ORANGE = Color.rgb(252, 76, 2) // #FC4C02 token desain v2

object ExportFrameRenderer {
    // C14 — Paint per thread, bukan satu instance bersama: Paint ini dimutasi
    // di tiap panggilan (color, style, shader, strokeWidth, isFakeBoldText,
    // textSize), jadi dua thread yang memakainya bergantian akan saling
    // menimpa state di tengah gambar. ThreadLocal memberi tiap thread
    // instancenya sendiri; pemakaian di dalam satu thread tidak berubah.
    // (Renderer ini saat ini hanya dipakai worker thread export, tapi
    // proteksi yang sama diterapkan di StableExportFrameRenderer yang
    // DIPAKAI dua thread — UI preview + worker export.)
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
        options: ReplayExportOptions = ReplayExportOptions(),
        realMap: RealMapTileRenderer? = null
    ) {
        val sample = TelemetrySampler.sample(ride, sourceMs)
        canvas.drawColor(Color.rgb(8, 10, 12))

        val portrait = height > width
        val headerBottom = if (portrait) height * 0.27f else height * 0.28f
        val mapBottom = if (portrait) height * 0.905f else height * 0.88f
        val mapBox = RectF(0f, 0f, width.toFloat(), mapBottom)

        val camera = realMap?.cameraFor(ride, sample, mapBox, options.mapStyle)

        // Real flyover perspective: map tiles and route are warped together into a
        // trapezoid, so 3D is visually different from the flat 2D mode.
        canvas.save()
        perspectiveMatrix(width, mapBottom, options.mapStyle)?.let { canvas.concat(it) }
        val paintedRealMap = if (realMap != null && camera != null) realMap.draw(canvas, camera) else false
        if (!paintedRealMap) drawFallbackMap(canvas, width, mapBottom)

        if (options.showRoute) {
            if (realMap != null && camera != null) {
                drawRouteOnRealMap(canvas, width, ride, sample, camera, realMap, sourceMs)
            } else {
                drawFallbackRoute(canvas, width, ride, sample, mapBox, options.mapStyle, sourceMs)
            }
        }
        canvas.restore()
        // Kabut horizon flyover: peta miring memudar ke langit gelap di atas.
        if (options.mapStyle != ReplayExportOptions.MapStyle.MAP_2D) {
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(
                0f, 0f, 0f, mapBottom * 0.30f,
                Color.argb(215, 8, 10, 12), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, width.toFloat(), mapBottom * 0.30f, paint)
            paint.shader = null
        }

        drawHeader(canvas, width, height, ride, sample, logo, options, headerBottom)
        drawProgressBar(canvas, width, height, ride, sample)
        drawAttribution(canvas, width, mapBottom)
    }

    private fun perspectiveMatrix(width: Int, mapBottom: Float, style: ReplayExportOptions.MapStyle): Matrix? {
        if (style == ReplayExportOptions.MapStyle.MAP_2D) return null
        val w = width.toFloat()
        val src = floatArrayOf(
            0f, 0f,
            w, 0f,
            w, mapBottom,
            0f, mapBottom
        )
        val dst = when (style) {
            ReplayExportOptions.MapStyle.CINEMATIC -> floatArrayOf(
                w * 0.07f, mapBottom * 0.025f,
                w * 0.93f, mapBottom * 0.025f,
                w * 1.05f, mapBottom,
                -w * 0.05f, mapBottom
            )
            ReplayExportOptions.MapStyle.FLYOVER_3D -> floatArrayOf(
                w * 0.23f, mapBottom * 0.16f,
                w * 0.77f, mapBottom * 0.16f,
                w * 1.18f, mapBottom,
                -w * 0.18f, mapBottom
            )
            else -> return null
        }
        return Matrix().apply { setPolyToPoly(src, 0, dst, 0, 4) }
    }

    private fun drawFallbackMap(canvas: Canvas, width: Int, mapBottom: Float) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, mapBottom,
            intArrayOf(Color.rgb(24, 30, 31), Color.rgb(12, 16, 17)),
            null, Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.FILL
        canvas.drawRect(0f, 0f, width.toFloat(), mapBottom, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, width * 0.0015f)
        paint.color = Color.argb(32, 255, 255, 255)
        val step = width * 0.12f
        var x = 0f
        while (x < width) { canvas.drawLine(x, 0f, x, mapBottom, paint); x += step }
        var y = 0f
        while (y < mapBottom) { canvas.drawLine(0f, y, width.toFloat(), y, paint); y += step }
    }

    private fun drawRouteOnRealMap(
        canvas: Canvas,
        width: Int,
        ride: RideRecord,
        s: TelemetrySampler.Sample,
        camera: RealMapTileRenderer.Camera,
        map: RealMapTileRenderer,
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
        val currentXY = map.project(currentLat, currentLng, camera)

        // Rute di depan tetap terlihat: outline putih + oranye transparan.
        // Jejak yang sudah dilewati menyala penuh (glow + putih + oranye).
        val firstVisible = (currentIndex - 500).coerceAtLeast(0)
        val lastVisible = (currentIndex + 650).coerceAtMost(pts.lastIndex)

        val coursePath = Path()
        var courseStarted = false
        for (i in firstVisible until firstVisible) { // rute depan belum digambar (flyover Strava)
            val (x, y) = map.project(pts[i].lat, pts[i].lng, camera)
            if (!courseStarted) { coursePath.moveTo(x, y); courseStarted = true } else coursePath.lineTo(x, y)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = max(6f, width * 0.013f)
        paint.color = Color.argb(200, 255, 255, 255)
        canvas.drawPath(coursePath, paint)
        paint.strokeWidth = max(3.5f, width * 0.0075f)
        paint.color = Color.argb(150, 252, 76, 2)
        canvas.drawPath(coursePath, paint)

        val completedPath = Path()
        var started = false
        for (i in firstVisible..currentIndex) {
            val (x, y) = map.project(pts[i].lat, pts[i].lng, camera)
            if (!started) { completedPath.moveTo(x, y); started = true } else completedPath.lineTo(x, y)
        }
        if (started && nextIndex > currentIndex) completedPath.lineTo(currentXY.first, currentXY.second)

        // Jejak dilewati: glow oranye + outline putih + inti oranye menyala.
        paint.strokeWidth = max(16f, width * 0.034f)
        paint.color = Color.argb(85, 252, 76, 2)
        canvas.drawPath(completedPath, paint)
        paint.strokeWidth = max(10f, width * 0.021f)
        paint.color = Color.WHITE
        canvas.drawPath(completedPath, paint)
        paint.strokeWidth = max(6.5f, width * 0.0135f)
        paint.color = ORANGE
        canvas.drawPath(completedPath, paint)

        // Titik posisi berdenyut (fase dari waktu sumber, deterministik).
        val pulse = 0.5f + 0.5f * sin(sourceMs / 280.0).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((60 + 70 * pulse).toInt(), 252, 76, 2)
        canvas.drawCircle(currentXY.first, currentXY.second, width * (0.034f + 0.018f * pulse), paint)
        paint.color = Color.WHITE
        canvas.drawCircle(currentXY.first, currentXY.second, width * 0.024f, paint)
        paint.color = ORANGE
        canvas.drawCircle(currentXY.first, currentXY.second, width * 0.016f, paint)

        val (sx, sy) = map.project(pts.first().lat, pts.first().lng, camera)
        if (camera.box.contains(sx, sy)) {
            paint.color = Color.WHITE
            canvas.drawCircle(sx, sy, width * 0.017f, paint)
            paint.color = Color.rgb(65, 205, 108)
            canvas.drawCircle(sx, sy, width * 0.011f, paint)
        }
    }

    private fun drawFallbackRoute(
        canvas: Canvas,
        width: Int,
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
        // Heading dihaluskan: vektor dari titik jauh di belakang ke titik
        // jauh di depan, bukan segmen pendek yang bergetar tiap frame GPS.
        val behind = pts[(currentIndex - 25).coerceAtLeast(0)]
        val look = pts[(currentIndex + 25).coerceAtMost(pts.lastIndex)]
        val lookDx = (look.lng - behind.lng) * metersPerDegLng
        val lookDy = (look.lat - behind.lat) * metersPerDegLat
        val heading = if (abs(lookDx) + abs(lookDy) > 0.5) atan2(lookDx, lookDy) else 0.0
        val rotation = if (style == ReplayExportOptions.MapStyle.MAP_2D) 0.0 else -heading
        val cosH = cos(rotation)
        val sinH = sin(rotation)
        val centerX = box.centerX()
        val centerY = box.top + box.height() * 0.62f
        val metersPerPx = 2.25f

        fun project(lat: Double, lng: Double): Pair<Float, Float> {
            val dx = (lng - currentLng) * metersPerDegLng
            val dy = (lat - currentLat) * metersPerDegLat
            val rx = dx * cosH - dy * sinH
            val ry = dx * sinH + dy * cosH
            return (centerX + (rx / metersPerPx).toFloat()) to (centerY - (ry / metersPerPx).toFloat())
        }

        val firstVisible = (currentIndex - 250).coerceAtLeast(0)
        val lastVisible = (currentIndex + 350).coerceAtMost(pts.lastIndex)
        // Rute di depan: outline putih + oranye transparan.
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
        val cur = project(currentLat, currentLng)
        if (started) path.lineTo(cur.first, cur.second)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = max(7f, width * 0.014f)
        paint.color = Color.argb(195, 255, 255, 255)
        canvas.drawPath(aheadPath, paint)
        paint.strokeWidth = max(4f, width * 0.008f)
        paint.color = Color.argb(145, 252, 76, 2)
        canvas.drawPath(aheadPath, paint)
        // Bayangan rute (relief semu flyover) lalu glow + putih + oranye.
        canvas.save()
        canvas.translate(0f, width * 0.012f)
        paint.strokeWidth = max(11f, width * 0.022f)
        paint.color = Color.argb(90, 0, 0, 0)
        canvas.drawPath(path, paint)
        canvas.restore()
        paint.strokeWidth = max(15f, width * 0.030f)
        paint.color = Color.argb(85, 252, 76, 2)
        canvas.drawPath(path, paint)
        paint.strokeWidth = max(10f, width * 0.020f)
        paint.color = Color.WHITE
        canvas.drawPath(path, paint)
        paint.strokeWidth = max(6.5f, width * 0.013f)
        paint.color = ORANGE
        canvas.drawPath(path, paint)
        val pulse = 0.5f + 0.5f * sin(sourceMs / 280.0).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((60 + 70 * pulse).toInt(), 252, 76, 2)
        canvas.drawCircle(cur.first, cur.second, width * (0.034f + 0.018f * pulse), paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cur.first, cur.second, width * 0.024f, paint)
        paint.color = ORANGE
        canvas.drawCircle(cur.first, cur.second, width * 0.016f, paint)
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
        val portrait = height > width
        // HUD kartu kaca gelap (desain §2): panel membulat semi-transparan
        // di atas peta, bukan pita gradien penuh.
        val card = RectF(
            width * 0.035f, height * 0.018f,
            width * 0.965f, headerBottom
        )
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(196, 17, 17, 17)
        canvas.drawRoundRect(card, width * 0.038f, width * 0.038f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, width * 0.002f)
        paint.color = Color.argb(70, 255, 255, 255)
        canvas.drawRoundRect(card, width * 0.038f, width * 0.038f, paint)
        paint.style = Paint.Style.FILL

        if (options.showLogo) {
            val maxW = width * if (portrait) 0.33f else 0.22f
            val maxH = headerBottom * 0.25f
            val scale = min(maxW / logo.width, maxH / logo.height)
            val w = logo.width * scale
            val h = logo.height * scale
            val top = headerBottom * 0.07f
            // Alpha paint sisa frame sebelumnya (atribusi argb(190,...))
            // memodulasi bitmap; paksa opak agar logo konsisten.
            paint.color = Color.WHITE
            canvas.drawBitmap(logo, null, RectF((width - w) / 2f, top, (width + w) / 2f, top + h), paint)
        }

        val hour = java.util.Calendar.getInstance().apply { timeInMillis = ride.startedAtMs }
            .get(java.util.Calendar.HOUR_OF_DAY)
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
        drawCentered(canvas, title, width / 2f, headerBottom * 0.43f)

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

    private fun drawStat(
        canvas: Canvas,
        x: Float,
        y: Float,
        label: String,
        value: String,
        unit: String,
        valueSize: Float,
        labelSize: Float,
        unitSize: Float
    ) {
        paint.color = Color.WHITE
        paint.isFakeBoldText = true
        paint.textSize = labelSize
        drawCentered(canvas, label, x, y)
        paint.color = ORANGE
        paint.textSize = valueSize
        drawCentered(canvas, value, x, y + valueSize * 0.78f)
        paint.color = Color.WHITE
        paint.textSize = unitSize
        drawCentered(canvas, unit, x, y + valueSize * 1.17f)
    }

    /** Clean Strava-like progress strip. Playback controls are NOT burned into the MP4. */
    private fun drawProgressBar(canvas: Canvas, width: Int, height: Int, ride: RideRecord, s: TelemetrySampler.Sample) {
        val portrait = height > width
        val box = if (portrait) {
            RectF(width * 0.055f, height * 0.915f, width * 0.945f, height * 0.972f)
        } else {
            RectF(width * 0.12f, height * 0.895f, width * 0.88f, height * 0.965f)
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(210, 8, 9, 10)
        canvas.drawRoundRect(box, width * 0.022f, width * 0.022f, paint)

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
        paint.strokeWidth = max(3f, width * 0.005f)
        paint.color = Color.argb(90, 255, 255, 255)
        canvas.drawLine(lineLeft, lineY, lineRight, lineY, paint)
        val p = (s.elapsedMs.toFloat() / ride.activeDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        val px = lineLeft + (lineRight - lineLeft) * p
        paint.color = ORANGE
        canvas.drawLine(lineLeft, lineY, px, lineY, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(px, lineY, width * if (portrait) 0.010f else 0.007f, paint)
    }

    private fun drawAttribution(canvas: Canvas, width: Int, mapBottom: Float) {
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(190, 255, 255, 255)
        paint.textSize = max(11f, width * 0.014f)
        paint.isFakeBoldText = false
        val text = "© OpenStreetMap contributors"
        canvas.drawText(text, width - paint.measureText(text) - width * 0.018f, mapBottom - width * 0.018f, paint)
    }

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
