package com.moviebox.tv.livetv

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable

@Stable
data class UnifiedChannel(
    val id: String,
    val name: String,
    val logo: String? = null,
    val category: String = "General",
    val streamUrl: String,
    val isJioTv: Boolean = false,
    val directKeyId: String? = null,
    val directKey: String? = null,
    val directCookie: String? = null,
    val isDirectWorker: Boolean = false,
    val headers: Map<String, String>? = null
)

@Immutable
data class ClearKeyPair(
    val keyId: String? = null,
    val key: String? = null
)

@Stable
data class FallbackChannelKey(
    val id: String? = null,
    val keyId: String? = null,
    val key: String? = null,
    val keys: List<ClearKeyPair>? = null
)

@Immutable
data class CountryItem(
    val name: String,
    val code: String,
    val flag: String? = null
)

@Immutable
data class ManishWorkerChannelItem(
    val id: String? = null,
    val name: String? = null,
    val url: String? = null,
    val logo: String? = null,
    val category: String? = null,
    val cat: String? = null,
    val keyId: String? = null,
    val key: String? = null,
    val cookie: String? = null
)

@Immutable
data class LiveChannelItem(
    val name: String,
    val logo: String? = null
)
