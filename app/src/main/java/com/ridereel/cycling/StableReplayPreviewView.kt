package com.ridereel.cycling

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.max

/**
 * Lightweight live preview that uses the exact same renderer as MP4 export.
 * This keeps aspect ratio, map style and route motion consistent between preview and export.
 */
class StableReplayPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // C3 — struktur ticker IDENTIK dengan ReplayPreviewView (Handler 33 ms
    // + wall clock), jadi perubahan yang sama diterapkan di sini: frame
    // callback selaras vsync + jam monotonik (SystemClock.uptimeMillis).
    // Dilepas di pause()/stop()/onDetachedFromWindow() supaya tidak bocor.
    private val choreographer = Choreographer.getInstance()
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var ride: RideRecord? = null
    private var logo: Bitmap? = null
    private var options: ReplayExportOptions = ReplayExportOptions()
    private var buffer: Bitmap? = null
    private var bufferCanvas: Canvas? = null
    private var playing = false
    private var progress = 0f
    private var playbackStartMs = 0L
    private var playbackStartProgress = 0f

    var onProgressChanged: ((Float) -> Unit)? = null
    var onPlayingChanged: ((Boolean) -> Unit)? = null
    var onSampleChanged: ((TelemetrySampler.Sample, Long) -> Unit)? = null
    var onMapTap: (() -> Unit)? = null

    private val frameCallback: Choreographer.FrameCallback = Choreographer.FrameCallback {
        if (!playing) return@FrameCallback
        val elapsed = SystemClock.uptimeMillis() - playbackStartMs
        val duration = previewDurationMs()
        progress = (playbackStartProgress + elapsed.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        onProgressChanged?.invoke(progress)
        notifySample()
        invalidate()
        if (progress >= 1f) {
            playing = false
            onPlayingChanged?.invoke(false)
        } else {
            choreographer.postFrameCallback(frameCallback)
        }
    }

    fun setReplay(ride: RideRecord, logo: Bitmap, options: ReplayExportOptions) {
        this.ride = ride
        this.logo = logo
        this.options = options
        ensureBuffer(force = true)
        invalidate()
    }

    fun updateOptions(options: ReplayExportOptions) {
        this.options = options
        ensureBuffer(force = true)
        invalidate()
    }

    fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        if (playing) {
            playbackStartProgress = progress
            playbackStartMs = SystemClock.uptimeMillis()
        }
        onProgressChanged?.invoke(progress)
        notifySample()
        invalidate()
    }

    fun getProgress(): Float = progress
    fun isPlaying(): Boolean = playing

    fun play() {
        if (ride == null || logo == null) return
        // C12 — guard yang sama seperti ReplayPreviewView.play(): ride yang
        // tidak bisa diputar tidak dijalankan (penolakan + pesan di Activity).
        if (ride?.isPlayableForReplay() == false) return
        if (progress >= 1f) progress = 0f
        playing = true
        playbackStartProgress = progress
        playbackStartMs = SystemClock.uptimeMillis()
        choreographer.removeFrameCallback(frameCallback)
        choreographer.postFrameCallback(frameCallback)
        onPlayingChanged?.invoke(true)
    }

    fun pause() {
        if (!playing) return
        playing = false
        choreographer.removeFrameCallback(frameCallback)
        onPlayingChanged?.invoke(false)
    }

    fun toggle() {
        if (playing) pause() else play()
    }

    fun stop() {
        playing = false
        choreographer.removeFrameCallback(frameCallback)
        progress = 0f
        invalidate()
        onPlayingChanged?.invoke(false)
    }

    override fun onDetachedFromWindow() {
        choreographer.removeFrameCallback(frameCallback)
        playing = false
        buffer?.recycle()
        buffer = null
        bufferCanvas = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val r = ride
        val l = logo
        if (r == null || l == null || r.points.size < 2) {
            drawPaint.color = Color.WHITE
            drawPaint.textSize = 34f
            drawPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("Rute belum tersedia", width / 2f, height / 2f, drawPaint)
            return
        }

        ensureBuffer(force = false)
        val b = buffer ?: return
        val bc = bufferCanvas ?: return
        val sourceMs = (r.activeDurationMs * progress.toDouble()).toLong().coerceIn(0L, r.activeDurationMs)
        StableExportFrameRenderer.drawAtTime(
            canvas = bc,
            width = b.width,
            height = b.height,
            ride = r,
            logo = l,
            sourceMs = sourceMs,
            options = options
        )

        val target = fitRect(b.width.toFloat(), b.height.toFloat(), width.toFloat(), height.toFloat())
        canvas.drawBitmap(b, null, target, drawPaint)
    }

    private fun ensureBuffer(force: Boolean) {
        val (w, h) = when (options.aspect) {
            ReplayExportOptions.Aspect.VERTICAL_9_16 -> 360 to 640
            ReplayExportOptions.Aspect.HORIZONTAL_16_9 -> 640 to 360
        }
        val old = buffer
        if (!force && old != null && old.width == w && old.height == h) return
        old?.recycle()
        buffer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bufferCanvas = Canvas(buffer!!)
    }

    /**
     * C9 — preview kecil ini SENGAJA memakai klip singkat (60/30/12/6 dtk),
     * bukan durasi real-time: ia cuplikan share-friendly di kartu Export,
     * bukan pemutaran penuh. Fullscreen preview dan export MP4 memakai SATU
     * sumber durasi real-time yang sama
     * (`ReplayExportOptions.realTimeDurationMs`: durasi ride / kecepatan).
     * Jangan "menyamakan" fungsi ini dengan export tanpa keputusan Edo.
     */
    fun previewDurationMs(): Long = when (options.speedMultiplier.coerceIn(1, 10)) {
        1 -> 60_000L
        2 -> 30_000L
        5 -> 12_000L
        else -> 6_000L
    }


    fun resumeMap() = Unit
    fun pauseMap() = Unit

    private fun notifySample() {
        val r = ride ?: return
        val sourceMs = (r.activeDurationMs * progress.toDouble()).toLong().coerceIn(0L, r.activeDurationMs)
        onSampleChanged?.invoke(TelemetrySampler.sample(r, sourceMs), sourceMs)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onMapTap?.invoke()
        return true
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP) performClick()
        return true
    }

    private fun fitRect(srcW: Float, srcH: Float, dstW: Float, dstH: Float): RectF {
        val scale = max(dstW / srcW, dstH / srcH)
        val w = srcW * scale
        val h = srcH * scale
        val left = (dstW - w) / 2f
        val top = (dstH - h) / 2f
        return RectF(left, top, left + w, top + h)
    }
}
