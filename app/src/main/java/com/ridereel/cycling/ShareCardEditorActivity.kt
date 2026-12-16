package com.ridereel.cycling

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import com.ridereel.cycling.databinding.ActivityShareCardEditorBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class ShareCardEditorActivity : AppCompatActivity() {
    private lateinit var binding: ActivityShareCardEditorBinding
    private var ride: RideRecord? = null
    private var updatingScale = false
    private var saving = false
    private var shareAfterSave = false

    // Encode PNG 1080x1920 + tulis MediaStore itu kerja IO/CPU berat;
    // dulu semua jalan di UI thread dari click listener (freeze/ANR dan
    // exception apa pun = crash karena tidak ada try/catch).
    private val worker = Executors.newSingleThreadExecutor()

    // Android 8/9 (API 26-28, minSdk app ini): simpan ke Pictures publik
    // butuh WRITE_EXTERNAL_STORAGE runtime. Editor dulu tidak pernah
    // memintanya (hanya ExportActivity yang minta), jadi di API <29 save
    // selalu EACCES -> crash. Android 10+ tidak butuh izin apa pun untuk
    // insert MediaStore sendiri, jadi jangan minta di sana.
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) savePng(shareAfterSave) else Toast.makeText(this, "Izin storage dibutuhkan untuk Android 8/9", Toast.LENGTH_LONG).show()
    }

    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        // BUG LAMA: decodeStream ukuran penuh di UI thread. Foto kamera
        // modern (mis. 50MP) = bitmap ~200MB -> OOM/freeze/crash saat
        // memilih foto, dan orientasi EXIF diabaikan (foto portrait
        // tampil miring di PNG). Sekarang: sampling maks ~2048px +
        // rotasi EXIF, di background thread.
        worker.execute {
            val bitmap = runCatching { decodePhotoSampled(uri) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmap?.takeIf { !it.isRecycled }?.recycle()
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    Toast.makeText(this, "Foto tidak bisa dibuka", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                binding.editorView.setPhoto(bitmap)
                setBackgroundMode(ShareCardEditorView.BackgroundMode.PHOTO)
                binding.togglePhoto.isChecked = true
                selectElement(ShareCardEditorView.Element.PHOTO)
                binding.btnPhoto.text = "FOTO"
            }
        }
    }

    private fun decodePhotoSampled(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) sample *= 2
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val orientation = runCatching {
            contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return decoded
        }
        return try {
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } catch (_: Throwable) {
            decoded
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShareCardEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)

        ride = intent.getStringExtra(EXTRA_RIDE_ID)?.let { RideStore.byId(this, it) } ?: RideStore.latest(this)
        val r = ride
        if (r != null) {
            // BUG LAMA: kalau decode logo null, setContent tidak pernah
            // dipanggil -> preview/export kosong tapi toast tetap
            // "PNG tersimpan". Pasang ride apa pun hasil decode logo.
            val logo = runCatching { BitmapFactory.decodeResource(resources, R.drawable.sic_logo_share) }.getOrNull()
            binding.editorView.setContent(r, logo)
        }

        binding.btnBack.setOnClickListener { finish() }

        binding.btnPhoto.setOnClickListener {
            if (binding.editorView.hasPhoto()) {
                setBackgroundMode(ShareCardEditorView.BackgroundMode.PHOTO)
                selectElement(ShareCardEditorView.Element.PHOTO)
            } else picker.launch("image/*")
        }
        binding.btnPhoto.setOnLongClickListener {
            picker.launch("image/*")
            true
        }
        binding.btnRoute.setOnClickListener { selectElement(ShareCardEditorView.Element.ROUTE) }
        binding.btnStats.setOnClickListener { selectElement(ShareCardEditorView.Element.STATS) }
        binding.btnTitle.setOnClickListener { selectElement(ShareCardEditorView.Element.TITLE) }
        binding.btnLogo.setOnClickListener { selectElement(ShareCardEditorView.Element.LOGO) }

        val templateButtons = listOf(
            binding.tplVMinimal to ShareCardEditorView.Template.VERTICAL_MINIMAL,
            binding.tplVClassic to ShareCardEditorView.Template.VERTICAL_CLASSIC,
            binding.tplVCustom to ShareCardEditorView.Template.VERTICAL_CUSTOM,
            binding.tplHMinimal to ShareCardEditorView.Template.HORIZONTAL_MINIMAL,
            binding.tplHClassic to ShareCardEditorView.Template.HORIZONTAL_CLASSIC,
            binding.tplHCustom to ShareCardEditorView.Template.HORIZONTAL_CUSTOM
        )
        templateButtons.forEach { (button, template) ->
            button.setOnClickListener { applyTemplate(template, button) }
        }
        binding.modeTransparent.setOnClickListener {
            setBackgroundMode(ShareCardEditorView.BackgroundMode.TRANSPARENT)
        }
        binding.modePhoto.setOnClickListener {
            if (binding.editorView.hasPhoto()) {
                setBackgroundMode(ShareCardEditorView.BackgroundMode.PHOTO)
            } else {
                picker.launch("image/*")
            }
        }
        binding.modeMap.setOnClickListener {
            setBackgroundMode(ShareCardEditorView.BackgroundMode.MAP)
        }
        setBackgroundMode(ShareCardEditorView.BackgroundMode.TRANSPARENT)

        binding.btnResetLayout.setOnClickListener {
            binding.editorView.resetCurrentTemplate()
            selectElement(binding.editorView.selectedElement)
            updateTemplateInfo()
            Toast.makeText(this, "Layout dikembalikan ke template", Toast.LENGTH_SHORT).show()
        }

        binding.togglePhoto.setOnCheckedChangeListener { _, v ->
            binding.editorView.showPhoto = v
            if (v && binding.editorView.hasPhoto()) {
                setBackgroundMode(ShareCardEditorView.BackgroundMode.PHOTO)
            } else if (!v && binding.editorView.backgroundMode == ShareCardEditorView.BackgroundMode.PHOTO) {
                setBackgroundMode(ShareCardEditorView.BackgroundMode.TRANSPARENT)
            }
        }
        binding.toggleLogo.setOnCheckedChangeListener { _, v -> binding.editorView.showLogo = v }
        binding.toggleRoute.setOnCheckedChangeListener { _, v -> binding.editorView.showRoute = v }
        binding.toggleTitle.setOnCheckedChangeListener { _, v -> binding.editorView.showTitle = v }
        binding.toggleStats.setOnCheckedChangeListener { _, v -> binding.editorView.showStats = v }

        binding.elementScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingScale) return
                val percent = 45 + progress
                binding.editorView.setSelectedScalePercent(percent)
                binding.txtScaleValue.text = "$percent%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        selectElement(ShareCardEditorView.Element.PHOTO)
        applyTemplate(ShareCardEditorView.Template.VERTICAL_CLASSIC, binding.tplVClassic)

        binding.btnSave.setOnClickListener { requestSave(share = false) }
        binding.btnShare.setOnClickListener { requestSave(share = true) }
    }

    private fun requestSave(share: Boolean) {
        if (ride == null) {
            Toast.makeText(this, "Belum ada aktivitas", Toast.LENGTH_SHORT).show()
            return
        }
        if (saving) return
        shareAfterSave = share
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            savePng(share)
        }
    }

    private fun setBackgroundMode(mode: ShareCardEditorView.BackgroundMode) {
        binding.editorView.backgroundMode = mode
        listOf(
            binding.modeTransparent to ShareCardEditorView.BackgroundMode.TRANSPARENT,
            binding.modePhoto to ShareCardEditorView.BackgroundMode.PHOTO,
            binding.modeMap to ShareCardEditorView.BackgroundMode.MAP
        ).forEach { (chip, m) ->
            chip.setBackgroundResource(if (m == mode) R.drawable.card_outline_orange else R.drawable.card_dark_soft)
        }
        updateTemplateInfo()
    }

    private fun savePng(share: Boolean = false) {
        val r = ride ?: return
        if (saving) return
        saving = true
        binding.btnSave.isEnabled = false
        binding.btnShare.isEnabled = false
        // render() tetap di UI thread: ia memakai Paint/state yang sama
        // dengan onDraw, jadi tidak aman dipindah ke background. Yang
        // berat (encode PNG + MediaStore) yang dipindah ke worker.
        val bitmap = try {
            binding.editorView.render()
        } catch (t: Throwable) {
            saving = false
            binding.btnSave.isEnabled = true
            binding.btnShare.isEnabled = true
            Toast.makeText(this, "PNG gagal dibuat: ${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            return
        }
        val modeName = binding.editorView.backgroundMode.name
        val orientation = if (binding.editorView.isVerticalTemplate()) "V" else "H"
        // Milidetik: nama lama presisi detik, save dua kali dalam detik
        // yang sama bertabrakan (overwrite di legacy / rename di MediaStore).
        val name = "SIC_STICKER_${modeName}_${orientation}_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}.png"
        val appContext = applicationContext
        worker.execute {
            var failure: Throwable? = null
            var savedUri: Uri? = null
            try {
                savedUri = MediaGallerySaver.savePng(appContext, bitmap, name)
            } catch (t: Throwable) {
                failure = t
            } finally {
                // BUG LAMA: recycle setelah savePng tanpa try/finally;
                // savePng throw = bitmap bocor + crash tanpa pesan.
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            runOnUiThread {
                saving = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.btnSave.isEnabled = true
                binding.btnShare.isEnabled = true
                val error = failure
                val uri = savedUri
                if (error != null || uri == null) {
                    Toast.makeText(this, "PNG gagal disimpan: ${error?.message ?: error?.javaClass?.simpleName ?: "uri kosong"}", Toast.LENGTH_LONG).show()
                } else if (share) {
                    // Bagikan FILE gambarnya (bukan teks): Uri MediaStore
                    // langsung, Uri file legacy lewat FileProvider
                    // (file_paths.xml mencakup Pictures/SIC_CYCLING).
                    sharePngFile(uri)
                } else {
                    Toast.makeText(this, "PNG tersimpan di Gallery", Toast.LENGTH_LONG).show()
                    startActivity(Intent(this, ExportResultActivity::class.java).apply {
                        putExtra(ExportResultActivity.EXTRA_RIDE_ID, r.id)
                        putExtra(ExportResultActivity.EXTRA_IS_VIDEO, false)
                        putExtra(ExportResultActivity.EXTRA_MEDIA_URI, uri.toString())
                    })
                }
            }
        }
    }

    private fun sharePngFile(rawUri: Uri) {
        val mediaUri = if (rawUri.scheme == "file") {
            runCatching {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", File(rawUri.path!!))
            }.getOrNull()
        } else rawUri
        if (mediaUri == null) {
            Toast.makeText(this, "PNG tersimpan, tapi tidak bisa dibagikan", Toast.LENGTH_LONG).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, mediaUri)
            clipData = android.content.ClipData.newRawUri("S.I.C SPORT", mediaUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Bagikan stiker"))
    }

    override fun onDestroy() {
        // shutdown() (bukan shutdownNow): save yang sedang jalan tetap
        // selesai menulis file; callback UI-nya sudah dijaga isDestroyed.
        worker.shutdown()
        super.onDestroy()
    }

    private fun selectElement(element: ShareCardEditorView.Element) {
        binding.editorView.selectedElement = element
        binding.txtScaleLabel.text = when (element) {
            ShareCardEditorView.Element.PHOTO -> "Zoom Foto"
            ShareCardEditorView.Element.LOGO -> "Ukuran Logo"
            ShareCardEditorView.Element.TITLE -> "Ukuran Judul"
            ShareCardEditorView.Element.STATS -> "Ukuran Stat"
            ShareCardEditorView.Element.ROUTE -> "Ukuran Rute"
        }
        val percent = binding.editorView.selectedScalePercent().coerceIn(45, 155)
        updatingScale = true
        binding.elementScale.progress = percent - 45
        binding.txtScaleValue.text = "$percent%"
        updatingScale = false
    }

    private fun applyTemplate(template: ShareCardEditorView.Template, selected: TextView) {
        binding.editorView.applyTemplate(template)
        listOf(
            binding.tplVMinimal, binding.tplVClassic, binding.tplVCustom,
            binding.tplHMinimal, binding.tplHClassic, binding.tplHCustom
        ).forEach {
            it.setBackgroundResource(if (it === selected) R.drawable.card_outline_orange else R.drawable.card_dark_soft)
        }
        selectElement(binding.editorView.selectedElement)
        updateTemplateInfo()
    }

    private fun updateTemplateInfo() {
        val vertical = binding.editorView.isVerticalTemplate()
        val mode = when (binding.editorView.backgroundMode) {
            ShareCardEditorView.BackgroundMode.TRANSPARENT -> "Transparan"
            ShareCardEditorView.BackgroundMode.PHOTO -> "Di atas foto"
            ShareCardEditorView.BackgroundMode.MAP -> "Peta"
        }
        binding.txtTemplateInfo.text = if (vertical) {
            "$mode • Vertical 9:16 • 1080×1920"
        } else {
            "$mode • Horizontal 16:9 • 1920×1080"
        }
    }

    companion object { const val EXTRA_RIDE_ID = "share_ride_id" }
}
