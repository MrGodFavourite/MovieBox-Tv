package com.lagradost.cloudstream3

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object APIHolder {
    val allProviders: CopyOnWriteArrayList<MainAPI> = CopyOnWriteArrayList()

    fun getApiFromNameNull(apiName: String?): MainAPI? {
        if (apiName.isNullOrBlank()) return null
        return allProviders.firstOrNull { it.name.equals(apiName, ignoreCase = true) }
    }

    val unixTime: Long
        get() = System.currentTimeMillis() / 1000L

    val unixTimeMS: Long
        get() = System.currentTimeMillis()

    fun String.capitalize(): String =
        replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
}

object AcraApplication {
    @Volatile
    var context: Context? = null

    private val memoryKeys = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun <T> getKey(path: String, valueKey: String, defVal: T? = null): T? {
        @Suppress("UNCHECKED_CAST")
        return (memoryKeys["$path:$valueKey"] as? T) ?: defVal
    }

    fun <T> getKey(path: String): T? {
        @Suppress("UNCHECKED_CAST")
        return memoryKeys[path] as? T
    }

    fun setKey(path: String, value: Any?) {
        if (value == null) memoryKeys.remove(path) else memoryKeys[path] = value
    }

    fun setKey(path: String, valueKey: String, value: Any?) {
        val full = "$path:$valueKey"
        if (value == null) memoryKeys.remove(full) else memoryKeys[full] = value
    }

    fun removeKey(path: String) {
        memoryKeys.remove(path)
    }

    fun removeKey(path: String, valueKey: String) {
        memoryKeys.remove("$path:$valueKey")
    }
}

object CloudStreamApp {
    val context: Context?
        get() = AcraApplication.context
}

suspend fun <A, B> Iterable<A>.amap(f: suspend (A) -> B): List<B> = coroutineScope {
    map { async(Dispatchers.IO) { f(it) } }.awaitAll()
}

suspend fun <A, B> Array<A>.amap(f: suspend (A) -> B): List<B> = coroutineScope {
    map { async(Dispatchers.IO) { f(it) } }.awaitAll()
}

suspend fun <A, B> Iterable<A>.apmap(f: suspend (A) -> B): List<B> = amap(f)

suspend fun <A, B> Array<A>.apmap(f: suspend (A) -> B): List<B> = amap(f)

fun fixTitle(str: String): String = str.trim().replace(Regex("\\s+"), " ")

fun getQualityFromString(quality: String?): SearchQuality? {
    if (quality.isNullOrBlank()) return null
    val q = quality.lowercase(Locale.US)
    return when {
        q.contains("cam") -> SearchQuality.Cam
        q.contains("hdts") -> SearchQuality.HdCam
        q.contains("4k") || q.contains("2160") || q.contains("uhd") -> SearchQuality.UHD
        q.contains("bluray") || q.contains("bdrip") -> SearchQuality.BlueRay
        q.contains("web") -> SearchQuality.WebRip
        q.contains("1080") || q.contains("720") || q.contains("hd") -> SearchQuality.HD
        q.contains("dvd") -> SearchQuality.DVD
        else -> null
    }
}

fun String?.toRatingInt(): Int? {
    if (this.isNullOrBlank()) return null
    val d = this.trim().replace(",", ".").toDoubleOrNull() ?: return null
    return if (d <= 10.0) (d * 1000.0).toInt() else d.toInt()
}
