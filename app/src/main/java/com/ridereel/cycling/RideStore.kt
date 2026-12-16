package com.ridereel.cycling

import android.content.Context
import android.util.JsonReader
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Penyimpanan ride lokal (file JSON per-ride di `files/rides/`).
 *
 * FASE 3 KELOMPOK 1 (D1/D9) — ketahanan file:
 * - Semua tulis bersifat ATOMIK: tulis ke file `.tmp` lalu `renameTo()` ke nama
 *   final. Bila tulis gagal (disk penuh, crash di tengah tulis), file asli tetap
 *   utuh dan file `.tmp` sisa dibersihkan saat pemulihan.
 * - Autosave ride yang sedang berjalan disimpan sebagai file terpisah
 *   `<startedAtMs>_<id>.autosave.json`. `all()` / `latest()` / `byId()` TIDAK
 *   PERNAH mengembalikan file autosave — hanya ride final.
 * - `recoverOrphanedAutosaves()` mempromosikan autosave yatim (service mati /
 *   crash / OS kill, tanpa `finishRide()`) menjadi ride final biasa, agar ride
 *   yang terputus tidak hilang total. Autosave yang masih segar (< 90 detik)
 *   dilewati: ride kemungkinan masih berjalan dan service akan menulis
 *   autosave baru tiap 30 detik.
 *
 * FASE 3 KELOMPOK 6 (D4) — daftar header-only:
 * - `allHeaders()` membaca HANYA field skalar (id, tanggal, jarak, durasi,
 *   tipe aktivitas, elevasi, detak jantung) dengan `JsonReader` streaming —
 *   array `points` TIDAK pernah dimaterialisasi penuh dan `sensorSamples`
 *   dilewati total (`skipValue()`). Satu-satunya yang diambil dari `points`
 *   adalah sampel turun (downsample) maks 200 titik lat/lng untuk thumbnail
 *   rute — cukup untuk kartu 126 dp, dan `RouteThumbnailView.setRide()`
 *   sudah memfilter koordinat invalid sendiri.
 * - `RideRecord` hasil `allHeaders()` BUKAN ride lengkap: `points` hanya
 *   sampel thumbnail dan `sensorSamples` kosong. BOLEH dipakai untuk daftar
 *   (History/Home/Profil/Target mingguan) dan statistik skalar, TIDAK BOLEH
 *   dipakai untuk replay/export/rangkuman detail — jalur itu tetap memakai
 *   `latest()`/`byId()`/`all()` (parse penuh + `validatedForPlayback()`).
 * - RecyclerView SENGAJA tidak dilakukan di kelompok ini (lihat
 *   PERUBAHAN_FASE3.md Kelompok 6): v3.1.9 adalah rollback karena perubahan
 *   History pernah membuat compiler Kotlin FIR crash, dan build tidak bisa
 *   diverifikasi di VM ini — perubahan struktural HistoryActivity adalah
 *   risiko yang tidak bisa diuji. Yang dilakukan adalah menghilangkan
 *   penyebab utama lambatnya (parse penuh semua ride di main thread).
 */
object RideStore {
    private const val TAG = "RideStore"
    private const val DIR = "rides"
    private const val AUTOSAVE_SUFFIX = ".autosave.json"
    private const val TMP_SUFFIX = ".tmp"

    /** D4: batas titik thumbnail di header — kartu History 126 dp tidak bisa
     *  menampilkan 10.000 titik; 200 titik sudah jauh melebihi resolusi gambar. */
    private const val HEADER_THUMBNAIL_MAX_POINTS = 200

    /** Autosave dianggap yatim bila tidak disentuh selama ini. Service yang hidup
     *  menulis ulang autosave tiap 30 detik, jadi ambang 90 detik membedakan
     *  "ride masih berjalan" dari "service mati/crash". */
    private const val ORPHAN_AUTOSAVE_STALE_MS = 90_000L
    private const val STALE_TMP_MAX_AGE_MS = 24L * 60L * 60L * 1000L

    fun save(context: Context, ride: RideRecord): File {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val file = File(dir, "${ride.startedAtMs}_${ride.id}.json")
        if (!writeAtomically(file, ride.toJson().toString())) {
            throw IllegalStateException("RideStore.save gagal menulis ${file.name}")
        }
        context.getSharedPreferences("ride_reel", Context.MODE_PRIVATE)
            .edit().putString("latestRide", file.absolutePath).apply()
        return file
    }

    /**
     * D1: tulis snapshot ride yang sedang berjalan ke file autosave terpisah.
     * Tidak pernah melempar — mengembalikan null bila tulis gagal, supaya
     * pemanggil di jalur tracking tidak crash karena masalah disk.
     */
    fun saveAutosave(context: Context, ride: RideRecord): File? {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val file = File(dir, "${ride.startedAtMs}_${ride.id}$AUTOSAVE_SUFFIX")
        return if (writeAtomically(file, ride.toJson().toString())) file else null
    }

    /** D1: hapus file autosave setelah ride final berhasil disimpan. */
    fun deleteAutosave(context: Context, startedAtMs: Long, id: String) {
        runCatching {
            File(File(context.filesDir, DIR), "${startedAtMs}_${id}$AUTOSAVE_SUFFIX").delete()
        }
    }

    /**
     * D1: pulihkan autosave yatim menjadi ride final.
     *
     * Aturan:
     * - Autosave yang masih segar dilewati (ride mungkin masih berjalan).
     * - Bila file final dengan nama yang sama sudah ada, autosave dihapus saja
     *   (`finishRide()` sudah menyimpan ride final — tidak boleh duplikat).
     * - Isi autosave divalidasi (parse penuh) sebelum promosi; JSON korup
     *   TIDAK dipromosikan dan dibiarkan untuk diagnosis, bukan dihapus diam-diam.
     * - File `.tmp` sisa yang berumur > 24 jam dihapus.
     * - Bila ride yang dipulihkan adalah yang terbaru, penunjuk `latestRide`
     *   diperbarui agar Summary membukanya.
     * Idempotent dan murah (hanya `listFiles` + cek umur bila tidak ada yatim).
     */
    fun recoverOrphanedAutosaves(context: Context): List<RideRecord> {
        val dir = File(context.filesDir, DIR)
        if (!dir.exists()) return emptyList()
        val now = System.currentTimeMillis()
        val recovered = mutableListOf<RideRecord>()
        var latestPromoted: File? = null
        for (file in dir.listFiles() ?: return emptyList()) {
            if (!file.isFile) continue
            if (file.name.endsWith(TMP_SUFFIX)) {
                if (now - file.lastModified() > STALE_TMP_MAX_AGE_MS) {
                    runCatching { file.delete() }
                }
                continue
            }
            if (!file.name.endsWith(AUTOSAVE_SUFFIX)) continue
            if (now - file.lastModified() < ORPHAN_AUTOSAVE_STALE_MS) continue
            val baseName = file.name.removeSuffix(AUTOSAVE_SUFFIX)
            val finalFile = File(dir, "$baseName.json")
            if (finalFile.exists()) {
                Log.i(TAG, "Autosave ${file.name} sudah ada finalnya, hapus autosave")
                runCatching { file.delete() }
                continue
            }
            val ride = runCatching { read(file) }.onFailure { t ->
                Log.w(TAG, "Autosave korup, tidak dipulihkan: ${file.name}", t)
            }.getOrNull() ?: continue
            if (file.renameTo(finalFile)) {
                Log.i(TAG, "Autosave dipulihkan menjadi ride: ${finalFile.name} (${ride.points.size} titik)")
                recovered += ride
                if (latestPromoted == null || finalFile.lastModified() > latestPromoted.lastModified()) {
                    latestPromoted = finalFile
                }
            } else {
                Log.w(TAG, "Gagal mempromosikan autosave ${file.name}")
            }
        }
        if (latestPromoted != null) {
            val prefs = context.getSharedPreferences("ride_reel", Context.MODE_PRIVATE)
            val current = prefs.getString("latestRide", null)?.let(::File)
            if (current == null || !current.exists() || latestPromoted.lastModified() >= current.lastModified()) {
                prefs.edit().putString("latestRide", latestPromoted.absolutePath).apply()
            }
        }
        return recovered
    }

    /** Tulis atomik: file `.tmp` di folder yang sama, lalu `renameTo()` (satu
     *  filesystem, jadi rename bersifat atomik). File target lama tetap utuh
     *  bila tulis/rename gagal. Mengembalikan false bila gagal (sudah di-log). */
    private fun writeAtomically(target: File, json: String): Boolean {
        val tmp = File(target.parentFile, target.name + TMP_SUFFIX)
        return try {
            tmp.writeText(json)
            if (tmp.renameTo(target)) {
                true
            } else {
                // renameTo bisa gagal di beberapa filesystem; fallback salin manual.
                Log.w(TAG, "renameTo gagal untuk ${target.name}, coba salin manual")
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal menulis ${target.name}", t)
            runCatching { tmp.delete() }
            false
        }
    }

    fun latest(context: Context): RideRecord? {
        val pref = context.getSharedPreferences("ride_reel", Context.MODE_PRIVATE)
            .getString("latestRide", null)
        val file = pref?.let(::File)
        if (file != null && file.exists()) return read(file)
        return all(context).firstOrNull()
    }

    fun byId(context: Context, id: String): RideRecord? =
        all(context).firstOrNull { it.id == id }

    /**
     * D4 — daftar header-only untuk History/Home/Profil/Target mingguan.
     *
     * Beda dengan `all()`: TIDAK mem-parse array `points`/`sensorSamples`
     * menjadi objek (20 ride × 10.000 titik = 200.000 `TelemetryPoint` +
     * sort validasi di `validatedForPlayback()` — itu yang membuat History
     * lama dibuka). `JsonReader` streaming membaca field skalar saja dan
     * `skipValue()` melewati array besar tanpa alokasi objek; dari `points`
     * hanya diambil sampel turun maks 200 titik (lat/lng) untuk thumbnail.
     * Urutan hasil SAMA dengan `all()` (terbaru dulu, `lastModified` turun),
     * filter file SAMA (bukan autosave, bukan `.tmp`), file korup dilewati
     * dengan log yang sama. Panggil dari background thread (HistoryActivity
     * sudah melakukannya — D3); parse satu file tetap O(ukuran file) karena
     * token JSON harus dipindai, tapi tanpa alokasi pohon/objek.
     */
    fun allHeaders(context: Context): List<RideRecord> {
        val dir = File(context.filesDir, DIR)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f ->
            f.isFile && f.extension == "json" && !f.name.endsWith(AUTOSAVE_SUFFIX)
        }
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { file ->
                runCatching { readHeader(file) }.onFailure { t ->
                    Log.w(TAG, "Header ride korup/dilewati: ${file.name}", t)
                }.getOrNull()
            }
            ?: emptyList()
    }

    /** D4 — baca header satu file secara streaming. Field skalar dibaca penuh
     *  (nilainya sama persis dengan `read()`); `points` hanya diambil sampel
     *  turunnya (lihat `readThumbnailPoints`); `sensorSamples` dilewati. */
    private fun readHeader(file: File): RideRecord {
        var id = ""
        var startedAtMs = 0L
        var finishedAtMs = 0L
        var activeDurationMs = 0L
        var distanceM = 0.0
        var avgSpeedKmh = 0.0
        var maxSpeedKmh = 0.0
        var elevationGainM = 0.0
        var activityType = RideRecord.ACTIVITY_CYCLING
        var avgHeartRateBpm = 0
        var maxHeartRateBpm = 0
        var avgCadenceRpm = 0
        var maxCadenceRpm = 0
        var totalCaloriesKcal = 0.0
        var totalSteps = 0L
        var thumbnailPoints: List<TelemetryPoint> = emptyList()
        file.bufferedReader().use { br ->
            JsonReader(br).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "id" -> id = reader.nextString()
                        "startedAtMs" -> startedAtMs = reader.nextLong()
                        "finishedAtMs" -> finishedAtMs = reader.nextLong()
                        "activeDurationMs" -> activeDurationMs = reader.nextLong()
                        "distanceM" -> distanceM = reader.nextDouble()
                        "avgSpeedKmh" -> avgSpeedKmh = reader.nextDouble()
                        "maxSpeedKmh" -> maxSpeedKmh = reader.nextDouble()
                        "elevationGainM" -> elevationGainM = reader.nextDouble()
                        "activityType" -> activityType = reader.nextString()
                        "avgHeartRateBpm" -> avgHeartRateBpm = reader.nextInt()
                        "maxHeartRateBpm" -> maxHeartRateBpm = reader.nextInt()
                        "avgCadenceRpm" -> avgCadenceRpm = reader.nextInt()
                        "maxCadenceRpm" -> maxCadenceRpm = reader.nextInt()
                        "totalCaloriesKcal" -> totalCaloriesKcal = reader.nextDouble()
                        "totalSteps" -> totalSteps = reader.nextLong()
                        "points" -> thumbnailPoints = readThumbnailPoints(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        }
        return RideRecord(
            id = id,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            activeDurationMs = activeDurationMs,
            distanceM = distanceM,
            avgSpeedKmh = avgSpeedKmh,
            maxSpeedKmh = maxSpeedKmh,
            elevationGainM = elevationGainM,
            points = thumbnailPoints,
            activityType = activityType,
            sensorSamples = emptyList(),
            avgHeartRateBpm = avgHeartRateBpm,
            maxHeartRateBpm = maxHeartRateBpm,
            avgCadenceRpm = avgCadenceRpm,
            maxCadenceRpm = maxCadenceRpm,
            totalCaloriesKcal = totalCaloriesKcal,
            totalSteps = totalSteps
        )
    }

    /**
     * D4 — sampel turun (downsample) array `points` untuk thumbnail, SATU pass
     * streaming tanpa menyimpan semua titik. Hanya lat/lng/activeElapsedMs
     * yang dibaca per titik; field lain dilewati. Tiap kali sampel mencapai
     * batas, buang selang-seling separuhnya dan gandakan stride — sampling
     * tetap merata di sepanjang rute (bukan hanya 200 titik pertama).
     * Field lain `TelemetryPoint` diisi 0: thumbnail hanya memakai lat/lng
     * (`RouteThumbnailView`), dan record header tidak boleh dipakai untuk
     * replay/export (lihat KDoc `allHeaders()`).
     */
    private fun readThumbnailPoints(reader: JsonReader): List<TelemetryPoint> {
        val kept = ArrayList<TelemetryPoint>()
        var stride = 1
        var index = 0
        reader.beginArray()
        while (reader.hasNext()) {
            var lat = 0.0
            var lng = 0.0
            var activeElapsedMs = 0L
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "lat" -> lat = reader.nextDouble()
                    "lng" -> lng = reader.nextDouble()
                    "activeElapsedMs" -> activeElapsedMs = reader.nextLong()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (index % stride == 0) {
                kept += TelemetryPoint(
                    lat = lat,
                    lng = lng,
                    altitude = 0.0,
                    speedKmh = 0.0,
                    cumulativeDistanceM = 0.0,
                    activeElapsedMs = activeElapsedMs,
                    timestampMs = 0L
                )
                if (kept.size >= HEADER_THUMBNAIL_MAX_POINTS) {
                    val decimated = kept.filterIndexed { i, _ -> i % 2 == 0 }
                    kept.clear()
                    kept.addAll(decimated)
                    stride *= 2
                }
            }
            index++
        }
        reader.endArray()
        return kept
    }

    fun all(context: Context): List<RideRecord> {
        val dir = File(context.filesDir, DIR)
        if (!dir.exists()) return emptyList()
        // D1/D9: file autosave (`*.autosave.json`) dan file `.tmp` BUKAN ride final
        // dan tidak boleh muncul di History/Statistik/ringkasan.
        return dir.listFiles { f ->
            f.isFile && f.extension == "json" && !f.name.endsWith(AUTOSAVE_SUFFIX)
        }
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { file ->
                runCatching { read(file) }.onFailure { t ->
                    // D9: file korup dicatat, bukan hilang diam-diam.
                    Log.w(TAG, "Ride korup/dilewati: ${file.name}", t)
                }.getOrNull()
            }
            ?: emptyList()
    }

    private fun read(file: File): RideRecord =
        // C11 — validasi + sort timestamp di SATU tempat ini (semua load
        // lewat sini): urutkan titik, buang yang invalid/duplikat. Hanya
        // di memori; file di disk tidak pernah ditulis ulang di sini.
        RideRecord.fromJson(JSONObject(file.readText())).validatedForPlayback()
}
