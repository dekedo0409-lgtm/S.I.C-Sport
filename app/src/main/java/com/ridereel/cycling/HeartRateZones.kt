package com.ridereel.cycling

object HeartRateZones {
    data class Zone(val number: Int, val label: String, val minBpm: Int, val maxBpm: Int)

    fun zoneFor(bpm: Int, maxHr: Int): Zone? {
        if (bpm <= 0 || maxHr <= 0) return null
        val pct = bpm.toDouble() / maxHr.toDouble()
        val n = when {
            pct < .50 -> 1
            pct < .60 -> 1
            pct < .70 -> 2
            pct < .80 -> 3
            pct < .90 -> 4
            else -> 5
        }
        return zones(maxHr)[n - 1]
    }

    fun zones(maxHr: Int): List<Zone> {
        fun p(x: Double) = (maxHr * x).toInt()
        return listOf(
            Zone(1, "Z1", p(.50), p(.60) - 1),
            Zone(2, "Z2", p(.60), p(.70) - 1),
            Zone(3, "Z3", p(.70), p(.80) - 1),
            Zone(4, "Z4", p(.80), p(.90) - 1),
            Zone(5, "Z5", p(.90), maxHr)
        )
    }

    fun durationByZone(samples: List<SensorSample>, maxHr: Int): LongArray {
        val out = LongArray(5)
        if (samples.size < 2) return out
        for (i in 0 until samples.lastIndex) {
            val a = samples[i]
            val b = samples[i + 1]
            val z = zoneFor(a.heartRateBpm, maxHr) ?: continue
            val dt = (b.activeElapsedMs - a.activeElapsedMs).coerceIn(0L, 5_000L)
            out[z.number - 1] += dt
        }
        return out
    }
}
