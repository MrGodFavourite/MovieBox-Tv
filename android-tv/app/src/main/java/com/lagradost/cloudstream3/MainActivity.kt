package com.lagradost.cloudstream3

/**
 * Exposes `app` from `com.lagradost.cloudstream3.MainActivityKt.getApp()` to match
 * upstream CloudStream 3 bytecode referenced by compiled `.cs3` plugins.
 */
val app: CloudStreamHttpClient = CloudStreamHttpClient
