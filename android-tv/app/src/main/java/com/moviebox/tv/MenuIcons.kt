package com.moviebox.tv

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Zero-bitmap, lightweight vector icons drawn directly via Canvas for the native Quick Menu
 * and Search UI. Crisp at every TV DPI with zero asset or memory overhead.
 */
object MenuIcons {

    enum class Kind {
        SEARCH,
        BROWSE,
        FAVORITE,
        DOWNLOAD,
        DELETE,
        HISTORY,
        LIVE_TV,
        EXTENSIONS,
        SETTINGS,
        FILTER,
        PHONE,
        REFRESH,
        HELP,
        TYPE,
        PLAYER,
        FOLDER,
        TEXT_SIZE,
        DIAGNOSTICS,
        UPDATE,
        EXIT,
        BACKSPACE
    }

    fun create(kind: Kind, sizePx: Int, color: Int): Drawable {
        return VectorIconDrawable(kind, sizePx, color).apply {
            setBounds(0, 0, sizePx, sizePx)
        }
    }

    private class VectorIconDrawable(
        private val kind: Kind,
        private val sizePx: Int,
        color: Int
    ) : Drawable() {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (sizePx * 0.095f).coerceAtLeast(1.8f)
            this.color = color
        }

        private val rect = RectF()
        private val path = Path()

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
            val h = bounds.height().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
            val s = minOf(w, h)
            val ox = bounds.left + (w - s) * 0.5f
            val oy = bounds.top + (h - s) * 0.5f

            fun x(f: Float) = ox + s * f
            fun y(f: Float) = oy + s * f

            path.reset()
            when (kind) {
                Kind.SEARCH -> {
                    canvas.drawCircle(x(0.44f), y(0.44f), s * 0.27f, paint)
                    canvas.drawLine(x(0.64f), y(0.64f), x(0.86f), y(0.86f), paint)
                }
                Kind.BROWSE -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.37f, paint)
                    path.moveTo(x(0.66f), y(0.34f))
                    path.lineTo(x(0.55f), y(0.55f))
                    path.lineTo(x(0.34f), y(0.66f))
                    path.lineTo(x(0.45f), y(0.45f))
                    path.close()
                    canvas.drawPath(path, paint)
                }
                Kind.FAVORITE -> {
                    path.moveTo(x(0.50f), y(0.82f))
                    path.cubicTo(x(0.14f), y(0.58f), x(0.14f), y(0.24f), x(0.35f), y(0.24f))
                    path.cubicTo(x(0.44f), y(0.24f), x(0.50f), y(0.31f), x(0.50f), y(0.37f))
                    path.cubicTo(x(0.50f), y(0.31f), x(0.56f), y(0.24f), x(0.65f), y(0.24f))
                    path.cubicTo(x(0.86f), y(0.24f), x(0.86f), y(0.58f), x(0.50f), y(0.82f))
                    canvas.drawPath(path, paint)
                }
                Kind.DOWNLOAD -> {
                    canvas.drawLine(x(0.50f), y(0.18f), x(0.50f), y(0.64f), paint)
                    path.moveTo(x(0.31f), y(0.47f))
                    path.lineTo(x(0.50f), y(0.66f))
                    path.lineTo(x(0.69f), y(0.47f))
                    canvas.drawPath(path, paint)
                    canvas.drawLine(x(0.22f), y(0.82f), x(0.78f), y(0.82f), paint)
                }
                Kind.DELETE -> {
                    canvas.drawLine(x(0.20f), y(0.28f), x(0.80f), y(0.28f), paint)
                    canvas.drawLine(x(0.38f), y(0.18f), x(0.62f), y(0.18f), paint)
                    path.moveTo(x(0.28f), y(0.28f))
                    path.lineTo(x(0.33f), y(0.82f))
                    path.lineTo(x(0.67f), y(0.82f))
                    path.lineTo(x(0.72f), y(0.28f))
                    canvas.drawPath(path, paint)
                    canvas.drawLine(x(0.43f), y(0.42f), x(0.44f), y(0.68f), paint)
                    canvas.drawLine(x(0.57f), y(0.42f), x(0.56f), y(0.68f), paint)
                }
                Kind.HISTORY -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.37f, paint)
                    path.moveTo(x(0.50f), y(0.28f))
                    path.lineTo(x(0.50f), y(0.52f))
                    path.lineTo(x(0.67f), y(0.62f))
                    canvas.drawPath(path, paint)
                }
                Kind.LIVE_TV -> {
                    rect.set(x(0.14f), y(0.30f), x(0.86f), y(0.80f))
                    canvas.drawRoundRect(rect, s * 0.08f, s * 0.08f, paint)
                    canvas.drawLine(x(0.34f), y(0.16f), x(0.50f), y(0.30f), paint)
                    canvas.drawLine(x(0.66f), y(0.16f), x(0.50f), y(0.30f), paint)
                }
                Kind.EXTENSIONS -> {
                    rect.set(x(0.18f), y(0.18f), x(0.46f), y(0.46f))
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, paint)
                    rect.set(x(0.54f), y(0.18f), x(0.82f), y(0.46f))
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, paint)
                    rect.set(x(0.18f), y(0.54f), x(0.46f), y(0.82f))
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, paint)
                    rect.set(x(0.54f), y(0.54f), x(0.82f), y(0.82f))
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, paint)
                }
                Kind.SETTINGS -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.16f, paint)
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.33f, paint)
                    canvas.drawLine(x(0.50f), y(0.10f), x(0.50f), y(0.18f), paint)
                    canvas.drawLine(x(0.50f), y(0.82f), x(0.50f), y(0.90f), paint)
                    canvas.drawLine(x(0.10f), y(0.50f), x(0.18f), y(0.50f), paint)
                    canvas.drawLine(x(0.82f), y(0.50f), x(0.90f), y(0.50f), paint)
                }
                Kind.FILTER -> {
                    path.moveTo(x(0.16f), y(0.24f))
                    path.lineTo(x(0.84f), y(0.24f))
                    path.lineTo(x(0.58f), y(0.54f))
                    path.lineTo(x(0.58f), y(0.80f))
                    path.lineTo(x(0.42f), y(0.72f))
                    path.lineTo(x(0.42f), y(0.54f))
                    path.close()
                    canvas.drawPath(path, paint)
                }
                Kind.PHONE -> {
                    rect.set(x(0.28f), y(0.14f), x(0.72f), y(0.86f))
                    canvas.drawRoundRect(rect, s * 0.09f, s * 0.09f, paint)
                    canvas.drawLine(x(0.44f), y(0.76f), x(0.56f), y(0.76f), paint)
                }
                Kind.REFRESH -> {
                    rect.set(x(0.18f), y(0.18f), x(0.82f), y(0.82f))
                    canvas.drawArc(rect, -45f, 290f, false, paint)
                    path.moveTo(x(0.72f), y(0.16f))
                    path.lineTo(x(0.82f), y(0.32f))
                    path.lineTo(x(0.64f), y(0.34f))
                    canvas.drawPath(path, paint)
                }
                Kind.HELP -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.37f, paint)
                    rect.set(x(0.38f), y(0.28f), x(0.62f), y(0.50f))
                    canvas.drawArc(rect, 180f, 240f, false, paint)
                    canvas.drawLine(x(0.50f), y(0.52f), x(0.50f), y(0.60f), paint)
                    canvas.drawPoint(x(0.50f), y(0.71f), paint)
                }
                Kind.TYPE -> {
                    rect.set(x(0.14f), y(0.26f), x(0.86f), y(0.74f))
                    canvas.drawRoundRect(rect, s * 0.08f, s * 0.08f, paint)
                    canvas.drawLine(x(0.26f), y(0.42f), x(0.36f), y(0.42f), paint)
                    canvas.drawLine(x(0.45f), y(0.42f), x(0.55f), y(0.42f), paint)
                    canvas.drawLine(x(0.64f), y(0.42f), x(0.74f), y(0.42f), paint)
                    canvas.drawLine(x(0.32f), y(0.58f), x(0.68f), y(0.58f), paint)
                }
                Kind.PLAYER -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), s * 0.37f, paint)
                    path.moveTo(x(0.42f), y(0.34f))
                    path.lineTo(x(0.68f), y(0.50f))
                    path.lineTo(x(0.42f), y(0.66f))
                    path.close()
                    canvas.drawPath(path, paint)
                }
                Kind.FOLDER -> {
                    path.moveTo(x(0.16f), y(0.28f))
                    path.lineTo(x(0.42f), y(0.28f))
                    path.lineTo(x(0.50f), y(0.36f))
                    path.lineTo(x(0.84f), y(0.36f))
                    path.lineTo(x(0.84f), y(0.78f))
                    path.lineTo(x(0.16f), y(0.78f))
                    path.close()
                    canvas.drawPath(path, paint)
                }
                Kind.TEXT_SIZE -> {
                    canvas.drawLine(x(0.20f), y(0.26f), x(0.80f), y(0.26f), paint)
                    canvas.drawLine(x(0.50f), y(0.26f), x(0.50f), y(0.80f), paint)
                    canvas.drawLine(x(0.36f), y(0.80f), x(0.64f), y(0.80f), paint)
                }
                Kind.DIAGNOSTICS -> {
                    path.moveTo(x(0.14f), y(0.52f))
                    path.lineTo(x(0.32f), y(0.52f))
                    path.lineTo(x(0.44f), y(0.24f))
                    path.lineTo(x(0.58f), y(0.76f))
                    path.lineTo(x(0.70f), y(0.52f))
                    path.lineTo(x(0.86f), y(0.52f))
                    canvas.drawPath(path, paint)
                }
                Kind.UPDATE -> {
                    canvas.drawLine(x(0.50f), y(0.82f), x(0.50f), y(0.24f), paint)
                    path.moveTo(x(0.30f), y(0.44f))
                    path.lineTo(x(0.50f), y(0.22f))
                    path.lineTo(x(0.70f), y(0.44f))
                    canvas.drawPath(path, paint)
                }
                Kind.EXIT -> {
                    path.moveTo(x(0.52f), y(0.20f))
                    path.lineTo(x(0.22f), y(0.20f))
                    path.lineTo(x(0.22f), y(0.80f))
                    path.lineTo(x(0.52f), y(0.80f))
                    canvas.drawPath(path, paint)
                    canvas.drawLine(x(0.44f), y(0.50f), x(0.84f), y(0.50f), paint)
                    path.moveTo(x(0.68f), y(0.34f))
                    path.lineTo(x(0.84f), y(0.50f))
                    path.lineTo(x(0.68f), y(0.66f))
                    canvas.drawPath(path, paint)
                }
                Kind.BACKSPACE -> {
                    path.moveTo(x(0.32f), y(0.26f))
                    path.lineTo(x(0.84f), y(0.26f))
                    path.lineTo(x(0.84f), y(0.74f))
                    path.lineTo(x(0.32f), y(0.74f))
                    path.lineTo(x(0.14f), y(0.50f))
                    path.close()
                    canvas.drawPath(path, paint)
                    canvas.drawLine(x(0.46f), y(0.40f), x(0.68f), y(0.60f), paint)
                    canvas.drawLine(x(0.68f), y(0.40f), x(0.46f), y(0.60f), paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
