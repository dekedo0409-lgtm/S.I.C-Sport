package com.ridereel.cycling

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/** Lightweight route thumbnail for Home/History. No map tiles, no network, fast scrolling. */
class RouteThumbnailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var points: List<TelemetryPoint> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(15, 18, 20) }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 38, 42)
        strokeWidth = resources.displayMetrics.density
    }
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 106, 0)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4.5f * resources.displayMetrics.density
    }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(80, 210, 120) }
    private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(140, 145, 150)
        textAlign = Paint.Align.CENTER
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    fun setRide(ride: RideRecord?) {
        points = ride?.points.orEmpty().filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 22f, 22f, bgPaint)

        val stepX = max(1f, width / 5f)
        val stepY = max(1f, height / 4f)
        var x = stepX
        while (x < width) { canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint); x += stepX }
        var y = stepY
        while (y < height) { canvas.drawLine(0f, y, width.toFloat(), y, gridPaint); y += stepY }

        if (points.size < 2) {
            canvas.drawText("Rute belum tersedia", width / 2f, height / 2f + mutedPaint.textSize / 3f, mutedPaint)
            return
        }

        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val minLng = points.minOf { it.lng }
        val maxLng = points.maxOf { it.lng }
        val latSpan = (maxLat - minLat).coerceAtLeast(0.00001)
        val lngSpan = (maxLng - minLng).coerceAtLeast(0.00001)
        val pad = 14f * resources.displayMetrics.density
        val drawW = (width - pad * 2).coerceAtLeast(1f)
        val drawH = (height - pad * 2).coerceAtLeast(1f)

        fun px(lng: Double) = pad + (((lng - minLng) / lngSpan) * drawW).toFloat()
        fun py(lat: Double) = pad + (((maxLat - lat) / latSpan) * drawH).toFloat()

        val path = Path()
        points.forEachIndexed { i, p ->
            val xx = px(p.lng)
            val yy = py(p.lat)
            if (i == 0) path.moveTo(xx, yy) else path.lineTo(xx, yy)
        }
        canvas.drawPath(path, routePaint)

        val first = points.first()
        val last = points.last()
        val radius = 5.5f * resources.displayMetrics.density
        canvas.drawCircle(px(first.lng), py(first.lat), radius, startPaint)
        canvas.drawCircle(px(last.lng), py(last.lat), radius, endPaint)
    }
}
