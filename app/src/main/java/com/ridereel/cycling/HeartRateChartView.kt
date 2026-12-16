package com.ridereel.cycling

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

class HeartRateChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var samples: List<SensorSample> = emptyList()

    fun setSamples(value: List<SensorSample>) {
        samples = value.filter { it.heartRateBpm > 0 }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + 8f
        val right = width - paddingRight - 8f
        val top = paddingTop + 10f
        val bottom = height - paddingBottom - 22f
        if (right <= left || bottom <= top) return

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = Color.rgb(55, 55, 58)
        for (i in 0..4) {
            val y = top + (bottom - top) * i / 4f
            canvas.drawLine(left, y, right, y, paint)
        }

        if (samples.size < 2) {
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(145, 145, 150)
            paint.textSize = 13f * resources.displayMetrics.scaledDensity
            canvas.drawText("Belum cukup data heart rate", left, (top + bottom) / 2f, paint)
            return
        }

        val minHr = min(80, samples.minOf { it.heartRateBpm } - 5).coerceAtLeast(40)
        val maxHr = max(180, samples.maxOf { it.heartRateBpm } + 5).coerceAtMost(240)
        val startMs = samples.first().activeElapsedMs
        val endMs = samples.last().activeElapsedMs.coerceAtLeast(startMs + 1)

        fun x(ms: Long) = left + ((ms - startMs).toFloat() / (endMs - startMs).toFloat()) * (right - left)
        fun y(hr: Int) = bottom - ((hr - minHr).toFloat() / (maxHr - minHr).toFloat()) * (bottom - top)

        val path = Path()
        path.moveTo(x(samples.first().activeElapsedMs), y(samples.first().heartRateBpm))
        for (i in 1 until samples.size) path.lineTo(x(samples[i].activeElapsedMs), y(samples[i].heartRateBpm))

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f * resources.displayMetrics.density
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.rgb(232, 82, 42)
        canvas.drawPath(path, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(145, 145, 150)
        paint.textSize = 10f * resources.displayMetrics.scaledDensity
        canvas.drawText("$maxHr", left, top + paint.textSize, paint)
        canvas.drawText("$minHr", left, bottom, paint)
    }
}
