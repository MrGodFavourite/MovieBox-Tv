package com.moviebox.tv.backend.providers

import android.util.Base64
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.TreeMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Exact Kotlin port of `moviebox/src/providers/moviebox/crypto.rs`.
 * Uses HMAC-MD5 and MD5 only (no AES), spoofing `com.community.oneroom`.
 */
object MovieBoxCrypto {
    private val DEFAULT_SECRET_BYTES: ByteArray = byteArrayOf(
        0xef.toByte(), 0xa8.toByte(), 0x91.toByte(), 0x97.toByte(), 0x4e, 0xec.toByte(), 0xd3.toByte(), 0x14,
        0x8d.toByte(), 0xf6.toByte(), 0x3a, 0xa6.toByte(), 0x11, 0x60, 0x2d, 0xef.toByte(),
        0xd1.toByte(), 0x01, 0x25, 0x9b.toByte(), 0xa5.toByte(), 0x21, 0x02, 0x2c,
        0x57, 0xae.toByte(), 0x05, 0x66, 0xbd.toByte(), 0x8e.toByte()
    )
    private const val SIGNATURE_BODY_MAX_BYTES = 102_400
    private const val STOCK_CERT_SHA256 = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
    private const val BUILD_TAG_SALT = "oneroom"

    const val MOVIEBOX_APP_ID = "4U01pxRu278GqCZKY9"
    const val MOVIEBOX_VERSION_NAME = "4.0.04.1127.03"
    const val MOVIEBOX_VERSION_CODE = 50020139
    const val MOVIEBOX_PLAY_INFO_M_VERSION = "4.0.04"
    const val MOVIEBOX_SIGN_VERSION = "2.0"
    const val PLAYBACK_USER_AGENT = "okhttp/4.12.0"
    const val DEFAULT_USER_AGENT = "com.community.oneroom/50020139 (Linux; U; Android 13; en_US; Pixel 8; Build/TQ3A.230805.001; Cronet/135.0.7012.3)"
    const val DEFAULT_REGION = "US"
    const val DEFAULT_LANG = "en"

    const val WITHHELD_FORWARDED_FOR = "unknown"
    const val DIRECT_FILE_CARRIER = "21403"
    const val LEGACY_LIST_VERSION_CODE = 50020121
    const val THROTTLE_RETRY_BD_PREFIX = "114.130.128"

    val COUNTRY_IP_PREFIXES: Map<String, String> = mapOf(
        "US" to "23.210.12", "SG" to "103.21.244", "GB" to "81.149.12",
        "NL" to "145.112.0", "DE" to "53.128.0", "ES" to "83.48.0",
        "FR" to "86.192.10", "IT" to "79.16.12", "CA" to "99.224.14",
        "AU" to "101.160.12", "JP" to "126.15.10", "KR" to "121.128.10",
        "IN" to "106.51.12", "BD" to THROTTLE_RETRY_BD_PREFIX, "PK" to "119.152.10",
        "ID" to "114.120.10", "PH" to "112.198.10", "VN" to "113.160.10",
        "TH" to "110.168.10", "MY" to "115.132.10", "BR" to "177.12.10",
        "MX" to "187.188.10", "AR" to "181.46.10", "CL" to "186.104.10",
        "CO" to "181.50.10", "PE" to "190.232.10", "ZA" to "105.184.10",
        "NG" to "105.112.10", "KE" to "105.160.10", "EG" to "156.192.10",
        "SA" to "94.96.10", "AE" to "94.200.10", "TR" to "78.160.10",
        "PL" to "83.4.10", "SE" to "83.226.10", "NO" to "84.208.10",
        "FI" to "84.248.10", "DK" to "80.160.10", "CH" to "85.0.10",
        "AT" to "80.108.10", "BE" to "81.240.10", "PT" to "85.240.10",
        "IE" to "86.40.10", "NZ" to "122.56.10", "HK" to "113.252.10"
    )

    enum class LinkProfile(val label: String, private val networkPrefix: String?) {
        ADDRESS_WITHHELD("address-withheld", null),
        VIEWER_NL("viewer-NL", "145.112.0"),
        VIEWER_DE("viewer-DE", "53.128.0"),
        VIEWER_ES("viewer-ES", "83.48.0");

        fun viewerAddress(hostOctet: Int): String? =
            networkPrefix?.let { "$it.$hostOctet:443" }
    }

    data class SignedHeaderOptions(
        val forwardedFor: String,
        val viewerAddress: String? = null,
        val withholdCarrier: Boolean = false,
        val carrierOverride: String? = null,
        val versionCodeOverride: Int? = null,
        val region: String = DEFAULT_REGION,
        val lang: String = DEFAULT_LANG,
        val sendRegionHeader: Boolean = false,
        val extendedHeaders: Boolean = false
    )

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
            sb.append(Character.forDigit(b.toInt() and 0xF, 16))
        }
        return sb.toString()
    }

    fun randomDeviceId(): String = Random.nextBytes(16).joinToString("") { "%02x".format(it) }
    fun randomHostOctet(): Int = Random.nextInt(10, 240)

    fun spoofedIpForRegion(region: String, octet: Int = randomHostOctet()): String {
        val prefix = COUNTRY_IP_PREFIXES[region.uppercase()] ?: COUNTRY_IP_PREFIXES[DEFAULT_REGION]!!
        return "$prefix.$octet"
    }

    fun defaultClientInfoJson(deviceId: String = randomDeviceId(), region: String = DEFAULT_REGION): String {
        return JSONObject().apply {
            put("package_name", "com.community.oneroom")
            put("version_name", MOVIEBOX_VERSION_NAME)
            put("version_code", MOVIEBOX_VERSION_CODE)
            put("os", "android")
            put("os_version", "13")
            put("device_id", deviceId)
            put("brand", "Google")
            put("model", "Pixel 8")
            put("region", region)
            put("sp_code", "40401")
            put("install_ch", "ps")
            put("install_store", "ps")
            put("gaid", "")
            put("system_language", "en")
            put("net", "wifi")
            put("timezone", "Asia/Kolkata")
            put("X-Play-Mode", "2")
        }.toString()
    }

    fun replaceClientInfoDeviceId(clientInfo: String, newDeviceId: String): String =
        runCatching { JSONObject(clientInfo).apply { put("device_id", newDeviceId) }.toString() }
            .getOrDefault(clientInfo)

    fun generateXClientToken(tsMs: Long): String {
        val tsStr = tsMs.toString()
        return "$tsStr,${md5Hex(tsStr.reversed().toByteArray(Charsets.UTF_8))}"
    }

    fun generateXClientBuild(tsMs: Long, randPart: Int = Random.nextInt(0, 1000)): String {
        val stamp = "${tsMs / 1000}${String.format(java.util.Locale.US, "%03d", tsMs % 1000)}000$randPart"
        val hash = md5Hex("$STOCK_CERT_SHA256$BUILD_TAG_SALT$stamp".toByteArray(Charsets.UTF_8))
        return "$stamp.$hash-"
    }

    fun isPlaybackEndpointUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return path.endsWith("/wefeed-mobile-bff/subject-api/play-info") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/play-info/v2") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource/v2") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource-position") ||
            path.endsWith("/wefeed-mobile-bff/subject-api/resource-position/v2")
    }

    private fun sortedQueryString(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return ""
        val rawQuery = uri.rawQuery ?: return ""
        if (rawQuery.isEmpty()) return ""
        val params = TreeMap<String, MutableList<String>>()
        for (pair in rawQuery.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) URLDecoder.decode(pair.substring(0, idx), "UTF-8") else URLDecoder.decode(pair, "UTF-8")
            val v = if (idx >= 0) URLDecoder.decode(pair.substring(idx + 1), "UTF-8") else ""
            params.getOrPut(k) { mutableListOf() }.add(v)
        }
        return params.entries.flatMap { (k, vals) -> vals.map { "$k=$it" } }.joinToString("&")
    }

    fun buildCanonicalString(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String?,
        timestampMs: Long
    ): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val canonicalUrl = if (uri != null) {
            val path = uri.rawPath.orEmpty()
            val query = sortedQueryString(url)
            if (query.isEmpty()) path else "$path?$query"
        } else url

        val (bodyHash, bodyLength) = if (body != null) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val truncated = if (bytes.size > SIGNATURE_BODY_MAX_BYTES) bytes.copyOf(SIGNATURE_BODY_MAX_BYTES) else bytes
            md5Hex(truncated) to bytes.size.toString()
        } else "" to ""

        return buildString {
            append(method.uppercase()).append('\n')
            append(accept.orEmpty()).append('\n')
            append(contentType.orEmpty()).append('\n')
            append(bodyLength).append('\n')
            append(timestampMs).append('\n')
            append(bodyHash).append('\n')
            append(canonicalUrl)
        }
    }

    fun generateXTrSignature(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String?,
        timestampMs: Long
    ): String {
        val canonical = buildCanonicalString(method, accept, contentType, url, body, timestampMs)
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(DEFAULT_SECRET_BYTES, "HmacMD5"))
        val digest = mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
        val sigB64 = try {
            Base64.encodeToString(digest, Base64.NO_WRAP)
        } catch (_: Throwable) {
            java.util.Base64.getEncoder().encodeToString(digest)
        }
        return "$timestampMs|2|$sigB64"
    }

    private fun clientInfoWithOverrides(
        clientInfo: String,
        buildTag: String,
        options: SignedHeaderOptions,
        isPlayback: Boolean
    ): String = runCatching {
        val obj = JSONObject(clientInfo)
        obj.put("X-Client-Build", buildTag)
        if (options.region.isNotEmpty()) obj.put("region", options.region)
        if (isPlayback) obj.put("brand", "")
        when {
            options.carrierOverride != null -> obj.put("sp_code", options.carrierOverride)
            options.withholdCarrier || isPlayback -> obj.put("sp_code", "")
        }
        options.versionCodeOverride?.let { obj.put("version_code", it) }
        obj.toString()
    }.getOrDefault(clientInfo)

    fun buildSignedHeaders(
        method: String,
        url: String,
        body: String? = null,
        authToken: String? = null,
        userAgent: String = DEFAULT_USER_AGENT,
        clientInfo: String = defaultClientInfoJson(),
        options: SignedHeaderOptions = SignedHeaderOptions(forwardedFor = spoofedIpForRegion(DEFAULT_REGION)),
        timestampMs: Long = System.currentTimeMillis()
    ): Map<String, String> {
        val accept = "application/json"
        val contentType = "application/json"
        val clientToken = generateXClientToken(timestampMs)
        val signature = generateXTrSignature(method, accept, contentType, url, body, timestampMs)
        val buildTag = generateXClientBuild(timestampMs)
        val effectiveRegion = options.region.ifEmpty { DEFAULT_REGION }
        val effectiveLang = options.lang.ifEmpty { DEFAULT_LANG }
        val isPlayback = isPlaybackEndpointUrl(url)
        val modifiedClientInfo = clientInfoWithOverrides(clientInfo, buildTag, options, isPlayback)
        val mVersion = if (url.contains("/play-info")) MOVIEBOX_PLAY_INFO_M_VERSION else MOVIEBOX_VERSION_NAME

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = if (isPlayback) PLAYBACK_USER_AGENT else userAgent
        headers["Accept"] = accept
        headers["Content-Type"] = contentType
        headers["Connection"] = "keep-alive"
        if (options.extendedHeaders) {
            headers["appid"] = MOVIEBOX_APP_ID
            headers["region"] = effectiveRegion
            headers["lang"] = effectiveLang
            headers["os"] = "android"
        } else if (options.sendRegionHeader) {
            headers["region"] = effectiveRegion
        }
        headers["x-client-token"] = clientToken
        headers["x-tr-signature"] = signature
        headers["x-client-build"] = buildTag
        headers["x-client-info"] = modifiedClientInfo
        headers["x-client-status"] = "0"
        if (isPlayback) {
            headers["x-play-mode"] = "2"
            headers["x-family-mode"] = "0"
            headers["x-idle-data"] = "1"
            headers["x-child-uid"] = "0"
            headers["x-content-mode"] = "0"
            headers["x-pm-active"] = "0"
            headers["x-pm-level"] = "0"
        }
        if (options.extendedHeaders) {
            headers["x-timestamp"] = timestampMs.toString()
            headers["x-m-version"] = mVersion
            headers["x-sign-version"] = MOVIEBOX_SIGN_VERSION
            headers["x-play-mode"] = "2"
        }
        if (options.forwardedFor.isNotBlank()) headers["X-Forwarded-For"] = options.forwardedFor
        if (!options.viewerAddress.isNullOrBlank()) headers["cloudfront-viewer-address"] = options.viewerAddress
        if (!authToken.isNullOrBlank()) headers["Authorization"] = "Bearer $authToken"
        return headers
    }
}
