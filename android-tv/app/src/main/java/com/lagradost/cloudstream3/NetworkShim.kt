package com.lagradost.cloudstream3

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.moviebox.tv.backend.NetworkModule
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

val USER_AGENT: String = NetworkModule.CHROME_UA

class NiceResponse(
    val okhttpResponse: Response,
    val text: String,
    val url: String = okhttpResponse.request.url.toString(),
    val code: Int = okhttpResponse.code,
    val headers: Headers = okhttpResponse.headers,
    val isSuccessful: Boolean = okhttpResponse.isSuccessful
) {
    val document: Document by lazy { Jsoup.parse(text, url) }

    val cookies: Map<String, String> by lazy {
        val out = LinkedHashMap<String, String>()
        for (raw in headers.values("Set-Cookie")) {
            val pair = raw.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq > 0) {
                out[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
            }
        }
        out
    }

    inline fun <reified T> parsed(): T {
        val type = object : TypeToken<T>() {}.type
        return CloudStreamGson.gson.fromJson(text, type)
    }

    inline fun <reified T> parsedSafe(): T? = runCatching { parsed<T>() }.getOrNull()
}

object CloudStreamGson {
    val gson: Gson = Gson()
}

object CloudStreamHttpClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun buildClient(
        allowRedirects: Boolean,
        timeoutSeconds: Long,
        interceptor: Interceptor? = null
    ) = NetworkModule.sharedClient.newBuilder()
        .followRedirects(allowRedirects)
        .followSslRedirects(allowRedirects)
        .connectTimeout(timeoutSeconds.coerceIn(5L, 60L), TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds.coerceIn(5L, 60L), TimeUnit.SECONDS)
        .apply { if (interceptor != null) addInterceptor(interceptor) }
        .build()

    private fun buildUrl(url: String, params: Map<String, String>): String {
        if (params.isEmpty()) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        val b = parsed.newBuilder()
        for ((k, v) in params) b.addQueryParameter(k, v)
        return b.build().toString()
    }

    private fun applyHeaders(
        rb: Request.Builder,
        headers: Map<String, String>,
        referer: String?,
        cookies: Map<String, String>
    ) {
        var hasUa = false
        for ((k, v) in headers) {
            if (k.equals("User-Agent", true)) hasUa = true
            rb.header(k, v)
        }
        if (!hasUa) rb.header("User-Agent", USER_AGENT)
        if (!referer.isNullOrBlank() && headers.keys.none { it.equals("Referer", true) }) {
            rb.header("Referer", referer)
        }
        if (cookies.isNotEmpty() && headers.keys.none { it.equals("Cookie", true) }) {
            val cookieStr = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            rb.header("Cookie", cookieStr)
        }
    }

    private fun execute(
        req: Request,
        allowRedirects: Boolean,
        timeoutSeconds: Long,
        interceptor: Interceptor? = null
    ): NiceResponse {
        val client = buildClient(allowRedirects, timeoutSeconds, interceptor)
        client.newCall(req).execute().use { resp ->
            val bodyStr = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
            return NiceResponse(
                okhttpResponse = resp,
                text = bodyStr,
                url = resp.request.url.toString(),
                code = resp.code,
                headers = resp.headers,
                isSuccessful = resp.isSuccessful
            )
        }
    }

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
        timeout: Long = 20L,
        verify: Boolean = true,
        interceptor: Interceptor? = null
    ): NiceResponse {
        val target = buildUrl(url, params)
        val rb = Request.Builder().url(target).get()
        applyHeaders(rb, headers, referer, cookies)
        return execute(rb.build(), allowRedirects, timeout, interceptor)
    }

    suspend fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String> = emptyMap(),
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        timeout: Long = 20L,
        verify: Boolean = true,
        interceptor: Interceptor? = null
    ): NiceResponse {
        val target = buildUrl(url, params)
        val body: RequestBody = when {
            requestBody != null -> requestBody
            json != null -> {
                val raw = if (json is String) json else CloudStreamGson.gson.toJson(json)
                raw.toRequestBody(jsonMediaType)
            }
            data.isNotEmpty() -> {
                val fb = FormBody.Builder()
                for ((k, v) in data) fb.add(k, v)
                fb.build()
            }
            else -> ByteArray(0).toRequestBody(null)
        }
        val rb = Request.Builder().url(target).post(body)
        applyHeaders(rb, headers, referer, cookies)
        return execute(rb.build(), allowRedirects, timeout, interceptor)
    }

    suspend fun head(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
        timeout: Long = 20L
    ): NiceResponse {
        val target = buildUrl(url, params)
        val rb = Request.Builder().url(target).head()
        applyHeaders(rb, headers, referer, cookies)
        return execute(rb.build(), allowRedirects, timeout)
    }

    suspend fun put(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        data: Map<String, String> = emptyMap(),
        json: Any? = null,
        requestBody: RequestBody? = null,
        allowRedirects: Boolean = true,
        timeout: Long = 20L
    ): NiceResponse {
        val target = buildUrl(url, params)
        val body: RequestBody = when {
            requestBody != null -> requestBody
            json != null -> {
                val raw = if (json is String) json else CloudStreamGson.gson.toJson(json)
                raw.toRequestBody(jsonMediaType)
            }
            data.isNotEmpty() -> {
                val fb = FormBody.Builder()
                for ((k, v) in data) fb.add(k, v)
                fb.build()
            }
            else -> ByteArray(0).toRequestBody(null)
        }
        val rb = Request.Builder().url(target).put(body)
        applyHeaders(rb, headers, referer, cookies)
        return execute(rb.build(), allowRedirects, timeout)
    }
}
