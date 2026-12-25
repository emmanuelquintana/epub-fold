package com.emmanuel.epubfold

import android.content.Intent
import android.graphics.Typeface
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Vocabulario: las palabras que buscas al leer, con su significado buscado solo
 * (Wikcionario + traducción sin conexión), tarjetas de repaso espaciado, prueba rápida,
 * pronunciación, vuelta a la frase del libro y exportación a Anki.
 */
class VocabActivity : GroupedActivity() {

    override val screenTitle = "Vocabulario"
    private lateinit var vocab: Vocabulary
    private var revealed = false
    private var query = ""
    private var cardBox: LinearLayout? = null
    private var listBox: LinearLayout? = null
    private var status: TextView? = null
    private var fillJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val notifPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (!granted) toast("Sin permiso de notificaciones la palabra del día no puede aparecer") }

    override fun build() {
        vocab = Vocabulary(this)
        cardBox = null
        listBox = null
        status = null
        if (vocab.words.isEmpty()) {
            group().addView(paragraph(
                "Aquí se guardan las palabras que buscas con «Definir» o «Traducir» mientras lees, " +
                    "junto con la frase donde aparecían. Su significado y su traducción se buscan solos, " +
                    "y luego puedes repasarlas como tarjetas o con una prueba rápida."
            ))
            spacer(12)
            group().rows(row("Añadir una palabra…") { addWord() })
            return
        }

        // --- Repaso
        caption("Repasar hoy")
        cardBox = group()
        fillCard()
        spacer(10)
        val practice = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun lp() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dpi(4); marginEnd = dpi(4)
        }
        practice.addView(pill("Prueba rápida", filled = false) { startQuiz() }, lp())
        practice.addView(pill("Añadir palabra", filled = false) { addWord() }, lp())
        col.addView(practice)

        // --- Buscar
        spacer(22)
        caption("Todas las palabras (${vocab.words.size})")
        col.addView(field("Buscar palabra, significado o libro", query).apply {
            (layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, dpi(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    fillList()
                }
            })
        })
        listBox = group()
        fillList()
        status = TextView(this).apply {
            setTextAppearance(R.style.Text_Footnote)
            setPadding(dpi(16), dpi(8), dpi(16), 0)
        }
        col.addView(status)

        spacer(22)
        val wod = WordOfDay.isOn(this)
        group().rows(
            row(
                "Palabra del día",
                sub = "Un aviso diario con una palabra para repasar",
                trailing = if (wod) minutesLabel(WordOfDay.minute(this)) else "No",
            ) { wordOfDaySettings() },
            row("Exportar a Anki…", sub = "Archivo de texto: palabra, significado, frase y libro") { exportAnki() },
        )
        footnote("Toca una palabra para ver su ficha. Mantén pulsada para borrarla.")

        fillPending()
    }

    override fun onDestroy() {
        super.onDestroy()
        fillJob?.cancel()
        tts?.shutdown()
    }

    // ---------------------------------------------------------------- búsqueda automática

    private fun fillPending() {
        val pending = vocab.words.count { it.needsLookup() }
        if (pending == 0 || fillJob?.isActive == true) return
        status?.text = "Buscando significados de $pending palabras…"
        val job = WordLookup.fillPending(this) { left ->
            if (isFinishing || isDestroyed) return@fillPending
            vocab.reload()
            fillList()
            if (!revealed) fillCard()
            status?.text = if (left > 0) "Buscando significados… faltan $left" else ""
        }
        fillJob = job
        job.invokeOnCompletion {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val left = vocab.words.count { it.meaning.isBlank() && it.translation.isBlank() && it.needsLookup() }
                status?.text = if (left > 0) "Sin conexión: el significado de $left palabras se buscará más tarde." else ""
            }
        }
    }

    // ---------------------------------------------------------------- tarjeta

    private fun fillCard() {
        val card = cardBox ?: return
        card.removeAllViews()
        val due = vocab.due()
        val w = due.firstOrNull()
        if (w == null) {
            card.addView(paragraph("¡Al día! No hay tarjetas pendientes. Vuelve mañana o haz una prueba rápida."))
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dpi(20), dpi(22), dpi(20), dpi(18))
        }
        box.addView(TextView(this).apply {
            text = "Quedan ${due.size}"
            setTextAppearance(R.style.Text_Footnote)
        })
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        head.addView(TextView(this).apply {
            text = w.word
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setTextColor(color(R.color.label))
            setPadding(0, dpi(10), dpi(8), dpi(8))
        })
        head.addView(speakButton(w))
        box.addView(head)
        if (w.context.isNotEmpty()) box.addView(TextView(this).apply {
            // La palabra se oculta en la frase para obligar a recordarla
            text = "“" + w.context.replace(Regex(Regex.escape(w.word), RegexOption.IGNORE_CASE), "＿＿＿") + "”"
            setTextAppearance(R.style.Text_Subhead)
            gravity = Gravity.CENTER
            typeface = Typeface.SERIF
        })
        if (revealed) {
            if (w.translation.isNotBlank()) box.addView(TextView(this).apply {
                text = w.translation
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(color(R.color.accent))
                gravity = Gravity.CENTER
                setPadding(0, dpi(16), 0, 0)
            })
            box.addView(TextView(this).apply {
                text = w.meaning.ifBlank {
                    if (w.translation.isBlank()) "Aún sin significado: se busca solo cuando haya conexión." else ""
                }
                setTextAppearance(R.style.Text_Body)
                gravity = Gravity.CENTER
                setPadding(0, dpi(8), 0, 0)
                visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
            })
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpi(18), 0, 0)
        }
        fun lp() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dpi(4); marginEnd = dpi(4)
        }
        if (!revealed) {
            buttons.addView(pill("Mostrar significado") { revealed = true; fillCard() }, lp())
        } else {
            buttons.addView(pill("Otra vez", filled = false) { answer(w, 0) }, lp())
            buttons.addView(pill("Bien") { answer(w, 1) }, lp())
            buttons.addView(pill("Fácil", filled = false) { answer(w, 2) }, lp())
        }
        box.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(box)
    }

    private fun answer(w: VocabWord, grade: Int) {
        vocab.answer(w, grade)
        revealed = false
        fillCard()
        fillList()
    }

    // ---------------------------------------------------------------- lista

    private fun fillList() {
        val list = listBox ?: return
        list.removeAllViews()
        val q = query.trim().lowercase()
        val shown = vocab.words
            .filter { q.isEmpty() || listOf(it.word, it.meaning, it.translation, it.book).any { s -> s.lowercase().contains(q) } }
            .sortedByDescending { it.created }
        if (shown.isEmpty()) {
            list.addView(paragraph("Ninguna palabra coincide con «$query»."))
            return
        }
        // Con cientos de palabras basta con las más recientes; el buscador encuentra el resto
        shown.take(300).forEach { v ->
            val next = if (v.due <= System.currentTimeMillis()) "hoy" else DateFormat.getDateInstance(DateFormat.SHORT).format(Date(v.due))
            val sub = v.summary.ifBlank { if (v.needsLookup()) "Buscando significado…" else "" }
            list.rows(row(
                v.word,
                sub = listOf(sub.take(110), v.book).filter { it.isNotBlank() }.joinToString(" · "),
                trailing = "Nivel ${v.box} · $next",
                plain = true,
                onLongClick = { confirmDelete(v) },
            ) { showWord(v) })
        }
    }

    private fun confirmDelete(v: VocabWord, after: (() -> Unit)? = null) {
        MaterialAlertDialogBuilder(this)
            .setTitle("¿Borrar «${v.word}»?")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                vocab.remove(v)
                after?.invoke()
                rebuild()
            }
            .show()
    }

    // ---------------------------------------------------------------- ficha

    private fun showWord(v: VocabWord) {
        val dialog = BottomSheetDialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(12), dpi(22), dpi(32))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = v.word
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTextColor(color(R.color.label))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(speakButton(v))
        col.addView(head)
        if (v.lang.isNotBlank()) col.addView(TextView(this).apply {
            text = Locale.forLanguageTag(v.lang).getDisplayLanguage(Locale.forLanguageTag("es")).replaceFirstChar { it.uppercase() } +
                " · nivel ${v.box}"
            setTextAppearance(R.style.Text_Footnote)
        })

        fun section(title: String, body: CharSequence, big: Boolean = false) {
            col.addView(TextView(this).apply {
                text = title.uppercase()
                setTextAppearance(R.style.Text_Caption)
                setPadding(0, dpi(18), 0, dpi(4))
            })
            col.addView(TextView(this).apply {
                text = body
                setTextAppearance(R.style.Text_Body)
                if (big) setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setLineSpacing(0f, 1.2f)
                setTextIsSelectable(true)
            })
        }
        if (v.translation.isNotBlank()) section("Traducción", v.translation, big = true)
        if (v.meaning.isNotBlank()) section("Significado", v.meaning)
        if (v.summary.isBlank()) section("Significado",
            if (v.needsLookup()) "Se buscará solo en cuanto haya conexión." else "No se encontró en Wikcionario. Prueba «Buscar ahora».")
        if (v.context.isNotBlank()) section("En el libro", highlighted(v.context, v.word))
        if (v.book.isNotBlank()) col.addView(TextView(this).apply {
            text = "— ${v.book}"
            setTextAppearance(R.style.Text_Footnote)
            setPadding(0, dpi(6), 0, 0)
        })

        val actions = group(col)
        val canOpen = v.bookId.isNotBlank() && v.chapter >= 0 && Library(this).get(v.bookId) != null
        if (canOpen) actions.rows(row("Abrir en el libro") {
            dialog.dismiss()
            val epub = Library(this).get(v.bookId)?.format?.let { it == BookFormat.EPUB } ?: true
            startActivity(
                Intent(this, if (epub) ReaderActivity::class.java else ImageReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_ID, v.bookId)
                    .putExtra(ReaderActivity.EXTRA_CHAPTER, v.chapter)
                    .putExtra(ReaderActivity.EXTRA_START, v.start.coerceAtLeast(0))
                    .putExtra(ReaderActivity.EXTRA_END, v.end.coerceAtLeast(v.start.coerceAtLeast(0)))
            )
        })
        actions.rows(row("Buscar ahora (diccionario y traducción)") {
            dialog.dismiss()
            LookupSheet(this, lifecycleScope, prefs, v.lang) { meaning ->
                vocab.setMeaning(v.word, meaning)
                vocab.reload()
                fillList()
            }.show(v.word, translateFirst = v.meaning.isNotBlank() && v.translation.isBlank())
        })
        actions.rows(row("Borrar palabra", destructive = true) { confirmDelete(v) { dialog.dismiss() } })

        dialog.setContentView(NestedScrollView(this).apply { addView(col) })
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.maxWidth = dpi(680)
        dialog.show()
    }

    private fun group(parent: LinearLayout): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(color(R.color.fill), dp(12f))
            clipToOutline = true
        }
        parent.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpi(22)
        })
        return g
    }

    private fun highlighted(sentence: String, word: String): CharSequence {
        val s = SpannableString("“$sentence”")
        Regex(Regex.escape(word), RegexOption.IGNORE_CASE).findAll(s).forEach {
            s.setSpan(StyleSpan(Typeface.BOLD), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    // ---------------------------------------------------------------- pronunciación

    private fun speakButton(w: VocabWord) =
        iconButton(R.drawable.ic_volume, "Escuchar pronunciación de ${w.word}", color(R.color.accent)) { speak(w) }

    private fun speak(w: VocabWord) {
        val say = {
            val engine = tts
            if (engine != null) {
                val loc = Locale.forLanguageTag(w.lang.ifBlank { Locale.getDefault().language })
                if (engine.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE) engine.language = loc
                engine.speak(w.word, TextToSpeech.QUEUE_FLUSH, null, "vocab")
            }
        }
        if (tts == null) {
            tts = TextToSpeech(this) { st ->
                ttsReady = st == TextToSpeech.SUCCESS
                if (ttsReady) say() else toast("No hay voz de texto a voz disponible")
            }
        } else if (ttsReady) say()
    }

    // ---------------------------------------------------------------- prueba rápida

    /** Muestra un significado y cuatro palabras: eliges la correcta. Cuenta como repaso. */
    private fun startQuiz() {
        val pool = vocab.words.filter { it.summary.isNotBlank() }
        if (pool.size < 4) {
            toast("La prueba necesita al menos 4 palabras con significado (tienes ${pool.size}).")
            return
        }
        val dialog = BottomSheetDialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(14), dpi(22), dpi(32))
        }
        var round = 0
        var right = 0
        val total = minOf(10, pool.size)
        val order = (vocab.due().filter { it.summary.isNotBlank() } + pool.shuffled()).distinctBy { it.word }.take(total)

        fun next() {
            col.removeAllViews()
            if (round >= total) {
                col.addView(TextView(this).apply {
                    text = "$right de $total"
                    typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
                    setTextColor(color(R.color.label))
                    gravity = Gravity.CENTER
                    setPadding(0, dpi(18), 0, dpi(6))
                })
                col.addView(TextView(this).apply {
                    text = when {
                        right == total -> "¡Perfecto! Las palabras subieron de nivel."
                        right * 2 >= total -> "¡Bien! Las que fallaste volverán pronto a tus tarjetas."
                        else -> "Las que fallaste volverán pronto a tus tarjetas para repasarlas."
                    }
                    setTextAppearance(R.style.Text_Subhead)
                    gravity = Gravity.CENTER
                })
                col.addView(pill("Listo") { dialog.dismiss() }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(22) })
                return
            }
            val w = order[round]
            col.addView(TextView(this).apply {
                text = "Pregunta ${round + 1} de $total · ¿Qué palabra es?"
                setTextAppearance(R.style.Text_Footnote)
            })
            col.addView(TextView(this).apply {
                // Se oculta la palabra si la definición la repite
                text = w.summary.replace(Regex(Regex.escape(w.word), RegexOption.IGNORE_CASE), "＿＿＿")
                setTextAppearance(R.style.Text_Body)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setLineSpacing(0f, 1.2f)
                setPadding(0, dpi(10), 0, dpi(16))
            })
            val options = (pool.filter { it.word != w.word }.shuffled().take(3) + w).shuffled()
            val buttons = ArrayList<Pair<String, TextView>>()
            options.forEach { o ->
                val b = pill(o.word, filled = false) {}
                b.setOnClickListener {
                    buttons.forEach { it.second.isEnabled = false }
                    val ok = o.word == w.word
                    if (ok) right++
                    vocab.answer(w, if (ok) 1 else 0)
                    buttons.forEach { (word, x) ->
                        val fill = when {
                            word == w.word -> 0xFF34C759.toInt()
                            !ok && word == o.word -> 0xFFFF3B30.toInt()
                            else -> null
                        }
                        if (fill != null) {
                            x.background = roundRect(fill, dp(12f))
                            x.setTextColor(0xFFFFFFFF.toInt())
                        }
                    }
                    round++
                    col.postDelayed({ if (dialog.isShowing) next() }, if (ok) 700L else 1600L)
                }
                buttons += o.word to b
                col.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dpi(8)
                })
            }
        }
        next()
        dialog.setOnDismissListener { vocab.reload(); revealed = false; fillCard(); fillList() }
        dialog.setContentView(NestedScrollView(this).apply { addView(col) })
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.behavior.maxWidth = dpi(680)
        dialog.show()
    }

    // ---------------------------------------------------------------- añadir y exportar

    private fun addWord() {
        val input = field("Palabra")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(8), dpi(8), dpi(8), 0)
            addView(input)
        }
        input.inputType = InputType.TYPE_CLASS_TEXT
        MaterialAlertDialogBuilder(this)
            .setTitle("Añadir palabra")
            .setMessage("Se buscarán solos su significado y su traducción.")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Añadir") { _, _ ->
                val word = input.text.toString().trim()
                if (word.isEmpty()) return@setPositiveButton
                Vocabulary(this).add(word, "", "")
                query = ""
                rebuild()
            }
            .show()
    }

    private fun wordOfDaySettings() {
        val on = WordOfDay.isOn(this)
        fun pickTime() {
            val m = WordOfDay.minute(this)
            android.app.TimePickerDialog(this, { _, h, min ->
                WordOfDay.set(this, true, h * 60 + min)
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                rebuild()
            }, m / 60, m % 60, true).show()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Palabra del día")
            .setMessage(
                "Cada día, a la hora que elijas, una palabra de tu vocabulario que toca repasar, con su " +
                    "significado y la frase donde la encontraste.\n\n" +
                    if (on) "Activada a las ${minutesLabel(WordOfDay.minute(this))}" else "Desactivada"
            )
            .setPositiveButton(if (on) "Cambiar hora" else "Activar") { _, _ -> pickTime() }
            .apply {
                if (on) setNeutralButton("Desactivar") { _, _ -> WordOfDay.set(this@VocabActivity, false); rebuild() }
                setNegativeButton("Cancelar", null)
            }
            .show()
    }

    private fun exportAnki() {
        runCatching {
            val dir = File(cacheDir, "shared").apply { mkdirs() }
            val f = File(dir, "vocabulario-epubfold.txt")
            f.writeText(
                "#separator:tab\n#html:true\n#columns:Palabra\tSignificado\tFrase\tLibro\n" + vocab.toTsv()
            )
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Vocabulario de EpubFold")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Exportar vocabulario"))
        }.onFailure { toast("No se pudo exportar: ${it.message}") }
    }
}
