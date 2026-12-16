package com.ridereel.cycling

import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.ridereel.cycling.databinding.ActivityRoutineBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RoutineActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRoutineBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRoutineBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiInsets.applyTopAndBottom(binding.root, 0)
        binding.btnBack.setOnClickListener { finish() }
        render()
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        binding.routineDate.text = SimpleDateFormat("EEEE, dd MMM yyyy", Locale.getDefault()).format(Date())
        binding.routineList.removeAllViews()
        RoutineStore.defaults.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(18.dp, 14.dp, 10.dp, 14.dp)
                background = androidx.core.content.ContextCompat.getDrawable(this@RoutineActivity, R.drawable.card_dark_soft)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 10.dp }
            }
            val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            text.addView(TextView(this).apply { this.text = item.title; setTextColor(Color.WHITE); textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD) })
            text.addView(TextView(this).apply { this.text = item.subtitle; setTextColor(Color.rgb(160,160,165)); textSize = 12f; setPadding(0,4.dp,0,0) })
            card.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(CheckBox(this).apply {
                isChecked = RoutineStore.isDone(this@RoutineActivity, item.id)
                buttonTintList = android.content.res.ColorStateList.valueOf(Color.rgb(255, 98, 26))
                setOnCheckedChangeListener { _, checked -> RoutineStore.setDone(this@RoutineActivity, item.id, checked); renderProgress() }
            })
            binding.routineList.addView(card)
        }
        renderProgress()
    }

    private fun renderProgress() {
        val done = RoutineStore.doneCount(this)
        val total = RoutineStore.defaults.size
        binding.routineProgress.max = total
        binding.routineProgress.progress = done
        binding.routineProgressText.text = "$done dari $total selesai"
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()
}
