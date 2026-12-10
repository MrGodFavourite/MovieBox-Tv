package com.vasim.moviebox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.LruCache
import android.view.View
import com.termux.view.TerminalView
import java.io.File

/** Paints the real poster images over the terminal's blocky ones. */
class PosterOverlay(context: Context, private val terminal: TerminalView) : View(context) {

    private class Slot(val x: Int, val y: Int, val w: Int, val h: Int, val path: String)

    private var slots = emptyList<Slot>()
    private var last = ""
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun refresh(manifest: File) {
        val text = try {
            if (manifest.exists()) manifest.readText() else ""
        } catch (_: Exception) {
            return
        }
        if (text != last) {
            last = text
            slots = text.lines().mapNotNull { line ->
                val p = line.split('\t', limit = 5)
                if (p.size < 5) return@mapNotNull null
                Slot(
                    p[0].toIntOrNull() ?: return@mapNotNull null,
                    p[1].toIntOrNull() ?: return@mapNotNull null,
                    p[2].toIntOrNull() ?: return@mapNotNull null,
                    p[3].toIntOrNull() ?: return@mapNotNull null,
                    p[4]
                )
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val renderer = terminal.mRenderer ?: return
        val cw = renderer.getFontWidth()
        val ch = renderer.getFontLineSpacing().toFloat()
        for (s in slots) {
            val bmp = cache.get(s.path)
                ?: BitmapFactory.decodeFile(s.path)?.also { cache.put(s.path, it) }
                ?: continue
            val left = terminal.left + s.x * cw
            val top = terminal.top + s.y * ch
            canvas.drawBitmap(bmp, null, RectF(left, top, left + s.w * cw, top + s.h * ch), paint)
        }
    }
}
