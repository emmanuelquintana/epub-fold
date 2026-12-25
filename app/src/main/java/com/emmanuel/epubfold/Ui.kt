package com.emmanuel.epubfold

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density
fun Context.dpi(v: Int): Int = (v * resources.displayMetrics.density).toInt()
/** El acento se resuelve al color elegido en «Apariencia»; el resto, tal cual. */
fun Context.color(id: Int): Int =
    LibraryTheme.override(this, id)
        ?: ContextCompat.getColor(this, if (id == R.color.accent) AppAccent.current(this).colorRes else id)

fun roundRect(color: Int, radius: Float, strokeColor: Int = 0, strokeWidth: Int = 0) =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokeWidth > 0) setStroke(strokeWidth, strokeColor)
    }

/**
 * Control segmentado al estilo iOS: cápsula gris con una "píldora" clara que se desliza
 * hasta el segmento elegido (ease-in-out, 260 ms; instantáneo si las animaciones están quitadas).
 */
class SegmentedControl(context: Context) : LinearLayout(context) {

    var onSelected: ((Int) -> Unit)? = null
    private val segments = ArrayList<TextView>()
    var selected = 0
        private set

    private val pill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.seg_selected)
        setShadowLayer(context.dp(1.5f), 0f, context.dp(0.6f), 0x22000000)
    }
    private val radius = context.dp(7f)
    private val pillRect = android.graphics.RectF()
    private var fromL = 0f
    private var fromR = 0f
    private var anim: android.animation.ValueAnimator? = null
    private var progress = 1f

    init {
        orientation = HORIZONTAL
        val pad = context.dpi(2)
        setPadding(pad, pad, pad, pad)
        background = roundRect(context.color(R.color.seg_bg), context.dp(9f))
        setWillNotDraw(false)
        minimumHeight = context.dpi(36)
    }

    fun setOptions(options: List<String>, selectedIndex: Int) {
        removeAllViews()
        segments.clear()
        options.forEachIndexed { i, label ->
            val tv = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(context.color(R.color.label))
                val v = context.dpi(8)
                // Con muchas opciones o poco ancho, menos relleno y letra que se encoge
                val h = if (options.size >= 4) context.dpi(4) else context.dpi(10)
                setPadding(h, v, h, v)
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 9, 13, 1, TypedValue.COMPLEX_UNIT_SP
                )
                setOnClickListener { select(i, notify = true) }
            }
            addView(tv, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            segments += tv
        }
        select(selectedIndex, notify = false, animate = false)
    }

    fun select(index: Int, notify: Boolean) = select(index, notify, animate = true)

    private fun select(index: Int, notify: Boolean, animate: Boolean) {
        val changed = index != selected
        // La píldora sale de donde está ahora (aunque esté a medio camino) y no desde el inicio
        fromL = pillRect.left
        fromR = pillRect.right
        selected = index
        segments.forEachIndexed { i, tv ->
            val on = i == index
            tv.typeface = Typeface.create(if (on) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            tv.isSelected = on
            tv.contentDescription = tv.text.toString() + if (on) ", seleccionado" else ""
        }
        anim?.cancel()
        if (animate && changed && Motion.enabled() && !pillRect.isEmpty) {
            progress = 0f
            anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                interpolator = Motion.easeInOut
                addUpdateListener { progress = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            progress = 1f
        }
        invalidate()
        if (notify) {
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            onSelected?.invoke(index)
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val target = segments.getOrNull(selected) ?: return
        if (target.width == 0) return
        val l = target.left.toFloat()
        val r = target.right.toFloat()
        val p = if (fromR > fromL) progress else 1f
        pillRect.set(fromL + (l - fromL) * p, target.top.toFloat(), fromR + (r - fromR) * p, target.bottom.toFloat())
        canvas.drawRoundRect(pillRect, radius, radius, pill)
    }
}

/** Ancho disponible en dp (cambia al plegar, desplegar o usar pantalla dividida). */
fun Context.widthDp(): Int = resources.configuration.screenWidthDp

/**
 * En pantallas anchas (Fold abierto, tablet) limita el ancho de [content] y lo centra,
 * para que las listas y formularios no se estiren de borde a borde.
 */
fun Context.capWidth(content: View, maxDp: Int = 640) {
    val lp = content.layoutParams
    val max = dpi(maxDp)
    val avail = (widthDp() * resources.displayMetrics.density).toInt()
    if (lp is android.widget.FrameLayout.LayoutParams) {
        lp.width = if (avail > max + dpi(32)) max else android.view.ViewGroup.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.CENTER_HORIZONTAL
        content.layoutParams = lp
    }
}

/** Separador fino de 1px, como los de las listas agrupadas de iOS. */
fun hairline(context: Context, insetStart: Int = 0): View = View(context).apply {
    setBackgroundColor(context.color(R.color.separator))
    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
        marginStart = insetStart
    }
}

/**
 * Tarjeta de portada con proporción 2:3 resuelta al medir. Antes se corregía la altura
 * después de dibujar (post + requestLayout) y cada portada daba un salto al desplazarse.
 */
class CoverCard @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null,
) : androidx.cardview.widget.CardView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = android.view.View.MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(
            widthMeasureSpec,
            android.view.View.MeasureSpec.makeMeasureSpec(w * 3 / 2, android.view.View.MeasureSpec.EXACTLY),
        )
    }
}

/**
 * Botón de icono con área táctil de 48 dp (Material), ondulación, respuesta al tocar
 * y etiqueta para TalkBack. Sustituye a los glifos y emojis que hacían de iconos.
 */
fun Context.iconButton(
    icon: Int,
    description: String,
    tint: Int,
    background: Int = 0,
    sizeDp: Int = 48,
    onClick: () -> Unit,
): android.widget.ImageView = android.widget.ImageView(this).apply {
    setImageResource(icon)
    imageTintList = android.content.res.ColorStateList.valueOf(tint)
    contentDescription = description
    scaleType = android.widget.ImageView.ScaleType.CENTER
    val pad = dpi(((sizeDp - 24) / 2).coerceAtLeast(0))
    setPadding(pad, pad, pad, pad)
    if (background != 0) this.background = roundRect(background, dp(sizeDp / 2f))
    else {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        setBackgroundResource(tv.resourceId)
    }
    minimumWidth = dpi(48)
    minimumHeight = dpi(48)
    setOnClickListener {
        it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        onClick()
    }
    Motion.pressable(this, 0.92f)
}
