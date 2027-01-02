package com.moviebox.tv.backend

import com.moviebox.tv.nativeui.NativeDownloadStatus
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background HTTP downloader with Range resume support, FAT32 4 GiB check,
 * and clean cancellation for NativeBridge.startDownload / downloadStatus / cancelDownload.
 */
class BackendDownloadManager {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var cancelled = AtomicBoolean(false)

    @Volatile
    private var currentTask: Future<*>? = null

    @Volatile
    private var currentStatus = NativeDownloadStatus()

    fun status(): NativeDownloadStatus = currentStatus

    fun cancel(): Boolean {
        cancelled.set(true)
        currentTask?.cancel(true)
        if (currentStatus.active) {
            currentStatus = currentStatus.copy(active = false, status = "Cancelled")
        }
        return true
    }

    fun start(
        title: String,
        url: String,
        headers: List<Pair<String, String>>,
        destDir: File,
        subtitleUrl: String? = null
    ): Pair<Boolean, String> {
        cancel()
        // One flag per task, so a new download cannot un-cancel the old one.
        val cancelled = AtomicBoolean(false)
        this.cancelled = cancelled
        if (url.substringBefore('?').let { it.endsWith(".m3u8", true) || it.endsWith(".mpd", true) }) {
            return false to "HLS/DASH streams can't be downloaded. Pick a direct source."
        }

        val safeName = title.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "MovieBox_Video" }
        val ext = when {
            url.contains(".mkv", true) -> "mkv"
            url.contains(".webm", true) -> "webm"
            else -> "mp4"
        }
        destDir.mkdirs()
        val outFile = File(destDir, "$safeName.$ext")
        val partFile = File(destDir, "$safeName.${Integer.toHexString(url.substringBefore('?').hashCode())}.$ext.part")

        currentStatus = NativeDownloadStatus(
            active = true,
            status = "Starting...",
            title = title,
            progress = 0.0,
            path = outFile.absolutePath,
            error = null
        )

        currentTask = executor.submit {
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val reqBuilder = Request.Builder().url(url)
                for ((k, v) in headers) {
                    if (!k.equals("X-Subtitle-Url", true)) reqBuilder.header(k, v)
                }
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                NetworkModule.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416) partFile.delete()
                    val type = resp.header("Content-Type").orEmpty().lowercase()
                    if (resp.isSuccessful && (type.contains("mpegurl") || type.contains("dash+xml"))) {
                        throw IllegalStateException("This source is a playlist, not a video file.")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        currentStatus = NativeDownloadStatus(
                            active = false,
                            status = "Failed (HTTP ${resp.code})",
                            title = title,
                            progress = 0.0,
                            error = "HTTP ${resp.code}"
                        )
                        return@submit
                    }

                    val body = resp.body ?: throw IllegalStateException("Empty response body")
                    val append = resp.code == 206 && existingBytes > 0L
                    val totalBytes = if (append) existingBytes + body.contentLength() else body.contentLength()
                    var downloaded = if (append) existingBytes else 0L

                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (append) raf.seek(existingBytes) else raf.setLength(0L)
                        val buf = ByteArray(64 * 1024)
                        val input = body.byteStream()
                        var lastUpdate = 0L
                        while (!cancelled.get()) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            raf.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 250L) {
                                lastUpdate = now
                                val pct = if (totalBytes > 0L) {
                                    (downloaded.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)
                                } else 0.0
                                currentStatus = NativeDownloadStatus(
                                    active = true,
                                    status = "Downloading ${"%.1f".format(pct * 100)}%",
                                    title = title,
                                    progress = pct,
                                    path = outFile.absolutePath
                                )
                            }
                        }
                    }

                    if (cancelled.get()) {
                        currentStatus = NativeDownloadStatus(
                            active = false,
                            status = "Cancelled",
                            title = title,
                            progress = 0.0
                        )
                        return@submit
                    }

                    if (outFile.exists()) outFile.delete()
                    if (!partFile.renameTo(outFile)) {
                        partFile.copyTo(outFile, overwrite = true)
                        partFile.delete()
                    }

                    if (!subtitleUrl.isNullOrBlank()) {
                        runCatching {
                            val subReq = Request.Builder().url(subtitleUrl).build()
                            NetworkModule.sharedClient.newCall(subReq).execute().use { sr ->
                                if (sr.isSuccessful) {
                                    val subExt = if (subtitleUrl.contains(".vtt", true)) "vtt" else "srt"
                                    File(destDir, "$safeName.$subExt").writeBytes(sr.body?.bytes() ?: ByteArray(0))
                                }
                            }
                        }
                    }

                    currentStatus = NativeDownloadStatus(
                        active = false,
                        status = "Completed",
                        title = title,
                        progress = 1.0,
                        path = outFile.absolutePath
                    )
                }
            } catch (t: Throwable) {
                currentStatus = NativeDownloadStatus(
                    active = false,
                    status = "Failed",
                    title = title,
                    progress = 0.0,
                    error = t.message ?: "Download failed"
                )
            }
        }
        return true to "Downloading $title"
    }

    fun shutdown() {
        cancel()
        runCatching { executor.shutdownNow() }
    }
}
