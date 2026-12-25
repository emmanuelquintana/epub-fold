package com.emmanuel.epubfold

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/**
 * Miniaturas de portadas compartidas por toda la app.
 *
 * Las hojas de temas y la biblioteca pedían cada portada a tamaño completo y en el hilo
 * principal; con muchos libros, cambiar de tema dos veces (cada cambio recrea la pantalla)
 * agotaba la memoria. Aquí se decodifican a la medida que se muestran, en segundo plano,
 * y quedan en una caché única que sobrevive a las recreaciones.
 */
object Covers {

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 10).coerceIn(8L shl 20, 64L shl 20).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private fun key(path: String, width: Int) = "$path@${bucket(width)}"

    /** Redondea el ancho pedido para reutilizar la misma miniatura en vistas parecidas. */
    private fun bucket(width: Int) = when {
        width <= 120 -> 120
        width <= 240 -> 240
        width <= 400 -> 400
        else -> 640
    }

    fun cached(path: String, width: Int): Bitmap? = cache.get(key(path, width))

    /** Decodifica (o toma de la caché) una portada a ~[width] px de ancho. Llamar fuera del hilo principal. */
    fun thumb(path: String?, width: Int): Bitmap? {
        path ?: return null
        val k = key(path, width)
        cache.get(k)?.let { return it }
        val f = File(path)
        if (!f.exists()) return null
        val target = bucket(width)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= target) sample *= 2
        val bmp = try {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: OutOfMemoryError) {
            cache.evictAll()
            null
        } ?: return null
        cache.put(k, bmp)
        return bmp
    }

    /**
     * Pone la portada en [image] sin bloquear: si ya está en caché aparece al momento;
     * si no, se decodifica aparte. [onResult] recibe si había portada (para mostrar el título si no).
     */
    fun load(image: ImageView, path: String?, width: Int, onResult: ((Boolean) -> Unit)? = null) {
        image.tag = path
        if (path == null) {
            image.setImageDrawable(null)
            onResult?.invoke(false)
            return
        }
        cached(path, width)?.let {
            image.setImageBitmap(it)
            onResult?.invoke(true)
            return
        }
        image.setImageDrawable(null)
        pool.execute {
            val bmp = runCatching { thumb(path, width) }.getOrNull()
            main.post {
                // La vista pudo reciclarse para otro libro mientras tanto
                if (image.tag != path) return@post
                if (bmp != null) image.setImageBitmap(bmp)
                onResult?.invoke(bmp != null)
            }
        }
    }

    /** Olvida las miniaturas de una portada (tras cambiarla) o todas. */
    fun forget(path: String? = null) {
        if (path == null) cache.evictAll()
        else cache.snapshot().keys.filter { it.startsWith("$path@") }.forEach { cache.remove(it) }
    }
}
