package com.emmanuel.epubfold

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/**
 * Movimiento de toda la app en un solo sitio, para que se sienta como una sola cosa.
 *
 * - Entrar o salir: ease-out fuerte (arranca rápido, responde al instante).
 * - Moverse en pantalla: ease-in-out.
 * - Respuesta al tocar: 100-160 ms. Hojas y pantallas: 250-400 ms.
 * - Nada aparece desde la nada: escala mínima 0,96 con opacidad.
 * - Si el sistema tiene las animaciones quitadas, solo fundidos o cambios instantáneos.
 */
object Motion {
    /** Ease-out fuerte para entradas y respuestas: cubic-bezier(0.23, 1, 0.32, 1). */
    val easeOut: Interpolator = PathInterpolator(0.23f, 1f, 0.32f, 1f)

    /** Para lo que se desplaza en pantalla (indicadores, paneles): cubic-bezier(0.77, 0, 0.175, 1). */
    val easeInOut: Interpolator = PathInterpolator(0.77f, 0f, 0.175f, 1f)

    /** Curva de cajón/hoja al estilo iOS: cubic-bezier(0.32, 0.72, 0, 1). */
    val drawer: Interpolator = PathInterpolator(0.32f, 0.72f, 0f, 1f)

    const val PRESS = 120L
    const val RELEASE = 220L
    const val SHORT = 200L
    const val MEDIUM = 280L

    /** ¿El sistema permite animaciones? (Ajustes › Accesibilidad › Quitar animaciones) */
    fun enabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /**
     * Respuesta al tocar: la vista se hunde un poco al apoyar el dedo (no al soltarlo) y
     * vuelve con un ease-out. No interfiere con el clic ni con la pulsación larga.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun pressable(v: View, scale: Float = 0.97f) {
        v.setOnTouchListener { view, e ->
            if (!enabled() || !view.isEnabled) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(scale).scaleY(scale)
                    .setDuration(PRESS).setInterpolator(easeOut).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f)
                    .setDuration(RELEASE).setInterpolator(easeOut).start()
            }
            false
        }
    }

    /**
     * Entrada escalonada de un grupo (una sola por contenedor): subida de 8 dp y fundido,
     * 40 ms entre elementos y como mucho 8 escalonados; el resto entra con el último.
     * Nunca bloquea los toques.
     */
    fun stagger(group: ViewGroup, from: Int = 0) {
        if (!enabled()) return
        val d = group.resources.displayMetrics.density
        for (i in from until group.childCount) {
            val c = group.getChildAt(i)
            val n = (i - from).coerceAtMost(8)
            c.alpha = 0f
            c.translationY = 8 * d
            c.animate().alpha(1f).translationY(0f)
                .setStartDelay(n * 40L).setDuration(MEDIUM).setInterpolator(easeOut).start()
        }
    }

    /** Aparece con fundido y una escala mínima (0,96 → 1). */
    fun fadeIn(v: View, duration: Long = SHORT) {
        v.visibility = View.VISIBLE
        if (!enabled()) { v.alpha = 1f; return }
        v.alpha = 0f
        v.scaleX = 0.96f
        v.scaleY = 0.96f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(duration).setInterpolator(easeOut).start()
    }
}
