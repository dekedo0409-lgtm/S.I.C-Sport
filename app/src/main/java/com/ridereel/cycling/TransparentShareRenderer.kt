package com.ridereel.cycling

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.min
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * S.I.C share-card PNG renderer — v3.4.0 gaya stiker Strava (desain §3).
 *
 * Mode:
 * - [Mode.TRANSPARENT]: PNG transparan 1080x1920, rute oranye besar
 *   ber-outline putih di tengah, 3 statistik besar di bawahnya
 *   (jarak / waktu / pace untuk lari atau kecepatan rata-rata sepeda),
 *   wordmark S.I.C SPORT kecil di bawah. Ditempel di Story/foto.
 * - [Mode.PHOTO]: stiker yang sama di atas foto pilihan user (full-bleed).
 * - [Mode.MAP]: kartu peta gelap (#111111 + grid) + rute + statistik.
 *   (Tile peta asli tidak dirender di sini: renderer ini tanpa Context;
 *   kartu grid adalah fallback offline yang deterministik.)
 *
 * API lama [renderNoMap]/[renderWithRoute] dipertahankan untuk pemanggil
 * yang ada; keduanya kini memakai tampilan baru.
 */
object TransparentShareRenderer {

    enum class Mode { TRANSPARENT, PHOTO, MAP }

    /** Varian stiker overlay (referensi activity stickers terbaru, versi S.I.C sendiri). */
    enum class StickerLayout(val label: String) {
        ROUTE_STATS("Rute + Statistik"),
        KM_SPLITS("KM Splits"),
        PILLS("Pill Statistik"),
        DAY_CARD("Kartu Hari"),
        ROUTE_TILTED("Rute Miring")
    }

    private val ORANGE = Color.rgb(252, 76, 2) // #FC4C02 token desain v2

    fun render(
        mode: Mode,
        width: Int,
        height: Int,
        ride: RideRecord,
        logo: Bitmap,
        photo: Bitmap? = null,
        layout: StickerLayout = StickerLayout.ROUTE_STATS
    ): Bitmap {
        require(width > 0 && height > 0) { "Ukuran PNG tidak valid: ${width}x$height" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        val paint = basePaint()
        val usablePhoto = photo?.takeIf { !it.isRecycled }

        when (mode) {
            Mode.PHOTO -> if (usablePhoto != null) {
                drawPhotoCover(canvas, paint, usablePhoto, width, height)
                drawReadabilityGradients(canvas, paint, width, height)
            }
            Mode.MAP -> drawMapCard(canvas, paint, width, height)
            Mode.TRANSPARENT -> Unit // tetap transparan penuh
        }

        when (layout) {
            StickerLayout.ROUTE_STATS -> {
                drawRouteOrange(canvas, paint, ride,
                    RectF(width * 0.09f, height * 0.10f, width * 0.91f, height * 0.56f))
                drawBigStats(canvas, paint, ride, width, height * 0.66f)
                drawSensorSummary(canvas, paint, ride, width, height * 0.80f)
                drawWordmark(canvas, paint, logo, width, height * 0.885f)
            }
            StickerLayout.KM_SPLITS -> drawKmSplits(canvas, paint, ride, logo, width, height)
            StickerLayout.PILLS -> drawPills(canvas, paint, ride, logo, width, height)
            StickerLayout.DAY_CARD -> drawDayCard(canvas, paint, ride, logo, width, height)
            StickerLayout.ROUTE_TILTED -> drawRouteTilted(canvas, paint, ride, logo, width, height)
        }
        return bitmap
    }

    /** Stiker rute (transparan, atau di atas foto bila [photo] diberikan). */
    fun renderWithRoute(
        width: Int,
        height: Int,
        ride: RideRecord,
        logo: Bitmap,
        photo: Bitmap? = null,
        layout: StickerLayout = StickerLayout.ROUTE_STATS
    ): Bitmap = render(
        if (photo != null && !photo.isRecycled) Mode.PHOTO else Mode.TRANSPARENT,
        width, height, ride, logo, photo, layout
    )

    /** Kartu statistik 6 metrik tanpa rute besar (mode lama, tampilan baru). */
    fun renderNoMap(
        width: Int,
        height: Int,
        ride: RideRecord,
        logo: Bitmap,
        photo: Bitmap? = null
    ): Bitmap {
        require(width > 0 && height > 0) { "Ukuran PNG tidak valid: ${width}x$height" }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        val paint = basePaint()
        val usablePhoto = photo?.takeIf { !it.isRecycled }
        if (usablePhoto != null) {
            drawPhotoCover(canvas, paint, usablePhoto, width, height)
            drawReadabilityGradients(canvas, paint, width, height)
        }

        drawBigStats(canvas, paint, ride, width, height * 0.34f)
        val row2Y = height * 0.52f
        val third = width / 3f
        drawMetricCentered(canvas, paint, third * 0.5f, row2Y, "ELEVASI", "%.0f m".format(ride.elevationGainM), width, big = false)
        drawMetricCentered(canvas, paint, third * 1.5f, row2Y, "KEC. MAKS", "%.1f km/j".format(ride.maxSpeedKmh), width, big = false)
        drawMetricCentered(canvas, paint, third * 2.5f, row2Y, "ELEVASI MAKS", "%.0f m".format(maxElevation(ride)), width, big = false)
        drawSensorSummary(canvas, paint, ride, width, height * 0.66f)
        drawWordmark(canvas, paint, logo, width, height * 0.885f)
        return bitmap
    }

    /** 3 statistik besar ala Strava: jarak, waktu, pace (lari) / kecepatan (sepeda). */
    private fun drawBigStats(canvas: Canvas, paint: Paint, ride: RideRecord, width: Int, labelY: Float) {
        val third = width / 3f
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        drawMetricCentered(canvas, paint, third * 0.5f, labelY, "JARAK", "%.2f km".format(ride.distanceM / 1000.0), width, big = true)
        drawMetricCentered(canvas, paint, third * 1.5f, labelY, "WAKTU", shortDuration(ride.activeDurationMs), width, big = true)
        if (running) {
            drawMetricCentered(canvas, paint, third * 2.5f, labelY, "PACE", paceText(ride), width, big = true)
        } else {
            drawMetricCentered(canvas, paint, third * 2.5f, labelY, "KECEPATAN", "%.1f km/j".format(ride.avgSpeedKmh), width, big = true)
        }
    }

    private fun paceText(ride: RideRecord): String {
        val km = ride.distanceM / 1000.0
        if (km <= 0.01 || ride.activeDurationMs <= 0L) return "--'--\"/km"
        val secPerKm = (ride.activeDurationMs / 1000.0 / km).toLong()
        return "%d'%02d\"/km".format(secPerKm / 60, secPerKm % 60)
    }

    private fun basePaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans", Typeface.NORMAL)
    }

    private fun drawPhotoCover(canvas: Canvas, paint: Paint, photo: Bitmap, width: Int, height: Int) {
        val srcRatio = photo.width.toFloat() / photo.height.coerceAtLeast(1)
        val dstRatio = width.toFloat() / height.coerceAtLeast(1)
        val src = if (srcRatio > dstRatio) {
            val cropW = (photo.height * dstRatio).toInt().coerceIn(1, photo.width)
            val left = ((photo.width - cropW) / 2).coerceAtLeast(0)
            Rect(left, 0, (left + cropW).coerceAtMost(photo.width), photo.height)
        } else {
            val cropH = (photo.width / dstRatio).toInt().coerceIn(1, photo.height)
            val top = ((photo.height - cropH) / 2).coerceAtLeast(0)
            Rect(0, top, photo.width, (top + cropH).coerceAtMost(photo.height))
        }
        paint.alpha = 255
        paint.shader = null
        canvas.drawBitmap(photo, src, RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
    }

    private fun drawReadabilityGradients(canvas: Canvas, paint: Paint, width: Int, height: Int) {
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, height * 0.52f, 0f, height.toFloat(),
            Color.TRANSPARENT, Color.argb(165, 0, 0, 0), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, height * 0.52f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null
    }

    /** Kartu "peta" offline: latar #111111 membulat + grid halus. */
    private fun drawMapCard(canvas: Canvas, paint: Paint, width: Int, height: Int) {
        val card = RectF(width * 0.035f, height * 0.03f, width * 0.965f, height * 0.97f)
        val radius = width * 0.045f
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, card.top, 0f, card.bottom,
            Color.rgb(27, 27, 30), Color.rgb(17, 17, 17), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = null
        val save = canvas.save()
        val clip = Path().apply { addRoundRect(card, radius, radius, Path.Direction.CW) }
        canvas.clipPath(clip)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, width * 0.0016f)
        paint.color = Color.argb(36, 255, 255, 255)
        val step = width * 0.11f
        var x = card.left
        while (x < card.right) { canvas.drawLine(x, card.top, x, card.bottom, paint); x += step }
        var y = card.top
        while (y < card.bottom) { canvas.drawLine(card.left, y, card.right, y, paint); y += step }
        canvas.restoreToCount(save)
        paint.style = Paint.Style.FILL
    }

    private fun drawWordmark(canvas: Canvas, paint: Paint, logo: Bitmap, width: Int, baselineY: Float) {
        // Logo bitmap kecil di atas wordmark teks; logo bisa sudah di-recycle
        // pemanggil (activity ditutup saat worker jalan) — lewati saja.
        if (!logo.isRecycled && logo.width > 0 && logo.height > 0) {
            val maxW = width * 0.26f
            val maxH = width * 0.075f
            val scale = min(maxW / logo.width.toFloat(), maxH / logo.height.toFloat())
            val w = logo.width * scale
            val h = logo.height * scale
            val top = baselineY - width * 0.085f - h
            paint.alpha = 255
            paint.shader = null
            canvas.drawBitmap(logo, null, RectF((width - w) / 2f, top, (width + w) / 2f, top + h), paint)
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.color = Color.WHITE
        paint.isFakeBoldText = true
        paint.letterSpacing = 0.22f
        paint.textSize = width * 0.030f
        paint.setShadowLayer(width * 0.004f, 0f, width * 0.002f, Color.argb(170, 0, 0, 0))
        canvas.drawText("S.I.C SPORT", width / 2f, baselineY, paint)
        paint.clearShadowLayer()
        paint.letterSpacing = 0f
        paint.isFakeBoldText = false
    }

    private fun drawMetricCentered(
        canvas: Canvas, paint: Paint, x: Float, labelY: Float,
        label: String, value: String, width: Int, big: Boolean
    ) {
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.setShadowLayer(width * 0.005f, 0f, width * 0.0025f, Color.argb(185, 0, 0, 0))
        // Label kecil ber-spasi di atas nilai besar (desain §3).
        paint.color = Color.argb(232, 255, 255, 255)
        paint.isFakeBoldText = true
        paint.letterSpacing = 0.18f
        paint.textSize = width * if (big) 0.024f else 0.020f
        canvas.drawText(label, x, labelY, paint)
        paint.letterSpacing = 0f
        paint.color = Color.WHITE
        val preferred = if (big) 0.072f else 0.046f
        paint.textSize = valueTextSize(value, width, preferred)
        canvas.drawText(value, x, labelY + width * if (big) 0.088f else 0.060f, paint)
        paint.clearShadowLayer()
        paint.isFakeBoldText = false
    }

    private fun valueTextSize(value: String, width: Int, preferred: Float): Float = when {
        value.length >= 12 -> width * (preferred * 0.68f)
        value.length >= 9 -> width * (preferred * 0.82f)
        else -> width * preferred
    }

    private fun drawRouteOrange(canvas: Canvas, paint: Paint, ride: RideRecord, box: RectF) {
        // Titik NaN/di luar rentang membuat Path kosong diam-diam (rute
        // hilang dari PNG tanpa error); saring seperti ShareCardEditorView.
        val pts = ride.points.filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
        if (pts.size < 2) return
        val minLat = pts.minOf { it.lat }; val maxLat = pts.maxOf { it.lat }
        val minLng = pts.minOf { it.lng }; val maxLng = pts.maxOf { it.lng }
        // Koreksi aspek lintang supaya rute tidak gepeng di ekuator/atas.
        val cosLat = kotlin.math.cos(Math.toRadians((minLat + maxLat) / 2.0)).coerceAtLeast(0.2)
        val lngRange = ((maxLng - minLng) * cosLat).coerceAtLeast(0.000001)
        val latRange = (maxLat - minLat).coerceAtLeast(0.000001)
        val scale = min(box.width() / lngRange.toFloat(), box.height() / latRange.toFloat())
        val routeW = lngRange.toFloat() * scale; val routeH = latRange.toFloat() * scale
        val ox = box.left + (box.width() - routeW) / 2f; val oy = box.top + (box.height() - routeH) / 2f
        fun px(lng: Double) = ox + (((lng - minLng) * cosLat).toFloat() * scale)
        fun py(lat: Double) = oy + routeH - ((lat - minLat).toFloat() * scale)
        val path = Path().apply {
            moveTo(px(pts.first().lng), py(pts.first().lat))
            for (i in 1 until pts.size) lineTo(px(pts[i].lng), py(pts[i].lat))
        }
        paint.style = Paint.Style.STROKE; paint.strokeJoin = Paint.Join.ROUND; paint.strokeCap = Paint.Cap.ROUND
        paint.shader = null
        // Stiker Strava: bayangan lembut + outline putih tebal + inti oranye besar.
        paint.color = Color.argb(110, 0, 0, 0); paint.strokeWidth = box.width() * 0.038f; canvas.drawPath(path, paint)
        paint.color = Color.WHITE; paint.strokeWidth = box.width() * 0.030f; canvas.drawPath(path, paint)
        paint.color = ORANGE; paint.strokeWidth = box.width() * 0.020f; canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        val dot = box.width() * 0.020f
        // Titik start hijau, finish oranye — keduanya ber-ring putih.
        paint.color = Color.WHITE
        canvas.drawCircle(px(pts.first().lng), py(pts.first().lat), dot * 1.25f, paint)
        paint.color = Color.rgb(65, 205, 108)
        canvas.drawCircle(px(pts.first().lng), py(pts.first().lat), dot * 0.85f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(px(pts.last().lng), py(pts.last().lat), dot * 1.25f, paint)
        paint.color = ORANGE
        canvas.drawCircle(px(pts.last().lng), py(pts.last().lat), dot * 0.85f, paint)
    }

    private fun drawSensorSummary(canvas: Canvas, paint: Paint, ride: RideRecord, width: Int, y: Float) {
        if (ride.avgHeartRateBpm <= 0 && ride.avgCadenceRpm <= 0 && ride.totalSteps <= 0L && ride.totalCaloriesKcal <= 0.0) return
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        val text = buildString {
            if (ride.avgHeartRateBpm > 0) append("♥ ${ride.avgHeartRateBpm} BPM")
            if (ride.avgCadenceRpm > 0) { if (isNotEmpty()) append("  •  "); append(if (running) "${ride.avgCadenceRpm} SPM" else "${ride.avgCadenceRpm} RPM") }
            if (running && ride.totalSteps > 0L) { if (isNotEmpty()) append("  •  "); append("${ride.totalSteps} STEP") }
            if (ride.totalCaloriesKcal > 0.0) { if (isNotEmpty()) append("  •  "); append("%.0f KCAL".format(ride.totalCaloriesKcal)) }
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER; paint.color = Color.WHITE; paint.isFakeBoldText = true; paint.textSize = width * 0.023f
        paint.setShadowLayer(width * 0.004f, 0f, width * 0.002f, Color.argb(170, 0, 0, 0))
        canvas.drawText(text, width / 2f, y, paint)
        paint.clearShadowLayer(); paint.isFakeBoldText = false
    }

    // ---------- Varian stiker overlay baru ----------

    private fun shadow(paint: Paint, width: Int) =
        paint.setShadowLayer(width * 0.005f, 0f, width * 0.0025f, Color.argb(185, 0, 0, 0))

    private fun textLeft(canvas: Canvas, paint: Paint, x: Float, y: Float, text: String, size: Float, bold: Boolean = true, color: Int = Color.WHITE, spacing: Float = 0f) {
        paint.style = Paint.Style.FILL; paint.textAlign = Paint.Align.LEFT
        paint.color = color; paint.isFakeBoldText = bold; paint.textSize = size; paint.letterSpacing = spacing
        canvas.drawText(text, x, y, paint); paint.letterSpacing = 0f; paint.isFakeBoldText = false
    }

    /** Split per km dari titik telemetri: (label km, durasi ms segmen). */
    private fun kmSplits(ride: RideRecord): List<Pair<String, Long>> {
        val pts = ride.points.filter { it.cumulativeDistanceM.isFinite() }
        if (pts.size < 2 || ride.distanceM < 500.0) return emptyList()
        val out = mutableListOf<Pair<String, Long>>()
        var nextKm = 1000.0; var lastMs = pts.first().activeElapsedMs; var km = 1
        for (pt in pts) {
            while (pt.cumulativeDistanceM >= nextKm) {
                out += km.toString() to (pt.activeElapsedMs - lastMs).coerceAtLeast(1L)
                lastMs = pt.activeElapsedMs; nextKm += 1000.0; km++
            }
        }
        val remainM = ride.distanceM - (nextKm - 1000.0)
        if (remainM > 50.0 && out.isNotEmpty()) {
            val remainMs = (ride.activeDurationMs - lastMs).coerceAtLeast(1L)
            out += "%.1f".format(remainM / 1000.0) to (remainMs * 1000.0 / remainM).toLong()
        }
        return out.take(24)
    }

    private fun splitTimeText(ride: RideRecord, msPerKm: Long): String =
        if (ride.activityType == RideRecord.ACTIVITY_RUNNING) {
            val s = msPerKm / 1000; "%d'%02d\"".format(s / 60, s % 60)
        } else {
            val kmh = if (msPerKm > 0) 3600000.0 / msPerKm else 0.0
            "%.1f".format(kmh)
        }

    /** KM Splits: bar oranye per km, label kiri, nilai kanan. */
    private fun drawKmSplits(canvas: Canvas, paint: Paint, ride: RideRecord, logo: Bitmap, width: Int, height: Int) {
        val splits = kmSplits(ride)
        shadow(paint, width)
        textLeft(canvas, paint, width * 0.14f, height * 0.16f, "KM Splits", width * 0.052f)
        paint.clearShadowLayer()
        if (splits.isEmpty()) {
            drawRouteOrange(canvas, paint, ride, RectF(width * 0.14f, height * 0.22f, width * 0.86f, height * 0.55f))
            drawBigStats(canvas, paint, ride, width, height * 0.66f)
            drawWordmark(canvas, paint, logo, width, height * 0.885f); return
        }
        val fastest = splits.minOf { it.second }.toDouble()
        val slowest = splits.maxOf { it.second }.toDouble()
        val top = height * 0.20f; val areaH = height * 0.56f
        val rowH = areaH / splits.size
        val barH = min(rowH * 0.62f, width * 0.030f)
        val barLeft = width * 0.20f; val barMaxW = width * 0.52f
        splits.forEachIndexed { i, (label, ms) ->
            val cy = top + rowH * i + rowH / 2f
            // Bar tercepat terpanjang (pace kecil = cepat), sisanya proporsional.
            val frac = if (slowest > fastest) 1.0 - 0.55 * (ms - fastest) / (slowest - fastest) else 1.0
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(90, 255, 255, 255)
            canvas.drawRoundRect(RectF(barLeft, cy - barH / 2f, barLeft + barMaxW, cy + barH / 2f), barH / 2f, barH / 2f, paint)
            paint.color = ORANGE
            canvas.drawRoundRect(RectF(barLeft, cy - barH / 2f, barLeft + barMaxW * frac.toFloat(), cy + barH / 2f), barH / 2f, barH / 2f, paint)
            shadow(paint, width)
            paint.textAlign = Paint.Align.RIGHT
            paint.color = Color.WHITE; paint.isFakeBoldText = true; paint.textSize = width * 0.026f
            canvas.drawText(label, width * 0.17f, cy + width * 0.009f, paint)
            paint.textAlign = Paint.Align.LEFT; paint.isFakeBoldText = false
            canvas.drawText(splitTimeText(ride, ms), barLeft + barMaxW + width * 0.03f, cy + width * 0.009f, paint)
            paint.clearShadowLayer()
        }
        drawWordmark(canvas, paint, logo, width, height * 0.885f)
    }

    /** Pill statistik melayang ber-outline putih, sedikit miring. */
    private fun drawPills(canvas: Canvas, paint: Paint, ride: RideRecord, logo: Bitmap, width: Int, height: Int) {
        drawRouteOrange(canvas, paint, ride, RectF(width * 0.16f, height * 0.08f, width * 0.84f, height * 0.40f))
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        val date = SimpleDateFormat("d MMM yyyy", Locale("id", "ID")).format(Date(ride.startedAtMs)).uppercase()
        val pills = mutableListOf(
            date,
            "JARAK %.2f KM".format(ride.distanceM / 1000.0),
            if (running) "PACE ${paceText(ride)}" else "KEC. %.1f KM/J".format(ride.avgSpeedKmh),
            "WAKTU ${shortDuration(ride.activeDurationMs).uppercase()}",
            "ELEVASI %.0f M".format(ride.elevationGainM)
        )
        if (ride.totalCaloriesKcal > 0) pills += "KALORI %.0f KCAL".format(ride.totalCaloriesKcal)
        if (ride.avgCadenceRpm > 0) pills += if (running) "CADENCE ${ride.avgCadenceRpm} SPM" else "CADENCE ${ride.avgCadenceRpm} RPM"
        val save = canvas.save()
        canvas.rotate(-4f, width / 2f, height * 0.62f)
        paint.textSize = width * 0.030f; paint.isFakeBoldText = true
        var y = height * 0.50f
        pills.chunked(2).forEach { row ->
            val widths = row.map { paint.measureText(it) + width * 0.09f }
            var x = (width - widths.sum() - width * 0.025f * (row.size - 1)) / 2f
            row.forEachIndexed { i, label ->
                val r = RectF(x, y, x + widths[i], y + width * 0.068f)
                paint.style = Paint.Style.FILL; paint.color = Color.argb(120, 0, 0, 0)
                canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, paint)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = width * 0.0035f; paint.color = Color.WHITE
                canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, paint)
                paint.style = Paint.Style.FILL; paint.textAlign = Paint.Align.CENTER
                canvas.drawText(label, r.centerX(), r.centerY() + width * 0.011f, paint)
                x += widths[i] + width * 0.025f
            }
            y += width * 0.088f
        }
        paint.isFakeBoldText = false
        canvas.restoreToCount(save)
        drawWordmark(canvas, paint, logo, width, height * 0.885f)
    }

    /** Kartu tiket hari/tanggal + ikon olahraga, tepi bawah zigzag. */
    private fun drawDayCard(canvas: Canvas, paint: Paint, ride: RideRecord, logo: Bitmap, width: Int, height: Int) {
        val cardW = width * 0.56f; val cardH = height * 0.42f
        val left = (width - cardW) / 2f; val top = height * 0.24f
        val save = canvas.save()
        canvas.rotate(-3f, width / 2f, top + cardH / 2f)
        val zig = width * 0.028f
        val path = Path().apply {
            moveTo(left, top); lineTo(left + cardW, top); lineTo(left + cardW, top + cardH)
            var x = left + cardW
            while (x > left) { x -= zig; lineTo(max(x, left), top + cardH - zig * 0.7f); x -= zig; lineTo(max(x, left), top + cardH) }
            close()
        }
        paint.style = Paint.Style.FILL; paint.color = Color.argb(215, 10, 10, 10)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width * 0.004f; paint.color = Color.WHITE
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL; paint.textAlign = Paint.Align.CENTER
        paint.color = Color.WHITE; paint.isFakeBoldText = true; paint.letterSpacing = 0.14f
        paint.textSize = width * 0.042f
        canvas.drawText("S.I.C SPORT", width / 2f, top + cardH * 0.16f, paint)
        paint.letterSpacing = 0f
        drawSportIcon(canvas, paint, ride.activityType == RideRecord.ACTIVITY_RUNNING, width / 2f, top + cardH * 0.44f, width * 0.13f)
        val day = SimpleDateFormat("EEEE", Locale("id", "ID")).format(Date(ride.startedAtMs))
        val date = SimpleDateFormat("d MMMM", Locale("id", "ID")).format(Date(ride.startedAtMs))
        paint.textSize = width * 0.052f
        canvas.drawText(day.replaceFirstChar { it.uppercase() }, width / 2f, top + cardH * 0.78f, paint)
        paint.isFakeBoldText = false; paint.textSize = width * 0.030f
        paint.color = Color.argb(220, 255, 255, 255)
        canvas.drawText(date, width / 2f, top + cardH * 0.87f, paint)
        canvas.restoreToCount(save)
        drawBigStats(canvas, paint, ride, width, height * 0.76f)
    }

    /** Ikon garis oranye: sepeda (dua roda + rangka) atau pelari sederhana. */
    private fun drawSportIcon(canvas: Canvas, paint: Paint, running: Boolean, cx: Float, cy: Float, s: Float) {
        paint.style = Paint.Style.STROKE; paint.strokeWidth = s * 0.09f
        paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND; paint.color = ORANGE
        if (!running) {
            val r = s * 0.34f
            canvas.drawCircle(cx - s * 0.62f, cy + s * 0.30f, r, paint)
            canvas.drawCircle(cx + s * 0.62f, cy + s * 0.30f, r, paint)
            val frame = Path().apply {
                moveTo(cx - s * 0.62f, cy + s * 0.30f); lineTo(cx - s * 0.18f, cy - s * 0.34f)
                lineTo(cx + s * 0.42f, cy - s * 0.34f); lineTo(cx + s * 0.62f, cy + s * 0.30f)
                moveTo(cx - s * 0.18f, cy - s * 0.34f); lineTo(cx + s * 0.02f, cy + s * 0.30f)
                lineTo(cx + s * 0.42f, cy - s * 0.34f)
                moveTo(cx - s * 0.34f, cy - s * 0.46f); lineTo(cx - s * 0.06f, cy - s * 0.46f)
                moveTo(cx + s * 0.42f, cy - s * 0.34f); lineTo(cx + s * 0.52f, cy - s * 0.52f)
            }
            canvas.drawPath(frame, paint)
        } else {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx + s * 0.28f, cy - s * 0.62f, s * 0.17f, paint)
            paint.style = Paint.Style.STROKE
            val body = Path().apply {
                moveTo(cx + s * 0.18f, cy - s * 0.40f); lineTo(cx - s * 0.10f, cy + s * 0.05f)
                lineTo(cx + s * 0.34f, cy + s * 0.34f); lineTo(cx + s * 0.30f, cy + s * 0.78f)
                moveTo(cx - s * 0.10f, cy + s * 0.05f); lineTo(cx - s * 0.52f, cy + s * 0.40f); lineTo(cx - s * 0.78f, cy + s * 0.34f)
                moveTo(cx + s * 0.10f, cy - s * 0.28f); lineTo(cx + s * 0.58f, cy - s * 0.08f)
                moveTo(cx + s * 0.06f, cy - s * 0.22f); lineTo(cx - s * 0.44f, cy - s * 0.02f)
            }
            canvas.drawPath(body, paint)
        }
        paint.style = Paint.Style.FILL
    }

    /** Rute miring + statistik lengkap bertumpuk di kanan rute. */
    private fun drawRouteTilted(canvas: Canvas, paint: Paint, ride: RideRecord, logo: Bitmap, width: Int, height: Int) {
        val save = canvas.save()
        canvas.rotate(-7f, width / 2f, height * 0.48f)
        drawRouteOrange(canvas, paint, ride, RectF(width * 0.08f, height * 0.16f, width * 0.52f, height * 0.72f))
        val running = ride.activityType == RideRecord.ACTIVITY_RUNNING
        val stats = mutableListOf(
            "Jarak" to "%.2f km".format(ride.distanceM / 1000.0),
            (if (running) "Pace" else "Kecepatan") to (if (running) paceText(ride) else "%.1f km/j".format(ride.avgSpeedKmh)),
            "Waktu" to shortDuration(ride.activeDurationMs),
            "Elevasi" to "%.0f m".format(ride.elevationGainM)
        )
        if (ride.totalCaloriesKcal > 0) stats += "Kalori" to "%.0f kcal".format(ride.totalCaloriesKcal)
        if (ride.avgCadenceRpm > 0) stats += "Cadence" to "${ride.avgCadenceRpm} ${if (running) "spm" else "rpm"}"
        if (ride.avgHeartRateBpm > 0) stats += "Detak Jantung" to "${ride.avgHeartRateBpm} bpm"
        shadow(paint, width)
        textLeft(canvas, paint, width * 0.56f, height * 0.20f, "S.I.C SPORT", width * 0.034f, spacing = 0.10f)
        var y = height * 0.26f
        for ((label, value) in stats) {
            textLeft(canvas, paint, width * 0.56f, y, label, width * 0.024f, bold = false, color = Color.argb(225, 255, 255, 255))
            textLeft(canvas, paint, width * 0.56f, y + width * 0.052f, value, width * 0.046f)
            y += width * 0.105f
        }
        paint.clearShadowLayer()
        canvas.restoreToCount(save)
        drawWordmark(canvas, paint, logo, width, height * 0.885f)
    }

    private fun maxElevation(ride: RideRecord): Double = ride.points.maxOfOrNull { it.altitude } ?: 0.0
    private fun shortDuration(ms: Long): String {
        val totalMin = ms.coerceAtLeast(0L) / 60_000L; val h = totalMin / 60; val m = totalMin % 60
        return when { h > 0 && m > 0 -> "${h}j ${m}m"; h > 0 -> "${h}j"; else -> "${m}m" }
    }
}
