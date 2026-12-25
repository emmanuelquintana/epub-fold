package com.emmanuel.epubfold

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Lector de PDF y cómics (CBZ/CBR): páginas como imágenes, doble página con el
 * Fold abierto, zoom con dos dedos o doble toque y lectura de derecha a izquierda (manga).
 */
class ImageReaderActivity : AppCompatActivity() {

    /** Acento elegido en «Apariencia», en su versión oscura (la barra del lector es oscura). */
    private val accent by lazy { AppAccent.color(this, true) }

    private lateinit var library: Library
    private lateinit var entry: BookEntry
    private lateinit var stats: ReadingStats
    private lateinit var sp: android.content.SharedPreferences
    private var book: ImageBook? = null

    private lateinit var pageView: SpreadView
    private lateinit var webtoon: WebtoonView
    private lateinit var image: ComicImageSettings
    private lateinit var btnMode: ImageButton

    /** Proporción de cada página (antes de recortar), para colocar panorámicas solas. */
    private var pageAspects: FloatArray? = null
    /** Proporción tras recortar márgenes (se escribe desde el hilo que dibuja: mapa concurrente). */
    private val croppedAspects = java.util.concurrent.ConcurrentHashMap<Int, Float>()
    /** Zona de la página que queda tras recortar, normalizada 0–1 (para situar el texto del PDF). */
    private val cropRects = java.util.concurrent.ConcurrentHashMap<Int, android.graphics.RectF>()
    private var imageDialog: androidx.appcompat.app.AlertDialog? = null
    /** Viñetas detectadas por página. */
    private val panelCache = HashMap<Int, List<FloatArray>>()
    private var panelIndex = 0
    /** Al retroceder de página en modo viñetas, empezar por la última. */
    private var panelFromEnd = false
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var info: TextView
    private lateinit var btnRtl: ImageButton
    private lateinit var btnSpread: ImageButton
    private lateinit var loading: ProgressBar
    private lateinit var insets: WindowInsetsControllerCompat

    /** Grupos de páginas que se ven a la vez (1 o 2). */
    private var slots: List<IntArray> = emptyList()
    private var slot = 0
    private var startPage = 0
    private var overlay = false
    private var renderJob: Job? = null
    private var lastActivity = 0L
    private var cacheSize = 0 to 0
    private val cache = object : LruCache<Int, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }

    private var rtl: Boolean
        get() = sp.getBoolean("rtl_${entry.id}", sp.getBoolean("rtlDefault", false))
        set(v) = sp.edit().putBoolean("rtl_${entry.id}", v).putBoolean("rtlDefault", v).apply()

    /** 0 automático (doble con el Fold abierto), 1 una página, 2 doble. */
    private var spreadMode: Int
        get() = sp.getInt("imageSpread", 0)
        set(v) = sp.edit().putInt("imageSpread", v).apply()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = Library(this)
        stats = ReadingStats(this)
        sp = getSharedPreferences("reader", MODE_PRIVATE)
        image = ComicImageSettings(sp)
        val e = intent.getStringExtra(ReaderActivity.EXTRA_ID)?.let { library.get(it) }
        if (e == null) {
            finish()
            return
        }
        entry = e
        startPage = intent.getIntExtra(ReaderActivity.EXTRA_CHAPTER, e.chapter).coerceAtLeast(0)
        if (intent.hasExtra(ReaderActivity.EXTRA_START)) {
            pendingSelect = Triple(
                startPage,
                intent.getIntExtra(ReaderActivity.EXTRA_START, 0),
                intent.getIntExtra(ReaderActivity.EXTRA_END, 0),
            )
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (ReaderPrefs(this).keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        insets = WindowInsetsControllerCompat(window, window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        insets.isAppearanceLightStatusBars = false

        // Modo Flex: medio doblado en horizontal, la página arriba y los controles abajo
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                androidx.window.layout.WindowInfoTracker.getOrCreate(this@ImageReaderActivity)
                    .windowLayoutInfo(this@ImageReaderActivity)
                    .collect { info ->
                        val fold = info.displayFeatures.filterIsInstance<androidx.window.layout.FoldingFeature>().firstOrNull()
                        val flex = fold != null && fold.state == androidx.window.layout.FoldingFeature.State.HALF_OPENED &&
                            fold.orientation == androidx.window.layout.FoldingFeature.Orientation.HORIZONTAL
                        setFlex(if (flex) fold!!.bounds else null)
                    }
            }
        }

        lifecycleScope.launch {
            val b = runCatching { withContext(Dispatchers.IO) { Formats.open(entry.format, File(entry.path)) } }
            b.onSuccess {
                book = it
                // Proporciones de todas las páginas (rápido: sólo lee las cabeceras)
                pageAspects = withContext(Dispatchers.IO) {
                    FloatArray(it.pageCount) { i -> runCatching { it.aspect(i) }.getOrDefault(0.7f) }
                }
                loading.visibility = View.GONE
                relayout()
            }.onFailure {
                Toast.makeText(this@ImageReaderActivity, "No se pudo abrir: ${it.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private val handsFree by lazy { HandsFree(this) { forward -> if (!overlay) turn(forward) } }

    override fun onResume() {
        super.onResume()
        if (::entry.isInitialized) {
            lastActivity = SystemClock.elapsedRealtime()
            handsFree.start(ReaderPrefs(this).handsFree)
        }
    }

    override fun onPause() {
        super.onPause()
        if (!::entry.isInitialized) return
        handsFree.stop()
        stopListening()
        markActivity()
        lastActivity = 0L
        savePosition()
        CloudSync.schedulePush(applicationContext, entry.id)
        Widgets.updateAll(applicationContext)
        Clubs.pushProgress(applicationContext, entry.id)
    }

    override fun onDestroy() {
        super.onDestroy()
        renderJob?.cancel()
        tts?.shutdown()
        tts = null
        // Cerramos en segundo plano por si aún se está dibujando una página
        book?.let { b -> Thread { runCatching { b.close() } }.start() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        pageView.post { relayout() }
    }

    // ---------------------------------------------------------------- interfaz

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(BG) }
        pageView = SpreadView(this)
        root.addView(pageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        webtoon = WebtoonView(this).apply { visibility = View.GONE }
        root.addView(webtoon, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loading = ProgressBar(this)
        root.addView(loading, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xE6121214.toInt())
            setPadding(dpi(10), dpi(6), dpi(10), dpi(6))
            visibility = View.GONE
        }
        topBar.addView(iconButton(R.drawable.ic_back, "Atrás") { finish() })
        topBar.addView(TextView(this).apply {
            text = entry.title
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dpi(10), 0, dpi(10), 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnMode = iconButton(R.drawable.ic_panel, "Modo de lectura: páginas, viñeta a viñeta o vertical") { chooseMode() }
        btnSpread = iconButton(R.drawable.ic_spread, "Una o dos páginas") { chooseSpread() }
        btnRtl = iconButton(R.drawable.ic_rtl, "Leer de derecha a izquierda (manga)") { toggleRtl() }
        if (entry.format == BookFormat.PDF) {
            // PDF: buscar y las herramientas de texto a mano; viñetas y manga pasan al menú «Más»
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                topBar.addView(iconButton(R.drawable.ic_search, "Buscar en el PDF") { showSearch() })
            }
            topBar.addView(iconButton(R.drawable.ic_sun, "Imagen: contraste, brillo, blanco y negro y márgenes") { showImageSettings() })
            topBar.addView(btnSpread)
            topBar.addView(iconButton(R.drawable.ic_more, "Más opciones") { showPdfMenu() })
        } else {
            topBar.addView(btnMode)
            topBar.addView(iconButton(R.drawable.ic_sun, "Imagen: contraste, brillo, blanco y negro y márgenes") { showImageSettings() })
            topBar.addView(btnSpread)
            topBar.addView(btnRtl)
        }
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6121214.toInt())
            setPadding(dpi(16), dpi(8), dpi(16), dpi(12))
            visibility = View.GONE
        }
        seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, v: Int, fromUser: Boolean) {
                    if (fromUser) info.text = "Página ${v + 1} de ${book?.pageCount ?: 0}"
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    if (image.mode == 2) webtoon.scrollToPage(sb.progress) else showSlot(slotFor(sb.progress))
                }
            })
        }
        bottomBar.addView(seek)
        info = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        bottomBar.addView(info)
        root.addView(bottomBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, i ->
            val b = i.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topBar.updatePadding(top = b.top + dpi(6), left = b.left + dpi(10), right = b.right + dpi(10))
            bottomBar.updatePadding(bottom = b.bottom + dpi(12), left = b.left + dpi(16), right = b.right + dpi(16))
            i
        }
        setContentView(root)
        updateButtons()

        pageView.bgColor = BG
        pageView.animation = ReaderPrefs(this).animation
        pageView.onCenterTap = { setOverlay(!overlay) }
        pageView.onSize = { relayout() }
        pageView.neighbor = { forward -> (slot + if (forward) 1 else -1).takeIf { it in slots.indices } }
        pageView.slotContent = { s ->
            val b = book
            val pages = slots.getOrNull(s)
            if (b == null || pages == null) null
            else {
                val ordered = if (rtl) pages.reversedArray() else pages
                SpreadView.Content(ordered.map { aspectOf(it) }, ordered.map { cache.get(it) })
            }
        }
        pageView.onFlipped = { target ->
            markActivity()
            showSlot(target)
        }
        pageView.onEdgeReached = { forward ->
            if (forward) Toast.makeText(this, "Fin del libro", Toast.LENGTH_SHORT).show()
        }
        pageView.onZoomSettled = { z -> renderHiRes(z) }
        pageView.onLongPressAt = { i, u, v -> pdfLongPress(i, u, v) }
        pageView.onTapAt = { i, u, v -> pdfTap(i, u, v) }
        pageView.markColor = (accent and 0x00FFFFFF) or 0x55000000
        pageView.onPanelStep = { forward -> panelStep(forward) }
        pageView.onLongPressPage = { i ->
            val pages = slots.getOrNull(slot)
            if (pages != null) {
                val ordered = if (rtl) pages.reversedArray() else pages
                val p = ordered.getOrNull(i) ?: ordered.first()
                cache.get(p)?.let { bmp ->
                    runCatching { DragDrop.dragImage(this, pageView, bmp, "${cleanBookTitle(entry.title)} p${p + 1}") }
                }
            }
        }
        pageView.imageFilter = image.filter()

        webtoon.aspect = { p -> aspectOf(p) }
        webtoon.cached = { p -> cache.get(p) }
        webtoon.render = { p, w, done ->
            val b = book
            if (b == null) done(null) else lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { runCatching { renderPage(b, p, w, (w / aspectOf(p)).toInt() + 1) }.getOrNull() }
                bmp?.let { cache.put(p, it) }
                done(bmp)
            }
        }
        webtoon.onPageVisible = { p ->
            slot = slotFor(p)
            markActivity()
            seek.progress = p
            info.text = "Página ${p + 1} de ${book?.pageCount ?: 0}"
            savePage(p)
        }
        webtoon.onCenterTap = { setOverlay(!overlay) }
        webtoon.imageFilter = image.filter()
    }

    private fun iconButton(res: Int, desc: String, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        contentDescription = desc
        imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
        background = roundRect(0x33FFFFFF, dp(22f))
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setPadding(dpi(11), dpi(11), dpi(11), dpi(11))
        layoutParams = LinearLayout.LayoutParams(dpi(44), dpi(44)).apply { marginStart = dpi(6) }
        setOnClickListener { onClick() }
        Motion.pressable(this, 0.92f)
    }

    private var flexPanel: LinearLayout? = null
    private var flexInfo: TextView? = null

    private fun setFlex(fold: android.graphics.Rect?) {
        val root = pageView.parent as FrameLayout
        if (fold == null) {
            flexPanel?.visibility = View.GONE
            listOf<View>(pageView, webtoon).forEach { v ->
                v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { height = FrameLayout.LayoutParams.MATCH_PARENT }
            }
            return
        }
        if (root.height == 0) { root.post { setFlex(fold) }; return }
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val top = (fold.top - loc[1]).coerceAtLeast(dpi(200))
        listOf<View>(pageView, webtoon).forEach { v ->
            v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { height = top; gravity = Gravity.TOP }
        }
        val panel = flexPanel ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF1C1C1E.toInt())
            setPadding(dpi(24), dpi(12), dpi(24), dpi(12))
            flexInfo = TextView(this@ImageReaderActivity).apply {
                setTextColor(0xFFE5E5EA.toInt())
                gravity = Gravity.CENTER
                textSize = 14f
            }
            addView(flexInfo)
            val row = LinearLayout(this@ImageReaderActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, dpi(14), 0, 0)
            }
            fun button(label: String, filled: Boolean, onClick: () -> Unit) = TextView(this@ImageReaderActivity).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 16f
                setTextColor(0xFFFFFFFF.toInt())
                background = roundRect(if (filled) accent else 0x33FFFFFF, dp(16f))
                setPadding(dpi(16), dpi(14), dpi(16), dpi(14))
                setOnClickListener { onClick() }
            }
            row.addView(button("‹ Anterior", false) { turn(false) }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(button("Modo", true) { chooseMode() }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dpi(10); marginEnd = dpi(10)
            })
            row.addView(button("Siguiente ›", false) { turn(true) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(row, LinearLayout.LayoutParams(-1, -2))
        }.also { flexPanel = it; root.addView(it) }
        panel.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, (root.height - (fold.bottom - loc[1])).coerceAtLeast(dpi(120)), Gravity.BOTTOM
        )
        panel.visibility = View.VISIBLE
        flexInfo?.text = info.text
        setOverlay(false)
    }

    private fun chooseMode() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Modo de lectura")
            .setSingleChoiceItems(arrayOf(
                "Páginas (pasar la hoja)",
                "Viñeta a viñeta (zoom guiado)",
                "Vertical continuo (webtoon / manhwa)",
            ), image.mode) { d, which ->
                image.mode = which
                updateButtons()
                relayout()
                d.dismiss()
                if (which == 1) Toast.makeText(this, "Toca los bordes o desliza para ir de viñeta en viñeta. Doble toque: página entera.", Toast.LENGTH_LONG).show()
            }
            .show()
    }

    /** Contraste, brillo, blanco y negro y recorte de márgenes, aplicados al momento. */
    private fun showImageSettings() {
        // Un segundo toque mientras se abre no crea otra ventana encima
        if (imageDialog?.isShowing == true || isFinishing) return
        // El deslizador exige que el valor caiga justo en un paso: se ajusta antes de dárselo
        fun snap(v: Float, from: Float, to: Float, step: Float): Float {
            val n = Math.round((v.coerceIn(from, to) - from) / step)
            return (from + n * step).coerceIn(from, to)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(8), dpi(22), 0)
        }
        fun label(t: String) = TextView(this).apply { text = t; setTextAppearance(R.style.Text_Subhead); setPadding(0, dpi(10), 0, 0) }
        fun apply() {
            val f = image.filter()
            pageView.imageFilter = f
            webtoon.imageFilter = f
        }
        box.addView(label("Contraste"))
        box.addView(com.google.android.material.slider.Slider(this).apply {
            valueFrom = 0.6f; valueTo = 1.8f; stepSize = 0.05f
            value = snap(image.contrast, 0.6f, 1.8f, 0.05f)
            addOnChangeListener { _, v, _ -> image.contrast = v; apply() }
        })
        box.addView(label("Brillo"))
        box.addView(com.google.android.material.slider.Slider(this).apply {
            valueFrom = -60f; valueTo = 60f; stepSize = 5f
            value = snap(image.brightness, -60f, 60f, 5f)
            addOnChangeListener { _, v, _ -> image.brightness = v; apply() }
        })
        box.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Blanco y negro (escaneos amarillentos, manga)"
            isChecked = image.grayscale
            setOnCheckedChangeListener { _, c -> image.grayscale = c; apply() }
        })
        box.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Recortar márgenes blancos o negros"
            isChecked = image.crop
            setOnCheckedChangeListener { _, c ->
                image.crop = c
                // Primero se paran los dibujos en curso: si no, mezclaban páginas recortadas y sin recortar
                renderJob?.cancel()
                hiResJob?.cancel()
                pageView.dropHiRes()
                cache.evictAll()
                croppedAspects.clear()
                cropRects.clear()
                panelCache.clear()
                relayout()
            }
        })
        imageDialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Imagen")
            .setView(box)
            .setNeutralButton("Restablecer") { _, _ ->
                image.contrast = 1f; image.brightness = 0f; image.grayscale = false
                apply()
            }
            .setPositiveButton("Listo", null)
            .show()
    }

    private fun updateButtons() {
        btnMode.imageTintList = ColorStateList.valueOf(if (image.mode != 0) accent else 0xFFFFFFFF.toInt())
        btnRtl.imageTintList = ColorStateList.valueOf(if (rtl) accent else 0xFFFFFFFF.toInt())
        btnSpread.imageTintList = ColorStateList.valueOf(if (spreadMode == 2) accent else 0xFFFFFFFF.toInt())
    }

    private fun chooseSpread() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Páginas")
            .setSingleChoiceItems(arrayOf("Automático (doble con el Fold abierto)", "Una página", "Doble página"), spreadMode) { d, which ->
                spreadMode = which
                updateButtons()
                relayout()
                d.dismiss()
            }
            .show()
    }

    private fun setOverlay(show: Boolean) {
        overlay = show
        listOf(topBar, bottomBar).forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
        if (show) insets.show(WindowInsetsCompat.Type.systemBars()) else insets.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ---------------------------------------------------------------- páginas

    private fun wantsSpread(): Boolean = when (spreadMode) {
        1 -> false
        2 -> true
        else -> pageView.width / resources.displayMetrics.density >= 600f && pageView.width > pageView.height * 0.9f
    }

    /** Recalcula los grupos de páginas (al abrir, plegar/desplegar o cambiar el modo). */
    private fun relayout() {
        val b = book ?: return
        if (pageView.width == 0) return
        val first = slots.getOrNull(slot)?.first() ?: startPage
        val n = b.pageCount
        val vertical = image.mode == 2
        pageView.visibility = if (vertical) View.GONE else View.VISIBLE
        webtoon.visibility = if (vertical) View.VISIBLE else View.GONE
        pageView.panelMode = image.mode == 1
        val list = ArrayList<IntArray>()
        // Una página que ya es doble (más ancha que alta) se muestra sola, a todo lo ancho
        fun wide(i: Int) = (pageAspects?.getOrNull(i) ?: 0.7f) > 1.05f
        if (wantsSpread() && image.mode == 0) {
            // La portada va sola, como en un libro impreso
            list += intArrayOf(0)
            var i = 1
            while (i < n) {
                if (wide(i)) {
                    list += intArrayOf(i); i++
                } else if (i + 1 < n && !wide(i + 1)) {
                    list += intArrayOf(i, i + 1); i += 2
                } else {
                    list += intArrayOf(i); i++
                }
            }
        } else {
            for (i in 0 until n) list += intArrayOf(i)
        }
        slots = list
        if (cacheSize != pageView.width to pageView.height) {
            cache.evictAll()
            cacheSize = pageView.width to pageView.height
        }
        seek.max = max(0, n - 1)
        if (vertical) {
            slot = slotFor(first)
            webtoon.pageCount = n
            webtoon.reload()
            webtoon.scrollToPage(first)
            seek.progress = first
            info.text = "Página ${first + 1} de $n"
            return
        }
        panelFromEnd = false
        showSlot(slotFor(first))
    }

    private fun aspectOf(p: Int): Float =
        croppedAspects[p] ?: pageAspects?.getOrNull(p) ?: book?.aspectSafe(p) ?: 0.7f

    /** Dibuja una página y, si está activado, le recorta los márgenes. */
    private fun renderPage(b: ImageBook, p: Int, w: Int, h: Int): Bitmap? {
        val bmp = b.render(p, w, h) ?: return null
        if (!image.crop) {
            cropRects.remove(p)
            return bmp
        }
        // Si falta memoria para recortar, mejor la página entera que cerrar la app
        return try {
            cropMargins(bmp, p)
        } catch (e: OutOfMemoryError) {
            cache.trimToSize(cache.maxSize() / 2)
            bmp
        }
    }

    private fun cropMargins(bmp: Bitmap, p: Int): Bitmap {
        val g = ImageAnalysis.gray(bmp, 240)
        val r = ImageAnalysis.contentBounds(g.lum, g.w, g.h) ?: return bmp
        val sx = bmp.width.toFloat() / g.w
        val sy = bmp.height.toFloat() / g.h
        val pad = (2 * sx).toInt()
        val l = (r[0] * sx).toInt() - pad
        val t = (r[1] * sy).toInt() - pad
        val rr = (r[2] * sx).toInt() + pad
        val bb = (r[3] * sy).toInt() + pad
        val x = l.coerceAtLeast(0)
        val y = t.coerceAtLeast(0)
        val cw = (rr.coerceAtMost(bmp.width) - x)
        val ch = (bb.coerceAtMost(bmp.height) - y)
        // Si apenas hay margen no merece la pena recortar
        if (cw < bmp.width * 0.4f || ch < bmp.height * 0.4f || (cw > bmp.width * 0.97f && ch > bmp.height * 0.97f)) {
            cropRects.remove(p)
            return bmp
        }
        val fullW = bmp.width.toFloat()
        val fullH = bmp.height.toFloat()
        val out = Bitmap.createBitmap(bmp, x, y, cw, ch)
        // La página entera ya no se usa: antes quedaban las dos en memoria (el doble por página)
        if (out !== bmp) bmp.recycle()
        croppedAspects[p] = cw.toFloat() / ch
        cropRects[p] = android.graphics.RectF(x / fullW, y / fullH, (x + cw) / fullW, (y + ch) / fullH)
        return out
    }

    // ---------------------------------------------------------------- viñeta a viñeta

    private fun currentPanels(): List<FloatArray>? = slots.getOrNull(slot)?.first()?.let { panelCache[it] }

    /** Mueve a la viñeta siguiente/anterior de la página; false si no quedan. */
    private fun panelStep(forward: Boolean): Boolean {
        val panels = currentPanels() ?: return false
        val next = panelIndex + if (forward) 1 else -1
        if (next !in panels.indices) {
            panelFromEnd = !forward
            return false
        }
        panelIndex = next
        markActivity()
        pageView.focusOn(panels[next])
        return true
    }

    /** Detecta las viñetas de la página ya dibujada y encuadra la primera (o la última). */
    private fun startPanels(page: Int, bmp: Bitmap) {
        lifecycleScope.launch {
            val panels = panelCache[page] ?: withContext(Dispatchers.Default) {
                val g = ImageAnalysis.gray(bmp, 360)
                ImageAnalysis.panels(g.lum, g.w, g.h, rtl)
            }.also { panelCache[page] = it }
            if (slots.getOrNull(slot)?.first() != page || !pageView.panelMode) return@launch
            panelIndex = if (panelFromEnd) panels.size - 1 else 0
            panelFromEnd = false
            pageView.focusOn(panels[panelIndex])
        }
    }

    private fun slotFor(page: Int) = slots.indexOfFirst { page in it }.coerceAtLeast(0)

    /** Pasa página con la animación elegida (la vista avisa al terminar con onFlipped). */
    private fun turn(forward: Boolean) {
        if (slots.isEmpty()) return
        when (image.mode) {
            2 -> webtoon.step(forward)
            1 -> if (!panelStep(forward)) pageView.animateTurn(forward)
            else -> pageView.animateTurn(forward)
        }
    }

    private var hiResJob: Job? = null

    /** Con zoom, vuelve a dibujar las páginas visibles a más resolución para que se lean nítidas. */
    private fun renderHiRes(zoom: Float) {
        hiResJob?.cancel()
        val b = book ?: return
        if (zoom <= 1.2f || slots.isEmpty()) return
        val current = slot
        val pages = slots[current]
        val ordered = if (rtl) pages.reversedArray() else pages
        val factor = zoom.coerceAtMost(3f)
        val w = (pageView.width / pages.size * factor).toInt()
        val h = (pageView.height * factor).toInt()
        hiResJob = lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                ordered.map { p -> runCatching { renderPage(b, p, w, h) }.getOrNull() }
            }
            if (slot == current) pageView.setHiRes(current, list)
        }
    }

    private fun showSlot(index: Int) {
        val b = book ?: return
        if (slots.isEmpty()) return
        slot = index.coerceIn(0, slots.size - 1)
        val pages = slots[slot]
        val ordered = if (rtl) pages.reversedArray() else pages
        pageView.rtl = rtl
        seek.progress = pages.first()
        info.text = if (pages.size == 2) "Páginas ${pages[0] + 1}–${pages[1] + 1} de ${b.pageCount}"
        else "Página ${pages[0] + 1} de ${b.pageCount}"
        flexInfo?.text = info.text
        savePosition()

        val w = pageView.width / pages.size
        val h = pageView.height
        val cached = ordered.map { cache.get(it) }
        pageView.setSlot(slot, ordered.map { aspectOf(it) }, cached)
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            val bitmaps = ordered.map { p ->
                cache.get(p) ?: withContext(Dispatchers.IO) { runCatching { renderPage(b, p, w * 5 / 4, h * 5 / 4) }.getOrNull() }
                    ?.also { cache.put(p, it) }
            }
            pageView.setSlot(slot, ordered.map { aspectOf(it) }, bitmaps)
            updateMarks()
            loadPageText(pages)
            if (speakAfterTurn) {
                speakAfterTurn = false
                speakCurrent()
            }
            if (pageView.panelMode) bitmaps.firstOrNull()?.let { startPanels(ordered.first(), it) }
            // Precarga las páginas vecinas
            listOf(slot + 1, slot - 1).filter { it in slots.indices }.flatMap { slots[it].toList() }.forEach { p ->
                if (cache.get(p) == null) {
                    withContext(Dispatchers.IO) { runCatching { renderPage(b, p, w * 5 / 4, h * 5 / 4) }.getOrNull() }?.let {
                        cache.put(p, it)
                        pageView.invalidate()
                    }
                }
            }
        }
    }

    private fun ImageBook.aspectSafe(i: Int) = runCatching { aspect(i) }.getOrDefault(0.7f)

    private fun savePosition() {
        if (image.mode == 2) {
            slots.getOrNull(slot)?.first()?.let { savePage(it) }
            return
        }
        val b = book ?: return
        val pages = slots.getOrNull(slot) ?: return
        val last = pages.last()
        val progress = if (b.pageCount <= 1) 1f else last.toFloat() / (b.pageCount - 1)
        val id = entry.id
        val first = pages.first()
        lifecycleScope.launch(Dispatchers.IO) { library.updatePosition(id, first, 0, progress) }
    }

    /** Guarda la posición en modo vertical. */
    // ---------------------------------------------------------------- texto del PDF (Android 15+)

    private val pdf get() = book as? PdfBook
    /** Texto de cada página ya leída (para buscar, elegir frases y escuchar). */
    private val pageTexts = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val pageLinks = java.util.concurrent.ConcurrentHashMap<Int, List<PdfLink>>()
    private val searchMarks = java.util.concurrent.ConcurrentHashMap<Int, List<List<android.graphics.RectF>>>()
    private var searchQuery: String? = null
    private var selection: PdfSelection? = null
    private var selectionBar: View? = null
    /** Selección pendiente al abrir desde el vocabulario: página, inicio y fin. */
    private var pendingSelect: Triple<Int, Int, Int>? = null
    private var pdfLang = ""
    private var textHintShown = false

    private fun orderedPages(): IntArray? = slots.getOrNull(slot)?.let { if (rtl) it.reversedArray() else it }

    private fun textOf(pdf: PdfBook, p: Int): String = pageTexts.getOrPut(p) { pdf.pageText(p) }

    /** Del punto tocado en la imagen (quizá recortada) al punto de la página completa. */
    private fun toPage(p: Int, u: Float, v: Float): Pair<Float, Float> {
        val c = cropRects[p] ?: return u to v
        return (c.left + u * c.width()) to (c.top + v * c.height())
    }

    /** De un rectángulo de la página completa a la imagen que se ve (quizá recortada). */
    private fun toView(p: Int, r: android.graphics.RectF): android.graphics.RectF {
        val c = cropRects[p] ?: return r
        val w = c.width().coerceAtLeast(0.01f)
        val h = c.height().coerceAtLeast(0.01f)
        return android.graphics.RectF((r.left - c.left) / w, (r.top - c.top) / h, (r.right - c.left) / w, (r.bottom - c.top) / h)
    }

    private fun updateMarks() {
        val ordered = orderedPages() ?: return
        pageView.marks = ordered.map { p ->
            val out = ArrayList<android.graphics.RectF>()
            selection?.takeIf { it.page == p }?.rects?.forEach { out += toView(p, it) }
            searchMarks[p]?.forEach { m -> m.forEach { out += toView(p, it) } }
            out
        }
    }

    /** Al mostrar páginas de un PDF: su texto, sus enlaces y, si se está buscando, las coincidencias. */
    private fun loadPageText(pages: IntArray) {
        val pdf = pdf ?: return
        if (android.os.Build.VERSION.SDK_INT < 35) return
        lifecycleScope.launch {
            val anyText = withContext(Dispatchers.IO) {
                var found = false
                for (p in pages) {
                    if (textOf(pdf, p).isNotBlank()) found = true
                    if (!pageLinks.containsKey(p)) pageLinks[p] = pdf.links(p)
                    val q = searchQuery
                    if (q != null && !searchMarks.containsKey(p)) searchMarks[p] = pdf.search(p, q)
                }
                found
            }
            if (anyText && pdfLang.isEmpty()) {
                val sample = pages.joinToString(" ") { pageTexts[it].orEmpty() }.take(1500)
                pdfLang = WordLookup.detectLanguage(sample)?.takeIf { it != "und" }.orEmpty()
            }
            if (anyText && !textHintShown && !sp.getBoolean("pdfTextHint", false)) {
                textHintShown = true
                sp.edit().putBoolean("pdfTextHint", true).apply()
                Toast.makeText(this@ImageReaderActivity, "Mantén pulsada una palabra para copiarla, definirla o traducirla", Toast.LENGTH_LONG).show()
            }
            pendingSelect?.let { (pg, st, en) ->
                if (pg in pages) {
                    pendingSelect = null
                    withContext(Dispatchers.IO) { pdf.range(pg, st, en) }?.let { select(it) }
                }
            }
            updateMarks()
        }
    }

    private fun pdfLongPress(i: Int, u: Float, v: Float): Boolean {
        val pdf = pdf ?: return false
        if (android.os.Build.VERSION.SDK_INT < 35) return false
        val p = orderedPages()?.getOrNull(i) ?: return false
        // Página escaneada (solo imagen): se mantiene arrastrar la página a otra app
        if (pageTexts[p]?.isBlank() == true) return false
        val (pu, pv) = toPage(p, u, v)
        lifecycleScope.launch {
            val s = withContext(Dispatchers.IO) { pdf.wordAt(p, pu, pv) }
            if (s == null) Toast.makeText(this@ImageReaderActivity, "Aquí no hay texto", Toast.LENGTH_SHORT).show()
            else select(s)
        }
        return true
    }

    private fun pdfTap(i: Int, u: Float, v: Float): Boolean {
        if (selection != null) {
            clearSelection()
            return true
        }
        val p = orderedPages()?.getOrNull(i) ?: return false
        val (pu, pv) = toPage(p, u, v)
        val slop = 0.012f
        val link = pageLinks[p]?.firstOrNull { l ->
            l.rects.any { r -> pu >= r.left - slop && pu <= r.right + slop && pv >= r.top - slop && pv <= r.bottom + slop }
        }
        if (link == null) {
            // Tocar fuera de un enlace quita los resaltados de la búsqueda (y hace lo de siempre)
            if (searchQuery != null) {
                searchQuery = null
                searchMarks.clear()
                updateMarks()
            }
            return false
        }
        if (link.page >= 0) {
            goToPage(link.page)
            Toast.makeText(this, "Página ${link.page + 1}", Toast.LENGTH_SHORT).show()
        } else link.url?.let { url ->
            runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                .onFailure { Toast.makeText(this, "No hay una app para abrir el enlace", Toast.LENGTH_SHORT).show() }
        }
        return true
    }

    private fun goToPage(p: Int) {
        val n = book?.pageCount ?: return
        val target = p.coerceIn(0, n - 1)
        if (image.mode == 2) {
            slot = slotFor(target)
            webtoon.scrollToPage(target)
            seek.progress = target
            info.text = "Página ${target + 1} de $n"
            savePage(target)
        } else showSlot(slotFor(target))
    }

    // ---------------------------------------------------------------- selección

    private fun select(s: PdfSelection) {
        selection = s
        if (overlay) setOverlay(false)
        updateMarks()
        showSelectionBar(s)
    }

    private fun clearSelection() {
        selection = null
        selectionBar?.let { bar ->
            bar.animate().alpha(0f).translationY(dp(12f)).setDuration(140).setInterpolator(Motion.easeOut)
                .withEndAction { (bar.parent as? ViewGroup)?.removeView(bar) }.start()
        }
        selectionBar = null
        updateMarks()
    }

    private fun isWord(t: String) = !t.contains(' ') && t.length in 2..40

    /** Frase que contiene la selección (en los PDF las líneas se cortan con saltos: no cuentan). */
    private fun sentenceRange(text: String, start: Int, stop: Int): Pair<Int, Int> {
        var s = start.coerceIn(0, text.length)
        var e = stop.coerceIn(s, text.length)
        while (s > 0 && s > start - 400 && text[s - 1] !in ".!?…") s--
        while (e < text.length && e < stop + 400 && text[e] !in ".!?…") e++
        if (e < text.length) e++
        while (s < e && text[s].isWhitespace()) s++
        return s to e
    }

    private fun contextOf(s: PdfSelection): String {
        val t = pageTexts[s.page] ?: return ""
        val (a, b) = sentenceRange(t, s.start, s.stop)
        return t.substring(a, b).replace(Regex("\\s+"), " ").trim()
    }

    private fun showSelectionBar(s: PdfSelection) {
        selectionBar?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val root = pageView.parent as FrameLayout
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(6), dpi(6), dpi(6), dpi(6))
        }
        fun chip(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minHeight = dpi(44)
            setPadding(dpi(14), 0, dpi(14), 0)
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF), null, roundRect(0xFFFFFFFF.toInt(), dp(22f)),
            )
            setOnClickListener { onClick() }
            Motion.pressable(this, 0.95f)
        }
        val word = isWord(s.text)
        row.addView(chip("Copiar") {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("EpubFold", s.text))
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
            clearSelection()
        })
        row.addView(chip(if (word) "Definir" else "Explicar") { lookup(s, translate = false) })
        row.addView(chip("Traducir") { lookup(s, translate = true) })
        if (word) row.addView(chip("Guardar palabra") {
            saveWord(s)
            Toast.makeText(this, "«${s.text}» guardada en tu vocabulario", Toast.LENGTH_SHORT).show()
            clearSelection()
        })
        row.addView(chip("Frase completa") { expandToSentence(s) })
        row.addView(chip("Compartir") {
            val text = "“${s.text}”\n— ${cleanBookTitle(entry.title)}, p. ${s.page + 1}"
            runCatching {
                startActivity(android.content.Intent.createChooser(
                    android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(android.content.Intent.EXTRA_TEXT, text), "Compartir"))
            }
            clearSelection()
        })
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
            background = roundRect(0xF2232326.toInt(), dp(28f))
            elevation = dp(8f)
        }
        val navBottom = ViewCompat.getRootWindowInsets(root)
            ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        root.addView(scroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = navBottom + dpi(20)
            leftMargin = dpi(12)
            rightMargin = dpi(12)
        })
        selectionBar = scroll
        if (Motion.enabled()) {
            scroll.alpha = 0f
            scroll.translationY = dp(16f)
            scroll.animate().alpha(1f).translationY(0f).setDuration(Motion.MEDIUM).setInterpolator(Motion.easeOut).start()
        }
    }

    private fun expandToSentence(s: PdfSelection) {
        val pdf = pdf ?: return
        val t = pageTexts[s.page] ?: return
        val (a, b) = sentenceRange(t, s.start, s.stop)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { pdf.range(s.page, a, b) }?.let { select(it) }
        }
    }

    private fun saveWord(s: PdfSelection) {
        Vocabulary(this).add(
            s.text, contextOf(s), entry.title, lang = pdfLang,
            bookId = entry.id, chapter = s.page, start = s.start, end = s.stop,
        )
    }

    /** Definir o traducir, como en los EPUB: las palabras sueltas se guardan en el vocabulario. */
    private fun lookup(s: PdfSelection, translate: Boolean) {
        val word = isWord(s.text)
        if (word) saveWord(s)
        clearSelection()
        LookupSheet(this, lifecycleScope, ReaderPrefs(this), pdfLang) { meaning ->
            if (word && meaning.isNotBlank()) Vocabulary(this).setMeaning(s.text, meaning)
        }.show(s.text, translate)
        if (word) pageView.postDelayed({ WordLookup.fillPending(applicationContext, limit = 5) }, 6000)
    }

    // ---------------------------------------------------------------- buscar

    private fun showSearch() {
        val pdf = pdf ?: return
        if (android.os.Build.VERSION.SDK_INT < 35) {
            Toast.makeText(this, "Buscar en PDF necesita Android 15 o posterior", Toast.LENGTH_LONG).show()
            return
        }
        val n = pdf.pageCount
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(20), dpi(12), dpi(20), dpi(20))
        }
        val field = android.widget.EditText(this).apply {
            hint = "Buscar en «${cleanBookTitle(entry.title)}»"
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setText(searchQuery.orEmpty())
        }
        col.addView(field)
        val status = TextView(this).apply {
            setTextAppearance(R.style.Text_Footnote)
            setPadding(0, dpi(8), 0, dpi(8))
        }
        col.addView(status)
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(androidx.core.widget.NestedScrollView(this).apply { addView(results) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.55f).toInt()))
        var job: Job? = null
        fun doSearch(q: String) {
            job?.cancel()
            results.removeAllViews()
            if (q.trim().length < 2) {
                status.text = "Escribe al menos dos letras"
                return
            }
            val query = q.trim()
            val ql = query.lowercase()
            job = lifecycleScope.launch {
                kotlinx.coroutines.delay(300)
                var hits = 0
                var pagesWith = 0
                var noText = 0
                for (p in 0 until n) {
                    val t = withContext(Dispatchers.IO) { textOf(pdf, p) }
                    if (t.isBlank()) noText++
                    val low = t.lowercase()
                    var i = low.indexOf(ql)
                    var shown = 0
                    if (i >= 0) pagesWith++
                    while (i >= 0 && hits < 300) {
                        hits++
                        if (shown < 3) {
                            shown++
                            results.addView(resultRow(p, t, i, query.length) {
                                dialog.dismiss()
                                searchQuery = query
                                searchMarks.clear()
                                goToPage(p)
                            })
                        }
                        i = low.indexOf(ql, i + ql.length)
                    }
                    if (p % 12 == 0 || p == n - 1) {
                        status.text = "Buscando… página ${p + 1} de $n · $hits resultados"
                    }
                    if (hits >= 300) break
                }
                status.text = when {
                    noText == n -> "Este PDF es una imagen escaneada: no tiene texto en el que buscar."
                    hits == 0 -> "Sin resultados para «$query»"
                    else -> "$hits resultados en $pagesWith páginas" + if (hits >= 300) " (se muestran los primeros)" else ""
                }
            }
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) = doSearch(e?.toString().orEmpty())
        })
        field.setOnEditorActionListener { _, _, _ -> doSearch(field.text.toString()); true }
        dialog.setContentView(col)
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.maxWidth = dpi(640)
        dialog.setOnDismissListener { job?.cancel() }
        dialog.show()
        if (field.text.isNotEmpty()) doSearch(field.text.toString()) else {
            status.text = "Escribe una palabra o una frase"
            field.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
    }

    private fun resultRow(page: Int, text: String, at: Int, len: Int, onClick: () -> Unit): View {
        val from = (at - 60).coerceAtLeast(0)
        val to = (at + len + 90).coerceAtMost(text.length)
        val raw = text.substring(from, to)
        val snippet = android.text.SpannableStringBuilder()
        if (from > 0) snippet.append("…")
        val pre = raw.substring(0, at - from).replace(Regex("\\s+"), " ")
        val hit = raw.substring(at - from, at - from + len)
        val post = raw.substring(at - from + len).replace(Regex("\\s+"), " ")
        snippet.append(pre)
        val s0 = snippet.length
        snippet.append(hit)
        snippet.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), s0, snippet.length, 0)
        snippet.setSpan(android.text.style.ForegroundColorSpan(accent), s0, snippet.length, 0)
        snippet.append(post)
        if (to < text.length) snippet.append("…")
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpi(10), 0, dpi(10))
            minimumHeight = dpi(48)
            val tv = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            addView(TextView(context).apply {
                this.text = "Página ${page + 1}"
                setTextAppearance(R.style.Text_Footnote)
            })
            addView(TextView(context).apply {
                this.text = snippet
                setTextAppearance(R.style.Text_Body)
                maxLines = 3
            })
            setOnClickListener { onClick() }
        }
    }

    // ---------------------------------------------------------------- menú del PDF

    private fun toggleRtl() {
        rtl = !rtl
        Toast.makeText(this, if (rtl) "Derecha a izquierda (manga)" else "Izquierda a derecha", Toast.LENGTH_SHORT).show()
        updateButtons()
        panelCache.clear()
        if (image.mode == 2) relayout() else showSlot(slot)
    }

    private fun showPdfMenu() {
        val text = android.os.Build.VERSION.SDK_INT >= 35
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (text) {
            items += (if (listening) "Detener la lectura en voz alta" else "Escuchar desde esta página") to {
                if (listening) stopListening() else startListening()
            }
            items += "Copiar el texto de esta página" to { copyPageText() }
        }
        items += "Ir a la página…" to { askPage() }
        items += "Modo de lectura (páginas, viñetas, vertical)…" to { chooseMode() }
        items += (if (rtl) "Leer de izquierda a derecha" else "Leer de derecha a izquierda (manga)") to { toggleRtl() }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .show()
    }

    private fun copyPageText() {
        val pdf = pdf ?: return
        val pages = slots.getOrNull(slot) ?: return
        lifecycleScope.launch {
            val t = withContext(Dispatchers.IO) { pages.joinToString("\n\n") { textOf(pdf, it).trim() } }.trim()
            if (t.isEmpty()) {
                Toast.makeText(this@ImageReaderActivity, "Esta página es una imagen escaneada: no tiene texto", Toast.LENGTH_LONG).show()
                return@launch
            }
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("EpubFold", t))
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this@ImageReaderActivity, "Texto copiado", Toast.LENGTH_SHORT).show()
        }
    }

    private fun askPage() {
        val n = book?.pageCount ?: return
        val f = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "1–$n"
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dpi(22), dpi(8), dpi(22), 0)
            addView(f)
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Ir a la página")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Ir") { _, _ ->
                f.text.toString().toIntOrNull()?.let { goToPage(it - 1) }
            }
            .show()
    }

    // ---------------------------------------------------------------- escuchar

    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private var speakAfterTurn = false
    private var stopChip: View? = null

    private fun startListening() {
        listening = true
        showStopChip()
        if (tts == null) {
            tts = android.speech.tts.TextToSpeech(applicationContext) { st ->
                runOnUiThread {
                    if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                        ttsReady = true
                        tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                            override fun onStart(id: String?) {}
                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) {}
                            override fun onDone(id: String?) {
                                if (id?.startsWith("end") == true) runOnUiThread { nextPageAloud() }
                            }
                        })
                        if (listening) speakCurrent()
                    } else {
                        Toast.makeText(this, "No hay voz para leer en este teléfono", Toast.LENGTH_LONG).show()
                        stopListening()
                    }
                }
            }
        } else if (ttsReady) speakCurrent()
    }

    private fun speakCurrent() {
        val pdf = pdf ?: return
        val pages = slots.getOrNull(slot) ?: return
        val engine = tts ?: return
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { pages.joinToString(" ") { textOf(pdf, it) } }
                .replace(Regex("-\\s*\\n\\s*"), "")   // palabras partidas al final de la línea
                .replace(Regex("\\s+"), " ").trim()
            if (!listening) return@launch
            if (text.isEmpty()) {
                nextPageAloud()
                return@launch
            }
            if (pdfLang.isNotEmpty()) runCatching { engine.setLanguage(java.util.Locale.forLanguageTag(pdfLang)) }
            engine.setSpeechRate(ReaderPrefs(this@ImageReaderActivity).ttsRate)
            val max = (android.speech.tts.TextToSpeech.getMaxSpeechInputLength() - 100).coerceAtLeast(500)
            val chunks = ArrayList<String>()
            var rest = text
            while (rest.length > max) {
                var cut = rest.lastIndexOf(". ", max).takeIf { it > max / 2 }?.plus(1) ?: rest.lastIndexOf(' ', max)
                if (cut <= 0) cut = max
                chunks += rest.substring(0, cut)
                rest = rest.substring(cut).trimStart()
            }
            chunks += rest
            chunks.forEachIndexed { i, c ->
                val id = if (i == chunks.size - 1) "end$slot" else "p$slot-$i"
                engine.speak(c, if (i == 0) android.speech.tts.TextToSpeech.QUEUE_FLUSH else android.speech.tts.TextToSpeech.QUEUE_ADD, null, id)
            }
        }
    }

    private fun nextPageAloud() {
        if (!listening) return
        if (slot >= slots.size - 1) {
            stopListening()
            Toast.makeText(this, "Fin del libro", Toast.LENGTH_SHORT).show()
            return
        }
        if (image.mode == 2) {
            goToPage(slots[slot + 1].first())
            speakCurrent()
        } else {
            speakAfterTurn = true
            pageView.animateTurn(true)
        }
    }

    private fun stopListening() {
        listening = false
        speakAfterTurn = false
        tts?.stop()
        stopChip?.let { (it.parent as? ViewGroup)?.removeView(it) }
        stopChip = null
    }

    private fun showStopChip() {
        if (stopChip != null) return
        val root = pageView.parent as FrameLayout
        val chip = TextView(this).apply {
            text = "Detener lectura"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            minHeight = dpi(44)
            setPadding(dpi(16), 0, dpi(16), 0)
            background = roundRect(accent, dp(22f))
            elevation = dp(6f)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_headphones, 0, 0, 0)
            compoundDrawablePadding = dpi(8)
            compoundDrawableTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            setOnClickListener { stopListening() }
            Motion.pressable(this)
        }
        val top = ViewCompat.getRootWindowInsets(root)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        root.addView(chip, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = top + dpi(12)
            rightMargin = dpi(12)
        })
        stopChip = chip
    }

    private fun savePage(p: Int) {
        val b = book ?: return
        val progress = if (b.pageCount <= 1) 1f else p.toFloat() / (b.pageCount - 1)
        val id = entry.id
        lifecycleScope.launch(Dispatchers.IO) { library.updatePosition(id, p, 0, progress) }
    }

    private fun markActivity() {
        val now = SystemClock.elapsedRealtime()
        if (lastActivity > 0L) stats.addSeconds(min(((now - lastActivity) / 1000L).toInt(), 180), entry.key)
        lastActivity = now
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val volume = ReaderPrefs(this).volumeKeys && !overlay
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (volume) { turn(true); return true }
            KeyEvent.KEYCODE_VOLUME_UP -> if (volume) { turn(false); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { turn(!rtl); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { turn(rtl); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> { turn(true); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { turn(false); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val BG = 0xFF151517.toInt()
    }
}
