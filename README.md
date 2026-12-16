# S.I.C SPORT

Aplikasi Android pencatat olahraga bersepeda & lari berbasis GPS, terinspirasi
pengalaman Strava tetapi **sepenuhnya lokal/offline** — tanpa akun, tanpa server,
tanpa feed teman. Semua data aktivitas tersimpan di HP kamu sendiri.

Versi saat ini: **3.4.3** (`versionCode 62`, package `com.ridereel.cycling`,
minSdk 26 / Android 8.0, targetSdk 35).

> Catatan: screenshot dan aset gambar biner belum ikut ter-push lewat jalur teks; APK tersedia di halaman Releases bila sudah diunggah.

## Fitur

- **Rekam GPS** bersepeda/lari dengan auto-pause, peta live, izin lokasi runtime
  yang jelas, dan foreground service tipe lokasi.
- **Beranda** fresh sporty: ring target mingguan, progress olahraga & kalori,
  catatan olahraga, pusat data (detak jantung, kalori, elevasi, langkah),
  feed kartu aktivitas dengan peta rute oranye + Kudos lokal.
- **Aktivitas & Detail**: splits per km, rekor personal lokal, profil elevasi,
  export GPX (bisa diimpor ke Strava asli).
- **Target & Kalender Olahraga**: target mingguan, kalender bulanan, streak hari aktif.
- **Profil custom**: foto dari galeri, nama, bio/kota, gear sepeda, target mingguan.
- **Sensor BLE**: heart rate & cadence.
- **Route planner** dan target mingguan.
- **Peta mirip Strava**: basemap standar terang muted + mode satelit, rute oranye
  outline putih, tombol layer Satelit/Standar.
- **Replay flyover 3D**: tombol play oranye di Detail membuka replay rute peta
  miring 3D, kamera mengejar penanda, rute tergambar progresif, overlay
  3 statistik hidup, kontrol jeda/scrubber/kecepatan 1x–10x.
- **Export stiker PNG transparan** 1080×1920, 5 varian layout: rute+statistik,
  KM splits, pill statistik, kartu hari, rute miring. Bisa di atas foto, dibagikan
  sebagai gambar asli.
- **Export video flyover** MP4 durasi pilihan 15/30/60 detik, 9:16 / 16:9.

## Unduh APK

APK siap install (`SIC_SPORT_v343.apk`) diunggah manual di halaman **Releases** repo ini bila tersedia; file APK biner tidak ikut ter-push bersama source teks.

Catatan install: APK ditandatangani kunci debug. Bila sebelumnya kamu memasang
versi dengan kunci berbeda, Android menolak install menimpa — backup data dulu,
uninstall versi lama, baru install yang baru.

## Cara build dari source

Prasyarat: JDK 17, Android SDK platform 35, Gradle 8.9
(Android Gradle Plugin 8.7.3, Kotlin 2.2.10).

```bash
# Buka folder ini di Android Studio, atau dari terminal:
gradle :app:assembleDebug
# APK hasil build: app/build/outputs/apk/debug/
```

Repo ini belum menyertakan `gradlew`/`gradle-wrapper.jar`; gunakan Gradle 8.9
yang terpasang atau buka proyek di Android Studio (wrapper akan dibuat otomatis).

## Atribusi peta & lisensi data

- Data peta © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors (ODbL).
- Style vektor: [OpenFreeMap](https://openfreemap.org/) © OpenFreeMap © OpenMapTiles.
- Citra satelit: EOX Sentinel-2 cloudless 2016, CC BY 4.0
  (© [EOX IT Services](https://s2maps.eu/)).
- Peta membutuhkan tile online/cache; offline murni memakai fallback grid.
  Terrain 3D asli dan satelit resolusi tinggi ala Strava tidak tersedia offline.

S.I.C SPORT adalah proyek independen, tidak berafiliasi dengan Strava.
Tidak ada aset Strava/Mapbox yang disalin.

## Lisensi

Kode sumber dirilis dengan lisensi [MIT](LICENSE). Atribusi data peta di atas
tetap berlaku untuk data petanya masing-masing.
