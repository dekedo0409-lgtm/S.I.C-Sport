package com.ridereel.cycling

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

class SpeedometerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    var speedKmh: Double = 0.0
        set(value) {
            field = value.coerceIn(0.0, 80.0)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) * 0.38f
        val box = RectF(cx - r, cy - r, cx + r, cy + r)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * 0.085f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.rgb(45, 45, 45)
        canvas.drawArc(box, 140f, 260f, false, paint)

        val sweep = (speedKmh / 80.0 * 260.0).toFloat()
        paint.color = Color.rgb(248, 157, 6)
        canvas.drawArc(box, 140f, sweep, false, paint)

        val angle = Math.toRadians(140.0 + sweep)
        val nx = cx + cos(angle).toFloat() * r * 0.74f
        val ny = cy + sin(angle).toFloat() * r * 0.74f
        paint.strokeWidth = r * 0.032f
        paint.color = Color.WHITE
        canvas.drawLine(cx, cy, nx, ny, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(248, 157, 6)
        canvas.drawCircle(cx, cy, r * 0.075f, paint)
    }
}
