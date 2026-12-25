package com.emmanuel.epubfold

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/** Fila genérica de las hojas de Contenido / Marcadores / Búsqueda. */
class SheetRow(
    val title: CharSequence,
    val caption: CharSequence? = null,
    val trailing: CharSequence? = null,
    val highlighted: Boolean = false,
    val onLongClick: (() -> Unit)? = null,
    /** Texto que se arrastra a otra app (Fold abierto con pantalla dividida). */
    val dragText: String? = null,
    val onClick: () -> Unit,
)

class RowAdapter : RecyclerView.Adapter<RowAdapter.Holder>() {
    /** Colores opcionales (p. ej. para el panel lateral con los colores del tema de lectura). */
    var textColor: Int? = null
    var secondaryColor: Int? = null
    var accentColor: Int? = null
    /** Mantener pulsado arrastra el texto de la fila en lugar de abrir su menú. */
    var dragEnabled = false

    var rows: List<SheetRow> = emptyList()
        set(value) {
            field = value
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val caption: TextView = v.findViewById(R.id.rowCaption)
        val title: TextView = v.findViewById(R.id.rowTitle)
        val trailing: TextView = v.findViewById(R.id.rowTrailing)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false))

    override fun getItemCount() = rows.size

    override fun onBindViewHolder(h: Holder, position: Int) {
        val r = rows[position]
        val ctx = h.itemView.context
        h.title.text = r.title
        h.title.setTextColor(
            if (r.highlighted) accentColor ?: ctx.color(R.color.accent) else textColor ?: ctx.color(R.color.label)
        )
        h.caption.setTextColor(secondaryColor ?: ctx.color(R.color.label_secondary))
        h.trailing.setTextColor(secondaryColor ?: ctx.color(R.color.label_secondary))
        h.title.typeface = Typeface.create(if (r.highlighted) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        h.caption.visibility = if (r.caption.isNullOrEmpty()) View.GONE else View.VISIBLE
        h.caption.text = r.caption
        h.trailing.text = r.trailing ?: ""
        h.itemView.setOnClickListener { r.onClick() }
        h.itemView.setOnLongClickListener { v ->
            val drag = r.dragText
            if (dragEnabled && drag != null) {
                v.startDragAndDrop(
                    android.content.ClipData.newPlainText("EpubFold", drag),
                    View.DragShadowBuilder(v), null, View.DRAG_FLAG_GLOBAL
                )
                true
            } else {
                r.onLongClick?.invoke()
                r.onLongClick != null
            }
        }
    }
}

/** Hoja con título, cabecera opcional y lista. */
class ListSheet(activity: Activity, title: String) {
    val dialog = BottomSheetDialog(activity)
    val view: View = LayoutInflater.from(activity).inflate(R.layout.sheet_list, null)
    val headerBox: FrameLayout = view.findViewById(R.id.headerBox)
    val status: TextView = view.findViewById(R.id.status)
    val adapter = RowAdapter()

    init {
        view.findViewById<TextView>(R.id.sheetTitle).text = title
        val rows = view.findViewById<RecyclerView>(R.id.rows)
        rows.layoutManager = LinearLayoutManager(activity)
        rows.adapter = adapter
        val h = (activity.resources.displayMetrics.heightPixels * 0.82f).toInt()
        dialog.setContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.maxWidth = activity.dpi(680)
    }

    fun setStatus(text: String?) {
        status.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        status.text = text
    }

    fun show() = dialog.show()
    fun dismiss() = dialog.dismiss()
}

/**
 * Hoja "Temas y ajustes" al estilo Apple Books: brillo, tamaño de letra,
 * muestrario de temas y una lista agrupada para personalizar.
 */
class SettingsSheet(
    private val activity: Activity,
    private val prefs: ReaderPrefs,
    private val onTheme: (ReaderTheme) -> Unit,
    private val onRelayout: () -> Unit,
    private val onAnimation: () -> Unit,
    private val onBrightness: () -> Unit,
    private val onKeepScreenOn: () -> Unit,
    private val onAutoTheme: () -> Unit,
    private val onRuler: (() -> Unit)? = null,
    private val onSpeedRead: (() -> Unit)? = null,
    private val onScrollMode: (() -> Unit)? = null,
    private val onHandsFree: (() -> Unit)? = null,
    private val onTranslatePage: (() -> Unit)? = null,
    private val onVocabMarks: (() -> Unit)? = null,
) {
    private val ctx = activity
    private val accent = ctx.color(R.color.accent)
    private val themeTiles = ArrayList<Pair<ReaderTheme, View>>()
    private val fontTiles = ArrayList<Pair<ReaderFont, View>>()

    private fun fontTile(f: ReaderFont): View {
        val tile = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dpi(14), ctx.dpi(10), ctx.dpi(14), ctx.dpi(10))
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                prefs.font = f
                refreshFonts()
                onRelayout()
            }
        }
        val tf = f.typeface(ctx)
        tile.addView(TextView(ctx).apply {
            text = "Aa"
            typeface = tf
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(ctx.color(R.color.label))
        })
        tile.addView(TextView(ctx).apply {
            text = f.label
            gravity = Gravity.CENTER
            setTextAppearance(R.style.Text_Footnote)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        fontTiles += f to tile
        return tile.also {
            it.layoutParams = LinearLayout.LayoutParams(ctx.dpi(96), ctx.dpi(78)).apply { marginEnd = ctx.dpi(8) }
        }
    }

    private fun refreshFonts() {
        fontTiles.forEach { (f, v) ->
            val sel = f == prefs.font
            v.background = roundRect(ctx.color(R.color.group_bg), ctx.dp(12f),
                if (sel) accent else ctx.color(R.color.separator), if (sel) ctx.dpi(3) else 1)
        }
    }

    fun show() {
        val dialog = BottomSheetDialog(ctx)
        val scroll = NestedScrollView(ctx)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dpi(16), ctx.dpi(6), ctx.dpi(16), ctx.dpi(32))
        }
        scroll.addView(col)

        col.addView(TextView(ctx).apply {
            text = "Temas y ajustes"
            setTextAppearance(R.style.Text_Headline)
            gravity = Gravity.CENTER
            setPadding(0, ctx.dpi(6), 0, ctx.dpi(14))
        })

        // --- Brillo
        val brightness = group(col)
        val bRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dpi(14), ctx.dpi(6), ctx.dpi(14), ctx.dpi(6))
        }
        bRow.addView(icon(R.drawable.ic_sun, 16))
        val slider = Slider(ctx).apply {
            valueFrom = 0.02f
            valueTo = 1f
            value = if (prefs.brightness < 0) 0.6f else prefs.brightness.coerceIn(0.02f, 1f)
            trackActiveTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(ctx.color(R.color.seg_selected))
            trackInactiveTintList = ColorStateList.valueOf(ctx.color(R.color.seg_bg))
            labelBehavior = com.google.android.material.slider.LabelFormatter.LABEL_GONE
            isEnabled = prefs.brightness >= 0
        }
        bRow.addView(slider, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bRow.addView(icon(R.drawable.ic_sun, 24))
        brightness.addView(bRow)
        brightness.addView(hairline(ctx, ctx.dpi(16)))
        brightness.addView(switchRow("Brillo del sistema", prefs.brightness < 0) { on ->
            prefs.brightness = if (on) -1f else slider.value
            slider.isEnabled = !on
            onBrightness()
        })
        slider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                prefs.brightness = value
                onBrightness()
            }
        }

        // --- Tamaño de letra
        spacer(col, 14)
        val sizeGroup = group(col)
        val sizeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sizeLabel = TextView(ctx).apply {
            setTextAppearance(R.style.Text_Subhead)
            gravity = Gravity.CENTER
        }
        fun showSize() { sizeLabel.text = "${prefs.fontSizeSp.toInt()} pt" }
        showSize()
        sizeRow.addView(sizeButton("A", 15f) {
            if (prefs.fontSizeSp > 12f) { prefs.fontSizeSp -= 1f; showSize(); onRelayout() }
        }, LinearLayout.LayoutParams(0, ctx.dpi(52), 1f))
        sizeRow.addView(View(ctx).apply { setBackgroundColor(ctx.color(R.color.separator)) },
            LinearLayout.LayoutParams(1, ctx.dpi(28)))
        sizeRow.addView(sizeLabel, LinearLayout.LayoutParams(ctx.dpi(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        sizeRow.addView(View(ctx).apply { setBackgroundColor(ctx.color(R.color.separator)) },
            LinearLayout.LayoutParams(1, ctx.dpi(28)))
        sizeRow.addView(sizeButton("A", 24f) {
            if (prefs.fontSizeSp < 40f) { prefs.fontSizeSp += 1f; showSize(); onRelayout() }
        }, LinearLayout.LayoutParams(0, ctx.dpi(52), 1f))
        sizeGroup.addView(sizeRow)

        // --- Temas
        spacer(col, 22)
        col.addView(caption("Temas"))
        // 4 temas por fila; 3 si la pantalla es muy estrecha (ventana dividida)
        val perRow = if (ctx.widthDp() < 340) 3 else 4
        themeTiles.clear()
        ReaderTheme.entries.chunked(perRow).forEach { chunk ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { t -> row.addView(themeTile(t), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
            repeat(perRow - chunk.size) { row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f)) }
            col.addView(row)
        }
        refreshTiles()

        // --- Temas creados a partir de portadas
        col.addView(caption("Temas de tu biblioteca"))
        val libRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(android.widget.HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(libRow)
        })
        fun buildLibRow() {
            libRow.removeAllViews()
            libRow.addView(libraryThemeTile(null, "Desde un libro", "+") {
                BookThemeSheet(activity, prefs) {
                    onTheme(ReaderTheme.PERSONAL)
                    refreshTiles()
                    buildLibRow()
                }.show()
            })
            BookThemes.all(ctx).forEach { bt ->
                libRow.addView(libraryThemeTile(bt, bt.name, "Aa", onLongClick = {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                        .setTitle("¿Borrar «${bt.name}»?")
                        .setNegativeButton("Cancelar", null)
                        .setPositiveButton("Borrar") { _, _ -> BookThemes.remove(ctx, bt.id); buildLibRow() }
                        .show()
                }) {
                    BookThemes.apply(prefs, bt)
                    onTheme(ReaderTheme.PERSONAL)
                    refreshTiles()
                    buildLibRow()
                })
            }
        }
        buildLibRow()

        // --- Textura y tema automático
        spacer(col, 8)
        val look = group(col)
        look.addView(switchRow("Textura de papel", prefs.texture) {
            prefs.texture = it
            onTheme(prefs.theme)
            refreshTiles()
        })
        look.addView(hairline(ctx, ctx.dpi(16)))
        val schedule = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun timeRow(label: String, get: () -> Int, set: (Int) -> Unit): View {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dpi(48)
                setPadding(ctx.dpi(16), 0, ctx.dpi(16), 0)
            }
            row.addView(TextView(ctx).apply { text = label; setTextAppearance(R.style.Text_Body) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val value = TextView(ctx).apply {
                text = minutesLabel(get())
                setTextColor(accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                background = roundRect(ctx.color(R.color.fill), ctx.dp(8f))
                setPadding(ctx.dpi(10), ctx.dpi(4), ctx.dpi(10), ctx.dpi(4))
            }
            row.addView(value)
            row.setOnClickListener {
                android.app.TimePickerDialog(ctx, { _, h, m ->
                    set(h * 60 + m)
                    value.text = minutesLabel(h * 60 + m)
                    onAutoTheme()
                }, get() / 60, get() % 60, true).show()
            }
            return row
        }
        schedule.addView(hairline(ctx, ctx.dpi(16)))
        schedule.addView(timeRow("Oscuro desde", { prefs.nightStartMin }) { prefs.nightStartMin = it })
        schedule.addView(hairline(ctx, ctx.dpi(16)))
        schedule.addView(timeRow("Claro desde", { prefs.nightEndMin }) { prefs.nightEndMin = it })
        schedule.visibility = if (prefs.autoTheme == AutoTheme.SCHEDULE) View.VISIBLE else View.GONE
        look.addView(segmentRow("Tema automático (usa tu último tema claro y oscuro)",
            AutoTheme.entries.map { it.label }, prefs.autoTheme.ordinal) {
            prefs.autoTheme = AutoTheme.entries[it]
            schedule.visibility = if (prefs.autoTheme == AutoTheme.SCHEDULE) View.VISIBLE else View.GONE
            onAutoTheme()
            refreshTiles()
        })
        look.addView(schedule)

        // --- Tipografías
        spacer(col, 22)
        col.addView(caption("Tipografía"))
        val fontsScroll = android.widget.HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        val fontsRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fontTiles.clear()
        ReaderFont.entries.forEach { f -> fontsRow.addView(fontTile(f)) }
        fontsScroll.addView(fontsRow)
        col.addView(fontsScroll)
        refreshFonts()

        // --- Lectura enfocada
        if (onRuler != null || onSpeedRead != null) {
            spacer(col, 18)
            col.addView(caption("Lectura enfocada"))
            val focus = group(col)
            onRuler?.let { cb ->
                focus.addView(switchRow("Regla de lectura (resalta unas líneas)", prefs.ruler) { prefs.ruler = it; cb() })
            }
            onScrollMode?.let { cb ->
                focus.addView(hairline(ctx, ctx.dpi(16)))
                focus.addView(segmentRow("Modo de lectura", listOf("Páginas", "Continuo"), if (prefs.scrollMode) 1 else 0) {
                    prefs.scrollMode = it == 1
                    cb()
                })
            }
            onHandsFree?.let { cb ->
                focus.addView(hairline(ctx, ctx.dpi(16)))
                focus.addView(segmentRow(
                    "Pasar página sin tocar · Mano: pásala sobre la cámara frontal (mantenla para volver) · Inclinar: giro rápido",
                    HandsFreeMode.entries.map { it.label }, prefs.handsFree.ordinal,
                ) {
                    prefs.handsFree = HandsFreeMode.entries[it]
                    cb()
                })
            }
            onTranslatePage?.let { cb ->
                focus.addView(hairline(ctx, ctx.dpi(16)))
                focus.addView(TextView(ctx).apply {
                    text = "Traducción de la página…"
                    setTextAppearance(R.style.Text_Body)
                    setTextColor(accent)
                    minimumHeight = ctx.dpi(50)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ctx.dpi(16), 0, ctx.dpi(16), 0)
                    setOnClickListener { dialogRef?.dismiss(); cb() }
                })
            }
            onSpeedRead?.let { cb ->
                if (onRuler != null) focus.addView(hairline(ctx, ctx.dpi(16)))
                focus.addView(TextView(ctx).apply {
                    text = "Lectura rápida palabra a palabra…"
                    setTextAppearance(R.style.Text_Body)
                    setTextColor(accent)
                    minimumHeight = ctx.dpi(50)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ctx.dpi(16), 0, ctx.dpi(16), 0)
                    setOnClickListener { dialogRef?.dismiss(); cb() }
                })
            }
        }

        // --- Personalizar
        spacer(col, 18)
        col.addView(caption("Personalizar"))
        val custom = group(col)
        val spacings = listOf(1.12f, 1.3f, 1.55f)
        custom.addView(segmentRow("Interlineado", listOf("Compacto", "Normal", "Amplio"),
            spacings.indexOfFirst { kotlin.math.abs(it - prefs.lineSpacing) < 0.05f }.coerceAtLeast(1)) {
            prefs.lineSpacing = spacings[it]; onRelayout()
        })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        val margins = listOf(0.6f, 1f, 1.5f)
        custom.addView(segmentRow("Márgenes", listOf("Estrechos", "Normales", "Amplios"),
            margins.indexOfFirst { kotlin.math.abs(it - prefs.marginScale) < 0.05f }.coerceAtLeast(1)) {
            prefs.marginScale = margins[it]; onRelayout()
        })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(segmentRow("Pasar página", PageAnimation.entries.map { it.label }, prefs.animation.ordinal) {
            prefs.animation = PageAnimation.entries[it]; onAnimation()
        })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(segmentRow("Páginas (doble página con el Fold abierto)",
            listOf("Auto", "Una", "Doble"), prefs.layoutMode.ordinal) {
            prefs.layoutMode = LayoutMode.entries[it]; onRelayout()
        })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(switchRow("Justificar texto", prefs.justify) { prefs.justify = it; onRelayout() })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(switchRow("Lectura biónica (inicio de palabra en negrita)", prefs.bionic) { prefs.bionic = it; onRelayout() })
        onVocabMarks?.let { cb ->
            custom.addView(hairline(ctx, ctx.dpi(16)))
            custom.addView(switchRow("Marcar palabras de tu vocabulario (tócalas para ver su significado)", prefs.markVocab) {
                prefs.markVocab = it; cb()
            })
        }
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(switchRow("Estilos del libro (alineación, cursivas, tamaños)", prefs.bookStyles) { prefs.bookStyles = it; onRelayout() })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(switchRow("Pasar página con el volumen", prefs.volumeKeys) { prefs.volumeKeys = it })
        custom.addView(hairline(ctx, ctx.dpi(16)))
        custom.addView(switchRow("Mantener pantalla encendida", prefs.keepScreenOn) {
            prefs.keepScreenOn = it; onKeepScreenOn()
        })

        dialog.setContentView(scroll)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.maxWidth = ctx.dpi(680)
        dialogRef = dialog
        dialog.show()
    }

    private var dialogRef: BottomSheetDialog? = null

    // ---------------------------------------------------------------- piezas

    private fun group(parent: LinearLayout): LinearLayout {
        val g = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(ctx.color(R.color.group_bg), ctx.dp(12f))
            clipToOutline = true
        }
        parent.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return g
    }

    private fun spacer(parent: LinearLayout, h: Int) =
        parent.addView(View(ctx), LinearLayout.LayoutParams(1, ctx.dpi(h)))

    private fun caption(text: String) = TextView(ctx).apply {
        this.text = text
        setTextAppearance(R.style.Text_Caption)
        setPadding(ctx.dpi(16), 0, 0, ctx.dpi(8))
    }

    private fun icon(res: Int, sizeDp: Int) = ImageView(ctx).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(ctx.color(R.color.label_secondary))
        layoutParams = LinearLayout.LayoutParams(ctx.dpi(sizeDp), ctx.dpi(sizeDp))
    }

    private fun sizeButton(label: String, sizeSp: Float, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        gravity = Gravity.CENTER
        typeface = Typeface.SERIF
        setTextColor(ctx.color(R.color.label))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        val tv = TypedValue()
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        setBackgroundResource(tv.resourceId)
        setOnClickListener {
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            onClick()
        }
    }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dpi(50)
            setPadding(ctx.dpi(16), ctx.dpi(4), ctx.dpi(12), ctx.dpi(4))
        }
        row.addView(TextView(ctx).apply {
            text = label
            setTextAppearance(R.style.Text_Body)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = MaterialSwitch(ctx).apply {
            isChecked = checked
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ctx.color(R.color.accent), ctx.color(R.color.seg_bg))
            )
            thumbTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            trackDecorationTintList = ColorStateList.valueOf(0)
            setOnCheckedChangeListener { _, c -> onChange(c) }
        }
        row.addView(sw)
        return row
    }

    private fun segmentRow(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dpi(16), ctx.dpi(12), ctx.dpi(16), ctx.dpi(12))
        }
        row.addView(TextView(ctx).apply {
            text = label
            setTextAppearance(R.style.Text_Body)
            setPadding(0, 0, 0, ctx.dpi(8))
        })
        val seg = SegmentedControl(ctx)
        seg.setOptions(options, selected)
        seg.onSelected = onSelect
        row.addView(seg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun themeTile(t: ReaderTheme): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dpi(5), ctx.dpi(4), ctx.dpi(5), ctx.dpi(10))
        }
        val swatch = TextView(ctx).apply {
            text = "Aa"
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(prefs.colorsFor(t).text)
            tag = t
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                if (t == ReaderTheme.PERSONAL) {
                    showCustomThemeEditor(activity, prefs) {
                        onTheme(t)
                        refreshTiles()
                    }
                } else {
                    onTheme(t)
                    refreshTiles()
                }
            }
        }
        box.addView(swatch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(62)))
        box.addView(TextView(ctx).apply {
            text = t.label
            gravity = Gravity.CENTER
            maxLines = 1
            setTextAppearance(R.style.Text_Footnote)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, ctx.dpi(6), 0, 0)
        })
        themeTiles += t to swatch
        return box
    }

    /** Muestra un tema generado (o el botón «+») en la fila de temas de la biblioteca. */
    private fun libraryThemeTile(
        t: BookTheme?,
        label: String,
        sample: String,
        onLongClick: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dpi(5), ctx.dpi(4), ctx.dpi(5), ctx.dpi(10))
            layoutParams = LinearLayout.LayoutParams(ctx.dpi(88), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val active = t != null && BookThemes.isActive(prefs, t)
        val swatch = TextView(ctx).apply {
            text = sample
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (t == null) 26f else 22f)
            setTextColor(t?.text ?: accent)
            background = roundRect(
                t?.paper ?: ctx.color(R.color.fill), ctx.dp(14f),
                if (active) accent else ctx.color(R.color.separator),
                if (active) ctx.dpi(3) else ctx.dpi(1),
            )
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
        }
        box.addView(swatch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dpi(62)))
        box.addView(TextView(ctx).apply {
            text = label.substringBefore(" · ")
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextAppearance(R.style.Text_Footnote)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, ctx.dpi(6), 0, 0)
        })
        if (t != null) box.addView(TextView(ctx).apply {
            text = label.substringAfter(" · ", "")
            gravity = Gravity.CENTER
            maxLines = 1
            setTextAppearance(R.style.Text_Footnote)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        return box
    }

    private fun refreshTiles() {
        val current = prefs.theme
        themeTiles.forEach { (t, v) ->
            val sel = t == current
            val c = prefs.colorsFor(t)
            (v as? TextView)?.setTextColor(c.text)
            v.background = roundRect(
                c.paper, ctx.dp(14f),
                if (sel) accent else ctx.color(R.color.separator),
                if (sel) ctx.dpi(3) else ctx.dpi(1)
            )
        }
    }
}
