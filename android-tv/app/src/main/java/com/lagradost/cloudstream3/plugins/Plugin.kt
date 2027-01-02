package com.lagradost.cloudstream3.plugins

import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorRegistry

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class CloudstreamPlugin

abstract class Plugin {
    val registeredApis: MutableList<MainAPI> = mutableListOf()
    val registeredExtractors: MutableList<ExtractorApi> = mutableListOf()

    open fun load(context: Context) {
        load()
    }

    open fun load() {}

    open fun beforeUnload() {}

    fun registerMainAPI(api: MainAPI) {
        registeredApis.removeAll { it.name.equals(api.name, ignoreCase = true) }
        registeredApis.add(api)
    }

    fun registerExtractorAPI(extractor: ExtractorApi) {
        registeredExtractors.add(extractor)
        ExtractorRegistry.register(extractor)
    }
}

abstract class BasePlugin : Plugin()
