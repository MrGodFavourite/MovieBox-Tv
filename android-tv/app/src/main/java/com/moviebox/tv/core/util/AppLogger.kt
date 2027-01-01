package com.moviebox.tv.core.util

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Asynchronous, buffered, rotating file logger off the I/O hot path.
 * Replaces synchronous logging from the legacy Rust proxy.
 */
object AppLogger {
    private const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    private val queue = Channel<String>(capacity = 256)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var logFile: File? = null
    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        logFile = File(dir, "moviebox.log")
        scope.launch {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            for (line in queue) {
                val f = logFile ?: continue
                runCatching {
                    if (f.exists() && f.length() > MAX_LOG_BYTES) {
                        val backup = File(f.parentFile, "moviebox.log.1")
                        if (backup.exists()) backup.delete()
                        f.renameTo(backup)
                    }
                    f.appendText("${fmt.format(Date())} $line\n")
                }
            }
        }
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        queue.trySend("I/$tag: $msg")
    }

    fun w(tag: String, msg: String, err: Throwable? = null) {
        Log.w(tag, msg, err)
        queue.trySend("W/$tag: $msg${err?.let { " (${it.message})" }.orEmpty()}")
    }

    fun e(tag: String, msg: String, err: Throwable? = null) {
        Log.e(tag, msg, err)
        queue.trySend("E/$tag: $msg${err?.let { " (${it.message})" }.orEmpty()}")
    }

    fun readRecentLines(maxLines: Int = 120): String {
        val f = logFile ?: return "No logs yet."
        if (!f.isFile) return "No logs yet."
        return runCatching {
            val lines = f.readLines()
            lines.takeLast(maxLines).joinToString("\n")
        }.getOrDefault("Unable to read logs.")
    }
}
