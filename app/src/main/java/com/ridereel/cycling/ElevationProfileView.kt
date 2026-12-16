package com.ridereel.cycling

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Profil elevasi (S.I.C SPORT v3.4.0, offline): area chart oranye dari
 * altitude titik trek, sumbu-x mengikuti jarak kumulatif bila tersedia.
 *
 * Aman untuk data kosong (<2 titik valid -> teks kosong) dan datar
 * (rentang <1 m -> garis tengah + label "relatif datar"), tidak pernah
 * membagi dengan nol. Altitude NaN/Infinity dibuang.
 */
class ElevationProfileView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Sample(val distanceM: Double, val altitudeM: Double)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var samples: List<Sample> = emptyList()
    private var totalDistanceM: Double = 0.0

    private val density get() = resources.displayMetrics.density
    private val scaledDensity get() = resources.displayMetrics.scaledDensity

    fun setPoints(points: List<TelemetryPoint>) {
        val valid = points.filter { it.altitude.isFinite() }
        totalDistanceM = valid.maxOfOrNull { it.cumulativeDistanceM }
            ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        samples = downsample(valid.mapIndexed { index, pt ->
            val dist = pt.cumulativeDistanceM
                .takeIf { it.isFinite() && it >= 0.0 }
                ?: index.toDouble()
            Sample(dist, pt.altitude)
        })
        contentDescription = when {
            samples.size < 2 -> "Profil elevasi belum tersedia"
            else -> "Profil elevasi %.0f sampai %.0f meter".format(
                samples.minOf { it.altitudeM }, samples.maxOf { it.altitudeM }
            )
        }
        invalidate()
    }

    fun setRide(ride: RideRecord?) = setPoints(ride?.points.orEmpty())

    /** Batasi titik gambar (~300) agar garis rapi; titik terakhir selalu ikut. */
    private fun downsample(all: List<Sample>): List<Sample> {
        if (all.size <= MAX_DRAW_POINTS) return smooth(all)
        val stride = (all.size + MAX_DRAW_POINTS - 1) / MAX_DRAW_POINTS
        val picked = all.filterIndexed { i, _ -> i % stride == 0 }.toMutableList()
        if (picked.lastOrNull() != all.last()) picked += all.last()
        return smooth(picked)
    }

    /** Rata-rata bergerak ringan (jendela 3); ujung dan profil datar tidak berubah. */
    private fun smooth(input: List<Sample>): List<Sample> {
        if (input.size < 3) return input
        return input.mapIndexed { i, s ->
            if (i == 0 || i == input.lastIndex) s
            else s.copy(
                altitudeM = (input[i - 1].altitudeM + s.altitudeM + input[i + 1].altitudeM) / 3.0
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + 40f * density
        val right = width - paddingRight - 8f * density
        val top = paddingTop + 14f * density
        val bottom = height - paddingBottom - 20f * density
        if (right <= left || bottom <= top) return

        // Grid horizontal halus.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = Color.parseColor("#2A2A2E")
        for (i in 0..3) {
            val y = top + (bottom - top) * i / 3f
            canvas.drawLine(left, y, right, y, paint)
        }

        if (samples.size < 2) {
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#A3A3A3")
            paint.textSize = 12f * scaledDensity
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(
                "Data elevasi belum tersedia",
                (left + right) / 2f, (top + bottom) / 2f, paint
            )
            paint.textAlign = Paint.Align.LEFT
            return
        }

        val minAlt = samples.minOf { it.altitudeM }
        val maxAlt = samples.maxOf { it.altitudeM }
        val range = maxAlt - minAlt
        val flat = range < 1.0
        val pad = if (flat) 1.0 else max(2.0, range * 0.15)
        val yMin = minAlt - pad
        val yMax = maxAlt + pad

        val xMin = samples.first().distanceM
        val xSpan = (samples.last().distanceM - xMin).takeIf { it > 0.0 }
            ?: (samples.size - 1).toDouble()
        fun x(s: Sample, index: Int): Float {
            val fraction = if (samples.last().distanceM > xMin) {
                ((s.distanceM - xMin) / xSpan).coerceIn(0.0, 1.0)
            } else {
                index.toDouble() / (samples.size - 1)
            }
            return left + fraction.toFloat() * (right - left)
        }
        fun y(altitudeM: Double): Float =
            bottom - ((altitudeM - yMin) / (yMax - yMin)).toFloat() * (bottom - top)

        val line = Path()
        samples.forEachIndexed { i, s ->
            val px = x(s, i)
            val py = y(s.altitudeM)
            if (i == 0) line.moveTo(px, py) else line.lineTo(px, py)
        }

        // Area di bawah garis.
        val area = Path(line).apply {
            lineTo(x(samples.last(), samples.lastIndex), bottom)
            lineTo(x(samples.first(), 0), bottom)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(64, 252, 76, 2) // #FC4C02 @ 25%
        canvas.drawPath(area, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * density
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.parseColor("#FC4C02")
        canvas.drawPath(line, paint)

        // Penanda titik tertinggi.
        if (!flat) {
            val peakIndex = samples.indices.maxByOrNull { samples[it].altitudeM } ?: 0
            val peak = samples[peakIndex]
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(x(peak, peakIndex), y(peak.altitudeM), 3.5f * density, paint)
            paint.color = Color.parseColor("#FC4C02")
            canvas.drawCircle(x(peak, peakIndex), y(peak.altitudeM), 2f * density, paint)
        }

        // Label min/maks (kiri) dan jarak (bawah).
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#A3A3A3")
        paint.textSize = 10f * scaledDensity
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("%.0f m".format(maxAlt), left - 6f * density, top + paint.textSize * 0.4f, paint)
        canvas.drawText("%.0f m".format(minAlt), left - 6f * density, bottom, paint)
        paint.textAlign = Paint.Align.LEFT
        val axisY = height - paddingBottom - 4f * density
        canvas.drawText("0 km", left, axisY, paint)
        if (totalDistanceM > 0.0) {
            paint.textAlign = Paint.Align.RIGHT
            canvas.drawText("%.1f km".format(totalDistanceM / 1000.0), right, axisY, paint)
        }
        if (flat) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.parseColor("#A3A3A3")
            canvas.drawText(
                "Relatif datar • %.0f m".format(minAlt),
                (left + right) / 2f, top + paint.textSize, paint
            )
        }
        paint.textAlign = Paint.Align.LEFT
    }

    private companion object {
        const val MAX_DRAW_POINTS = 300
    }
}
