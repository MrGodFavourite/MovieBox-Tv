package com.moviebox.tv.livetv

import kotlinx.serialization.Serializable

@Serializable
data class LiveTvCountry(
    val code: String,
    val name: String,
    val playlistUrls: List<String>
)

@Serializable
data class LiveTvChannel(
    val id: String,
    val name: String,
    val logoUrl: String = "",
    val category: String = "General",
    val streamUrl: String,
    val countryCode: String = "IN",
    val headers: Map<String, String> = emptyMap(),
    val drmScheme: String = "",
    val drmKeyId: String = "",
    val drmKey: String = "",
    val drmLicenseUrl: String = ""
) {
    /**
     * Accurately detects 4K, FHD, or HD quality badge from channel name.
     * Fixes legacy bug that hardcoded "HD" for 4K and FHD channels.
     */
    fun qualityTag(): String? {
        val n = name.uppercase()
        return when {
            Regex("""\b(4K|UHD|2160P)\b""").containsMatchIn(n) -> "4K"
            Regex("""\b(FHD|1080P)\b""").containsMatchIn(n) -> "FHD"
            Regex("""\b(HD|720P)\b""").containsMatchIn(n) -> "HD"
            else -> null
        }
    }

    /** Checks if an __hdnea__ token inside the stream URL or Cookie has expired. */
    fun isTokenExpired(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val combined = "$streamUrl ${headers["Cookie"].orEmpty()}"
        val m = Regex("""__hdnea__=[^;\s]*?exp=(\d{10})""", RegexOption.IGNORE_CASE).find(combined)
            ?: return false
        val exp = m.groupValues[1].toLongOrNull() ?: return false
        return exp <= nowSec + 30L
    }
}
