package com.ridereel.cycling

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

object MediaGallerySaver {
    private const val FOLDER = "SIC_CYCLING"

    fun savePng(context: Context, bitmap: Bitmap, displayName: String): Uri {
        // Bitmap recycled / kosong: compress akan gagal/throw tanpa pesan
        // yang jelas. Android 10+ (termasuk 13+/targetSdk 35) TIDAK butuh
        // WRITE_EXTERNAL_STORAGE untuk insert MediaStore milik sendiri;
        // izin itu hanya untuk jalur legacy API 26-28 di bawah, dan yang
        // memintanya adalah activity pemanggil.
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
            "Bitmap PNG tidak valid (recycled/kosong)"
        }
        val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { "SIC_SHARE.png" }
            .let { if (it.endsWith(".png", ignoreCase = true)) it else "$it.png" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$FOLDER")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Tidak bisa membuat file PNG di Gallery")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        error("Gagal encode PNG")
                    }
                } ?: error("Tidak bisa membuka output PNG")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                // BUG LAMA: hasil update diabaikan. Kalau 0 baris, file
                // tertinggal IS_PENDING=1 = tidak pernah muncul di Gallery
                // padahal pemanggil menampilkan toast sukses.
                if (resolver.update(uri, values, null, null) <= 0) {
                    error("PNG gagal diterbitkan ke Gallery (IS_PENDING)")
                }
                uri
            } catch (t: Throwable) {
                // runCatching: delete yang ikut throw tidak boleh menutupi
                // error aslinya.
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                FOLDER
            )
            // BUG LAMA: hasil mkdirs() diabaikan, kegagalan baru meledak
            // sebagai FileNotFoundException yang tidak menjelaskan apa-apa.
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                error("Tidak bisa membuat folder Pictures/$FOLDER")
            }
            val file = File(dir, safeName)
            try {
                FileOutputStream(file).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        error("Gagal encode PNG")
                    }
                }
            } catch (t: Throwable) {
                // Jangan tinggalkan PNG parsial/rusak di Gallery.
                runCatching { file.delete() }
                throw t
            }
            scan(context, file, "image/png")
            Uri.fromFile(file)
        }
    }

    fun saveMp4(context: Context, source: File, displayName: String): Uri {
        require(source.exists() && source.length() > 0) { "File MP4 sementara tidak ditemukan" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Tidak bisa membuat file MP4 di Gallery")
            try {
                val copied = resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(source).use { input -> input.copyTo(out) }
                } ?: error("Tidak bisa membuka output MP4")
                // Salinan terpotong (storage penuh di tengah copy) tidak
                // boleh diterbitkan sebagai video "berhasil".
                check(copied == source.length()) {
                    "Salinan MP4 tidak utuh: $copied dari ${source.length()} byte"
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                // Hasil update dulu tidak dicek: bila 0 baris, file tetap
                // IS_PENDING=1 = tidak terlihat di Gallery, padahal UI
                // melaporkan sukses. Anggap gagal supaya entri pending
                // dibersihkan di catch dan user diberi tahu.
                check(resolver.update(uri, values, null, null) > 0) {
                    "Gagal menerbitkan MP4 ke Gallery"
                }
                uri
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                FOLDER
            ).apply { mkdirs() }
            // Nama sama (export ulang ride+opsi yang sama; stamp berasal
            // dari waktu mulai ride) dulu menimpa video lama diam-diam di
            // jalur legacy. Beri akhiran unik, seperti MediaStore di Q+.
            var file = File(dir, displayName)
            if (file.exists()) {
                val base = displayName.substringBeforeLast('.', displayName)
                val ext = displayName.substringAfterLast('.', "mp4")
                var n = 1
                do {
                    file = File(dir, "${base}_$n.$ext")
                    n++
                } while (file.exists())
            }
            val copied = FileInputStream(source).use { input ->
                FileOutputStream(file).use { out -> input.copyTo(out) }
            }
            check(copied == source.length()) {
                "Salinan MP4 tidak utuh: $copied dari ${source.length()} byte"
            }
            scan(context, file, "video/mp4")
            Uri.fromFile(file)
        }
    }

    private fun scan(context: Context, file: File, mime: String) {
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(mime),
            null
        )
    }
}
