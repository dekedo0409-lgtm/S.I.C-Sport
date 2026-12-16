package com.ridereel.cycling

import org.json.JSONArray
import org.json.JSONObject

data class TelemetryPoint(
    val lat: Double,
    val lng: Double,
    val altitude: Double,
    val speedKmh: Double,
    val cumulativeDistanceM: Double,
    val activeElapsedMs: Long,
    val timestampMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("lat", lat)
        put("lng", lng)
        put("altitude", altitude)
        put("speedKmh", speedKmh)
        put("cumulativeDistanceM", cumulativeDistanceM)
        put("activeElapsedMs", activeElapsedMs)
        put("timestampMs", timestampMs)
    }

    companion object {
        fun fromJson(o: JSONObject) = TelemetryPoint(
            lat = o.optDouble("lat"),
            lng = o.optDouble("lng"),
            altitude = o.optDouble("altitude"),
            speedKmh = o.optDouble("speedKmh"),
            cumulativeDistanceM = o.optDouble("cumulativeDistanceM"),
            activeElapsedMs = o.optLong("activeElapsedMs"),
            timestampMs = o.optLong("timestampMs")
        )
    }
}

/** Sensor samples are stored separately from GPS points so HR/cadence keeps a clean 1 Hz timeline. */
data class SensorSample(
    val activeElapsedMs: Long,
    val timestampMs: Long,
    val heartRateBpm: Int = 0,
    val cadenceRpm: Int = 0,
    val sensorSpeedKmh: Double = 0.0,
    val caloriesKcal: Double = 0.0,
    val steps: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("activeElapsedMs", activeElapsedMs)
        put("timestampMs", timestampMs)
        put("heartRateBpm", heartRateBpm)
        put("cadenceRpm", cadenceRpm)
        put("sensorSpeedKmh", sensorSpeedKmh)
        put("caloriesKcal", caloriesKcal)
        put("steps", steps)
    }

    companion object {
        fun fromJson(o: JSONObject) = SensorSample(
            activeElapsedMs = o.optLong("activeElapsedMs"),
            timestampMs = o.optLong("timestampMs"),
            heartRateBpm = o.optInt("heartRateBpm"),
            cadenceRpm = o.optInt("cadenceRpm"),
            sensorSpeedKmh = o.optDouble("sensorSpeedKmh"),
            caloriesKcal = o.optDouble("caloriesKcal"),
            steps = o.optLong("steps")
        )
    }
}

data class RideRecord(
    val id: String,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val activeDurationMs: Long,
    val distanceM: Double,
    val avgSpeedKmh: Double,
    val maxSpeedKmh: Double,
    val elevationGainM: Double,
    val points: List<TelemetryPoint>,
    val activityType: String = ACTIVITY_CYCLING,
    val sensorSamples: List<SensorSample> = emptyList(),
    val avgHeartRateBpm: Int = 0,
    val maxHeartRateBpm: Int = 0,
    val avgCadenceRpm: Int = 0,
    val maxCadenceRpm: Int = 0,
    val totalCaloriesKcal: Double = 0.0,
    val totalSteps: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("startedAtMs", startedAtMs)
        put("finishedAtMs", finishedAtMs)
        put("activeDurationMs", activeDurationMs)
        put("distanceM", distanceM)
        put("avgSpeedKmh", avgSpeedKmh)
        put("maxSpeedKmh", maxSpeedKmh)
        put("elevationGainM", elevationGainM)
        put("activityType", activityType)
        put("avgHeartRateBpm", avgHeartRateBpm)
        put("maxHeartRateBpm", maxHeartRateBpm)
        put("avgCadenceRpm", avgCadenceRpm)
        put("maxCadenceRpm", maxCadenceRpm)
        put("totalCaloriesKcal", totalCaloriesKcal)
        put("totalSteps", totalSteps)
        put("points", JSONArray().apply { points.forEach { put(it.toJson()) } })
        put("sensorSamples", JSONArray().apply { sensorSamples.forEach { put(it.toJson()) } })
    }

    /**
     * C12 — ride hanya bisa diputar/diekspor bila punya ≥ 2 titik valid dan
     * durasi ≥ 1 detik (field durasi DAN rentang timestamp titik terakhir).
     * Dipakai penolakan di ReplayPreviewActivity / ExportActivity /
     * Mp4RideExporter — bukan crash, bukan layar kosong/diam.
     */
    fun isPlayableForReplay(): Boolean =
        points.size >= 2 &&
            activeDurationMs >= 1_000L &&
            (points.lastOrNull()?.activeElapsedMs ?: 0L) >= 1_000L

    /**
     * C11 — validasi + sort saat load, HANYA di memori (file di disk tidak
     * diubah; `toJson()` tetap menulis apa yang ada di objek ini).
     * - Titik diurutkan menurut `activeElapsedMs` (binary search di
     *   TelemetrySampler berasumsi monoton; file hasil pause/resume atau
     *   edit manual bisa tidak monoton).
     * - Titik dibuang bila timestamp tidak valid (negatif) atau koordinat
     *   tidak valid (di luar rentang / NaN — `optDouble` tanpa fallback
     *   menghasilkan NaN bila field hilang; satu titik (0,0)/NaN membuat
     *   spike pada rute + sampler, lihat juga catatan C16 di audit).
     * - Duplikat timestamp dibuang (ambil kemunculan pertama setelah sort
     *   stabil) — dua titik dengan timestamp sama membuat span 0 di sampler.
     * - Sensor samples diperlakukan sama (sampler sensor juga binary search).
     * - Bila `activeDurationMs` hilang/0 padahal titik punya rentang waktu
     *   nyata, durasi diperbaiki dari timestamp titik terakhir — tanpa ini
     *   ride yang sebenarnya bisa diputar malah ditolak C12 karena field
     *   yang hilang. Bila titik tidak punya rentang, durasi dibiarkan 0
     *   supaya C12 tetap menolaknya.
     * Dipanggil SATU tempat: `RideStore.read()` — satu-satunya jalur semua
     * load ride (latest/byId/all/recoverOrphanedAutosaves), jadi replay,
     * export, History, dan Summary semuanya mendapat data tervalidasi.
     */
    fun validatedForPlayback(): RideRecord {
        val validPoints = points
            .filter { it.activeElapsedMs >= 0 && it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
            .sortedBy { it.activeElapsedMs }
            .distinctBy { it.activeElapsedMs }
        val validSensors = sensorSamples
            .filter { it.activeElapsedMs >= 0 }
            .sortedBy { it.activeElapsedMs }
            .distinctBy { it.activeElapsedMs }
        val repairedDuration = if (activeDurationMs <= 0L) {
            validPoints.lastOrNull()?.activeElapsedMs ?: 0L
        } else {
            activeDurationMs
        }
        return if (validPoints == points &&
            validSensors == sensorSamples &&
            repairedDuration == activeDurationMs
        ) {
            this
        } else {
            copy(points = validPoints, sensorSamples = validSensors, activeDurationMs = repairedDuration)
        }
    }

    companion object {
        const val ACTIVITY_CYCLING = "cycling"
        const val ACTIVITY_RUNNING = "running"

        fun fromJson(o: JSONObject): RideRecord {
            val arr = o.optJSONArray("points") ?: JSONArray()
            val points = buildList {
                for (i in 0 until arr.length()) add(TelemetryPoint.fromJson(arr.getJSONObject(i)))
            }
            val sensorArr = o.optJSONArray("sensorSamples") ?: JSONArray()
            val sensorSamples = buildList {
                for (i in 0 until sensorArr.length()) add(SensorSample.fromJson(sensorArr.getJSONObject(i)))
            }
            return RideRecord(
                id = o.optString("id"),
                startedAtMs = o.optLong("startedAtMs"),
                finishedAtMs = o.optLong("finishedAtMs"),
                activeDurationMs = o.optLong("activeDurationMs"),
                distanceM = o.optDouble("distanceM"),
                avgSpeedKmh = o.optDouble("avgSpeedKmh"),
                maxSpeedKmh = o.optDouble("maxSpeedKmh"),
                elevationGainM = o.optDouble("elevationGainM"),
                points = points,
                activityType = o.optString("activityType", ACTIVITY_CYCLING),
                sensorSamples = sensorSamples,
                avgHeartRateBpm = o.optInt("avgHeartRateBpm"),
                maxHeartRateBpm = o.optInt("maxHeartRateBpm"),
                avgCadenceRpm = o.optInt("avgCadenceRpm"),
                maxCadenceRpm = o.optInt("maxCadenceRpm"),
                totalCaloriesKcal = o.optDouble("totalCaloriesKcal"),
                totalSteps = o.optLong("totalSteps")
            )
        }
    }
}
