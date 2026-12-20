use crate::providers::models::{ProviderKind, Release, SourceMirror};
use crate::providers::moviebox::adapt;
use crate::providers::moviebox::client::MovieBoxClient;
use crate::providers::moviebox::enc_id;
use serde_json::Value;
use std::time::Duration;

const WEBSITE_PLAY_PATH: &str = "wefeed-h5api-bff/subject/play";
const WEBSITE_LOOKUP_TIMEOUT: Duration = Duration::from_secs(10);

/// Extracts `detailUrl` from a `subject-api/get` response payload (if present).
pub fn extract_detail_url(details_payload: &Value) -> Option<String> {
    let root = details_payload.get("data").unwrap_or(details_payload);
    root.get("detailUrl")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| s.starts_with("http://") || s.starts_with("https://"))
        .map(ToString::to_string)
}

/// Fetches direct MP4 streams from the MovieBox H5 website playback endpoint
/// (`wefeed-h5api-bff/subject/play`) using `detailUrl` as the `Referer` header,
/// ported from `hx/source/WebsiteFiles.java` in morphe-patches 1.108.0-dev.7.
///
/// Returned releases carry `Referer: <detailUrl>` and `User-Agent` in `mirror.headers`
/// so external players, the local proxy, and the downloader can stream/save them cleanly.
pub async fn fetch_episode_releases(
    client: &MovieBoxClient,
    subject_id: &str,
    season: usize,
    episode: usize,
    detail_url_hint: Option<&str>,
) -> Vec<(Release, Option<u64>)> {
    let detail_url = if let Some(url) = detail_url_hint.filter(|u| !u.is_empty()) {
        client.cache_website_detail_url(subject_id, url.to_string());
        url.to_string()
    } else if let Some(cached) = client.cached_website_detail_url(subject_id) {
        if cached.is_empty() {
            return Vec::new();
        }
        cached
    } else {
        return Vec::new();
    };

    let cache_key = format!("{subject_id}:{season}:{episode}");
    let streams = if let Some(cached) = client.cached_website_streams(&cache_key) {
        cached
    } else {
        match fetch_website_streams(client, &detail_url, subject_id, season, episode).await {
            Some(list) => {
                client.cache_website_streams(&cache_key, list.clone());
                list
            }
            None => return Vec::new(),
        }
    };

    streams_to_releases(&streams, &detail_url, client.user_agent(), season, episode)
}

async fn fetch_website_streams(
    client: &MovieBoxClient,
    detail_url: &str,
    subject_id: &str,
    season: usize,
    episode: usize,
) -> Option<Vec<Value>> {
    let parsed = url::Url::parse(detail_url).ok()?;
    let host = parsed.host_str()?;
    let authority = match parsed.port() {
        Some(port) => format!("{host}:{port}"),
        None => host.to_string(),
    };
    let play_url = format!(
        "{}://{authority}/{WEBSITE_PLAY_PATH}?subjectId={}&se={season}&ep={episode}",
        parsed.scheme(),
        enc_id(subject_id)
    );

    let resp = match client
        .http_client()
        .get(&play_url)
        .timeout(WEBSITE_LOOKUP_TIMEOUT)
        .header(reqwest::header::ACCEPT, "application/json")
        .header(reqwest::header::REFERER, detail_url)
        .header(reqwest::header::USER_AGENT, client.user_agent())
        .send()
        .await
    {
        Ok(r) if r.status().is_success() => r,
        Ok(r) => {
            log::warn!(
                "moviebox website play {subject_id} s{season}e{episode}: HTTP {}",
                r.status().as_u16()
            );
            return None;
        }
        Err(error) => {
            log::warn!("moviebox website play {subject_id} s{season}e{episode} failed: {error}");
            return None;
        }
    };

    let body = resp.json::<Value>().await.ok()?;
    let streams = body
        .get("data")
        .unwrap_or(&body)
        .get("streams")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();

    log::info!(
        "moviebox website files {subject_id} s{season}e{episode}: {} streams on {host}",
        streams.len()
    );
    Some(streams)
}

fn streams_to_releases(
    streams: &[Value],
    detail_url: &str,
    user_agent: &str,
    season: usize,
    episode: usize,
) -> Vec<(Release, Option<u64>)> {
    let mut out = Vec::new();
    for stream in streams {
        let url = stream
            .get("url")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if url.is_empty() || adapt::is_deprecation_notice_url(url) {
            continue;
        }
        let height = json_u64(stream, "resolutions")
            .or_else(|| json_u64(stream, "resolution"))
            .unwrap_or(0);
        if height == 0 {
            continue;
        }
        let quality = format!("{height}p");
        let size_bytes = json_u64(stream, "size").filter(|&s| s > 0);
        let duration = json_u64(stream, "duration").filter(|&d| d > 0);
        let codec = stream
            .get("codecName")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string);
        let id = stream
            .get("id")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string);
        let filename = match codec.as_deref() {
            Some(c) => format!("MovieBox Web {quality} ({c})"),
            None => format!("MovieBox Web {quality}"),
        };

        let release = Release {
            provider: ProviderKind::MovieBox,
            filename,
            quality: Some(quality),
            codec,
            language: None,
            size_bytes,
            season: (season > 0).then_some(season),
            episode: (episode > 0).then_some(episode),
            mirrors: vec![SourceMirror {
                label: "MovieBox Web".to_string(),
                resolver_url: url.to_string(),
                headers: vec![
                    ("Referer".to_string(), detail_url.to_string()),
                    ("User-Agent".to_string(), user_agent.to_string()),
                ],
                direct_file: true,
            }],
            resource_id: id,
        };
        out.push((release, duration));
    }
    out
}

fn json_u64(value: &Value, key: &str) -> Option<u64> {
    value.get(key).and_then(|v| {
        v.as_u64()
            .or_else(|| v.as_i64().and_then(|n| u64::try_from(n).ok()))
            .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn converts_website_streams_with_referer_header() {
        let streams = vec![
            json!({
                "id": "abc123",
                "url": "https://cdn.example.com/movie-1080p.mp4",
                "resolutions": "1080",
                "size": "1500000000",
                "duration": 7200,
                "codecName": "H.264"
            }),
            json!({
                "id": "bad",
                "url": "https://cdn.aoneroom.com/other/notice.mp4",
                "resolutions": "720",
                "size": "1000"
            }),
        ];
        let releases = streams_to_releases(
            &streams,
            "https://moviebox.ng/movies/sample",
            "TestUA/1.0",
            0,
            0,
        );
        assert_eq!(releases.len(), 1);
        let (rel, dur) = &releases[0];
        assert_eq!(rel.quality.as_deref(), Some("1080p"));
        assert_eq!(rel.size_bytes, Some(1500000000));
        assert_eq!(*dur, Some(7200));
        assert!(rel.mirrors[0].direct_file);
        assert!(rel.mirrors[0]
            .headers
            .iter()
            .any(|(k, v)| k == "Referer" && v == "https://moviebox.ng/movies/sample"));
    }
}
