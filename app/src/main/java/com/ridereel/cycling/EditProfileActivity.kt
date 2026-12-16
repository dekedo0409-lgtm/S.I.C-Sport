package com.ridereel.cycling

import android.graphics.Bitmap
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityEditProfileBinding
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Edit Profil (S.I.C SPORT UI v2): foto dari galeri, nama, bio/kota,
 * nama sepeda (GearStore), target mingguan km (WeeklyGoalStore —
 * field lain di store itu dipertahankan via copy()).
 *
 * Perubahan foto bersifat pending sampai tombol Simpan ditekan,
 * jadi Batal benar-benar membatalkan semuanya.
 */
class EditProfileActivity : AppCompatActivity() {
    private lateinit var binding: ActivityEditProfileBinding
    private val worker = Executors.newSingleThreadExecutor()

    /** Bitmap foto baru yang belum disimpan (null = tidak ada perubahan foto). */
    private var pendingPhoto: Bitmap? = null
    /** True bila user menekan Hapus Foto dan belum menyimpan. */
    private var pendingPhotoRemoval = false
    private var saving = false

    // GetContent tidak butuh izin storage: user memilih sendiri dari galeri.
    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        worker.execute {
            val bitmap = ProfileStore.decodeSquareBitmap(this, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmap?.takeIf { !it.isRecycled }?.recycle()
                    return@runOnUiThread
                }
                if (bitmap == null) {
                    Toast.makeText(this, "Foto tidak bisa dibuka", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                pendingPhoto?.takeIf { !it.isRecycled }?.recycle()
                pendingPhoto = bitmap
                pendingPhotoRemoval = false
                renderAvatarPreview()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.editProfileScroll, 2)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnCancelEdit.setOnClickListener { finish() }
        binding.avatarContainer.setOnClickListener { pickPhoto() }
        binding.btnChangePhoto.setOnClickListener { pickPhoto() }
        binding.btnRemovePhoto.setOnClickListener {
            pendingPhoto?.takeIf { !it.isRecycled }?.recycle()
            pendingPhoto = null
            pendingPhotoRemoval = true
            renderAvatarPreview()
        }
        binding.btnSaveProfile.setOnClickListener { save() }

        // Inisial avatar mengikuti nama yang sedang diketik (bila tanpa foto).
        binding.inputName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                binding.txtAvatarInitial.text =
                    ProfileStore.initial(s?.toString().orEmpty().ifBlank { ProfileStore.DEFAULT_NAME })
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        runCatching { prefill() }.onFailure {
            android.util.Log.e("EditProfileActivity", "prefill gagal", it)
            // Form tetap bisa dipakai dengan default aman.
            if (binding.inputName.text.isNullOrBlank()) {
                binding.inputName.setText(ProfileStore.DEFAULT_NAME)
            }
            if (binding.inputWeeklyTarget.text.isNullOrBlank()) {
                binding.inputWeeklyTarget.setText("100")
            }
            renderAvatarPreview()
        }
    }

    override fun onDestroy() {
        pendingPhoto?.takeIf { !it.isRecycled }?.recycle()
        pendingPhoto = null
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun pickPhoto() {
        runCatching { photoPicker.launch("image/*") }.onFailure {
            android.util.Log.e("EditProfileActivity", "buka galeri gagal", it)
            Toast.makeText(this, "Galeri tidak bisa dibuka", Toast.LENGTH_SHORT).show()
        }
    }

    private fun prefill() {
        val profile = ProfileStore.load(this)
        binding.inputName.setText(profile.name)
        binding.inputBio.setText(profile.bio)
        binding.inputGear.setText(runCatching { GearStore.bikeName(this) }
            .getOrDefault(GearStore.DEFAULT_BIKE_NAME))
        val goals = runCatching { WeeklyGoalStore.load(this) }
            .getOrDefault(WeeklyGoalStore.Goals())
        binding.inputWeeklyTarget.setText(formatKm(goals.distanceKm))
        renderAvatarPreview()
    }

    private fun renderAvatarPreview() {
        val name = binding.inputName.text?.toString().orEmpty()
            .ifBlank { ProfileStore.DEFAULT_NAME }
        val hasPhoto = when {
            pendingPhoto != null ->
                ProfileStore.bindAvatarBitmap(
                    binding.imgAvatar, binding.txtAvatarInitial, pendingPhoto, name
                )
            pendingPhotoRemoval ->
                ProfileStore.bindAvatarBitmap(
                    binding.imgAvatar, binding.txtAvatarInitial, null, name
                )
            else -> runCatching {
                ProfileStore.bindAvatar(this, binding.imgAvatar, binding.txtAvatarInitial, name)
            }.getOrDefault(false)
        }
        binding.btnRemovePhoto.visibility = if (hasPhoto) View.VISIBLE else View.GONE
        binding.btnChangePhoto.text = if (hasPhoto) "Ganti Foto" else "Tambah Foto"
    }

    private fun save() {
        if (saving) return
        val name = binding.inputName.text?.toString().orEmpty().trim()
        if (name.isBlank()) {
            binding.inputName.error = "Nama tidak boleh kosong"
            binding.inputName.requestFocus()
            Toast.makeText(this, "Nama tidak boleh kosong", Toast.LENGTH_SHORT).show()
            return
        }
        val targetKm = binding.inputWeeklyTarget.text?.toString()
            ?.trim()?.replace(',', '.')?.toFloatOrNull()
        if (targetKm == null || targetKm <= 0f || !targetKm.isFinite()) {
            binding.inputWeeklyTarget.error = "Target harus lebih dari 0 km"
            binding.inputWeeklyTarget.requestFocus()
            Toast.makeText(this, "Target mingguan harus lebih dari 0 km", Toast.LENGTH_SHORT).show()
            return
        }
        val bio = binding.inputBio.text?.toString().orEmpty()
        val gear = binding.inputGear.text?.toString().orEmpty()
        val photoToSave = pendingPhoto
        val removePhoto = pendingPhotoRemoval

        saving = true
        binding.btnSaveProfile.isEnabled = false
        binding.btnSaveProfile.text = "Menyimpan…"
        worker.execute {
            // Tulis foto (file) di background; sisanya SharedPreferences ringan.
            val photoOk = when {
                photoToSave != null -> ProfileStore.savePhotoBitmap(this, photoToSave)
                removePhoto -> { ProfileStore.deletePhoto(this); true }
                else -> true
            }
            val saved = runCatching {
                ProfileStore.save(this, name, bio)
                GearStore.saveBikeName(this, gear)
                // Pertahankan activityCount/elevationM/activeMinutes yang sudah ada.
                val current = WeeklyGoalStore.load(this)
                WeeklyGoalStore.save(this, current.copy(distanceKm = targetKm))
                true
            }.onFailure {
                android.util.Log.e("EditProfileActivity", "simpan profil gagal", it)
            }.getOrDefault(false)

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                saving = false
                binding.btnSaveProfile.isEnabled = true
                binding.btnSaveProfile.text = "Simpan"
                when {
                    saved && photoOk -> {
                        Toast.makeText(this, "Profil disimpan", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    saved -> Toast.makeText(
                        this, "Profil disimpan, tapi foto gagal disimpan", Toast.LENGTH_LONG
                    ).show().also { finish() }
                    else -> Toast.makeText(
                        this, "Profil gagal disimpan, coba lagi", Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /** 100f -> "100", 75.5f -> "75.5" (tanpa nol ekor). */
    private fun formatKm(km: Float): String =
        if (km % 1f == 0f) km.toInt().toString()
        else String.format(Locale.US, "%.2f", km).trimEnd('0').trimEnd('.')
}
