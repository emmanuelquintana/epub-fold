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
    /** Último cambio (para decidir qué copia gana al sincronizar con la nube). */
    val updated: Long = 0L,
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
    /** Palabras borradas (palabra normalizada → cuándo), para que no reaparezcan al sincronizar. */
    private val removedFile = File(context.filesDir, "vocab_removed.json")
    val words: MutableList<VocabWord> = ArrayList()
    private val removed = HashMap<String, Long>()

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
        mutate {
            words.removeAll { norm(it.word) == norm(w.word) }
            removed[norm(w.word)] = System.currentTimeMillis()
        }
    }

    // ---------------------------------------------------------------- nube

    /** Todo el vocabulario (con lo borrado) en un JSON para guardarlo en la cuenta. */
    fun cloudJson(): String = synchronized(LOCK) {
        load()
        val arr = JSONArray()
        words.forEach { arr.put(toJson(it)) }
        val del = JSONObject()
        val cutoff = System.currentTimeMillis() - 180 * 86_400_000L
        removed.filterValues { it > cutoff }.forEach { (k, v) -> del.put(k, v) }
        val full = JSONObject().put("words", arr).put("removed", del).toString()
        if (full.length < 900_000) return@synchronized full
        // Un documento de Firestore admite 1 MB: con miles de palabras se recortan las frases
        val slim = JSONArray()
        words.forEach { slim.put(toJson(it.copy(context = it.context.take(120)))) }
        JSONObject().put("words", slim).put("removed", del).toString()
    }

    /**
     * Une lo que hay en la nube con lo local: gana la copia cambiada más tarde, pero sin perder
     * un significado o una traducción que solo tenga la otra. Lo borrado en un dispositivo
     * se borra en todos (si se borró después del último cambio de la palabra).
     */
    fun mergeCloud(json: String): Int = mutate {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return@mutate 0
        o.optJSONObject("removed")?.let { del ->
            del.keys().forEach { k -> removed[k] = maxOf(removed[k] ?: 0L, del.optLong(k)) }
        }
        val byKey = LinkedHashMap<String, VocabWord>()
        words.forEach { byKey[norm(it.word)] = it }
        var added = 0
        val arr = o.optJSONArray("words") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val r = fromJson(arr.getJSONObject(i))
            val k = norm(r.word)
            if (k.isEmpty()) continue
            val l = byKey[k]
            byKey[k] = when {
                l == null -> { added++; r }
                r.updated > l.updated -> r.copy(
                    meaning = r.meaning.ifBlank { l.meaning },
                    translation = r.translation.ifBlank { l.translation },
                    context = r.context.ifBlank { l.context },
                )
                else -> l.copy(
                    meaning = l.meaning.ifBlank { r.meaning },
                    translation = l.translation.ifBlank { r.translation },
                    context = l.context.ifBlank { r.context },
                )
            }
        }
        words.clear()
        words += byKey.values.filter { w -> (removed[norm(w.word)] ?: 0L) < maxOf(w.updated, w.created) }
        added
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
        val before = words.associateBy { norm(it.word) }
        val r = block()
        // Marca la hora del cambio en las palabras nuevas o modificadas (no si vienen de la nube)
        val now = System.currentTimeMillis()
        for (i in words.indices) {
            val w = words[i]
            val b = before[norm(w.word)]
            if (b == null && w.updated == 0L) words[i] = w.copy(updated = now)
            else if (b != null && b != w && b.updated == w.updated) words[i] = w.copy(updated = now)
        }
        save()
        r
    }

    private fun load() {
        words.clear()
        removed.clear()
        if (removedFile.exists()) runCatching {
            val o = JSONObject(removedFile.readText())
            o.keys().forEach { k -> removed[k] = o.optLong(k) }
        }
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) words += fromJson(arr.getJSONObject(i))
        }
    }

    private fun save() {
        val arr = JSONArray()
        words.forEach { arr.put(toJson(it)) }
        writeAtomic(file, arr.toString())
        if (removed.isNotEmpty()) {
            val o = JSONObject()
            removed.forEach { (k, v) -> o.put(k, v) }
            writeAtomic(removedFile, o.toString())
        }
    }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }

    companion object {
        private val LOCK = Any()

        private fun toJson(it: VocabWord): JSONObject =
            JSONObject().put("word", it.word).put("context", it.context).put("meaning", it.meaning)
                .put("book", it.book).put("created", it.created).put("box", it.box).put("due", it.due)
                .put("translation", it.translation).put("lang", it.lang).put("bookId", it.bookId)
                .put("chapter", it.chapter).put("start", it.start).put("end", it.end)
                .put("lookedUp", it.lookedUp).put("updated", it.updated)

        private fun fromJson(o: JSONObject): VocabWord {
            var meaning = o.optString("meaning")
            var translation = o.optString("translation")
            // Versiones anteriores guardaban la traducción como «→ …» en el significado
            if (translation.isEmpty() && meaning.startsWith("→")) {
                translation = meaning.removePrefix("→").trim()
                meaning = ""
            }
            return VocabWord(
                o.optString("word"), o.optString("context"), meaning, o.optString("book"),
                o.optLong("created"), o.optInt("box"), o.optLong("due"),
                translation = translation,
                lang = o.optString("lang"),
                bookId = o.optString("bookId"),
                chapter = o.optInt("chapter", -1),
                start = o.optInt("start", -1),
                end = o.optInt("end", -1),
                lookedUp = o.optLong("lookedUp"),
                updated = o.optLong("updated"),
            )
        }

        fun norm(w: String) = w.trim().trim { !it.isLetterOrDigit() }.lowercase()

        /**
         * Dónde aparecen en [text] las palabras de [set] (ya normalizadas), como palabras completas.
         * Un solo recorrido del texto: cientos de palabras no lo hacen más lento.
         */
        fun findWords(text: CharSequence, set: Set<String>, limit: Int = 3000): List<IntRange> {
            if (set.isEmpty()) return emptyList()
            val out = ArrayList<IntRange>()
            val n = text.length
            var i = 0
            while (i < n && out.size < limit) {
                if (!text[i].isLetterOrDigit()) { i++; continue }
                var j = i
                while (j < n && text[j].isLetterOrDigit()) j++
                if (text.subSequence(i, j).toString().lowercase() in set) out += i until j
                i = j
            }
            return out
        }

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
