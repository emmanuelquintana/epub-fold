# Auditoría UI/UX — EpubFold (build 37)

Método: auditoría nativa de *Impeccable* (5 dimensiones, 0–4; severidades P0–P3) + estándares de movimiento de Emil Kowalski. La skill *Taste* es sobre todo para webs/landing; se aplicó solo su criterio de jerarquía y contención.

## Puntuación

| Dimensión | Antes | Después | Notas |
|---|---|---|---|
| Accesibilidad | 2 | 3 | Áreas táctiles 44–48 dp, descripciones en iconos, estado «seleccionado» en el control segmentado, aviso de meta con región *live*. Falta: revisar contraste del texto secundario en temas de portada. |
| Rendimiento | 2 | 3 | Giro de página sin recomponer texto en cada fotograma, portadas en miniatura con caché, sombra del deslizamiento sin crear degradados por fotograma, DiffUtil en vez de recargar la lista entera. |
| Temas | 3 | 3 | Claro/oscuro y temas de portada consistentes; el nuevo punteado de vocabulario usa el acento del tema. |
| Convenciones de plataforma | 2 | 3 | Flecha Atrás de Android (antes «‹ Atrás» estilo iOS), retroceso predictivo, iconos vectoriales en vez de ▶ ❚❚ ✕ 🔊. |
| Adaptabilidad | 3 | 3 | Portadas con proporción 2:3 calculada (sin saltos al cargar), hojas inferiores limitadas a 560 dp en la pantalla abierta del Fold. |

## Hallazgos y estado

| Sev. | Hallazgo | Estado |
|---|---|---|
| P0 | Crash al cambiar de tema dos veces (portadas decodificadas a tamaño completo + recreate doble) | Corregido en build 36 |
| P1 | Tirones en el giro de página en la pantalla grande a 120 Hz | Corregido (RenderNode por página durante el giro) |
| P1 | Al soltar la hoja, la animación arrancaba a otra velocidad («frenazo») | Corregido (duración según la velocidad del dedo) |
| P1 | Botones de 36–38 dp en barra del lector, biblioteca y cómics | Corregido (44 dp + respuesta al pulsar) |
| P1 | Clubes sin denunciar/bloquear (exigido por Google Play para contenido generado por usuarios) | Corregido |
| P2 | Glifos Unicode/emoji como iconos (▶ ❚❚ ✕ 🔊 🔒) | Corregido (vectores) |
| P2 | «‹ Atrás» de texto, propio de iOS | Corregido (flecha Material 48 dp) |
| P2 | Cambio de pantalla con la animación genérica del sistema | Corregido (deslizamiento + fundido; libro: escala 0.94→1) |
| P2 | Lista de la biblioteca recargada entera al cambiar algo | Corregido (DiffUtil + animaciones de añadir/quitar/mover) |
| P2 | Altura fija de portada (180 dp) que deformaba en algunas columnas | Corregido (CoverCard 2:3) |
| P3 | Control segmentado sin transición | Corregido (píldora que se desliza, 260 ms) |
| P3 | Sin respuesta táctil al pulsar tarjetas | Corregido (escala 0.96–0.97, 120 ms) |
| P3 | Contraste del texto secundario sobre temas de portada muy claros | Pendiente (revisar con capturas reales) |
| P3 | La lectura en modo desplazamiento no marca las palabras del vocabulario | Pendiente (solo el modo páginas) |

## Movimiento (tokens en `Motion.kt`)

- Curvas: ease-out `(0.23, 1, 0.32, 1)`, ease-in-out `(0.77, 0, 0.175, 1)`, hoja `(0.32, 0.72, 0, 1)`. Nunca ease-in.
- Duraciones: pulsar 120 ms, soltar 220 ms, cortas 200 ms, medias 280 ms; salidas más rápidas que entradas.
- Nada empieza desde escala 0 (mínimo 0.94 + opacidad).
- Escalonado de 40 ms, máximo 8 elementos.
- Si el usuario desactiva las animaciones del sistema, todo se respeta (`Motion.enabled()`).
