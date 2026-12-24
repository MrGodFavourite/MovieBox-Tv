package com.moviebox.tv

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Off-thread TSV parser, view recycler, ARGB_8888 size-keyed bitmap cache,
 * focused poster frame styling (Suggestion 4), and zero-cost static hero ambient color
 * extraction (Suggestion 2).
 */
class PosterManager(
    private val context: Context,
    private val overlay: FrameLayout,
    private val postersFile: File,
    private val handler: Handler,
    private val dp: (Int) -> Int,
    private val onAmbientColor: (Int?) -> Unit = {}
) {
    companion object {
        const val KIND_GRID = 0
        const val KIND_FOCUSED = 1
        const val KIND_HERO = 2
    }

    private data class PosterSlot(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val path: String,
        val kind: Int
    )

    private class ActivePoster(
        val view: ImageView,
        var slot: PosterSlot,
        var cacheKey: String? = null,
        var job: Future<*>? = null
    )

    private var renderGen = 0L
    @Volatile
    private var isShutdown = false
    private val parseExecutor = Executors.newSingleThreadExecutor()
    private val decodeExecutor = Executors.newFixedThreadPool(2)
    private val activePosters = ArrayList<ActivePoster>()
    private val viewPool = ArrayDeque<ImageView>()
    private val ambientCache = LruCache<String, Int>(32)
    private val bitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 10).toInt().coerceIn(6 * 1024, 32 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun quantizeDim(px: Int, maxPx: Int): Int {
        val clamped = px.coerceIn(64, maxPx.coerceAtLeast(64))
        return ((clamped + 31) / 32) * 32
    }

    private fun cacheKey(path: String, reqW: Int, reqH: Int): String {
        val dm = context.resources.displayMetrics
        val bw = quantizeDim(reqW, dm.widthPixels)
        val bh = quantizeDim(reqH, dm.heightPixels)
        return "$path@${bw}x$bh"
    }

    /** Samples an 8x8 grid on the decoded poster to derive a subtle atmospheric top tint (<0.2ms). */
    private fun extractAmbientTint(bmp: Bitmap): Int {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return Color.rgb(30, 38, 72)
        val stepX = (w / 8).coerceAtLeast(1)
        val stepY = (h / 8).coerceAtLeast(1)
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0L
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                // Prefer colorful pixels over pure black/white letterboxing
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val weight = if (maxC - minC > 24 && maxC > 32) 3L else 1L
                rSum += r * weight
                gSum += g * weight
                bSum += b * weight
                count += weight
                x += stepX
            }
            y += stepY
        }
        if (count <= 0L) return Color.rgb(30, 38, 72)
        val r = (rSum / count).toInt().coerceIn(22, 130)
        val g = (gSum / count).toInt().coerceIn(24, 130)
        val b = (bSum / count).toInt().coerceIn(36, 165)
        return Color.rgb(r, g, b)
    }

    private fun decodeScaledBitmap(path: String, reqW: Int, reqH: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            val dm = context.resources.displayMetrics
            val densityScale = dm.density.coerceAtLeast(1.5f)
            val minLogoDim = (96f * densityScale).toInt().coerceAtLeast(128)
            val targetW = maxOf(reqW, minLogoDim).coerceIn(minLogoDim, dm.widthPixels.coerceAtLeast(minLogoDim))
            val targetH = maxOf(reqH, minLogoDim).coerceIn(minLogoDim, dm.heightPixels.coerceAtLeast(minLogoDim))

            var sample = 1
            while (srcW / (sample * 2) >= targetW && srcH / (sample * 2) >= targetH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            val finalBmp = if (raw.width > targetW * 3 / 2 && raw.height > targetH * 3 / 2) {
                val scale = minOf(targetW.toFloat() / raw.width, targetH.toFloat() / raw.height)
                val sw = (raw.width * scale).toInt().coerceAtLeast(1)
                val sh = (raw.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(raw, sw, sh, true)
                if (scaled !== raw) raw.recycle()
                scaled
            } else {
                raw
            }
            Log.d(
                "MovieBoxPosters",
                "file=${File(path).name} src=${srcW}x${srcH} sample=$sample dec=${finalBmp.width}x${finalBmp.height} view=${reqW}x${reqH}"
            )
            finalBmp
        } catch (_: Exception) {
            null
        }
    }

    private fun stylePosterFrame(view: ImageView, kind: Int) {
        val radiusPx = dp(if (kind == KIND_HERO) 10 else 8).toFloat()
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
        view.clipToOutline = true
        when (kind) {
            KIND_FOCUSED -> {
                val pad = dp(2)
                view.setPadding(pad, pad, pad, pad)
                view.background = GradientDrawable().apply {
                    setColor(0xFF0A0D14.toInt())
                    cornerRadius = radiusPx
                    setStroke(dp(2), 0xFF38BDF8.toInt())
                }
            }
            KIND_HERO -> {
                val pad = dp(1)
                view.setPadding(pad, pad, pad, pad)
                view.background = GradientDrawable().apply {
                    setColor(0xFF0A0A0E.toInt())
                    cornerRadius = radiusPx
                    setStroke(dp(1), 0xFF2E3240.toInt())
                }
            }
            else -> {
                view.setPadding(0, 0, 0, 0)
                view.background = null
            }
        }
    }

    private fun acquireView(kind: Int): ImageView {
        val recycled = viewPool.pollFirst()
        if (recycled != null) {
            recycled.animate().cancel()
            recycled.alpha = 1f
            recycled.setImageDrawable(null)
            stylePosterFrame(recycled, kind)
            return recycled
        }
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            stylePosterFrame(this, kind)
        }
    }

    fun clearAll() {
        renderGen++
        for (item in activePosters) {
            item.job?.cancel(true)
            item.view.setImageDrawable(null)
            overlay.removeView(item.view)
            if (viewPool.size < 24) viewPool.addLast(item.view)
        }
        activePosters.clear()
        onAmbientColor(null)
    }

    fun update(terminalWidth: Int, terminalHeight: Int) {
        if (isShutdown || terminalWidth <= 0 || terminalHeight <= 0) return
        val gen = ++renderGen
        val file = postersFile
        parseExecutor.execute {
            val slots = parseSlots(file, terminalWidth, terminalHeight)
            handler.post {
                if (gen == renderGen) {
                    applySlots(slots, gen)
                }
            }
        }
    }

    private fun parseSlots(file: File, tw: Int, th: Int): List<PosterSlot> {
        if (!file.exists()) return emptyList()
        val lines = try {
            file.readLines()
        } catch (_: Exception) {
            return emptyList()
        }
        if (lines.size <= 1) return emptyList()
        val grid = lines[0].split("\t")
        val cols = grid.getOrNull(0)?.toIntOrNull() ?: 0
        val rows = grid.getOrNull(1)?.toIntOrNull() ?: 0
        if (cols <= 0 || rows <= 0) return emptyList()

        val cellW = tw.toFloat() / cols
        val cellH = th.toFloat() / rows
        val result = ArrayList<PosterSlot>(lines.size - 1)
        for (i in 1 until lines.size) {
            val parts = lines[i].split("\t", limit = 6)
            if (parts.size < 5) continue
            val x = parts[0].toIntOrNull() ?: continue
            val y = parts[1].toIntOrNull() ?: continue
            val w = parts[2].toIntOrNull() ?: continue
            val h = parts[3].toIntOrNull() ?: continue
            val path = parts[4]
            val kind = parts.getOrNull(5)?.toIntOrNull() ?: KIND_GRID
            if (w <= 0 || h <= 0 || path.isEmpty()) continue
            result.add(
                PosterSlot(
                    left = (x * cellW).toInt(),
                    top = (y * cellH).toInt(),
                    width = (w * cellW).toInt().coerceAtLeast(1),
                    height = (h * cellH).toInt().coerceAtLeast(1),
                    path = path,
                    kind = kind
                )
            )
        }
        return result
    }

    private fun applySlots(slots: List<PosterSlot>, gen: Long) {
        if (slots.isEmpty()) {
            clearAll()
            return
        }
        val hasHero = slots.any { it.kind == KIND_HERO }
        if (!hasHero) {
            onAmbientColor(null)
        }

        val reusableByPath = HashMap<String, ArrayDeque<ActivePoster>>()
        for (active in activePosters) {
            reusableByPath.getOrPut(active.slot.path) { ArrayDeque() }.addLast(active)
        }
        val nextActive = ArrayList<ActivePoster>(slots.size)

        for (slot in slots) {
            val key = cacheKey(slot.path, slot.width, slot.height)
            val existing = reusableByPath[slot.path]?.pollFirst()
            val item = if (existing != null) {
                val lp = existing.view.layoutParams as FrameLayout.LayoutParams
                if (lp.width != slot.width || lp.height != slot.height ||
                    lp.leftMargin != slot.left || lp.topMargin != slot.top
                ) {
                    lp.width = slot.width
                    lp.height = slot.height
                    lp.leftMargin = slot.left
                    lp.topMargin = slot.top
                    existing.view.layoutParams = lp
                }
                if (existing.slot.kind != slot.kind) {
                    stylePosterFrame(existing.view, slot.kind)
                }
                existing.slot = slot
                existing
            } else {
                val iv = acquireView(slot.kind)
                val lp = FrameLayout.LayoutParams(slot.width, slot.height).apply {
                    leftMargin = slot.left
                    topMargin = slot.top
                }
                overlay.addView(iv, lp)
                ActivePoster(iv, slot)
            }

            if (slot.kind == KIND_HERO) {
                ambientCache.get(slot.path)?.let { onAmbientColor(it) }
            }

            if (item.cacheKey != key) {
                item.job?.cancel(true)
                item.job = null
                val cached = bitmapCache.get(key)?.takeIf { !it.isRecycled }
                if (cached != null) {
                    item.cacheKey = key
                    item.view.animate().cancel()
                    item.view.alpha = 1f
                    item.view.setImageBitmap(cached)
                    if (slot.kind == KIND_HERO && ambientCache.get(slot.path) == null) {
                        val tint = extractAmbientTint(cached)
                        ambientCache.put(slot.path, tint)
                        onAmbientColor(tint)
                    }
                } else {
                    if (existing == null) item.view.setImageDrawable(null)
                    item.cacheKey = null
                    item.job = decodeExecutor.submit {
                        if (Thread.currentThread().isInterrupted) return@submit
                        val bmp = decodeScaledBitmap(slot.path, slot.width, slot.height) ?: return@submit
                        bitmapCache.put(key, bmp)
                        val heroTint = if (slot.kind == KIND_HERO) {
                            ambientCache.get(slot.path) ?: extractAmbientTint(bmp).also {
                                ambientCache.put(slot.path, it)
                            }
                        } else {
                            null
                        }
                        handler.post {
                            if (!isShutdown && !bmp.isRecycled && gen == renderGen && item.slot.path == slot.path) {
                                item.cacheKey = key
                                item.job = null
                                item.view.setImageBitmap(bmp)
                                item.view.alpha = 0f
                                item.view.animate().alpha(1f).setDuration(150).start()
                                if (heroTint != null) {
                                    onAmbientColor(heroTint)
                                }
                            }
                        }
                    }
                }
            }
            nextActive.add(item)
        }

        for (queue in reusableByPath.values) {
            while (queue.isNotEmpty()) {
                val stale = queue.removeFirst()
                stale.job?.cancel(true)
                stale.view.setImageDrawable(null)
                overlay.removeView(stale.view)
                if (viewPool.size < 24) viewPool.addLast(stale.view)
            }
        }
        activePosters.clear()
        activePosters.addAll(nextActive)
    }

    fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> bitmapCache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ->
                bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
        }
    }

    fun shutdown() {
        isShutdown = true
        clearAll()
        bitmapCache.evictAll()
        ambientCache.evictAll()
        parseExecutor.shutdownNow()
        decodeExecutor.shutdownNow()
    }
}
