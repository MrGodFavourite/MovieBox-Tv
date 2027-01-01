package com.moviebox.tv.core.model

import java.util.Locale

/**
 * Single unified metadata parser for quality, codec, HDR/format, audio, language,
 * file size, and Nuvio-style pill badges across all providers.
 * Uses strict word-boundary regexes (fixing legacy bare substring bugs like "tc" in "Switch").
 */
object MetadataParser {
    data class ParsedMeta(
        val quality: String,
        val qualityScore: Int,
        val codec: String,
        val format: String,
        val language: String,
        val sizeLabel: String,
        val badges: List<String>
    )

    private val re4k = Regex("""\b(2160p|4k|uhd)\b""", RegexOption.IGNORE_CASE)
    private val re1440 = Regex("""\b(1440p|2k|qhd)\b""", RegexOption.IGNORE_CASE)
    private val re1080 = Regex("""\b(1080p|fhd|full\s*hd)\b""", RegexOption.IGNORE_CASE)
    private val re720 = Regex("""\b(720p|hd)\b""", RegexOption.IGNORE_CASE)
    private val re540 = Regex("""\b540p\b""", RegexOption.IGNORE_CASE)
    private val re480 = Regex("""\b(480p|sd)\b""", RegexOption.IGNORE_CASE)
    private val re360 = Regex("""\b(360p|240p)\b""", RegexOption.IGNORE_CASE)
    private val reCam = Regex("""\b(hdcam|camrip|cam|ts|hdts|telesync)\b""", RegexOption.IGNORE_CASE)
    private val reHdtc = Regex("""\b(hdtc|telecine|tc)\b""", RegexOption.IGNORE_CASE)

    private val reAv1 = Regex("""\bav1\b""", RegexOption.IGNORE_CASE)
    private val reHevc = Regex("""\b(hevc|h\.?265|x265)\b""", RegexOption.IGNORE_CASE)
    private val reAvc = Regex("""\b(h\.?264|x264|avc)\b""", RegexOption.IGNORE_CASE)
    private val reVp9 = Regex("""\bvp9\b""", RegexOption.IGNORE_CASE)

    private val reDv = Regex("""\b(dolby[\s._-]*vision|dovi|dv)\b""", RegexOption.IGNORE_CASE)
    private val reHdr10Plus = Regex("""\bhdr10\+\b""", RegexOption.IGNORE_CASE)
    private val reHdr = Regex("""\b(hdr10|hdr)\b""", RegexOption.IGNORE_CASE)
    private val re10Bit = Regex("""\b10[\s._-]*bit\b""", RegexOption.IGNORE_CASE)
    private val reRemux = Regex("""\bremux\b""", RegexOption.IGNORE_CASE)
    private val reBluray = Regex("""\b(blu[\s._-]*ray|bdrip|brrip)\b""", RegexOption.IGNORE_CASE)
    private val reWebDl = Regex("""\b(web[\s._-]*dl|webrip)\b""", RegexOption.IGNORE_CASE)
    private val reAtmos = Regex("""\batmos\b""", RegexOption.IGNORE_CASE)

    private val reSize = Regex("""(\d+(?:\.\d+)?)\s*(GB|GiB|MB|MiB)\b""", RegexOption.IGNORE_CASE)
    private val reYear = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val reSeasonEpisode = Regex("""\bS(\d{1,2})[\s._-]*E(\d{1,3})\b""", RegexOption.IGNORE_CASE)

    private val languagePatterns: List<Pair<Regex, String>> = listOf(
        Regex("""\bdual[\s._-]*audio\b""", RegexOption.IGNORE_CASE) to "Dual Audio",
        Regex("""\bmulti[\s._-]*(audio|lang)\b""", RegexOption.IGNORE_CASE) to "Multi",
        Regex("""\b(hindi|hin)\b""", RegexOption.IGNORE_CASE) to "Hindi",
        Regex("""\b(english|eng)\b""", RegexOption.IGNORE_CASE) to "English",
        Regex("""\b(tamil|tam)\b""", RegexOption.IGNORE_CASE) to "Tamil",
        Regex("""\b(telugu|tel)\b""", RegexOption.IGNORE_CASE) to "Telugu",
        Regex("""\b(malayalam|mal)\b""", RegexOption.IGNORE_CASE) to "Malayalam",
        Regex("""\b(kannada|kan)\b""", RegexOption.IGNORE_CASE) to "Kannada",
        Regex("""\b(bengali|bangla|ben)\b""", RegexOption.IGNORE_CASE) to "Bengali",
        Regex("""\b(japanese|jpn|jap)\b""", RegexOption.IGNORE_CASE) to "Japanese",
        Regex("""\b(korean|kor)\b""", RegexOption.IGNORE_CASE) to "Korean",
        Regex("""\b(spanish|esp|latino)\b""", RegexOption.IGNORE_CASE) to "Spanish",
        Regex("""\b(french|fre|fra)\b""", RegexOption.IGNORE_CASE) to "French"
    )

    fun extractYear(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return reYear.find(raw)?.groupValues?.get(1).orEmpty()
    }

    fun extractSeasonEpisode(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val m = reSeasonEpisode.find(raw) ?: return null
        val s = m.groupValues[1].toIntOrNull() ?: return null
        val e = m.groupValues[2].toIntOrNull() ?: return null
        return s to e
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB", mb)
        }
    }

    fun parse(text: String, explicitResolution: Int = 0, explicitSizeBytes: Long = 0L): ParsedMeta {
        val (quality, score) = detectQuality(text, explicitResolution)
        val codec = when {
            reAv1.containsMatchIn(text) -> "AV1"
            reHevc.containsMatchIn(text) -> "H.265"
            reAvc.containsMatchIn(text) -> "H.264"
            reVp9.containsMatchIn(text) -> "VP9"
            else -> ""
        }

        val formatParts = mutableListOf<String>()
        if (reDv.containsMatchIn(text)) formatParts.add("DV")
        if (reHdr10Plus.containsMatchIn(text)) formatParts.add("HDR10+")
        else if (reHdr.containsMatchIn(text)) formatParts.add("HDR")
        if (re10Bit.containsMatchIn(text)) formatParts.add("10-bit")
        when {
            reRemux.containsMatchIn(text) -> formatParts.add("REMUX")
            reBluray.containsMatchIn(text) -> formatParts.add("BluRay")
            reWebDl.containsMatchIn(text) -> formatParts.add("WEB-DL")
        }
        if (reAtmos.containsMatchIn(text)) formatParts.add("Atmos")
        val format = formatParts.joinToString(" ")

        val langs = languagePatterns.mapNotNull { (re, label) ->
            if (re.containsMatchIn(text)) label else null
        }.distinct().take(3)
        val language = langs.joinToString("/")

        val sizeLabel = if (explicitSizeBytes > 0L) {
            formatBytes(explicitSizeBytes)
        } else {
            reSize.find(text)?.let { "${it.groupValues[1]} ${it.groupValues[2].uppercase()}" }.orEmpty()
        }

        val badges = buildList {
            if (quality.isNotBlank()) add(quality)
            if (codec.isNotBlank()) add(codec)
            formatParts.take(2).forEach { add(it) }
            if (language.isNotBlank()) add(language)
        }

        return ParsedMeta(
            quality = quality,
            qualityScore = score,
            codec = codec,
            format = format,
            language = language,
            sizeLabel = sizeLabel,
            badges = badges
        )
    }

    private fun detectQuality(text: String, explicitRes: Int): Pair<String, Int> {
        if (explicitRes >= 2160) return "4K" to 2160
        if (explicitRes >= 1440) return "1440p" to 1440
        if (explicitRes >= 1080) return "1080p" to 1080
        if (explicitRes >= 720) return "720p" to 720
        if (explicitRes >= 540) return "540p" to 540
        if (explicitRes >= 480) return "480p" to 480
        if (explicitRes in 1..479) return "${explicitRes}p" to explicitRes

        return when {
            re4k.containsMatchIn(text) -> "4K" to 2160
            re1440.containsMatchIn(text) -> "1440p" to 1440
            re1080.containsMatchIn(text) -> "1080p" to 1080
            re720.containsMatchIn(text) -> "720p" to 720
            re540.containsMatchIn(text) -> "540p" to 540
            re480.containsMatchIn(text) -> "480p" to 480
            re360.containsMatchIn(text) -> "360p" to 360
            reHdtc.containsMatchIn(text) -> "HDTC" to 300
            reCam.containsMatchIn(text) -> "CAM" to 200
            else -> "" to 0
        }
    }
}
