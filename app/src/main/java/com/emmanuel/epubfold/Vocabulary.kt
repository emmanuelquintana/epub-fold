package com.emmanuel.epubfold

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Palabra buscada al leer, con su contexto y repaso espaciado (cajas de Leitner). */
data class VocabWord(
    val word: String,
    val context: String,
    /** Definición breve (Wikcionario). */
    val meaning: String,
    val book: String,
    val created: Long,
    /** Caja 0-5: cuanto más alta, más días hasta el siguiente repaso. */
    val box: Int = 0,
    val due: Long = 0L,
    /** Traducción al idioma elegido (ML Kit, sin conexión). */
    val translation: String = "",
    /** Idioma de la palabra (el del libro o el detectado). */
    val lang: String = "",
    /** Dónde apareció, para volver a esa frase del libro. */
    val bookId: String = "",
    val chapter: Int = -1,
    val start: Int = -1,
    val end: Int = -1,
    /** Última búsqueda automática de significado (0 = pendiente). */
    val lookedUp: Long = 0L,
) {
    /** Lo más útil para la tarjeta: la traducción y, si hay, la definición. */
    val summary: String
        get() = listOf(translation, meaning).filter { it.isNotBlank() }.joinToString(" · ")

    /** ¿Hay que buscarle significado? (nueva, o sin nada y el último intento fue hace días) */
    fun needsLookup(now: Long = System.currentTimeMillis()) =
        lookedUp == 0L || (meaning.isBlank() && translation.isBlank() && now - lookedUp > 3 * 86_400_000L)
}

/**
 * Lista de vocabulario guardada en vocab.json.
 *
 * Varias pantallas (y la búsqueda automática en segundo plano) usan su propia instancia:
 * cada cambio vuelve a leer el archivo bajo un candado para no pisar lo que guardó otra.
 */
class Vocabulary(context: Context) {

    private val file = File(context.filesDir, "vocab.json")
    val words: MutableList<VocabWord> = ArrayList()

    init {
        synchronized(LOCK) { load() }
    }

    fun find(word: String) = words.firstOrNull { norm(it.word) == norm(word) }

    /** Guarda la palabra (o actualiza su contexto y su sitio en el libro si ya estaba). */
    fun add(
        word: String,
        context: String,
        book: String,
        lang: String = "",
        bookId: String = "",
        chapter: Int = -1,
        start: Int = -1,
        end: Int = -1,
    ): VocabWord? {
        val clean = word.trim().trim { !it.isLetterOrDigit() }
        if (clean.isEmpty()) return null
        return mutate {
            val i = words.indexOfFirst { norm(it.word) == norm(clean) }
            if (i >= 0) {
                val e = words[i]
                words[i] = e.copy(
                    context = context.ifEmpty { e.context },
                    lang = e.lang.ifEmpty { lang },
                    bookId = if (chapter >= 0) bookId else e.bookId,
                    book = if (chapter >= 0) book else e.book,
                    chapter = if (chapter >= 0) chapter else e.chapter,
                    start = if (chapter >= 0) start else e.start,
                    end = if (chapter >= 0) end else e.end,
                )
                words[i]
            } else {
                VocabWord(
                    clean, context, "", book, System.currentTimeMillis(),
                    lang = lang, bookId = bookId, chapter = chapter, start = start, end = end,
                ).also { words += it }
            }
        }
    }

    /** Significado que el lector vio en «Definir» o «Traducir» («→ …» es una traducción). */
    fun setMeaning(word: String, meaning: String) {
        if (meaning.isBlank()) return
        mutate {
            val i = words.indexOfFirst { norm(it.word) == norm(word) }
            if (i < 0) return@mutate
            val w = words[i]
            words[i] = if (meaning.startsWith("→")) {
                w.copy(translation = meaning.removePrefix("→").trim().take(160))
            } else {
                // Una definición ya guardada no se pisa con otra (la primera suele ser la mejor)
                if (w.meaning.isNotBlank()) w else w.copy(meaning = meaning.trim().take(400))
            }
        }
    }

    /** Resultado de la búsqueda automática: rellena lo que falte. */
    fun setLookup(word: String, definition: String?, translation: String?, lang: String?) {
        mutate {
            val i = words.indexOfFirst { norm(it.word) == norm(word) }
            if (i < 0) return@mutate
            val w = words[i]
            words[i] = w.copy(
                meaning = w.meaning.ifBlank { definition?.take(400) ?: "" },
                translation = w.translation.ifBlank { translation?.take(160) ?: "" },
                lang = w.lang.ifBlank { lang ?: "" },
                lookedUp = System.currentTimeMillis(),
            )
        }
    }

    fun remove(w: VocabWord) {
        mutate { words.removeAll { norm(it.word) == norm(w.word) } }
    }

    /** Palabras para repasar hoy. */
    fun due(): List<VocabWord> {
        val now = System.currentTimeMillis()
        return words.filter { it.due <= now }.sortedBy { it.due }
    }

    /** Respuesta al repaso: 0 otra vez, 1 bien, 2 fácil. */
    fun answer(w: VocabWord, grade: Int) {
        val box = when (grade) {
            0 -> 0
            1 -> (w.box + 1).coerceAtMost(5)
            else -> (w.box + 2).coerceAtMost(5)
        }
        val days = intArrayOf(0, 1, 3, 7, 16, 35)[box]
        val due = if (grade == 0) System.currentTimeMillis() + 10 * 60_000L
        else System.currentTimeMillis() + days * 86_400_000L
        mutate {
            val i = words.indexOfFirst { norm(it.word) == norm(w.word) }
            if (i >= 0) words[i] = words[i].copy(box = box, due = due)
        }
    }

    /** Relee el archivo (otra pantalla o la búsqueda automática pudo cambiarlo). */
    fun reload() = synchronized(LOCK) { load() }

    /** Texto separado por tabuladores que Anki (y cualquier hoja de cálculo) importa tal cual. */
    fun toTsv(): String = buildString {
        fun clean(s: String) = s.replace('\t', ' ').replace(Regex("\\s*\\n\\s*"), " ").trim()
        words.sortedBy { it.created }.forEach { w ->
            val back = listOf(w.translation, w.meaning).filter { it.isNotBlank() }.joinToString("<br>") { clean(it) }
            append(clean(w.word)).append('\t').append(back).append('\t')
                .append(clean(w.context)).append('\t').append(clean(w.book)).append('\n')
        }
    }

    private fun <T> mutate(block: () -> T): T = synchronized(LOCK) {
        load()
        val r = block()
        save()
        r
    }

    private fun load() {
        words.clear()
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                var meaning = o.optString("meaning")
                var translation = o.optString("translation")
                // Versiones anteriores guardaban la traducción como «→ …» en el significado
                if (translation.isEmpty() && meaning.startsWith("→")) {
                    translation = meaning.removePrefix("→").trim()
                    meaning = ""
                }
                words += VocabWord(
                    o.optString("word"), o.optString("context"), meaning, o.optString("book"),
                    o.optLong("created"), o.optInt("box"), o.optLong("due"),
                    translation = translation,
                    lang = o.optString("lang"),
                    bookId = o.optString("bookId"),
                    chapter = o.optInt("chapter", -1),
                    start = o.optInt("start", -1),
                    end = o.optInt("end", -1),
                    lookedUp = o.optLong("lookedUp"),
                )
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        words.forEach {
            arr.put(
                JSONObject().put("word", it.word).put("context", it.context).put("meaning", it.meaning)
                    .put("book", it.book).put("created", it.created).put("box", it.box).put("due", it.due)
                    .put("translation", it.translation).put("lang", it.lang).put("bookId", it.bookId)
                    .put("chapter", it.chapter).put("start", it.start).put("end", it.end)
                    .put("lookedUp", it.lookedUp)
            )
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }

    companion object {
        private val LOCK = Any()

        fun norm(w: String) = w.trim().trim { !it.isLetterOrDigit() }.lowercase()

        /** Frase que contiene [start]..[end] dentro de [text] (para dar contexto a la palabra). */
        fun sentenceAround(text: CharSequence, start: Int, end: Int): String {
            var s = start.coerceIn(0, text.length)
            var e = end.coerceIn(s, text.length)
            while (s > 0 && s > start - 220 && text[s - 1] !in ".!?…\n") s--
            while (e < text.length && e < end + 220 && text[e] !in ".!?…\n") e++
            if (e < text.length && text[e] != '\n') e++
            return text.subSequence(s, e).toString().replace('￼', ' ').replace(Regex("\\s+"), " ").trim()
        }
    }
}
