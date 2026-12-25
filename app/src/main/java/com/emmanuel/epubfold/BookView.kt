package com.emmanuel.epubfold

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Medidas de una página (en una o dos columnas). */
data class PageMetrics(
    val pageW: Float,
    val height: Float,
    val marginH: Float,
    val marginTop: Float,
    val marginBottom: Float,
) {
    val contentW: Int get() = (pageW - 2 * marginH).toInt()
    val contentH: Int get() = (height - marginTop - marginBottom).toInt()

    companion object {
        /** Ancho máximo de la columna de texto (≈ 70 caracteres): más allá cuesta seguir las líneas. */
        private const val MAX_TEXT_DP = 620f

        fun of(w: Int, h: Int, spread: Boolean, density: Float, marginScale: Float = 1f): PageMetrics {
            val pageW = if (spread) w / 2f else w.toFloat()
            var marginH = max(14 * density, max(22 * density, pageW * 0.075f) * marginScale)
            // Una sola página en el Fold abierto (o una ventana muy ancha): columna centrada
            val maxText = MAX_TEXT_DP * density / marginScale.coerceAtLeast(0.6f)
            if (pageW - 2 * marginH > maxText) marginH = (pageW - maxText) / 2
            // Pantallas bajas (exterior en horizontal, ventana flotante): menos espacio arriba y abajo
            val short = h / density < 520f
            val top = (if (short) 34 else 56) * density
            val bottom = (if (short) 30 else 46) * density
            return PageMetrics(pageW, h.toFloat(), marginH, top, bottom)
        }
    }
}

/**
 * Vista que dibuja el libro (una página o doble página en el Fold abierto) y anima el
 * paso de página como un libro de papel: la esquina se levanta siguiendo el dedo, el
 * reverso de la hoja se refleja sobre la línea de doblez y se proyectan sombras.
 */
class BookView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    interface Listener {
        fun onSizeReady(w: Int, h: Int)
        fun onPageChanged(page: Int)
        fun onCenterTap()

        /** La selección cambió. [settled] = el dedo se levantó (mostrar menú). */
        fun onSelectionChanged(sel: TextSelection?, anchor: RectF?, settled: Boolean) {}

        /** Toque sobre el texto; devolver true si se gestionó (p. ej. un subrayado). */
        fun onTextTap(chapter: Int, offset: Int): Boolean = false

        /** Mantener pulsado dentro de la selección: arrastrarla a otra app (pantalla dividida). */
        fun onSelectionDrag(sel: TextSelection) {}
    }

    data class TextSelection(val chapter: Int, val start: Int, val end: Int)

    var listener: Listener? = null
    var chapterTitle: (Int) -> String = { "" }

    /** Indica si la página [index] tiene marcador (se dibuja una cinta). */
    var isBookmarked: (Int) -> Boolean = { false }

    /** Resaltado temporal de un resultado de búsqueda: capítulo, inicio, fin. */
    var highlight: Triple<Int, Int, Int>? = null
        set(value) {
            field = value
            invalidate()
        }

    var animation: PageAnimation = PageAnimation.CURL

    /** Subrayados guardados de un capítulo. */
    var highlightsFor: (Int) -> List<Highlight> = { emptyList() }

    /** Palabras de tu vocabulario que aparecen en un capítulo (se marcan con un punteado). */
    var vocabFor: (Int) -> List<IntRange> = { emptyList() }
    private val vocabPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val vocabPath = Path()
    private val vocabBounds = RectF()

    /** Frase que se está leyendo en voz alta. */
    var speakRange: Triple<Int, Int, Int>? = null
        set(value) {
            field = value
            invalidate()
        }

    var selection: TextSelection? = null
        private set

    var accentColor: Int = 0xFFFF9500.toInt()
        set(value) {
            field = value
            ribbonPaint.color = value
            applyTheme()
            invalidate()
        }

    var paginator: Paginator? = null
        private set
    var metrics: PageMetrics? = null
        private set
    var spread = false
        private set
    var currentPage = 0
        private set

    var theme: ThemeColors = ThemeColors(0xFFFFFFFF.toInt(), 0xFF1C1C1E.toInt(), 0xFF8E8E93.toInt(), false, false)
        set(value) {
            field = value
            applyTheme()
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val flingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4f

    private val paperPaint = Paint()
    private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        letterSpacing = 0.04f
    }
    private val spinePaintLeft = Paint()
    private val spinePaintRight = Paint()
    private val spinePaintSingle = Paint()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flapPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val creasePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF9500.toInt() }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slideShadowPaint = Paint()
    private var slideShadowDark = false
    private val ribbonPath = Path()
    private val highlightPath = Path()
    private val texturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val vignettePaint = Paint()
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val speakPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var textureLight: Bitmap? = null
    private var textureDark: Bitmap? = null

    // ---- estado del giro de página ----
    private class Curl(
        val liftLeft: Float,
        val liftRight: Float,
        val side: Int,            // 0 una página, 1 izquierda, 2 derecha
        val cornerX: Float,
        val cornerY: Float,
        val spineX: Float,        // borde cosido de la hoja que se levanta
        val front: Int,           // hoja que se levanta
        val under: Int,           // lo que aparece debajo
        val back: Int,            // reverso (doble página); -1 = papel
        val backLeft: Float,
        val backSide: Int,
        val staticPage: Int,      // la otra mitad en doble página; -1 = ninguna
        val staticLeft: Float,
        val staticSide: Int,
        val newPage: Int,
        val completeToFlipped: Boolean,
    ) {
        val flippedX get() = 2 * spineX - cornerX
        val paperBack get() = back == NO_BACK
    }

    private var curl: Curl? = null
        set(value) {
            field = value
            if (value == null) clearPageNodes()
        }
    private val t = PointF()
    private val start = PointF()
    private var dragFactor = 1f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var dragging = false
    private var movedFar = false
    private var gestureConsumed = false
    private var selDragging = 0
    private var velocity: VelocityTracker? = null
    private var animator: ValueAnimator? = null

    private val half = Path()
    private val rectPath = Path()
    private val lifted = Path()
    private val flap = Path()
    private val reflect = Matrix()
    private val reflectValues = FloatArray(9)

    init {
        applyTheme()
        isHapticFeedbackEnabled = true
    }

    fun setContent(p: Paginator, m: PageMetrics, isSpread: Boolean, page: Int) {
        animator?.cancel()
        animator = null
        curl = null
        paginator = p
        metrics = m
        spread = isSpread
        headerPaint.textSize = 12 * resources.displayMetrics.scaledDensity
        buildSpineShaders()
        currentPage = align(page)
        invalidate()
    }

    fun clearContent() {
        animator?.cancel()
        curl = null
        paginator = null
        invalidate()
    }

    fun goTo(page: Int) {
        animator?.cancel()
        curl = null
        if (selection != null) clearSelection()
        currentPage = align(page)
        invalidate()
        listener?.onPageChanged(currentPage)
    }

    private fun align(page: Int): Int {
        val count = paginator?.pageCount ?: 0
        val p = page.coerceIn(0, max(0, count - 1))
        return if (spread) p - p % 2 else p
    }

    private val step get() = if (spread) 2 else 1
    private fun canForward() = currentPage + step < (paginator?.pageCount ?: 0)
    private fun canBackward() = currentPage > 0

    private fun applyTheme() {
        paperPaint.color = theme.paper
        headerPaint.color = theme.secondary
        paginator?.paint?.color = theme.text
        paginator?.paint?.linkColor = theme.text
        flapPaint.color = theme.paper
        highlightPaint.color = (accentColor and 0x00FFFFFF) or 0x55000000
        selectionPaint.color = (accentColor and 0x00FFFFFF) or 0x4D000000
        handlePaint.color = accentColor
        ribbonPaint.color = accentColor
        speakPaint.color = (accentColor and 0x00FFFFFF) or (if (theme.isDark) 0x40000000 else 0x30000000)
        if (theme.texture) {
            val bmp = if (theme.isDark) {
                textureDark ?: makeTexture(true).also { textureDark = it }
            } else {
                textureLight ?: makeTexture(false).also { textureLight = it }
            }
            texturePaint.shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        } else {
            texturePaint.shader = null
        }
        flapPaint.setShadowLayer(14 * density, 0f, 0f, if (theme.isDark) 0xAA000000.toInt() else 0x55000000)
        buildSpineShaders()
    }

    private fun buildSpineShaders() {
        val m = metrics ?: return
        val sw = m.pageW * 0.09f
        val dark = if (theme.isDark) 0x50000000 else 0x30000000
        val mid = if (theme.isDark) 0x18000000 else 0x0E000000
        spinePaintLeft.shader = LinearGradient(
            m.pageW - sw, 0f, m.pageW, 0f,
            intArrayOf(Color.TRANSPARENT, mid, dark), floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP
        )
        spinePaintRight.shader = LinearGradient(
            m.pageW, 0f, m.pageW + sw, 0f,
            intArrayOf(dark, mid, Color.TRANSPARENT), floatArrayOf(0f, 0.3f, 1f), Shader.TileMode.CLAMP
        )
        spinePaintSingle.shader = LinearGradient(
            0f, 0f, sw * 0.5f, 0f,
            intArrayOf(mid, Color.TRANSPARENT), null, Shader.TileMode.CLAMP
        )
        // Viñeta suave de papel (sólo con textura); centrada en la página izquierda/única
        vignettePaint.shader = RadialGradient(
            m.pageW / 2, m.height / 2, max(m.pageW, m.height) * 0.78f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, if (theme.isDark) 0x30000000 else 0x1C5A3A10),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP
        )
    }

    /** Ruido y fibras sutiles para simular papel. */
    private fun makeTexture(dark: Boolean): Bitmap {
        val size = 256
        val rnd = java.util.Random(11)
        val px = IntArray(size * size)
        for (i in px.indices) {
            val n = rnd.nextGaussian()
            val a = (abs(n) * (if (dark) 7 else 9)).toInt().coerceAtMost(34)
            px[i] = if (n > 0) (a shl 24) or 0x3A2A15 else (a shl 24) or 0xFFFFFF
        }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, size, 0, 0, size, size)
        val c = Canvas(bmp)
        val fiber = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f
            color = if (dark) 0x0EFFFFFF else 0x105A3A10
        }
        val path = Path()
        repeat(46) {
            val x = rnd.nextFloat() * size
            val y = rnd.nextFloat() * size
            val len = 8 + rnd.nextFloat() * 26
            val ang = rnd.nextFloat() * 6.283f
            path.rewind()
            path.moveTo(x, y)
            path.quadTo(
                x + kotlin.math.cos(ang) * len / 2 + rnd.nextFloat() * 6 - 3,
                y + kotlin.math.sin(ang) * len / 2 + rnd.nextFloat() * 6 - 3,
                x + kotlin.math.cos(ang) * len, y + kotlin.math.sin(ang) * len
            )
            c.drawPath(path, fiber)
        }
        return bmp
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) listener?.onSizeReady(w, h)
    }

    // ------------------------------------------------------------------ dibujo

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(theme.paper)
        val m = metrics ?: return
        if (paginator == null) return
        val k = curl
        if (k == null) {
            if (spread) {
                drawPage(canvas, currentPage, 0f, 1, m)
                drawPage(canvas, currentPage + 1, m.pageW, 2, m)
            } else {
                drawPage(canvas, currentPage, 0f, 0, m)
            }
        } else if (animation == PageAnimation.SLIDE) {
            drawSlide(canvas, k, m)
        } else {
            drawCurl(canvas, k, m)
        }
        if (k == null) drawHandles(canvas)
    }

    // ------------------------------------------------------------------ selección

    private fun visiblePages(): List<Pair<Int, Float>> {
        val m = metrics ?: return emptyList()
        return if (spread) listOf(currentPage to 0f, currentPage + 1 to m.pageW) else listOf(currentPage to 0f)
    }

    /** Capítulo y carácter bajo el punto (x, y). Con [strict] exige estar sobre el texto. */
    fun hitTest(x: Float, y: Float, strict: Boolean = false): Pair<Int, Int>? {
        val p = paginator ?: return null
        val m = metrics ?: return null
        val right = spread && x >= m.pageW
        val idx = if (right) currentPage + 1 else currentPage
        val left = if (right) m.pageW else 0f
        val page = p.pages.getOrNull(idx) ?: return null
        val layout = p.layouts[page.chapter] ?: return null
        if (page.endLine <= page.startLine) return null
        val top = layout.getLineTop(page.startLine)
        val ly = y - m.marginTop + top
        val lx = x - left - m.marginH
        if (strict) {
            if (lx < 0 || lx > m.contentW) return null
            if (ly < top || ly > layout.getLineBottom(page.endLine - 1)) return null
        }
        val line = layout.getLineForVertical(ly.toInt()).coerceIn(page.startLine, page.endLine - 1)
        if (strict && (lx < layout.getLineLeft(line) || lx > layout.justifiedLineRight(line, p.justify))) return null
        return page.chapter to layout.justifiedOffsetForX(line, lx, p.justify)
    }

    /** Posición en pantalla del cursor en [offset]: x, arriba, abajo. */
    private fun caret(chapter: Int, offset: Int, isEnd: Boolean): FloatArray? {
        val p = paginator ?: return null
        val m = metrics ?: return null
        for ((idx, left) in visiblePages()) {
            val page = p.pages.getOrNull(idx) ?: continue
            if (page.chapter != chapter || page.endLine <= page.startLine) continue
            val layout = p.layouts[chapter] ?: continue
            val len = layout.text.length
            val o = (if (isEnd) offset - 1 else offset).coerceIn(0, len)
            val line = layout.getLineForOffset(o)
            if (line < page.startLine || line >= page.endLine) continue
            val x = if (isEnd && offset >= layout.getLineEnd(line)) layout.justifiedLineRight(line, p.justify)
            else layout.justifiedX(offset.coerceIn(0, len), p.justify)
            val base = m.marginTop - layout.getLineTop(page.startLine)
            return floatArrayOf(left + m.marginH + x, base + layout.getLineTop(line), base + layout.getLineBottom(line))
        }
        return null
    }

    private fun drawHandles(c: Canvas) {
        val sel = selection ?: return
        val r = 6.5f * density
        caret(sel.chapter, sel.start, false)?.let { (x, top, bottom) ->
            c.drawRect(x - density, top, x + density, bottom, handlePaint)
            c.drawCircle(x, top - r + density, r, handlePaint)
        }
        caret(sel.chapter, sel.end, true)?.let { (x, top, bottom) ->
            c.drawRect(x - density, top, x + density, bottom, handlePaint)
            c.drawCircle(x, bottom + r - density, r, handlePaint)
        }
    }

    /** 1 = asa inicial, 2 = asa final, 0 = ninguna. */
    private fun handleAt(x: Float, y: Float): Int {
        val sel = selection ?: return 0
        val tol = 26 * density
        caret(sel.chapter, sel.end, true)?.let { (hx, top, bottom) ->
            if (abs(x - hx) < tol && y > top - tol && y < bottom + tol * 1.6f) return 2
        }
        caret(sel.chapter, sel.start, false)?.let { (hx, top, bottom) ->
            if (abs(x - hx) < tol && y > top - tol * 1.6f && y < bottom + tol) return 1
        }
        return 0
    }

    private fun selectionAnchor(): RectF? {
        val sel = selection ?: return null
        val a = caret(sel.chapter, sel.start, false)
        val b = caret(sel.chapter, sel.end, true)
        if (a == null && b == null) return null
        val top = a?.get(1) ?: 0f
        val bottom = b?.get(2) ?: height.toFloat()
        val l = minOf(a?.get(0) ?: 0f, b?.get(0) ?: width.toFloat())
        val r = maxOf(a?.get(0) ?: 0f, b?.get(0) ?: width.toFloat())
        return RectF(l, top, r, bottom)
    }

    /** Rectángulo en pantalla que ocupa un rango de texto (si está visible). */
    fun rangeAnchor(chapter: Int, start: Int, end: Int): RectF? {
        val a = caret(chapter, start, false)
        val b = caret(chapter, end, true)
        if (a == null && b == null) return null
        return RectF(
            minOf(a?.get(0) ?: 0f, b?.get(0) ?: width.toFloat()),
            a?.get(1) ?: 0f,
            maxOf(a?.get(0) ?: 0f, b?.get(0) ?: width.toFloat()),
            b?.get(2) ?: height.toFloat()
        )
    }

    private fun notifySelection(settled: Boolean) {
        listener?.onSelectionChanged(selection, selectionAnchor(), settled)
    }

    fun clearSelection() {
        if (selection == null) return
        selection = null
        invalidate()
        notifySelection(true)
    }

    private fun isWordChar(ch: Char) = ch.isLetterOrDigit() || ch == '\'' || ch == '’' || ch == '-'

    private val longPress = Runnable { onLongPress() }

    private val dragPress = Runnable {
        val sel = selection ?: return@Runnable
        if (movedFar) return@Runnable
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener?.onSelectionDrag(sel)
    }

    private fun onLongPress() {
        if (dragging || movedFar || curl != null) return
        val p = paginator ?: return
        val (ch, off) = hitTest(downX, downY, strict = true) ?: return
        val text = p.textOf(ch)
        var s = off.coerceIn(0, text.length)
        var e = s
        while (s > 0 && isWordChar(text[s - 1])) s--
        while (e < text.length && isWordChar(text[e])) e++
        if (e == s) {
            if (e < text.length && !text[e].isWhitespace()) e++ else return
        }
        selection = TextSelection(ch, s, e)
        selDragging = 2
        gestureConsumed = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        parent?.requestDisallowInterceptTouchEvent(true)
        invalidate()
        notifySelection(false)
    }

    private fun moveHandle(x: Float, y: Float) {
        val sel = selection ?: return
        val (ch, off) = hitTest(x, y - 8 * density) ?: return
        if (ch != sel.chapter) return
        var s = sel.start
        var e = sel.end
        if (selDragging == 1) s = off else e = off
        if (s > e) {
            val tmp = s; s = e; e = tmp
            selDragging = 3 - selDragging
        }
        if (s == e) return
        if (s != sel.start || e != sel.end) {
            selection = TextSelection(ch, s, e)
            invalidate()
            notifySelection(false)
        }
    }

    /** Dibuja una "vista" completa: una página o la doble página que empieza en [index]. */
    private fun drawSpread(c: Canvas, index: Int, m: PageMetrics) {
        if (spread) {
            drawPage(c, index, 0f, 1, m)
            drawPage(c, index + 1, m.pageW, 2, m)
        } else {
            drawPage(c, index, 0f, 0, m)
        }
    }

    /** Animación "Deslizar": la hoja actual se desliza y deja ver la siguiente, como en iOS. */
    private fun drawSlide(c: Canvas, k: Curl, m: PageMetrics) {
        val w = width.toFloat()
        val h = height.toFloat()
        val p = progress(k)
        val done = if (k.completeToFlipped) p else 1f - p
        val forward = k.newPage > currentPage
        val moving: Int
        val x: Float
        if (forward) {
            drawSpread(c, k.newPage, m)
            moving = currentPage
            x = -done * w
        } else {
            drawSpread(c, currentPage, m)
            moving = k.newPage
            x = -(1f - done) * w
        }
        val sw = 22 * density
        // El degradado se crea una vez por tema y se desplaza, en vez de uno nuevo por fotograma
        if (slideShadowDark != theme.isDark || slideShadowPaint.shader == null) {
            slideShadowDark = theme.isDark
            slideShadowPaint.shader = LinearGradient(
                0f, 0f, sw, 0f,
                intArrayOf(if (theme.isDark) 0x88000000.toInt() else 0x40000000, Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }
        c.save()
        c.translate(x + w, 0f)
        c.drawRect(0f, 0f, sw, h, slideShadowPaint)
        c.restore()
        c.save()
        c.translate(x, 0f)
        c.clipRect(0f, 0f, w, h)
        drawSpread(c, moving, m)
        c.restore()
    }

    /**
     * Páginas que intervienen en un giro: se graban una sola vez (RenderNode) y en cada fotograma
     * solo se reproducen. Antes cada fotograma volvía a componer el texto justificado, los subrayados
     * y la textura de hasta cuatro páginas, y en la pantalla grande del Fold a 120 Hz se notaban tirones.
     */
    private val pageNodes = HashMap<String, Any>()
    private var recordingPage = false

    private fun drawPage(c: Canvas, index: Int, left: Float, side: Int, m: PageMetrics) {
        if (curl != null && !recordingPage && Build.VERSION.SDK_INT >= 29 && c.isHardwareAccelerated) {
            drawRecordedPage(c, index, left, side, m)
            return
        }
        renderPage(c, index, left, side, m)
    }

    @androidx.annotation.RequiresApi(29)
    private fun drawRecordedPage(c: Canvas, index: Int, left: Float, side: Int, m: PageMetrics) {
        val key = "$index:$side:${left.toInt()}"
        val node = pageNodes.getOrPut(key) {
            RenderNode("page").also { n ->
                n.setPosition(0, 0, width, height)
                val rc = n.beginRecording()
                recordingPage = true
                try {
                    renderPage(rc, index, left, side, m)
                } finally {
                    recordingPage = false
                    n.endRecording()
                }
            }
        } as RenderNode
        c.drawRenderNode(node)
    }

    private fun clearPageNodes() {
        if (Build.VERSION.SDK_INT >= 29) pageNodes.values.forEach { (it as RenderNode).discardDisplayList() }
        pageNodes.clear()
    }

    private fun renderPage(c: Canvas, index: Int, left: Float, side: Int, m: PageMetrics) {
        val h = height.toFloat()
        c.save()
        c.clipRect(left, 0f, left + m.pageW, h)
        c.drawRect(left, 0f, left + m.pageW, h, paperPaint)
        if (theme.texture) {
            c.drawRect(left, 0f, left + m.pageW, h, texturePaint)
            c.save()
            c.translate(left, 0f)
            c.drawRect(0f, 0f, m.pageW, h, vignettePaint)
            c.restore()
        }
        val p = paginator
        if (p != null && index >= 0 && index < p.pageCount) {
            val page = p.pages[index]
            val cx = left + m.pageW / 2
            val title = TextUtils.ellipsize(chapterTitle(page.chapter), headerPaint, m.contentW.toFloat(), TextUtils.TruncateAt.END)
            c.drawText(title, 0, title.length, cx, m.marginTop * 0.52f, headerPaint)
            c.drawText((index + 1).toString(), cx, h - m.marginBottom * 0.38f, headerPaint)
            val layout = p.layouts[page.chapter]
            if (layout != null && page.endLine > page.startLine) {
                val top = layout.getLineTop(page.startLine).toFloat()
                val bottom = layout.getLineBottom(page.endLine - 1).toFloat()
                c.save()
                c.translate(left + m.marginH, m.marginTop - top)
                c.clipRect(0f, top, m.contentW.toFloat(), bottom)
                val len = layout.text.length
                // Subrayados guardados
                for (hlt in highlightsFor(page.chapter)) {
                    val s0 = hlt.start.coerceIn(0, len)
                    val s1 = hlt.end.coerceIn(0, len)
                    if (s1 <= s0 || s1 < page.startChar) continue
                    highlightPath.rewind()
                    layout.justifiedSelectionPath(s0, s1, highlightPath, p.justify)
                    val col = HIGHLIGHT_COLORS.getOrElse(hlt.color) { HIGHLIGHT_COLORS[0] }
                    markPaint.color = (col and 0x00FFFFFF) or (if (theme.isDark) 0x5C000000 else 0x66000000)
                    c.drawPath(highlightPath, markPaint)
                }
                speakRange?.let { sr ->
                    if (sr.first == page.chapter) {
                        val s0 = sr.second.coerceIn(0, len)
                        val s1 = sr.third.coerceIn(0, len)
                        if (s1 > s0) {
                            highlightPath.rewind()
                            layout.justifiedSelectionPath(s0, s1, highlightPath, p.justify)
                            c.drawPath(highlightPath, speakPaint)
                        }
                    }
                }
                selection?.let { sel ->
                    if (sel.chapter == page.chapter) {
                        highlightPath.rewind()
                        layout.justifiedSelectionPath(sel.start.coerceIn(0, len), sel.end.coerceIn(0, len), highlightPath, p.justify)
                        c.drawPath(highlightPath, selectionPaint)
                    }
                }
                val hl = highlight
                if (hl != null && hl.first == page.chapter) {
                    val len = layout.text.length
                    val s0 = hl.second.coerceIn(0, len)
                    val s1 = hl.third.coerceIn(0, len)
                    if (s1 > s0) {
                        highlightPath.rewind()
                        layout.justifiedSelectionPath(s0, s1, highlightPath, p.justify)
                        c.drawPath(highlightPath, highlightPaint)
                    }
                }
                // Palabras de tu vocabulario: punteado fino bajo la palabra, en el color de acento
                val marks = vocabFor(page.chapter)
                if (marks.isNotEmpty()) {
                    val pageStart = layout.getLineStart(page.startLine)
                    val pageEnd = layout.getLineEnd(page.endLine - 1)
                    vocabPaint.color = (accentColor and 0x00FFFFFF) or 0xB0000000.toInt()
                    vocabPaint.strokeWidth = 1.6f * density
                    if (vocabPaint.pathEffect == null) {
                        vocabPaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(0.1f, 3.2f * density), 0f)
                    }
                    for (r in marks) {
                        if (r.last < pageStart) continue
                        if (r.first >= pageEnd) break
                        vocabPath.rewind()
                        layout.justifiedSelectionPath(r.first, r.last + 1, vocabPath, p.justify)
                        vocabPath.computeBounds(vocabBounds, true)
                        val y = vocabBounds.bottom - 1.2f * density
                        c.drawLine(vocabBounds.left + density, y, vocabBounds.right - density, y, vocabPaint)
                    }
                }
                layout.draw(c)
                c.restore()
                // Indicador de nota en el margen
                for (hlt in highlightsFor(page.chapter)) {
                    if (hlt.note.isBlank()) continue
                    val line = layout.getLineForOffset(hlt.start.coerceIn(0, layout.text.length))
                    if (line < page.startLine || line >= page.endLine) continue
                    val cy = m.marginTop - top + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
                    val cx = left + m.pageW - m.marginH / 2
                    markPaint.color = HIGHLIGHT_COLORS.getOrElse(hlt.color) { HIGHLIGHT_COLORS[0] }
                    c.drawCircle(cx, cy, 4.5f * density, markPaint)
                }
            }
        }
        if (p != null && index >= 0 && index < p.pageCount && isBookmarked(index)) {
            val rw = 18 * density
            val rh = 34 * density
            val rx = left + m.pageW - m.marginH * 0.55f - rw
            ribbonPath.rewind()
            ribbonPath.moveTo(rx, 0f)
            ribbonPath.lineTo(rx + rw, 0f)
            ribbonPath.lineTo(rx + rw, rh)
            ribbonPath.lineTo(rx + rw / 2, rh - rw * 0.42f)
            ribbonPath.lineTo(rx, rh)
            ribbonPath.close()
            c.drawPath(ribbonPath, ribbonPaint)
        }
        // sombra del lomo
        when (side) {
            1 -> c.drawRect(left, 0f, left + m.pageW, h, spinePaintLeft)
            2 -> c.drawRect(left, 0f, left + m.pageW, h, spinePaintRight)
            else -> c.drawRect(left, 0f, left + m.pageW, h, spinePaintSingle)
        }
        c.restore()
    }

    private fun drawCurl(c: Canvas, k: Curl, m: PageMetrics) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (k.staticPage != NO_PAGE) drawPage(c, k.staticPage, k.staticLeft, k.staticSide, m)

        val dx = k.cornerX - t.x
        val dy = k.cornerY - t.y
        val len = hypot(dx, dy)
        if (len < 0.5f) {
            drawPage(c, k.front, k.liftLeft, k.side, m)
            return
        }
        // n: normal de la línea de doblez apuntando hacia la esquina levantada
        val nx = dx / len
        val ny = dy / len
        val mx = (t.x + k.cornerX) / 2
        val my = (t.y + k.cornerY) / 2
        val ux = -ny
        val uy = nx
        val big = (w + h) * 4

        half.rewind()
        half.moveTo(mx + ux * big, my + uy * big)
        half.lineTo(mx - ux * big, my - uy * big)
        half.lineTo(mx - ux * big + nx * big, my - uy * big + ny * big)
        half.lineTo(mx + ux * big + nx * big, my + uy * big + ny * big)
        half.close()
        rectPath.rewind()
        rectPath.addRect(k.liftLeft, 0f, k.liftRight, h, Path.Direction.CW)
        lifted.rewind()
        lifted.op(rectPath, half, Path.Op.INTERSECT)

        // 1) parte de la hoja que sigue plana
        c.save()
        c.clipOutPath(lifted)
        drawPage(c, k.front, k.liftLeft, k.side, m)
        c.restore()

        // 2) página que se descubre debajo + sombra de la hoja levantada
        c.save()
        c.clipPath(lifted)
        drawPage(c, k.under, k.liftLeft, k.side, m)
        val sw = min(len * 0.4f, 70 * density) + 1f
        shadowPaint.shader = LinearGradient(
            mx, my, mx + nx * sw, my + ny * sw,
            intArrayOf(if (theme.isDark) 0x99000000.toInt() else 0x66000000, 0x22000000, Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP
        )
        c.drawPath(lifted, shadowPaint)
        c.restore()

        // 3) reverso de la hoja: reflexión de la zona levantada sobre la línea de doblez
        val a = 1 - 2 * nx * nx
        val b = -2 * nx * ny
        val d = 1 - 2 * ny * ny
        reflectValues[0] = a; reflectValues[1] = b; reflectValues[2] = mx - (a * mx + b * my)
        reflectValues[3] = b; reflectValues[4] = d; reflectValues[5] = my - (b * mx + d * my)
        reflectValues[6] = 0f; reflectValues[7] = 0f; reflectValues[8] = 1f
        reflect.setValues(reflectValues)
        flap.rewind()
        lifted.transform(reflect, flap)

        c.drawPath(flap, flapPaint) // relleno + sombra proyectada
        c.save()
        c.clipPath(flap)
        c.save()
        c.concat(reflect)
        if (k.paperBack) {
            // Una sola página: el reverso deja entrever el texto al trasluz
            drawPage(c, k.front, k.liftLeft, k.side, m)
            c.drawColor((theme.paper and 0x00FFFFFF) or (if (theme.isDark) 0xE6000000.toInt() else 0xDD000000.toInt()))
        } else {
            // Doble página: el reverso es la página siguiente/anterior real
            c.scale(-1f, 1f, k.spineX, 0f)
            drawPage(c, k.back, k.backLeft, k.backSide, m)
        }
        c.restore()
        // curvatura: oscuro junto al pliegue, brillo en el centro, leve sombra al borde
        val fw = len / 2 + 1f
        creasePaint.shader = LinearGradient(
            mx, my, mx - nx * fw, my - ny * fw,
            intArrayOf(
                if (theme.isDark) 0x88000000.toInt() else 0x55000000,
                0x14000000,
                if (theme.isDark) 0x0AFFFFFF else 0x18FFFFFF,
                0x1E000000
            ),
            floatArrayOf(0f, 0.22f, 0.6f, 1f), Shader.TileMode.CLAMP
        )
        c.drawPaint(creasePaint)
        c.restore()
    }

    // ------------------------------------------------------------------ geometría

    private fun createCurl(forward: Boolean, cornerY: Float): Curl? {
        clearPageNodes()
        val w = width.toFloat()
        val m = metrics ?: return null
        val cur = currentPage
        return if (!spread) {
            if (forward) Curl(0f, w, 0, w, cornerY, 0f, cur, cur + 1, NO_BACK, 0f, 0,
                NO_PAGE, 0f, 0, cur + 1, true)
            else Curl(0f, w, 0, w, cornerY, 0f, cur - 1, cur, NO_BACK, 0f, 0,
                NO_PAGE, 0f, 0, cur - 1, false)
        } else {
            val pw = m.pageW
            if (forward) Curl(pw, w, 2, w, cornerY, pw, cur + 1, cur + 3, cur + 2, 0f, 1,
                cur, 0f, 1, cur + 2, true)
            else Curl(0f, pw, 1, 0f, cornerY, pw, cur, cur - 2, cur - 1, pw, 2,
                cur + 1, pw, 2, cur - 2, true)
        }
    }

    /** Impide que la hoja se "despegue" del lomo o se estire más allá de su tamaño. */
    private fun constrain(k: Curl, p: PointF) {
        val pageW = k.liftRight - k.liftLeft
        val h = height.toFloat()
        if (k.cornerX > k.spineX) p.x = min(p.x, k.cornerX) else p.x = max(p.x, k.cornerX)
        clampToCircle(p, k.spineX, k.cornerY, pageW - 0.5f)
        val otherY = if (k.cornerY > 0f) 0f else h
        clampToCircle(p, k.spineX, otherY, hypot(pageW, h) - 0.5f)
    }

    private fun clampToCircle(p: PointF, cx: Float, cy: Float, r: Float) {
        val d = hypot(p.x - cx, p.y - cy)
        if (d > r && d > 0f) {
            p.x = cx + (p.x - cx) * r / d
            p.y = cy + (p.y - cy) * r / d
        }
    }

    private fun progress(k: Curl): Float =
        ((k.cornerX - t.x) / (k.cornerX - k.flippedX)).coerceIn(0f, 1f)

    // ------------------------------------------------------------------ gestos

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (paginator == null) {
            if (e.actionMasked == MotionEvent.ACTION_UP) listener?.onCenterTap()
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.end()
                downX = e.x; downY = e.y; downTime = e.eventTime
                dragging = false
                movedFar = false
                gestureConsumed = false
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                selDragging = 0
                if (selection != null) {
                    selDragging = handleAt(e.x, e.y)
                    if (selDragging != 0) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        notifySelection(false)
                    } else {
                        val sel = selection!!
                        val hit = hitTest(e.x, e.y, strict = true)
                        if (hit != null && hit.first == sel.chapter && hit.second in sel.start until sel.end) {
                            postDelayed(dragPress, ViewConfiguration.getLongPressTimeout().toLong())
                        }
                    }
                    return true
                }
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                val dx = e.x - downX
                if (abs(dx) > touchSlop || abs(e.y - downY) > touchSlop) {
                    if (!movedFar) { removeCallbacks(longPress); removeCallbacks(dragPress) }
                    movedFar = true
                }
                if (selection != null) {
                    if (selDragging != 0) moveHandle(e.x, e.y)
                    return true
                }
                if (!dragging && !gestureConsumed && abs(dx) > touchSlop) {
                    val forward = dx < 0
                    if ((forward && canForward()) || (!forward && canBackward())) {
                        val cornerY = if (downY > height / 2f) height.toFloat() else 0f
                        val k = createCurl(forward, cornerY)
                        if (k != null && animation == PageAnimation.NONE) {
                            jumpTo(k.newPage)
                            gestureConsumed = true
                            movedFar = true
                            dragging = false
                            return true
                        } else if (k != null) {
                            curl = k
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            if (k.completeToFlipped) start.set(k.cornerX, k.cornerY)
                            else start.set(k.flippedX, k.cornerY)
                            val travel = abs(k.flippedX - k.cornerX)
                            dragFactor = if (animation == PageAnimation.SLIDE) travel / width
                            else max(1.2f, travel / (width * 0.8f))
                            downX = e.x
                        }
                    }
                }
                if (dragging) {
                    val k = curl ?: return true
                    val dy = if (animation == PageAnimation.SLIDE) 0f else (e.y - downY) * 0.8f
                    t.set(start.x + (e.x - downX) * dragFactor, start.y + dy)
                    constrain(k, t)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.addMovement(e)
                removeCallbacks(longPress)
                removeCallbacks(dragPress)
                if (selection != null) {
                    if (selDragging == 0 && !movedFar && e.actionMasked == MotionEvent.ACTION_UP) clearSelection()
                    else notifySelection(true)
                    selDragging = 0
                    velocity?.recycle()
                    velocity = null
                    return true
                }
                if (dragging) {
                    val k = curl
                    if (k != null) {
                        velocity?.computeCurrentVelocity(1000)
                        val vx = velocity?.xVelocity ?: 0f
                        val dir = if (k.flippedX > k.cornerX) 1f else -1f
                        val along = vx * dir
                        val pr = progress(k)
                        val toFlipped = when {
                            along > flingVelocity -> true
                            along < -flingVelocity -> false
                            k.completeToFlipped -> pr > 0.22f
                            else -> pr > 0.78f
                        }
                        // La hoja sigue a la velocidad con la que la soltaste, sin frenazo ni salto
                        val towards = if (toFlipped == (k.flippedX > k.cornerX)) vx else -vx
                        animateTo(k, toFlipped, bump = false, releaseVelocity = max(0f, towards))
                    }
                } else if (e.actionMasked == MotionEvent.ACTION_UP && !movedFar && e.eventTime - downTime < 500) {
                    val w = width
                    val hit = hitTest(e.x, e.y, strict = true)
                    if (hit != null && listener?.onTextTap(hit.first, hit.second) == true) {
                        velocity?.recycle()
                        velocity = null
                        return true
                    }
                    when {
                        e.x < w * 0.22f -> turn(false)
                        e.x > w * 0.78f -> turn(true)
                        else -> listener?.onCenterTap()
                    }
                }
                dragging = false
                velocity?.recycle()
                velocity = null
            }
        }
        return true
    }

    /** Pasa página con animación (toques en los bordes y teclas de volumen). */
    fun turn(forward: Boolean) {
        animator?.end()
        if (selection != null) clearSelection()
        if (paginator == null) return
        if (forward && !canForward()) return
        if (!forward && !canBackward()) return
        val k = createCurl(forward, height.toFloat()) ?: return
        if (animation == PageAnimation.NONE) {
            jumpTo(k.newPage)
            return
        }
        curl = k
        if (k.completeToFlipped) t.set(k.cornerX, k.cornerY) else t.set(k.flippedX, k.cornerY)
        animateTo(k, k.completeToFlipped, bump = animation == PageAnimation.CURL)
    }

    /** Cambio de página inmediato provocado por el usuario (sin animación). */
    private fun jumpTo(page: Int) {
        curl = null
        currentPage = align(page)
        highlight = null
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        listener?.onPageChanged(currentPage)
        invalidate()
    }

    private fun animateTo(k: Curl, toFlipped: Boolean, bump: Boolean, releaseVelocity: Float = 0f) {
        val fromX = t.x
        val fromY = t.y
        val toX = if (toFlipped) k.flippedX else k.cornerX
        val toY = k.cornerY
        val travel = abs(k.flippedX - k.cornerX).coerceAtLeast(1f)
        val dist = abs(toX - fromX) / travel
        val lift = (if (k.cornerY > 0) -1f else 1f) * height * 0.16f
        val factor = if (bump) 1.2f else 1.6f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            val base = when {
                bump -> 520L
                animation == PageAnimation.SLIDE -> (140 + 240 * dist).toLong()
                else -> (170 + 380 * dist).toLong()
            }
            // DecelerateInterpolator(f) arranca con pendiente 2f: con esta duración la velocidad
            // inicial coincide con la del dedo y la hoja continúa el gesto en lugar de reiniciarlo.
            val pxPerMs = releaseVelocity / 1000f
            val distPx = hypot(toX - fromX, toY - fromY)
            duration = if (pxPerMs > 0.4f && distPx > 1f) {
                (distPx * 2f * factor / pxPerMs).toLong().coerceIn(120L, base)
            } else base
            interpolator = DecelerateInterpolator(factor)
            addUpdateListener {
                val f = it.animatedValue as Float
                t.set(fromX + (toX - fromX) * f, fromY + (toY - fromY) * f)
                if (bump) t.y += lift * sin(PI * f).toFloat()
                constrain(k, t)
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                    if (curl !== k) return
                    curl = null
                    if (!cancelled && toFlipped == k.completeToFlipped) {
                        currentPage = align(k.newPage)
                        highlight = null
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        listener?.onPageChanged(currentPage)
                    }
                    invalidate()
                }
            })
            start()
        }
    }

    companion object {
        private const val NO_PAGE = -100
        private const val NO_BACK = -200
    }
}
