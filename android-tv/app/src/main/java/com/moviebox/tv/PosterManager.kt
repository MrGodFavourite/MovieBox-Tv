package com.moviebox.tv

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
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

/** Off-thread TSV parser, view recycler, and ARGB_8888 size-keyed bitmap cache for native posters. */
class PosterManager(
    private val context: Context,
    private val overlay: FrameLayout,
    private val postersFile: File,
    private val handler: Handler,
    private val dp: (Int) -> Int
) {
    private data class PosterSlot(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val path: String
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

    private fun acquireView(radiusPx: Float): ImageView {
        val recycled = viewPool.pollFirst()
        if (recycled != null) {
            recycled.setImageDrawable(null)
            return recycled
        }
        return ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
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
            val parts = lines[i].split("\t", limit = 5)
            if (parts.size < 5) continue
            val x = parts[0].toIntOrNull() ?: continue
            val y = parts[1].toIntOrNull() ?: continue
            val w = parts[2].toIntOrNull() ?: continue
            val h = parts[3].toIntOrNull() ?: continue
            val path = parts[4]
            if (w <= 0 || h <= 0 || path.isEmpty()) continue
            result.add(
                PosterSlot(
                    left = (x * cellW).toInt(),
                    top = (y * cellH).toInt(),
                    width = (w * cellW).toInt().coerceAtLeast(1),
                    height = (h * cellH).toInt().coerceAtLeast(1),
                    path = path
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
        val radiusPx = dp(6).toFloat()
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
                existing.slot = slot
                existing
            } else {
                val iv = acquireView(radiusPx)
                val lp = FrameLayout.LayoutParams(slot.width, slot.height).apply {
                    leftMargin = slot.left
                    topMargin = slot.top
                }
                overlay.addView(iv, lp)
                ActivePoster(iv, slot)
            }

            if (item.cacheKey != key) {
                item.job?.cancel(true)
                item.job = null
                val cached = bitmapCache.get(key)?.takeIf { !it.isRecycled }
                if (cached != null) {
                    item.cacheKey = key
                    item.view.setImageBitmap(cached)
                } else {
                    if (existing == null) item.view.setImageDrawable(null)
                    item.cacheKey = null
                    item.job = decodeExecutor.submit {
                        if (Thread.currentThread().isInterrupted) return@submit
                        val bmp = decodeScaledBitmap(slot.path, slot.width, slot.height) ?: return@submit
                        bitmapCache.put(key, bmp)
                        handler.post {
                            if (!isShutdown && !bmp.isRecycled && gen == renderGen && item.slot.path == slot.path) {
                                item.cacheKey = key
                                item.job = null
                                item.view.setImageBitmap(bmp)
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
        parseExecutor.shutdownNow()
        decodeExecutor.shutdownNow()
    }
}
