package com.ridereel.cycling

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

object UiInsets {
    fun applyTop(view: View, extraDp: Int = 8) {
        val density = view.resources.displayMetrics.density
        val extra = (extraDp * density).toInt()
        val initialLeft = view.paddingLeft
        val initialTop = view.paddingTop
        val initialRight = view.paddingRight
        val initialBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            v.setPadding(initialLeft, initialTop + bars.top + extra, initialRight, initialBottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /** targetSdk 35 = edge-to-edge wajib: bottom nav harus diberi padding
     *  setinggi gesture/navigation bar supaya tidak tertutup & konten di
     *  atasnya tidak terpotong. */
    fun applyBottom(view: View) {
        val initialBottom = view.paddingBottom
        val initialHeight = view.layoutParams?.height ?: 0
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            // Nav tinggi tetap (74dp): padding saja menyempitkan isi dan
            // gesture bar tetap menumpuk. Tumbuhkan tinggi nav sebesar
            // inset supaya isi nav utuh di atas gesture bar, dan ScrollView
            // yang ter-constraint ke atas nav ikut naik.
            if (initialHeight > 0) {
                val lp = v.layoutParams
                lp.height = initialHeight + bars.bottom
                v.layoutParams = lp
            }
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, initialBottom + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    /** Layar tanpa bottom nav: inset atas (status bar) + bawah
     *  (gesture/navigation bar) dalam satu listener, karena listener
     *  kedua pada view yang sama akan menimpa yang pertama. */
    fun applyTopAndBottom(view: View, extraDp: Int = 8) {
        val density = view.resources.displayMetrics.density
        val extra = (extraDp * density).toInt()
        val extraBottom = (24 * density).toInt()
        val initialLeft = view.paddingLeft
        val initialTop = view.paddingTop
        val initialRight = view.paddingRight
        val initialBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val status = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(initialLeft, initialTop + status.top + extra, initialRight,
                initialBottom + nav.bottom + extraBottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }
}
