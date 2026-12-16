package com.ridereel.cycling

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.ridereel.cycling.databinding.ActivityExportResultBinding
import java.io.File

class ExportResultActivity : AppCompatActivity() {
    private lateinit var binding: ActivityExportResultBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExportResultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)

        val rideId = intent.getStringExtra(EXTRA_RIDE_ID)
        val ride = rideId?.let { RideStore.byId(this, it) } ?: RideStore.latest(this)
        val isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)
        binding.resultType.text = if (isVideo) "Video Flyover (MP4)" else "Stiker PNG"
        binding.resultTitle.text = if (isVideo) "Video Berhasil Diekspor!" else "PNG Berhasil Disimpan!"
        binding.resultSubtitle.text = if (isVideo) "Video siap dibagikan ke Story/Reels." else "Stiker siap ditempel di Story/foto."
        if (ride != null) {
            binding.resultStats.text = "%.2f km   •   %s   •   %.0f m".format(
                ride.distanceM / 1000.0,
                Formatters.duration(ride.activeDurationMs),
                ride.elevationGainM
            )
            binding.resultRoute.setRide(ride)
        }
        binding.btnResultBack.setOnClickListener { finish() }
        binding.btnResultHome.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
            finish()
        }
        binding.btnResultShare.setOnClickListener {
            // Bagikan file hasil export-nya (PNG/MP4), bukan teks saja.
            // Uri MediaStore (Android 10+) bisa langsung dibagikan dengan
            // FLAG_GRANT_READ_URI_PERMISSION; Uri file legacy (API 26-28)
            // harus lewat FileProvider agar tidak FileUriExposedException.
            val rawUri = intent.getStringExtra(EXTRA_MEDIA_URI)?.let { Uri.parse(it) }
            val mediaUri = rawUri?.let { uri ->
                if (uri.scheme == "file") {
                    runCatching {
                        FileProvider.getUriForFile(this, "$packageName.fileprovider", File(uri.path!!))
                    }.getOrNull()
                } else uri
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                if (mediaUri != null) {
                    type = if (isVideo) "video/mp4" else "image/png"
                    putExtra(Intent.EXTRA_STREAM, mediaUri)
                    // ClipData + grant: sebagian app penerima hanya membaca
                    // izin dari ClipData intent chooser.
                    clipData = android.content.ClipData.newRawUri("S.I.C SPORT", mediaUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    type = "text/plain"
                }
                putExtra(Intent.EXTRA_TEXT, "S.I.C SPORT • ${binding.resultStats.text}")
            }
            startActivity(Intent.createChooser(send, "Bagikan aktivitas"))
        }
    }

    companion object {
        const val EXTRA_RIDE_ID = "result_ride_id"
        const val EXTRA_IS_VIDEO = "result_is_video"
        const val EXTRA_MEDIA_URI = "result_media_uri"
    }
}
