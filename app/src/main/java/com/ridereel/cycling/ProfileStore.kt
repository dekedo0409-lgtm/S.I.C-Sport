package com.ridereel.cycling

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.media.ExifInterface
import android.net.Uri
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream

/**
 * Profil custom S.I.C SPORT (offline, lokal saja).
 *
 * Nama + bio/kota + path foto disimpan di SharedPreferences; file foto
 * sendiri disimpan di filesDir internal (tidak butuh izin storage).
 * Foto dari galeri di-decode sampled (maks [MAX_PHOTO_PX]px), dirotasi
 * sesuai EXIF, lalu di-crop persegi tengah sebelum disimpan sebagai JPEG.
 *
 * Semua baca dibungkus runCatching: data lama/rusak tidak boleh
 * menjatuhkan layar Profil/Beranda (Profil pernah crash di HP Edo).
 */
object ProfileStore {
    private const val PREFS = "sic_profile"
    private const val KEY_NAME = "name"
    private const val KEY_BIO = "bio"
    private const val KEY_PHOTO_PATH = "photo_path"
    private const val PHOTO_FILE_NAME = "profile_photo.jpg"

    const val DEFAULT_NAME = "Edo"
    const val DEFAULT_BIO = "Cyclist • Creator • Explorer"
    const val MAX_NAME_LENGTH = 60
    const val MAX_BIO_LENGTH = 120
    const val MAX_PHOTO_PX = 1024

    data class Profile(
        val name: String = DEFAULT_NAME,
        val bio: String = DEFAULT_BIO,
        val photoPath: String? = null
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Baca profil; kegagalan apa pun kembali ke default yang aman. */
    fun load(context: Context): Profile = runCatching {
        val p = prefs(context)
        val name = p.getString(KEY_NAME, null)?.trim().orEmpty()
        // Bio boleh sengaja dikosongkan user: default hanya bila belum pernah disimpan.
        val bio = p.getString(KEY_BIO, null)?.trim() ?: DEFAULT_BIO
        val photoPath = p.getString(KEY_PHOTO_PATH, null)?.trim()?.ifBlank { null }
        Profile(
            name = name.ifBlank { DEFAULT_NAME },
            bio = bio,
            photoPath = photoPath
        )
    }.getOrElse {
        android.util.Log.e("ProfileStore", "load gagal, pakai default", it)
        Profile()
    }

    /** Simpan nama + bio. Nama kosong kembali ke default (validasi UI tetap menolak kosong). */
    fun save(context: Context, name: String, bio: String): Profile {
        val cleanedName = name.trim().take(MAX_NAME_LENGTH).ifBlank { DEFAULT_NAME }
        val cleanedBio = bio.trim().take(MAX_BIO_LENGTH)
        runCatching {
            prefs(context).edit()
                .putString(KEY_NAME, cleanedName)
                .putString(KEY_BIO, cleanedBio)
                .apply()
        }.onFailure { android.util.Log.e("ProfileStore", "save gagal", it) }
        return load(context)
    }

    /** Inisial untuk avatar tanpa foto: huruf/angka pertama nama, kapital. */
    fun initial(name: String): String =
        name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

    // ---------------------------------------------------------------- foto

    private fun photoFile(context: Context): File = File(context.filesDir, PHOTO_FILE_NAME)

    /** Path foto tersimpan bila file-nya benar-benar ada, selain itu null. */
    fun existingPhotoPath(context: Context): String? = runCatching {
        val path = load(context).photoPath ?: return@runCatching null
        val file = File(path)
        if (file.isFile && file.length() > 0L) path else null
    }.getOrNull()

    fun hasPhoto(context: Context): Boolean = existingPhotoPath(context) != null

    /**
     * Decode foto galeri: sampled, rotasi EXIF, crop persegi tengah,
     * sisi maks [MAX_PHOTO_PX]px. Panggil dari background thread.
     * Mengembalikan null bila foto tidak bisa dibuka.
     */
    fun decodeSquareBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_PHOTO_PX) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null

        val oriented = applyExifOrientation(context, uri, decoded)
        val square = cropCenterSquare(oriented)
        if (square !== oriented && !oriented.isRecycled) oriented.recycle()
        val scaled = scaleDownToMax(square, MAX_PHOTO_PX)
        if (scaled !== square && !square.isRecycled) square.recycle()
        scaled
    }.onFailure {
        android.util.Log.e("ProfileStore", "decode foto gagal", it)
    }.getOrNull()

    /** Tulis bitmap persegi ke filesDir + simpan path-nya. Panggil dari background thread. */
    fun savePhotoBitmap(context: Context, bitmap: Bitmap): Boolean = runCatching {
        val target = photoFile(context)
        val tmp = File(context.filesDir, "$PHOTO_FILE_NAME.tmp")
        FileOutputStream(tmp).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                error("compress JPEG gagal")
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        prefs(context).edit().putString(KEY_PHOTO_PATH, target.absolutePath).apply()
        true
    }.onFailure {
        android.util.Log.e("ProfileStore", "simpan foto gagal", it)
    }.getOrDefault(false)

    /** Jalan pintas decode + simpan sekaligus. Panggil dari background thread. */
    fun savePhotoFromUri(context: Context, uri: Uri): Boolean {
        val bitmap = decodeSquareBitmap(context, uri) ?: return false
        val ok = savePhotoBitmap(context, bitmap)
        if (!bitmap.isRecycled) bitmap.recycle()
        return ok
    }

    /** Hapus file foto + path-nya. Aman dipanggil walau belum ada foto. */
    fun deletePhoto(context: Context) {
        runCatching {
            load(context).photoPath?.let { File(it).delete() }
            photoFile(context).delete()
            prefs(context).edit().remove(KEY_PHOTO_PATH).apply()
        }.onFailure { android.util.Log.e("ProfileStore", "hapus foto gagal", it) }
    }

    /**
     * Baca foto tersimpan sebagai bitmap, decode sampled ke maks [maxPx]px
     * (avatar kecil tidak perlu 1024px). Null bila tidak ada foto/rusak.
     */
    fun loadPhotoBitmap(context: Context, maxPx: Int = 512): Bitmap? = runCatching {
        val path = existingPhotoPath(context) ?: return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.onFailure {
        android.util.Log.e("ProfileStore", "baca foto gagal", it)
    }.getOrNull()

    // ------------------------------------------------------------- avatar UI

    /** Bitmap lingkaran (center-crop) untuk avatar. */
    fun circularBitmap(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val scale = size.toFloat() / minOf(source.width, source.height)
                val dx = (size - source.width * scale) / 2f
                val dy = (size - source.height * scale) / 2f
                setLocalMatrix(Matrix().apply { setScale(scale, scale); postTranslate(dx, dy) })
            }
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        return output
    }

    /**
     * Tampilkan avatar dari store: foto lingkaran bila ada, selain itu
     * inisial nama. Mengembalikan true bila foto yang tampil.
     * Tidak pernah melempar — kegagalan jatuh ke inisial.
     */
    fun bindAvatar(
        context: Context,
        image: ImageView,
        initialView: TextView,
        name: String,
        maxPx: Int = 512
    ): Boolean {
        val bitmap = loadPhotoBitmap(context, maxPx)
        val shown = bindAvatarBitmap(image, initialView, bitmap, name)
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        return shown
    }

    /** Sama seperti [bindAvatar] tapi dari bitmap yang sudah di tangan (preview editor). */
    fun bindAvatarBitmap(
        image: ImageView,
        initialView: TextView,
        bitmap: Bitmap?,
        name: String
    ): Boolean {
        initialView.text = initial(name)
        val circular = bitmap?.takeIf { !it.isRecycled }?.let {
            runCatching { circularBitmap(it) }.getOrNull()
        }
        return if (circular != null) {
            image.setImageBitmap(circular)
            image.visibility = View.VISIBLE
            initialView.visibility = View.GONE
            true
        } else {
            image.setImageDrawable(null)
            image.visibility = View.GONE
            initialView.visibility = View.VISIBLE
            false
        }
    }

    // --------------------------------------------------------------- internal

    private fun applyExifOrientation(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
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
            else -> return bitmap
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap && !bitmap.isRecycled) bitmap.recycle()
            rotated
        }.getOrDefault(bitmap)
    }

    private fun cropCenterSquare(bitmap: Bitmap): Bitmap {
        val side = minOf(bitmap.width, bitmap.height)
        if (side <= 0 || (bitmap.width == side && bitmap.height == side)) return bitmap
        val x = (bitmap.width - side) / 2
        val y = (bitmap.height - side) / 2
        return runCatching { Bitmap.createBitmap(bitmap, x, y, side, side) }
            .getOrDefault(bitmap)
    }

    private fun scaleDownToMax(bitmap: Bitmap, maxPx: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxPx) return bitmap
        val scale = maxPx.toFloat() / longest
        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bitmap, w, h, true) }
            .getOrDefault(bitmap)
    }
}
