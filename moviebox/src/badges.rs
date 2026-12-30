//! Stream metadata badge extraction (resolution, HDR, audio, codec, source, language).

use crate::providers::models::Release;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MediaTags {
    pub hdr: Option<&'static str>,
    pub audio: Option<&'static str>,
    pub codec: Option<&'static str>,
    pub source: Option<&'static str>,
}

pub fn extract_media_tags(title: &str, codec_name: &str) -> MediaTags {
    let lower_title = title.to_ascii_lowercase();
    let lower_codec = codec_name.to_ascii_lowercase();

    let hdr = if lower_title.contains("hdr10+") || lower_title.contains("hdr10plus") {
        Some("HDR10+")
    } else if lower_title.contains("dovi")
        || lower_title.contains("dolby vision")
        || lower_title.contains("dolbyvision")
        || lower_title.contains(".dv.")
        || lower_title.contains(" dv ")
        || lower_title.contains("-dv")
    {
        Some("DV")
    } else if lower_title.contains("hdr") {
        Some("HDR")
    } else {
        None
    };

    let audio = if lower_title.contains("atmos") {
        Some("ATMOS")
    } else if lower_title.contains("7.1") {
        Some("7.1")
    } else if lower_title.contains("5.1")
        || lower_title.contains("ddp5.1")
        || lower_title.contains("dd5.1")
        || lower_title.contains("ac3")
    {
        Some("5.1")
    } else {
        None
    };

    let codec = if lower_codec.contains("hevc")
        || lower_codec.contains("x265")
        || lower_codec.contains("h265")
        || lower_title.contains("hevc")
        || lower_title.contains("x265")
        || lower_title.contains("h.265")
        || lower_title.contains("h265")
    {
        Some("HEVC")
    } else if lower_codec.contains("av1") || lower_title.contains("av1") {
        Some("AV1")
    } else if lower_codec.contains("h264")
        || lower_codec.contains("x264")
        || lower_codec.contains("avc")
        || lower_title.contains("x264")
        || lower_title.contains("h.264")
        || lower_title.contains("h264")
        || lower_title.contains("avc")
    {
        Some("H.264")
    } else {
        None
    };

    let base_source: Option<&'static str> = if lower_title.contains("remux") {
        Some("REMUX")
    } else if lower_title.contains("bluray")
        || lower_title.contains("blu-ray")
        || lower_title.contains("bdrip")
        || lower_title.contains("brrip")
    {
        Some("BluRay")
    } else if lower_title.contains("web-dl")
        || lower_title.contains("web_dl")
        || lower_title.contains("webdl")
        || lower_title.contains("web dl")
        || lower_title.contains(".web.")
        || lower_title.contains(" web ")
    {
        Some("WEB-DL")
    } else if lower_title.contains("webrip") || lower_title.contains("web-rip") {
        Some("WEBRip")
    } else if lower_title.contains("hdrip") {
        Some("HDRip")
    } else if lower_title.contains("hdtv") {
        Some("HDTV")
    } else if lower_title.contains("dvdrip") {
        Some("DVDRip")
    } else if lower_title.contains("hdcam")
        || lower_title.contains("camrip")
        || lower_title.contains(".cam.")
        || lower_title.contains("telesync")
        || lower_title.contains("hdts")
    {
        Some("CAM")
    } else {
        None
    };
    let source: Option<&'static str> = if lower_title.contains("imax") {
        match base_source {
            Some("WEB-DL") => Some("WEB-DL IMAX"),
            Some("WEBRip") => Some("WEBRip IMAX"),
            Some("BluRay") => Some("BluRay IMAX"),
            Some("REMUX") => Some("REMUX IMAX"),
            _ => Some("IMAX"),
        }
    } else {
        base_source
    };

    MediaTags {
        hdr,
        audio,
        codec,
        source,
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct NuvioBadgeSet {
    pub cached: bool,
    pub resolution: i64,
    pub hdr: Option<&'static str>,
    pub audio: Option<&'static str>,
    pub channels: Option<&'static str>,
    pub codec: Option<&'static str>,
    pub bit_depth: Option<&'static str>,
    pub source: Option<&'static str>,
    pub warning: Option<&'static str>,
    pub size: Option<String>,
    pub language: Option<String>,
}

pub fn extract_nuvio_badges(release: &Release) -> NuvioBadgeSet {
    let source_label = release.source_label();
    let codec_hint = release.codec.as_deref().unwrap_or("");
    let combined = format!("{} {} {}", release.filename, source_label, codec_hint);
    let lower = combined.to_ascii_lowercase();

    let cached = combined.contains('⚡')
        || lower.contains("cached")
        || lower.contains("instant")
        || lower.contains("[rd+]")
        || lower.contains("[tb+]")
        || lower.contains("[ad+]")
        || lower.contains("[pm+]")
        || lower.contains("[ed+]")
        || lower.contains("rd+")
        || lower.contains("tb+")
        || lower.contains("ad+")
        || lower.contains("pm+");

    let base_tags = extract_media_tags(&combined, codec_hint);

    let hdr = if lower.contains("dolby vision")
        || lower.contains("dolbyvision")
        || lower.contains("dovi")
        || lower.contains("dv+hdr")
        || lower.contains("hdr+dv")
        || lower.contains(".dv.")
        || lower.contains(" dv ")
        || lower.contains("-dv")
        || lower.contains("|dv")
    {
        if lower.contains("hdr10+") || lower.contains("hdr10plus") {
            Some("DV·HDR10+")
        } else if lower.contains("hdr") {
            Some("DV·HDR")
        } else {
            Some("DV")
        }
    } else if lower.contains("hdr10+") || lower.contains("hdr10plus") {
        Some("HDR10+")
    } else if lower.contains("hdr10") {
        Some("HDR10")
    } else if lower.contains("hlg") {
        Some("HLG")
    } else {
        base_tags.hdr
    };

    let audio = if lower.contains("atmos") {
        Some("ATMOS")
    } else if lower_title_has(&lower, &["truehd", "true-hd"]) {
        Some("TrueHD")
    } else if lower_title_has(&lower, &["dts-hd", "dtshd", "dts:x", "dtsx"]) {
        Some("DTS-HD")
    } else if lower.contains("dts") {
        Some("DTS")
    } else if lower_title_has(&lower, &["ddp", "dd+", "eac3", "e-ac-3"]) {
        Some("DD+")
    } else if lower_title_has(&lower, &["ac3", "dd5.1"]) {
        Some("DD")
    } else if lower.contains("aac") {
        Some("AAC")
    } else {
        None
    };

    let channels = if lower.contains("7.1") {
        Some("7.1")
    } else if lower_title_has(&lower, &["5.1", "ddp5.1", "dd5.1"]) {
        Some("5.1")
    } else if lower.contains("2.0") {
        Some("2.0")
    } else {
        None
    };

    let bit_depth = if lower_title_has(&lower, &["12bit", "12-bit"]) {
        Some("12bit")
    } else if lower_title_has(&lower, &["10bit", "10-bit"]) {
        Some("10bit")
    } else {
        None
    };

    let warning = if lower_title_has(&lower, &["hdcam", "camrip", ".cam."]) {
        Some("CAM")
    } else if lower_title_has(&lower, &["telesync", "hdts", ".ts."]) {
        Some("TS")
    } else {
        None
    };

    let source = if warning.is_some() {
        None
    } else {
        base_tags.source
    };

    let size = release
        .size_bytes
        .filter(|&b| b > 0)
        .map(|b| crate::text::format_file_size(b as f64));

    let language = release
        .language
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| crate::providers::fourkhdhub::parser::detect_language(&release.filename));

    NuvioBadgeSet {
        cached,
        resolution: release.resolution_i64(),
        hdr,
        audio,
        channels,
        codec: base_tags.codec,
        bit_depth,
        source,
        warning,
        size,
        language,
    }
}

fn lower_title_has(lower: &str, needles: &[&str]) -> bool {
    needles.iter().any(|needle| lower.contains(needle))
}
