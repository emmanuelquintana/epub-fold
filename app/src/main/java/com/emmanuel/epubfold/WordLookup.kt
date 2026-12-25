package com.emmanuel.epubfold

import android.content.Context
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Busca solas las palabras del vocabulario: definición breve en Wikcionario y traducción
 * sin conexión con ML Kit. Así cada tarjeta tiene significado aunque el lector solo
 * tocara «Definir» o solo «Traducir», o la guardara sin conexión.
 */
object WordLookup {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    // ---------------------------------------------------------------- Wikcionario

    /** Texto plano de la entrada de Wikcionario en [lang], o null si no existe o no hay conexión. */
    fun fetchExtract(lang: String, word: String): String? = runCatching {
        val url = URL(
            "https://$lang.wiktionary.org/w/api.php?action=query&format=json&prop=extracts" +
                "&explaintext=1&redirects=1&titles=" + URLEncoder.encode(word, "UTF-8")
        )
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", "EpubFold/1.0 (Android e-reader)")
        val json = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val pages = JSONObject(json).getJSONObject("query").getJSONObject("pages")
        val key = pages.keys().next()
        if (key == "-1") return@runCatching null
        pages.getJSONObject(key).optString("extract").trim().ifEmpty { null }
    }.getOrNull()

    /** Entrada completa: en el idioma del libro, en minúsculas y, si no, en el Wikcionario en español. */
    fun fetchEntry(lang: String, word: String): String? {
        val l = lang.take(2).lowercase().ifEmpty { "es" }
        return fetchExtract(l, word) ?: fetchExtract(l, word.lowercase())
            ?: if (l != "es") fetchExtract("es", word.lowercase()) else null
    }

    private val skipSections = listOf(
        "etimolog", "pronunci", "traduc", "véase", "vease", "referencia", "información adicional",
        "locucion", "conjugaci", "refranes", "forma flexiva de", "anagram",
        "etymology", "pronunciation", "translation", "see also", "references", "derived", "related",
        "descendants", "further reading", "alternative forms", "usage notes", "synonyms", "antonyms",
        "hyponyms", "hypernyms", "conjugation", "declension", "inflection", "anagrams",
        "étymologie", "prononciation", "traductions", "voir aussi", "références", "dérivés", "apparentés",
        "etimologia", "pronúncia", "tradução", "ver também", "referências",
        "aussprache", "übersetzungen", "wortbildungen", "quellen", "herkunft",
    )

    private val skipLines = listOf(
        "sinónimo", "antónimo", "ejemplo", "uso:", "ámbito", "hiperónimo", "hipónimo", "relacionado",
        "véase", "derivado", "parónimo", "variante", "silabación", "acentuación", "pronunciación",
        "rima", "homófono", "grafía", "separación", "información", "cognado", "etimología",
        "synonym", "antonym", "example", "quotation", "see also", "rhymes", "hyphenation", "ipa",
        "audio", "plural", "comparative", "superlative", "third-person", "present participle",
    )

    /** Las primeras acepciones de la entrada, sin etimología, pronunciación ni ejemplos. */
    fun shortDefinition(extract: String, senses: Int = 2): String? {
        val out = ArrayList<String>()
        var skip = false
        for (raw in extract.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("=")) {
                val title = line.trim('=', ' ').lowercase()
                skip = skipSections.any { title.startsWith(it) || title.contains(it) }
                continue
            }
            if (skip) continue
            val clean = line.replace(Regex("^\\d+[.):]?\\s*"), "").trim()
            if (clean.length < 12) continue
            // Línea de encabezado del inglés: «somber (comparative somberer, …)»
            if (Regex("^[\\p{L}'’-]+ \\(.*\\)$").matches(clean)) continue
            val low = clean.lowercase()
            if (skipLines.any { low.startsWith(it) }) continue
            // «Ejemplo:» o citas entre comillas no son definiciones
            if (clean.startsWith("«") || clean.startsWith("\"") || clean.startsWith("“")) continue
            out += clean
            if (out.size >= senses) break
        }
        return out.joinToString(" · ").take(260).ifEmpty { null }
    }

    // ---------------------------------------------------------------- ML Kit

    suspend fun detectLanguage(text: String): String? = runCatching {
        LanguageIdentification.getClient().identifyLanguage(text).await()
    }.getOrNull()?.takeIf { it != "und" }

    /**
     * Traduce sin conexión de [srcTag] a [target]. Con [context] (búsqueda automática) no descarga
     * idiomas por datos móviles: los ~30 MB solo se bajan con Wi-Fi o al traducir tú en el lector.
     */
    suspend fun translate(text: String, srcTag: String, target: String, context: Context? = null): String? {
        val src = TranslateLanguage.fromLanguageTag(srcTag.take(2)) ?: return null
        val dst = TranslateLanguage.fromLanguageTag(target.take(2)) ?: return null
        if (src == dst) return null
        if (context != null) {
            val manager = RemoteModelManager.getInstance()
            val have = runCatching {
                manager.isModelDownloaded(TranslateRemoteModel.Builder(src).build()).await() &&
                    manager.isModelDownloaded(TranslateRemoteModel.Builder(dst).build()).await()
            }.getOrDefault(false)
            if (!have && metered(context)) return null
        }
        val translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build()
        )
        return try {
            withTimeoutOrNull(90_000) {
                translator.downloadModelIfNeeded().await()
                translator.translate(text).await().trim().ifEmpty { null }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        } finally {
            translator.close()
        }
    }

    // ---------------------------------------------------------------- vocabulario

    private fun metered(context: Context): Boolean = runCatching {
        context.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
    }.getOrDefault(true)

    private fun online(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** Busca una palabra y guarda lo encontrado en el vocabulario. */
    suspend fun lookupWord(context: Context, w: VocabWord, target: String) {
        val lang = w.lang.take(2).ifBlank {
            detectLanguage(w.context.ifBlank { w.word }) ?: ""
        }
        val definition = if (w.meaning.isBlank()) {
            withContext(Dispatchers.IO) { fetchEntry(lang, w.word) }?.let { shortDefinition(it) }
        } else null
        val translation = if (w.translation.isBlank() && lang.isNotBlank()) {
            translate(w.word, lang, target, context)
                // ML Kit devuelve la misma palabra cuando no la conoce
                ?.takeIf { Vocabulary.norm(it) != Vocabulary.norm(w.word) }
        } else null
        Vocabulary(context).setLookup(w.word, definition, translation, lang.ifBlank { null })
    }

    /**
     * Rellena en segundo plano las palabras sin significado (como mucho [limit] por vez).
     * [onProgress] se llama en el hilo principal tras cada palabra, con las que faltan.
     */
    fun fillPending(context: Context, limit: Int = 30, onProgress: ((left: Int) -> Unit)? = null): Job {
        val app = context.applicationContext
        return scope.launch {
            // Sin conexión no se marca nada: se intentará la próxima vez
            if (!online(app)) return@launch
            mutex.withLock {
                val target = ReaderPrefs(app).translateTarget
                val pending = Vocabulary(app).words.filter { it.needsLookup() }.sortedByDescending { it.created }.take(limit)
                pending.forEachIndexed { i, w ->
                    runCatching { lookupWord(app, w, target) }
                    onProgress?.let { cb -> withContext(Dispatchers.Main) { cb(pending.size - i - 1) } }
                }
            }
        }
    }
}
