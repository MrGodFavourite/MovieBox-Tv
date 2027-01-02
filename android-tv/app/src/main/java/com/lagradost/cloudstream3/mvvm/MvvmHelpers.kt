package com.lagradost.cloudstream3.mvvm

import android.util.Log

fun logError(throwable: Throwable) {
    Log.w("CloudStreamShim", throwable.message ?: throwable.javaClass.simpleName, throwable)
}

fun <T> normalSafeApiCall(apiCall: () -> T): T? {
    return try {
        apiCall()
    } catch (t: Throwable) {
        logError(t)
        null
    }
}

suspend fun <T> suspendSafeApiCall(apiCall: suspend () -> T): T? {
    return try {
        apiCall()
    } catch (t: Throwable) {
        logError(t)
        null
    }
}

suspend fun <T> safeApiCall(apiCall: suspend () -> T): T? = suspendSafeApiCall(apiCall)
