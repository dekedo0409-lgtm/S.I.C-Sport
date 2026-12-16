package com.ridereel.cycling

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.ridereel.cycling.databinding.ActivityRoutePlannerBinding
import org.osmdroid.util.GeoPoint

class RoutePlannerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRoutePlannerBinding
    private val points = mutableListOf<GeoPoint>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRoutePlannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.routeRoot, 4)

        val saved = PlannedRouteStore.load(this)
        if (saved.isNotEmpty()) {
            points += saved
            redraw(fit = true)
        } else {
            centerOnUser()
        }

        // A normal tap adds a waypoint. Pan, pinch zoom and fling remain handled by the real map.
        binding.routeMap.setOnMapTapListener { lat, lng ->
            points += GeoPoint(lat, lng)
            redraw(fit = false)
        }

        binding.btnRouteBack.setOnClickListener { finish() }
        binding.btnUndoRoute.setOnClickListener {
            if (points.isNotEmpty()) points.removeAt(points.lastIndex)
            redraw(fit = false)
        }
        binding.btnClearRoute.setOnClickListener {
            points.clear()
            PlannedRouteStore.clear(this)
            redraw(fit = false)
        }
        binding.btnSaveRoute.setOnClickListener {
            if (points.size < 2) {
                Toast.makeText(this, "Tambahkan minimal 2 titik rute", Toast.LENGTH_SHORT).show()
            } else {
                PlannedRouteStore.save(this, points)
                Toast.makeText(this, "Rute tersimpan", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun centerOnUser() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        LocationServices.getFusedLocationProviderClient(this).lastLocation.addOnSuccessListener { l ->
            if (l != null) {
                binding.routeMap.setCurrentLocation(l.latitude, l.longitude)
                binding.routeMap.recenter(16.8)
            }
        }
    }

    private fun redraw(fit: Boolean) {
        binding.routeMap.setCustomPoints(points.map { it.latitude to it.longitude })
        if (fit && points.isNotEmpty()) binding.routeMap.fitRoute(points)
        binding.routeDistance.text = "%.2f km • %d titik".format(totalDistanceM(points) / 1000.0, points.size)
    }

    private fun totalDistanceM(p: List<GeoPoint>): Double {
        var d = 0.0
        for (i in 1 until p.size) d += p[i - 1].distanceToAsDouble(p[i])
        return d
    }

    override fun onResume() {
        super.onResume()
        binding.routeMap.onResume()
    }

    override fun onPause() {
        binding.routeMap.onPause()
        super.onPause()
    }

    // B3: MapView.onDetach() — hentikan tile thread + lepas tile provider
    // (lihat TrackingActivity.onDestroy untuk penjelasan).
    override fun onDestroy() {
        if (::binding.isInitialized) binding.routeMap.onDetach()
        super.onDestroy()
    }
}
