package com.moviebox.tv.playback

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.storage.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

data class StorageDestination(
    val label: String,
    val path: String
)

data class DownloadState(
    val active: Boolean = false,
    val title: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val status: String = "Idle",
    val outputPath: String = ""
) {
    val progressPercent: Int
        get() = if (totalBytes > 0) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

/**
 * Multi-segment Coroutine HTTP Range downloader (4 workers) with `.part` resume,
 * FAT32 4 GiB check, USB/SD StorageManager discovery, and clean cancellation.
 */
class DownloadManager(
    private val context: Context,
    private val settings: SettingsStore,
    private val scope: CoroutineScope
) {
    companion object {
        private const val WORKERS = 4
        private const val FAT32_LIMIT_BYTES = 4L * 1024L * 1024L * 1024L - 1L
    }

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private var activeJob: Job? = null

    fun discoverWritableDestinations(): List<StorageDestination> {
        val out = mutableListOf<StorageDestination>()
        val defaultDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "MovieBox"
        )
        out.add(StorageDestination("Internal Downloads/MovieBox", defaultDir.absolutePath))

        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null) {
            for (vol in sm.storageVolumes) {
                if (vol.isPrimary) continue
                val root = resolveVolumePath(vol) ?: continue
                val candidate = File(root, "MovieBox")
                if (probeWritable(candidate)) {
                    val desc = vol.getDescription(context).orEmpty().ifBlank { "USB / SD Storage" }
                    out.add(StorageDestination("$desc (MovieBox)", candidate.absolutePath))
                }
            }
        }
        return out.distinctBy { it.path }
    }

    private fun resolveVolumePath(vol: android.os.storage.StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return vol.directory
        }
        return runCatching {
            val m = vol.javaClass.getMethod("getPathFile")
            m.invoke(vol) as? File
        }.getOrNull() ?: runCatching {
            val m = vol.javaClass.getMethod("getPath")
            (m.invoke(vol) as? String)?.let { File(it) }
        }.getOrNull()
    }

    private fun probeWritable(dir: File): Boolean = runCatching {
        dir.mkdirs()
        val probe = File(dir, ".mb_write_probe")
        probe.writeText("ok")
        val ok = probe.isFile
        probe.delete()
        ok
    }.getOrDefault(false)

    fun activeDownloadDir(): File {
        val custom = settings.downloadDirPath?.let { File(it) }
        if (custom != null && probeWritable(custom)) return custom
        return File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "MovieBox"
        ).apply { mkdirs() }
    }

    fun listCompletedFiles(): List<File> {
        val dir = activeDownloadDir()
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".meta") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun startDownload(title: String, url: String, headers: Map<String, String> = emptyMap()) {
        cancel()
        val safeName = title.replace(Regex("""[^A-Za-z0-9._ -]"""), "_").take(80).ifBlank { "video" }
        val ext = when {
            url.contains(".mkv", true) -> ".mkv"
            url.contains(".webm", true) -> ".webm"
            else -> ".mp4"
        }
        val dir = activeDownloadDir()
        val outFile = File(dir, "$safeName$ext")
        val partFile = File(dir, "$safeName$ext.part")

        _state.value = DownloadState(active = true, title = title, status = "Probing server...")

        activeJob = scope.launch(Dispatchers.IO) {
            try {
                val headReq = Request.Builder().url(url).head().apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
                var totalSize = -1L
                var supportsRanges = false
                runCatching {
                    NetworkModule.sharedClient.newCall(headReq).execute().use { resp ->
                        totalSize = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        supportsRanges = resp.header("Accept-Ranges")?.contains("bytes", true) == true
                    }
                }

                // FAT32 4 GiB safety check for external USB storage
                val isExternal = settings.downloadDirPath != null &&
                    !dir.absolutePath.startsWith(Environment.getExternalStorageDirectory().absolutePath)
                if (isExternal && totalSize > FAT32_LIMIT_BYTES) {
                    _state.value = DownloadState(
                        active = false,
                        title = title,
                        status = "File exceeds 4 GiB FAT32 USB limit."
                    )
                    return@launch
                }

                if (supportsRanges && totalSize > 4 * 1024 * 1024) {
                    downloadSegmented(title, url, headers, partFile, totalSize)
                } else {
                    downloadSingle(title, url, headers, partFile, totalSize)
                }

                if (outFile.exists()) outFile.delete()
                partFile.renameTo(outFile)
                _state.value = DownloadState(
                    active = false,
                    title = title,
                    downloadedBytes = outFile.length(),
                    totalBytes = outFile.length(),
                    status = "Completed: ${outFile.name}",
                    outputPath = outFile.absolutePath
                )
            } catch (e: CancellationException) {
                _state.value = DownloadState(active = false, title = title, status = "Canceled")
                throw e
            } catch (e: Exception) {
                _state.value = DownloadState(
                    active = false,
                    title = title,
                    status = "Failed: ${e.message ?: "network error"}"
                )
            }
        }
    }

    private suspend fun downloadSegmented(
        title: String,
        url: String,
        headers: Map<String, String>,
        partFile: File,
        totalSize: Long
    ) = coroutineScope {
        RandomAccessFile(partFile, "rw").use { it.setLength(totalSize) }
        val chunkSize = totalSize / WORKERS
        val downloaded = AtomicLong(0L)

        (0 until WORKERS).map { idx ->
            async(Dispatchers.IO) {
                val start = idx * chunkSize
                val end = if (idx == WORKERS - 1) totalSize - 1 else (start + chunkSize - 1)
                val req = Request.Builder().url(url).header("Range", "bytes=$start-$end").apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    if (resp.code !in listOf(200, 206)) throw Exception("HTTP ${resp.code}")
                    val input = resp.body?.byteStream() ?: throw Exception("Empty stream")
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(start)
                        val buf = ByteArray(32 * 1024)
                        var lastUi = 0L
                        while (isActive) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            val totalNow = downloaded.addAndGet(n.toLong())
                            val now = System.currentTimeMillis()
                            if (now - lastUi >= 200L) {
                                lastUi = now
                                _state.value = DownloadState(
                                    active = true,
                                    title = title,
                                    downloadedBytes = totalNow,
                                    totalBytes = totalSize,
                                    status = "Downloading..."
                                )
                            }
                        }
                    }
                }
            }
        }.awaitAll()
    }

    private suspend fun downloadSingle(
        title: String,
        url: String,
        headers: Map<String, String>,
        partFile: File,
        knownTotal: Long
    ) = coroutineScope {
        val existing = if (partFile.exists()) partFile.length() else 0L
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (existing > 0) header("Range", "bytes=$existing-")
        }.build()
        NetworkModule.sharedClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
            val body = resp.body ?: throw Exception("Empty response")
            val append = resp.code == 206 && existing > 0
            val total = if (knownTotal > 0) knownTotal else (body.contentLength() + if (append) existing else 0L)
            var downloaded = if (append) existing else 0L
            RandomAccessFile(partFile, "rw").use { raf ->
                if (append) raf.seek(existing) else raf.setLength(0L)
                val buf = ByteArray(32 * 1024)
                val input = body.byteStream()
                var lastUi = 0L
                while (isActive) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    if (now - lastUi >= 200L) {
                        lastUi = now
                        _state.value = DownloadState(
                            active = true,
                            title = title,
                            downloadedBytes = downloaded,
                            totalBytes = total,
                            status = "Downloading..."
                        )
                    }
                }
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
    }
}
