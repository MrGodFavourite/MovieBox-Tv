package com.lagradost.cloudstream3

import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ResponseParser
import com.moviebox.tv.backend.NetworkModule
import kotlin.reflect.KClass

private val jacksonParser = object : ResponseParser {
    override fun <T : Any> parse(text: String, kClass: KClass<T>): T = mapper.readValue(text, kClass.java)

    override fun <T : Any> parseSafe(text: String, kClass: KClass<T>): T? =
        runCatching { parse(text, kClass) }.getOrNull()

    override fun writeValueAsString(obj: Any): String = mapper.writeValueAsString(obj)
}

/** Plugins link against `MainActivityKt.getApp()` returning NiceHttp's [Requests]. */
var app: Requests = Requests(
    baseClient = NetworkModule.sharedClient,
    responseParser = jacksonParser
).apply { defaultHeaders = mapOf("user-agent" to USER_AGENT) }
