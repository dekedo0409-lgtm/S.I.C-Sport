package com.ridereel.cycling

import kotlin.math.roundToInt

object TelemetrySampler {
    data class Sample(
        val index: Int,
        val nextIndex: Int,
        val fraction: Double,
        val speedKmh: Double,
        val distanceM: Double,
        val altitudeM: Double,
        val elapsedMs: Long,
        val heartRateBpm: Int,
        val cadenceRpm: Int,
        val sensorSpeedKmh: Double,
        val caloriesKcal: Double,
        val steps: Long
    )

    fun sample(ride: RideRecord, sourceMsRaw: Long): Sample {
        val points = ride.points
        val sourceMs = sourceMsRaw.coerceIn(0L, ride.activeDurationMs.coerceAtLeast(0L))
        val sensor = sampleSensor(ride.sensorSamples, sourceMs)
        if (points.isEmpty()) {
            return Sample(
                index = 0,
                nextIndex = 0,
                fraction = 0.0,
                speedKmh = 0.0,
                distanceM = 0.0,
                altitudeM = 0.0,
                elapsedMs = sourceMs,
                heartRateBpm = sensor.first,
                cadenceRpm = sensor.second,
                sensorSpeedKmh = sensor.third,
                caloriesKcal = sensor.fourth,
                steps = sensor.fifth
            )
        }

        if (points.size == 1 || sourceMs <= points.first().activeElapsedMs) {
            val p = points.first()
            return Sample(0, 0, 0.0, p.speedKmh, p.cumulativeDistanceM, p.altitude, sourceMs, sensor.first, sensor.second, sensor.third, sensor.fourth, sensor.fifth)
        }
        if (sourceMs >= points.last().activeElapsedMs) {
            val p = points.last()
            return Sample(
                points.lastIndex, points.lastIndex, 1.0,
                p.speedKmh, p.cumulativeDistanceM, p.altitude, sourceMs,
                sensor.first, sensor.second, sensor.third, sensor.fourth, sensor.fifth
            )
        }

        var lo = 0
        var hi = points.lastIndex
        var left = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (points[mid].activeElapsedMs <= sourceMs) {
                left = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }

        val right = (left + 1).coerceAtMost(points.lastIndex)
        val a = points[left]
        val b = points[right]
        val span = (b.activeElapsedMs - a.activeElapsedMs).coerceAtLeast(1L)
        val f = ((sourceMs - a.activeElapsedMs).toDouble() / span.toDouble()).coerceIn(0.0, 1.0)

        fun lerp(x: Double, y: Double): Double = x + (y - x) * f

        return Sample(
            index = left,
            nextIndex = right,
            fraction = f,
            speedKmh = lerp(a.speedKmh, b.speedKmh),
            distanceM = lerp(a.cumulativeDistanceM, b.cumulativeDistanceM),
            altitudeM = lerp(a.altitude, b.altitude),
            elapsedMs = sourceMs,
            heartRateBpm = sensor.first,
            cadenceRpm = sensor.second,
            sensorSpeedKmh = sensor.third,
            caloriesKcal = sensor.fourth,
            steps = sensor.fifth
        )
    }

    private data class SensorValue(val first: Int, val second: Int, val third: Double, val fourth: Double, val fifth: Long)

    private fun sampleSensor(samples: List<SensorSample>, sourceMs: Long): SensorValue {
        if (samples.isEmpty()) return SensorValue(0, 0, 0.0, 0.0, 0L)
        if (samples.size == 1 || sourceMs <= samples.first().activeElapsedMs) {
            val s = samples.first(); return SensorValue(s.heartRateBpm, s.cadenceRpm, s.sensorSpeedKmh, s.caloriesKcal, s.steps)
        }
        if (sourceMs >= samples.last().activeElapsedMs) {
            val s = samples.last(); return SensorValue(s.heartRateBpm, s.cadenceRpm, s.sensorSpeedKmh, s.caloriesKcal, s.steps)
        }
        var lo = 0
        var hi = samples.lastIndex
        var left = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (samples[mid].activeElapsedMs <= sourceMs) { left = mid; lo = mid + 1 } else hi = mid - 1
        }
        val right = (left + 1).coerceAtMost(samples.lastIndex)
        val a = samples[left]
        val b = samples[right]
        val span = (b.activeElapsedMs - a.activeElapsedMs).coerceAtLeast(1L)
        val f = ((sourceMs - a.activeElapsedMs).toDouble() / span).coerceIn(0.0, 1.0)
        fun lerpI(x: Int, y: Int): Int {
            if (x <= 0) return y
            if (y <= 0) return x
            return (x + (y - x) * f).roundToInt()
        }
        fun lerpD(x: Double, y: Double): Double {
            if (x <= 0.0) return y
            if (y <= 0.0) return x
            return x + (y - x) * f
        }
        val steps = (a.steps + ((b.steps - a.steps) * f)).toLong().coerceAtLeast(0L)
        return SensorValue(
            lerpI(a.heartRateBpm, b.heartRateBpm),
            lerpI(a.cadenceRpm, b.cadenceRpm),
            lerpD(a.sensorSpeedKmh, b.sensorSpeedKmh),
            lerpD(a.caloriesKcal, b.caloriesKcal),
            steps
        )
    }
}
