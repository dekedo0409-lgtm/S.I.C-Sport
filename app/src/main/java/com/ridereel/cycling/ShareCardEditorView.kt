package com.ridereel.cycling

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * WYSIWYG photo/transparent overlay editor.
 *
 * v3.1.0 rules:
 * - six templates: 3 vertical + 3 horizontal
 * - preview and exported bitmap share this exact renderer
 * - logo is the compact S.I.C + SHARE • INSPIRE • CONNECT asset
 * - no permanent black panel in the exported PNG
 * - route is clean white with an orange endpoint, no thick black outline
 */
class ShareCardEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Element { PHOTO, LOGO, TITLE, STATS, ROUTE }

    /** Mode latar stiker (desain §3): transparan / di atas foto / kartu peta. */
    enum class BackgroundMode { TRANSPARENT, PHOTO, MAP }
    enum class Template {
        VERTICAL_MINIMAL,
        VERTICAL_CLASSIC,
        VERTICAL_CUSTOM,
        HORIZONTAL_MINIMAL,
        HORIZONTAL_CLASSIC,
        HORIZONTAL_CUSTOM
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var ride: RideRecord? = null
    private var logo: Bitmap? = null
    private var photo: Bitmap? = null
    private var template = Template.VERTICAL_CLASSIC

    var selectedElement: Element = Element.PHOTO
        set(value) { field = value; invalidate() }

    var showPhoto = true; set(v) { field = v; invalidate() }
    var showLogo = true; set(v) { field = v; invalidate() }
    var showTitle = true; set(v) { field = v; invalidate() }
    var showStats = true; set(v) { field = v; invalidate() }
    var showRoute = true; set(v) { field = v; invalidate() }

    var backgroundMode: BackgroundMode = BackgroundMode.TRANSPARENT
        set(v) { field = v; invalidate() }

    private val pos = mutableMapOf<Element, PointF>()
    private val scale = mutableMapOf<Element, Float>()

    init { applyTemplate(Template.VERTICAL_CLASSIC) }

    // Logo boleh null (decode resource gagal): ride tetap harus terpasang,
    // kalau tidak export menghasilkan PNG kosong tapi dilaporkan sukses.
    fun setContent(ride: RideRecord, logo: Bitmap?) {
        this.ride = ride
        this.logo = logo
        invalidate()
    }

    fun setPhoto(bitmap: Bitmap?) {
        photo?.takeIf { it !== bitmap && !it.isRecycled }?.recycle()
        photo = bitmap
        showPhoto = bitmap != null
        selectedElement = Element.PHOTO
        invalidate()
    }

    fun hasPhoto(): Boolean = photo != null && photo?.isRecycled == false

    fun currentTemplate(): Template = template
    fun isVerticalTemplate(): Boolean = template.name.startsWith("VERTICAL")

    fun outputSize(): Pair<Int, Int> = if (isVerticalTemplate()) 1080 to 1920 else 1920 to 1080

    fun applyTemplate(value: Template) {
        template = value
        when (value) {
            Template.VERTICAL_MINIMAL -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.50f, .085f)
                pos[Element.TITLE] = PointF(.50f, .17f)
                pos[Element.STATS] = PointF(.50f, .38f)
                pos[Element.ROUTE] = PointF(.50f, .74f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .82f
                scale[Element.TITLE] = .78f
                scale[Element.STATS] = .90f
                scale[Element.ROUTE] = .82f
            }
            Template.VERTICAL_CLASSIC -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.50f, .075f)
                pos[Element.TITLE] = PointF(.50f, .15f)
                pos[Element.STATS] = PointF(.50f, .30f)
                pos[Element.ROUTE] = PointF(.50f, .68f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .78f
                scale[Element.TITLE] = .72f
                scale[Element.STATS] = .88f
                scale[Element.ROUTE] = .90f
            }
            Template.VERTICAL_CUSTOM -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.23f, .075f)
                pos[Element.TITLE] = PointF(.23f, .155f)
                pos[Element.STATS] = PointF(.36f, .34f)
                pos[Element.ROUTE] = PointF(.66f, .60f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .68f
                scale[Element.TITLE] = .68f
                scale[Element.STATS] = .88f
                scale[Element.ROUTE] = .74f
            }
            Template.HORIZONTAL_MINIMAL -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.16f, .13f)
                pos[Element.TITLE] = PointF(.17f, .25f)
                pos[Element.STATS] = PointF(.37f, .56f)
                pos[Element.ROUTE] = PointF(.79f, .52f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .62f
                scale[Element.TITLE] = .72f
                scale[Element.STATS] = .88f
                scale[Element.ROUTE] = .72f
            }
            Template.HORIZONTAL_CLASSIC -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.50f, .10f)
                pos[Element.TITLE] = PointF(.50f, .21f)
                pos[Element.STATS] = PointF(.42f, .46f)
                pos[Element.ROUTE] = PointF(.80f, .58f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .60f
                scale[Element.TITLE] = .66f
                scale[Element.STATS] = .82f
                scale[Element.ROUTE] = .68f
            }
            Template.HORIZONTAL_CUSTOM -> {
                pos[Element.PHOTO] = PointF(.50f, .50f)
                pos[Element.LOGO] = PointF(.14f, .18f)
                pos[Element.TITLE] = PointF(.14f, .30f)
                pos[Element.STATS] = PointF(.51f, .57f)
                pos[Element.ROUTE] = PointF(.88f, .55f)
                scale[Element.PHOTO] = 1.0f
                scale[Element.LOGO] = .54f
                scale[Element.TITLE] = .62f
                scale[Element.STATS] = .72f
                scale[Element.ROUTE] = .54f
            }
        }
        invalidate()
    }

    fun resetCurrentTemplate() = applyTemplate(template)

    fun selectedScalePercent(): Int = ((scale[selectedElement] ?: 1f) * 100f).toInt()

    fun setSelectedScalePercent(percent: Int) {
        scale[selectedElement] = (percent / 100f).coerceIn(.45f, 1.55f)
        invalidate()
    }

    fun render(): Bitmap {
        val (w, h) = outputSize()
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.TRANSPARENT)
        drawCard(Canvas(b), w.toFloat(), h.toFloat(), false)
        return b
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_DOWN && event.action != MotionEvent.ACTION_MOVE) return true
        val box = previewContentRect(width.toFloat(), height.toFloat())
        if (!box.contains(event.x, event.y)) return true
        val nx = ((event.x - box.left) / box.width()).coerceIn(.03f, .97f)
        val ny = ((event.y - box.top) / box.height()).coerceIn(.03f, .97f)
        pos[selectedElement] = PointF(nx, ny)
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val box = previewContentRect(width.toFloat(), height.toFloat())

        p.style = Paint.Style.FILL
        p.color = Color.rgb(13, 13, 15)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)

        // Subtle editor-stage frame. It is NOT exported.
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(1f, resources.displayMetrics.density)
        p.color = Color.rgb(48, 48, 52)
        canvas.drawRect(box, p)
        p.style = Paint.Style.FILL

        val (dw, dh) = outputSize()
        val sx = box.width() / dw.toFloat()
        val sy = box.height() / dh.toFloat()
        canvas.save()
        canvas.translate(box.left, box.top)
        canvas.scale(sx, sy)
        drawCard(canvas, dw.toFloat(), dh.toFloat(), true)
        canvas.restore()
    }

    private fun previewContentRect(vw: Float, vh: Float): RectF {
        val (dw, dh) = outputSize()
        val designRatio = dw.toFloat() / dh.toFloat()
        val viewRatio = vw / vh.coerceAtLeast(1f)
        return if (viewRatio > designRatio) {
            val w = vh * designRatio
            RectF((vw - w) / 2f, 0f, (vw + w) / 2f, vh)
        } else {
            val h = vw / designRatio
            RectF(0f, (vh - h) / 2f, vw, (vh + h) / 2f)
        }
    }

    private fun drawCard(c: Canvas, w: Float, h: Float, editor: Boolean) {
        val hasPhoto = backgroundMode == BackgroundMode.PHOTO &&
            showPhoto && photo != null && photo?.isRecycled == false
        if (backgroundMode == BackgroundMode.MAP) {
            drawMapCard(c, w, h)
        } else if (hasPhoto) {
            drawFullBleedPhoto(c, w, h)
            // Readability gradients only; no opaque panels.
            p.shader = LinearGradient(0f, 0f, 0f, h * .32f, Color.argb(135, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h * .34f, p)
            p.shader = LinearGradient(0f, h * .60f, 0f, h, Color.TRANSPARENT, Color.argb(150, 0, 0, 0), Shader.TileMode.CLAMP)
            c.drawRect(0f, h * .56f, w, h, p)
            p.shader = null
        } else if (editor) {
            drawEditorBackdrop(c, w, h)
        }

        if (showRoute) drawRoute(c, w, h)
        if (showLogo) drawLogo(c, w, h)
        if (showTitle) drawTitle(c, w, h)
        if (showStats) drawStats(c, w, h)
        if (showTitle) drawDate(c, w, h)
        if (showLogo) drawWordmark(c, w, h)
        if (editor) drawSelection(c, w, h)
    }

    /** Kartu peta offline (#111111 + grid), ikut ter-export pada mode MAP. */
    private fun drawMapCard(c: Canvas, w: Float, h: Float) {
        val card = RectF(w * .035f, h * .03f, w * .965f, h * .97f)
        val radius = w * .045f
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, card.top, 0f, card.bottom,
            Color.rgb(27, 27, 30), Color.rgb(17, 17, 17), Shader.TileMode.CLAMP)
        c.drawRoundRect(card, radius, radius, p)
        p.shader = null
        val save = c.save()
        c.clipPath(Path().apply { addRoundRect(card, radius, radius, Path.Direction.CW) })
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(1f, w * .0016f)
        p.color = Color.argb(36, 255, 255, 255)
        val step = w * .11f
        var gx = card.left
        while (gx < card.right) { c.drawLine(gx, card.top, gx, card.bottom, p); gx += step }
        var gy = card.top
        while (gy < card.bottom) { c.drawLine(card.left, gy, card.right, gy, p); gy += step }
        c.restoreToCount(save)
        p.style = Paint.Style.FILL
    }

    /** Wordmark kecil di bawah (desain §3), di atas zona aman bawah. */
    private fun drawWordmark(c: Canvas, w: Float, h: Float) {
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        p.color = Color.WHITE
        p.letterSpacing = .22f
        p.textSize = min(w, h) * .030f
        p.setShadowLayer(min(w, h) * .004f, 0f, min(w, h) * .002f, Color.argb(170, 0, 0, 0))
        c.drawText("S.I.C SPORT", w / 2f, h * .955f, p)
        p.clearShadowLayer()
        p.letterSpacing = 0f
    }

    private fun drawEditorBackdrop(c: Canvas, w: Float, h: Float) {
        p.style = Paint.Style.FILL
        p.color = Color.rgb(18, 18, 20)
        c.drawRect(0f, 0f, w, h, p)
        val grid = max(36f, min(w, h) * .045f)
        p.color = Color.rgb(23, 23, 26)
        var y = 0f
        var row = 0
        while (y < h) {
            var x = 0f
            var col = 0
            while (x < w) {
                if ((row + col) % 2 == 0) c.drawRect(x, y, min(x + grid, w), min(y + grid, h), p)
                x += grid
                col++
            }
            y += grid
            row++
        }
    }

    private fun drawFullBleedPhoto(c: Canvas, w: Float, h: Float) {
        val bmp = photo?.takeIf { !it.isRecycled } ?: return
        val q = pos[Element.PHOTO] ?: PointF(.5f, .5f)
        val zoom = (scale[Element.PHOTO] ?: 1f).coerceIn(.45f, 1.55f)
        val targetRatio = w / h
        val srcRatio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
        var cropW: Float
        var cropH: Float
        if (srcRatio > targetRatio) {
            cropH = bmp.height.toFloat()
            cropW = cropH * targetRatio
        } else {
            cropW = bmp.width.toFloat()
            cropH = cropW / targetRatio
        }
        cropW /= zoom
        cropH /= zoom
        // BUG LAMA: zoom < 1 (slider foto 45-99%) membuat crop lebih besar
        // dari foto itu sendiri, lalu coerceIn(crop/2, ukuran-crop/2)
        // dipanggil dengan min > max -> IllegalArgumentException, app crash
        // di onDraw/preview maupun saat render export. Sekarang crop
        // dibatasi ke ukuran foto dan rect tujuan diperkecil proporsional
        // (foto tampil lebih kecil, sisanya transparan/backdrop editor).
        var dstW = w
        var dstH = h
        if (cropW > bmp.width || cropH > bmp.height) {
            val fit = min(bmp.width / cropW, bmp.height / cropH)
            cropW *= fit
            cropH *= fit
            dstW = w * fit
            dstH = h * fit
        }
        cropW = cropW.coerceAtMost(bmp.width.toFloat())
        cropH = cropH.coerceAtMost(bmp.height.toFloat())
        val cx = (q.x * bmp.width).coerceIn(cropW / 2f, max(cropW / 2f, bmp.width - cropW / 2f))
        val cy = (q.y * bmp.height).coerceIn(cropH / 2f, max(cropH / 2f, bmp.height - cropH / 2f))
        val srcLeft = (cx - cropW / 2f).toInt().coerceIn(0, bmp.width - 1)
        val srcTop = (cy - cropH / 2f).toInt().coerceIn(0, bmp.height - 1)
        val src = Rect(
            srcLeft,
            srcTop,
            (cx + cropW / 2f).toInt().coerceIn(srcLeft + 1, bmp.width),
            (cy + cropH / 2f).toInt().coerceIn(srcTop + 1, bmp.height)
        )
        val dstLeft = (w - dstW) / 2f
        val dstTop = (h - dstH) / 2f
        c.drawBitmap(bmp, src, RectF(dstLeft, dstTop, dstLeft + dstW, dstTop + dstH), p)
    }

    private fun drawLogo(c: Canvas, w: Float, h: Float) {
        // drawBitmap bitmap recycled = RuntimeException; lewati saja.
        val bmp = logo?.takeIf { !it.isRecycled } ?: return
        val q = pos[Element.LOGO] ?: PointF(.5f, .08f)
        val s = scale[Element.LOGO] ?: 1f
        val maxW = if (isVerticalTemplate()) w * .43f * s else w * .24f * s
        val maxH = if (isVerticalTemplate()) h * .09f * s else h * .13f * s
        val k = min(maxW / bmp.width.toFloat(), maxH / bmp.height.toFloat())
        val bw = bmp.width * k
        val bh = bmp.height * k
        p.alpha = 255
        c.drawBitmap(bmp, null, RectF(q.x * w - bw / 2f, q.y * h - bh / 2f, q.x * w + bw / 2f, q.y * h + bh / 2f), p)
    }

    private fun drawTitle(c: Canvas, w: Float, h: Float) {
        val r = ride ?: return
        val q = pos[Element.TITLE] ?: PointF(.5f, .16f)
        val s = scale[Element.TITLE] ?: 1f
        val hour = java.util.Calendar.getInstance().apply { timeInMillis = r.startedAtMs }.get(java.util.Calendar.HOUR_OF_DAY)
        val dayPart = when (hour) { in 4..10 -> "Pagi"; in 11..14 -> "Siang"; in 15..18 -> "Sore"; else -> "Malam" }
        val title = if (r.activityType == RideRecord.ACTIVITY_RUNNING) "Lari $dayPart" else "Bersepeda $dayPart"
        p.typeface = Typeface.DEFAULT_BOLD
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.textSize = min(w, h) * .035f * s
        p.setShadowLayer(min(w, h) * .006f, 0f, min(w, h) * .002f, Color.argb(170, 0, 0, 0))
        c.drawText(title, q.x * w, q.y * h, p)
        p.clearShadowLayer()
    }

    private data class Metric(val label: String, val value: String)

    // v3.4.0 (desain §3): 3 statistik besar ala Strava di baris utama
    // (jarak / waktu / pace lari atau kecepatan sepeda), sisanya baris kecil.
    private fun metrics(r: RideRecord): List<Metric> {
        val running = r.activityType == RideRecord.ACTIVITY_RUNNING
        return listOf(
            Metric("JARAK", "%.2f km".format(r.distanceM / 1000.0)),
            Metric("WAKTU", shortDuration(r.activeDurationMs)),
            if (running) Metric("PACE", paceText(r))
            else Metric("KECEPATAN", "%.1f km/j".format(r.avgSpeedKmh)),
            Metric("ELEVASI", "%.0f m".format(r.elevationGainM)),
            Metric("KEC. MAKS", "%.1f km/j".format(r.maxSpeedKmh)),
            Metric("ELEVASI MAKS", "%.0f m".format(maxElevation(r)))
        )
    }

    private fun paceText(r: RideRecord): String {
        val km = r.distanceM / 1000.0
        if (km <= 0.01 || r.activeDurationMs <= 0L) return "--'--\"/km"
        val secPerKm = (r.activeDurationMs / 1000.0 / km).toLong()
        return "%d'%02d\"/km".format(secPerKm / 60, secPerKm % 60)
    }

    private fun drawStats(c: Canvas, w: Float, h: Float) {
        val r = ride ?: return
        val q = pos[Element.STATS] ?: PointF(.5f, .32f)
        val s = scale[Element.STATS] ?: 1f
        val m = metrics(r)
        when (template) {
            Template.VERTICAL_MINIMAL -> drawVerticalMinimal(c, w, h, q, s, m)
            Template.VERTICAL_CLASSIC -> drawVerticalClassic(c, w, h, q, s, m)
            Template.VERTICAL_CUSTOM -> drawVerticalCustom(c, w, h, q, s, m)
            Template.HORIZONTAL_MINIMAL -> drawHorizontalMinimal(c, w, h, q, s, m)
            Template.HORIZONTAL_CLASSIC -> drawHorizontalClassic(c, w, h, q, s, m)
            Template.HORIZONTAL_CUSTOM -> drawHorizontalCustom(c, w, h, q, s, m)
        }
    }

    private fun drawVerticalMinimal(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        drawMetric(c, w, h, q.x, q.y - .035f, m[0], s * 1.22f, hero = true)
        drawOrangeRule(c, w * .39f, h * (q.y + .055f), w * .61f, h * (q.y + .055f), w)
        drawMetric(c, w, h, .35f, q.y + .13f, m[1], s * .90f)
        drawMetric(c, w, h, .65f, q.y + .13f, m[2], s * .90f)
        drawMetric(c, w, h, .20f, q.y + .25f, m[3], s * .69f)
        drawMetric(c, w, h, .50f, q.y + .25f, m[4], s * .69f)
        drawMetric(c, w, h, .80f, q.y + .25f, m[5], s * .69f)
    }

    private fun drawVerticalClassic(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        val xs = floatArrayOf(.18f, .50f, .82f)
        for (i in 0..2) drawMetric(c, w, h, xs[i], q.y, m[i], s * .82f, hero = i == 0)
        drawOrangeRule(c, w * .10f, h * (q.y + .095f), w * .90f, h * (q.y + .095f), w)
        for (i in 0..2) drawMetric(c, w, h, xs[i], q.y + .16f, m[i + 3], s * .66f)
    }

    private fun drawVerticalCustom(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        drawMetric(c, w, h, q.x, q.y, m[0], s * 1.32f, hero = true)
        drawMetric(c, w, h, q.x - .18f, q.y + .14f, m[1], s * .78f)
        drawMetric(c, w, h, q.x + .18f, q.y + .14f, m[2], s * .78f)
        drawOrangeRule(c, w * (q.x - .24f), h * (q.y + .22f), w * (q.x + .24f), h * (q.y + .22f), w)
        drawMetric(c, w, h, q.x - .22f, q.y + .29f, m[3], s * .62f)
        drawMetric(c, w, h, q.x, q.y + .29f, m[4], s * .62f)
        drawMetric(c, w, h, q.x + .22f, q.y + .29f, m[5], s * .62f)
    }

    private fun drawHorizontalMinimal(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        drawMetric(c, w, h, q.x - .18f, q.y - .05f, m[0], s * 1.30f, hero = true)
        val startX = q.x - .28f
        for (i in 1..5) {
            drawMetric(c, w, h, startX + (i - 1) * .14f, q.y + .20f, m[i], s * .49f)
        }
    }

    private fun drawHorizontalClassic(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        val xs = floatArrayOf(q.x - .25f, q.x, q.x + .25f)
        for (i in 0..2) drawMetric(c, w, h, xs[i], q.y - .08f, m[i], s * .72f, hero = i == 0)
        drawOrangeRule(c, w * (q.x - .35f), h * (q.y + .06f), w * (q.x + .35f), h * (q.y + .06f), w)
        for (i in 0..2) drawMetric(c, w, h, xs[i], q.y + .20f, m[i + 3], s * .58f)
    }

    private fun drawHorizontalCustom(c: Canvas, w: Float, h: Float, q: PointF, s: Float, m: List<Metric>) {
        val left = q.x - .34f
        val step = .135f
        for (i in 0..5) drawMetric(c, w, h, left + i * step, q.y, m[i], s * if (i == 0) .60f else .47f, hero = i == 0)
    }

    private fun drawMetric(c: Canvas, w: Float, h: Float, xN: Float, yN: Float, metric: Metric, s: Float, hero: Boolean = false) {
        val base = min(w, h)
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        p.color = Color.argb(232, 255, 255, 255)
        p.letterSpacing = .16f
        p.textSize = base * (if (hero) .026f else .020f) * s
        p.setShadowLayer(base * .004f, 0f, base * .002f, Color.argb(180, 0, 0, 0))
        c.drawText(metric.label, xN * w, yN * h, p)
        p.letterSpacing = 0f
        p.typeface = Typeface.DEFAULT_BOLD
        p.color = Color.WHITE
        val valueSize = base * (if (hero) .082f else .052f) * s
        p.textSize = valueSize.coerceAtMost(w * .095f)
        c.drawText(metric.value, xN * w, yN * h + base * .072f * s, p)
        p.clearShadowLayer()
    }

    private fun drawOrangeRule(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, w: Float) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(2f, w * .0035f)
        p.strokeCap = Paint.Cap.ROUND
        p.color = Color.rgb(255, 102, 0)
        c.drawLine(x1, y1, x2, y2, p)
        p.style = Paint.Style.FILL
    }

    private fun drawRoute(c: Canvas, w: Float, h: Float) {
        val r = ride ?: return
        val pts = r.points.filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
        if (pts.size < 2) return
        val q = pos[Element.ROUTE] ?: PointF(.5f, .7f)
        val s = scale[Element.ROUTE] ?: 1f
        val minLat = pts.minOf { it.lat }
        val maxLat = pts.maxOf { it.lat }
        val minLng = pts.minOf { it.lng }
        val maxLng = pts.maxOf { it.lng }
        val rw = if (isVerticalTemplate()) w * .82f * s else w * .30f * s
        val rh = if (isVerticalTemplate()) h * .34f * s else h * .60f * s
        val cosLat = kotlin.math.cos(Math.toRadians((minLat + maxLat) / 2.0)).coerceAtLeast(0.2)
        val lngRange = ((maxLng - minLng) * cosLat).coerceAtLeast(1e-8)
        val latRange = (maxLat - minLat).coerceAtLeast(1e-8)
        val fit = min(rw / lngRange.toFloat(), rh / latRange.toFloat())
        val routeW = lngRange.toFloat() * fit
        val routeH = latRange.toFloat() * fit
        val left = q.x * w - routeW / 2f
        val top = q.y * h - routeH / 2f
        fun x(lng: Double) = left + (((lng - minLng) * cosLat).toFloat() * fit)
        fun y(lat: Double) = top + routeH - ((lat - minLat).toFloat() * fit)
        val path = Path().apply {
            moveTo(x(pts.first().lng), y(pts.first().lat))
            for (i in 1 until pts.size) lineTo(x(pts[i].lng), y(pts[i].lat))
        }
        val base = min(w, h)
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeCap = Paint.Cap.ROUND
        // Stiker Strava: bayangan lembut + outline putih + inti oranye #FC4C02.
        p.color = Color.argb(110, 0, 0, 0)
        p.strokeWidth = max(6f, base * .034f)
        c.drawPath(path, p)
        p.color = Color.WHITE
        p.strokeWidth = max(5f, base * .027f)
        c.drawPath(path, p)
        p.color = Color.rgb(252, 76, 2)
        p.strokeWidth = max(3.5f, base * .018f)
        c.drawPath(path, p)
        p.style = Paint.Style.FILL
        val dot = max(9f, base * .016f)
        p.color = Color.WHITE
        c.drawCircle(x(pts.first().lng), y(pts.first().lat), dot * 1.25f, p)
        p.color = Color.rgb(65, 205, 108)
        c.drawCircle(x(pts.first().lng), y(pts.first().lat), dot * .85f, p)
        p.color = Color.WHITE
        c.drawCircle(x(pts.last().lng), y(pts.last().lat), dot * 1.25f, p)
        p.color = Color.rgb(252, 76, 2)
        c.drawCircle(x(pts.last().lng), y(pts.last().lat), dot * .85f, p)
    }

    private fun drawDate(c: Canvas, w: Float, h: Float) {
        val r = ride ?: return
        val q = pos[Element.TITLE] ?: PointF(.5f, .16f)
        val s = scale[Element.TITLE] ?: 1f
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT
        p.textSize = min(w, h) * .020f * s
        p.color = Color.argb(215, 238, 238, 240)
        p.setShadowLayer(min(w, h) * .003f, 0f, min(w, h) * .001f, Color.BLACK)
        c.drawText(SimpleDateFormat("dd MMM yyyy • HH:mm", Locale.getDefault()).format(Date(r.startedAtMs)), q.x * w, q.y * h + min(w, h) * .046f * s, p)
        p.clearShadowLayer()
    }

    private fun drawSelection(c: Canvas, w: Float, h: Float) {
        val q = pos[selectedElement] ?: return
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(3f, min(w, h) * .003f)
        p.color = Color.rgb(255, 106, 0)
        c.drawCircle(q.x * w, q.y * h, max(18f, min(w, h) * .018f), p)
        p.style = Paint.Style.FILL
    }

    private fun maxElevation(ride: RideRecord): Double = ride.points.maxOfOrNull { it.altitude } ?: 0.0

    private fun shortDuration(ms: Long): String {
        val totalMin = ms.coerceAtLeast(0L) / 60_000L
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "${h}j ${m}m"
            h > 0 -> "${h}j"
            else -> "${m}m"
        }
    }
}
