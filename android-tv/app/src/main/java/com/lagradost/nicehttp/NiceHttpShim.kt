package com.lagradost.nicehttp

import com.lagradost.cloudstream3.CloudStreamHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

typealias NiceResponse = com.lagradost.cloudstream3.NiceResponse

object RequestBodyTypes {
    const val JSON: String = "application/json; charset=utf-8"
    const val TEXT: String = "text/plain; charset=utf-8"
}

fun String.toRequestBody(mediaType: String): RequestBody =
    this.toRequestBody(mediaType.toMediaType())

open class Requests {
    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        referer: String? = null,
        params: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
        timeout: Long = 20L
    ): NiceResponse = CloudStreamHttpClient.get(
        url = url,
        headers = headers,
        referer = referer,
        params = params,
        cookies = cookies,
        allowRedirects = allowRedirects,
        timeout = timeout
    )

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
        timeout: Long = 20L
    ): NiceResponse = CloudStreamHttpClient.post(
        url = url,
        headers = headers,
        referer = referer,
        params = params,
        cookies = cookies,
        data = data,
        json = json,
        requestBody = requestBody,
        allowRedirects = allowRedirects,
        timeout = timeout
    )
}
