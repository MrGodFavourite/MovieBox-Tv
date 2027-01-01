package com.moviebox.tv.backend

import java.util.Locale

data class ParsedBadges(
    val resolution: Int,
    val codec: String?,
    val source: String?,
    val hdr: String?,
    val imax: Boolean,
    val language: String?
)

object MetadataParser {
    private val RES_4K = Regex("""(?i)\b(2160p|4k|uhd)\b""")
    private val RES_1080 = Regex("""(?i)\b(1080p|fhd)\b""")
    private val RES_720 = Regex("""(?i)\b(720p)\b""")
    private val RES_480 = Regex("""(?i)\b(480p|sd)\b""")
    private val RES_360 = Regex("""(?i)\b(360p)\b""")
    private val CODEC_AV1 = Regex("""(?i)\bav1\b""")
    private val CODEC_HEVC = Regex("""(?i)\b(hevc|h\.?265|x265)\b""")
    private val CODEC_AVC = Regex("""(?i)\b(avc|h\.?264|x264)\b""")
    private val HDR_DV = Regex("""(?i)\b(dv|dovi|dolby[\s._-]*vision)\b""")
    private val HDR_10P = Regex("""(?i)\bhdr10\+|hdr10plus\b""")
    private val HDR_10 = Regex("""(?i)\b(hdr10|hdr)\b""")
    private val IMAX_RE = Regex("""(?i)\bimax\b""")
    private val YEAR_RE = Regex("""\b(19\d{2}|20\d{2})\b""")

    private val SRC_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\bremux\b""") to "REMUX",
        Regex("""(?i)\b(blu[\s._-]*ray|bdrip|brrip)\b""") to "BluRay",
        Regex("""(?i)\bweb[\s._-]*dl\b""") to "WEB-DL",
        Regex("""(?i)\bweb[\s._-]*rip\b""") to "WEBRip",
        Regex("""(?i)\bhdtv\b""") to "HDTV",
        Regex("""(?i)\bhdrip\b""") to "HDRip",
        Regex("""(?i)\bdvdrip\b""") to "DVDRip",
        Regex("""(?i)\b(hdtc|telecine)\b""") to "HDTC",
        Regex("""(?i)\b(hdts|telesync)\b""") to "HDTS",
        Regex("""(?i)\b(camrip|hdcam|\bcam\b)\b""") to "CAM"
    )

    private val LANG_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\b(dual[\s._-]*audio)\b""") to "Dual Audio",
        Regex("""(?i)\b(multi[\s._-]*audio|\bmulti\b)\b""") to "Multi",
        Regex("""(?i)\b(hindi|hin)\b""") to "Hindi",
        Regex("""(?i)\b(english|eng)\b""") to "English",
        Regex("""(?i)\b(tamil|tam)\b""") to "Tamil",
        Regex("""(?i)\b(telugu|tel)\b""") to "Telugu",
        Regex("""(?i)\b(malayalam|mal)\b""") to "Malayalam",
        Regex("""(?i)\b(kannada|kan)\b""") to "Kannada",
        Regex("""(?i)\b(bengali|bangla|ben)\b""") to "Bengali",
        Regex("""(?i)\b(japanese|jpn|\bjap\b)\b""") to "Japanese",
        Regex("""(?i)\b(korean|kor)\b""") to "Korean",
        Regex("""(?i)\b(spanish|esp|spa)\b""") to "Spanish",
        Regex("""(?i)\b(french|fra|fre)\b""") to "French",
        Regex("""(?i)\b(german|ger|deu)\b""") to "German",
        Regex("""(?i)\b(italian|ita)\b""") to "Italian",
        Regex("""(?i)\b(russian|rus)\b""") to "Russian",
        Regex("""(?i)\b(arabic|ara)\b""") to "Arabic",
        Regex("""(?i)\b(chinese|mandarin|chi|zho)\b""") to "Chinese",
        Regex("""(?i)\b(sub|subbed)\b""") to "SUB",
        Regex("""(?i)\b(dub|dubbed)\b""") to "DUB"
    )

    fun extractYear(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return YEAR_RE.find(text)?.groupValues?.get(1).orEmpty()
    }

    fun parseBadges(text: String, explicitResolution: Int = 0, explicitLanguage: String? = null): ParsedBadges {
        val res = when {
            explicitResolution > 0 -> explicitResolution
            RES_4K.containsMatchIn(text) -> 2160
            RES_1080.containsMatchIn(text) -> 1080
            RES_720.containsMatchIn(text) -> 720
            RES_480.containsMatchIn(text) -> 480
            RES_360.containsMatchIn(text) -> 360
            else -> 0
        }
        val codec = when {
            CODEC_AV1.containsMatchIn(text) -> "AV1"
            CODEC_HEVC.containsMatchIn(text) -> "HEVC"
            CODEC_AVC.containsMatchIn(text) -> "H.264"
            else -> null
        }
        val source = SRC_PATTERNS.firstOrNull { (re, _) -> re.containsMatchIn(text) }?.second
        val hdr = when {
            HDR_DV.containsMatchIn(text) -> "DV"
            HDR_10P.containsMatchIn(text) -> "HDR10+"
            HDR_10.containsMatchIn(text) -> "HDR"
            else -> null
        }
        val imax = IMAX_RE.containsMatchIn(text)
        val langs = LinkedHashSet<String>()
        if (!explicitLanguage.isNullOrBlank()) {
            explicitLanguage.split(',', '/', '|', '+').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                langs.add(it)
            }
        }
        for ((re, label) in LANG_PATTERNS) {
            if (re.containsMatchIn(text)) langs.add(label)
        }
        val langStr = langs.take(3).joinToString(" / ").ifBlank { null }
        return ParsedBadges(res, codec, source, hdr, imax, langStr)
    }

    fun upgradePosterUrl(url: String?): String? {
        val trimmed = url?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("http://")) {
            trimmed.replaceFirst("http://", "https://")
        } else {
            trimmed
        }
    }

    fun formatSubtitleLabel(name: String): String {
        val clean = name.trim()
        return clean.ifEmpty { "Subtitle" }
    }

    fun parseSizeBytes(text: String): Long {
        val m = Regex("""(?i)(\d+(?:\.\d+)?)\s*(gb|gib|mb|mib)""").find(text) ?: return 0L
        val num = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = m.groupValues[2].lowercase(Locale.US)
        return when {
            unit.startsWith("g") -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
            unit.startsWith("m") -> (num * 1024.0 * 1024.0).toLong()
            else -> 0L
        }
    }
}
