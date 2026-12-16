package com.moviebox.tv.livetv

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

data class ClearKeyPair(
    val keyId: String? = null,
    val key: String? = null
)

data class FallbackChannelKey(
    val id: String? = null,
    val keyId: String? = null,
    val key: String? = null,
    val keys: List<ClearKeyPair>? = null
)

data class CountryItem(
    val name: String,
    val code: String,
    val flag: String? = null
)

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

data class LiveChannelItem(
    val name: String,
    val logo: String? = null
)
