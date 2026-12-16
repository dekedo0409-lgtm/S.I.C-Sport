package com.ridereel.cycling

data class ReplayExportOptions(
    val aspect: Aspect = Aspect.VERTICAL_9_16,
    val mapStyle: MapStyle = MapStyle.FLYOVER_3D,
    val speedMultiplier: Int = 1,
    /**
     * v3.4.0 (desain §2): durasi video tujuan dalam detik — 15/30/60.
     * 0 = mode lama (durasi ride / [speedMultiplier], keputusan C9) supaya
     * fullscreen preview dan pemanggil lama tidak berubah perilaku.
     * Export MP4 dari ExportActivity selalu mengisi 15/30/60.
     */
    val targetDurationSec: Int = 0,
    val showStats: Boolean = true,
    val showRoute: Boolean = true,
    val showSpeed: Boolean = true,
    val showElevation: Boolean = true,
    val showLogo: Boolean = true
) {
    enum class Aspect { VERTICAL_9_16, HORIZONTAL_16_9 }
    enum class MapStyle { MAP_2D, CINEMATIC, FLYOVER_3D }

    /** Durasi MP4 akhir: target tetap 15/30/60 dtk bila dipilih, else mode lama. */
    fun outputDurationMs(rideDurationMs: Long): Long =
        if (targetDurationSec > 0) targetDurationSec.coerceIn(5, 120) * 1_000L
        else realTimeDurationMs(rideDurationMs, speedMultiplier)

    /**
     * Kecepatan replay setara untuk preview (badge + fullscreen preview yang
     * masih berbasis speedMultiplier 1..10). Untuk ride sangat panjang ini
     * mentok di 10x sehingga preview fullscreen bisa lebih lama dari video
     * hasil export — export sendiri selalu tepat [targetDurationSec].
     */
    fun previewSpeedMultiplier(rideDurationMs: Long): Int {
        if (targetDurationSec <= 0) return speedMultiplier.coerceIn(1, 10)
        val ratio = rideDurationMs.coerceAtLeast(1_000L).toDouble() / (targetDurationSec * 1_000.0)
        return kotlin.math.ceil(ratio).toInt().coerceIn(1, 10)
    }

    companion object {
        /** Pilihan durasi flyover yang ditawarkan UI (desain §2). */
        val DURATION_CHOICES_SEC = intArrayOf(15, 30, 60)

        /**
         * C9 — SATU sumber durasi real-time untuk fullscreen preview
         * (ReplayPreviewView, bila `realTimePlayback=true`) DAN export MP4
         * mode lama. 1x = waktu aktivitas asli, jadi durasi = durasi ride /
         * kecepatan (2x = setengah, 10x = sepersepuluh). Minimal 1 detik.
         * Sejak v3.4.0 export MP4 memakai [targetDurationSec] 15/30/60
         * (desain §2, menggantikan 1x asli); fungsi ini tetap untuk preview
         * dan pemanggil yang tidak memilih durasi target.
         */
        fun realTimeDurationMs(rideDurationMs: Long, speedMultiplier: Int): Long {
            val speed = speedMultiplier.coerceIn(1, 10)
            return (rideDurationMs.coerceAtLeast(1_000L) / speed).coerceAtLeast(1_000L)
        }
    }
}
