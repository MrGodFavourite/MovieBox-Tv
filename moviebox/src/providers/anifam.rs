//! AniFam anime provider. Endpoints and fields follow the AniFam app API models.
use serde_json::{Value, json};

use super::models::{
    CatalogItem, Episode, MediaDetails, MediaType, ProviderError, ProviderKind, ProviderMediaId,
    Release, Season, SourceMirror,
};
use super::{Provider, ProviderCapabilities, ReleaseProvider};

const SITE: &str = "https://anifam.net";
/// Home rows in the order they appear in the catalogue.
const HOME_ROWS: [&str; 8] = [
    "spotlight",
    "trending",
    "latest",
    "new_releases",
    "top_airing",
    "most_popular",
    "completed",
    "top_movies",
];
/// Pseudo header read by the TV app to hand a subtitle file to the player.
const SUBTITLE_HEADER: &str = "X-Subtitle-Url";

#[derive(Clone, Default)]
pub struct AniFamClient;

fn fail(e: impl std::fmt::Display) -> ProviderError {
    ProviderError::Unavailable(format!("AniFam: {e}"))
}

async fn call(
    path: &str,
    query: &[(&str, &str)],
    body: Option<Value>,
) -> Result<Value, ProviderError> {
    let mut url = reqwest::Url::parse(&format!("{SITE}/api/v1/app/{path}")).map_err(fail)?;
    if !query.is_empty() {
        url.query_pairs_mut().extend_pairs(query);
    }
    let client = crate::net::shared_http_client();
    let request = match body {
        Some(body) => client
            .post(url)
            .header("Content-Type", "application/json")
            .body(body.to_string()),
        None => client.get(url),
    };
    let text = request
        .header("Accept", "application/json")
        .header("User-Agent", "okhttp/4.12.0")
        .header("x-app-version", "20")
        .header("x-app-platform", "android")
        .send()
        .await
        .and_then(|r| r.error_for_status())
        .map_err(fail)?
        .text()
        .await
        .map_err(fail)?;
    serde_json::from_str(&text).map_err(fail)
}

fn text(v: &Value, key: &str) -> Option<String> {
    v[key].as_str().filter(|s| !s.is_empty()).map(str::to_string)
}

fn absolute(path: String) -> String {
    if path.starts_with("http") {
        path
    } else {
        format!("{SITE}/{}", path.trim_start_matches('/'))
    }
}

fn title_of(v: &Value) -> Option<String> {
    ["title", "name", "title_romaji", "title_jp"]
        .iter()
        .find_map(|k| text(v, k))
}

fn is_movie(v: &Value) -> bool {
    v["type"].as_str().is_some_and(|t| t.eq_ignore_ascii_case("movie"))
}

/// Adds anime entries to the list, skipping ids that are already there.
fn collect(list: &Value, out: &mut Vec<CatalogItem>) {
    for item in list.as_array().into_iter().flatten() {
        let (Some(id), Some(title)) = (item["id"].as_u64(), title_of(item)) else {
            continue;
        };
        let value = id.to_string();
        if out.iter().any(|o| o.id.value == value) {
            continue;
        }
        out.push(CatalogItem {
            id: ProviderMediaId { provider: ProviderKind::AniFam, value },
            title,
            media_type: if is_movie(item) { MediaType::Movie } else { MediaType::Series },
            year: None,
            poster_url: text(item, "poster").map(absolute),
            season_count: None,
        });
    }
}

/// (episode number, episode id), sorted. Half episodes (12.5) that would collide are skipped.
async fn episodes(anime_id: &str) -> Result<Vec<(usize, u64, Option<String>)>, ProviderError> {
    let data = call(&format!("anime/{anime_id}/episodes"), &[], None).await?;
    let mut list: Vec<(f64, u64, Option<String>)> = data["data"]
        .as_array()
        .into_iter()
        .flatten()
        .enumerate()
        .filter_map(|(i, e)| {
            let number = e["number"].as_f64().unwrap_or((i + 1) as f64);
            Some((number, e["id"].as_u64()?, text(e, "title")))
        })
        .collect();
    list.sort_by(|a, b| a.0.total_cmp(&b.0));
    let mut out: Vec<(usize, u64, Option<String>)> = list
        .into_iter()
        .map(|(number, id, title)| ((number as usize).max(1), id, title))
        .collect();
    out.dedup_by_key(|e| e.0);
    Ok(out)
}

/// Turns one play source into a release, asking the resolve endpoint if it has no URL yet.
async fn release(episode_id: u64, track: &str, source: &Value) -> Option<Release> {
    let mut source = source.clone();
    if text(&source, "url").is_none() {
        let server_id = source["server_id"].as_u64()?;
        source = call(
            &format!("episodes/{episode_id}/resolve"),
            &[],
            Some(json!({ "server_id": server_id, "track": track })),
        )
        .await
        .ok()?;
    }
    // Embedded web players cannot be opened by a video player.
    let kind = text(&source, "kind").unwrap_or_default().to_ascii_lowercase();
    if kind.contains("embed") || kind.contains("iframe") {
        return None;
    }
    let url = absolute(text(&source, "url")?);
    let mut headers: Vec<(String, String)> = source["media_headers"]
        .as_object()
        .into_iter()
        .flatten()
        .filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_string())))
        .collect();
    if headers.is_empty() {
        headers.push(("Referer".into(), format!("{SITE}/")));
    }
    let subtitles = source["subtitles"].as_array();
    let subtitle = subtitles.and_then(|list| {
        list.iter()
            .find(|s| s["default"].as_bool() == Some(true))
            .or_else(|| {
                list.iter().find(|s| {
                    ["lang", "label"].iter().any(|k| {
                        s[*k].as_str().is_some_and(|v| v.to_ascii_lowercase().starts_with("en"))
                    })
                })
            })
            .and_then(|s| text(s, "url"))
    });
    if let Some(subtitle) = subtitle {
        headers.push((SUBTITLE_HEADER.into(), absolute(subtitle)));
    }
    let height = source["qualities"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|q| q["height"].as_u64())
        .max();
    let server = text(&source, "server").unwrap_or_else(|| "Server".into());
    let track_label = track.to_ascii_uppercase();
    Some(Release {
        provider: ProviderKind::AniFam,
        filename: format!("AniFam {server} {track_label}"),
        quality: Some(height.map_or_else(|| "Auto".into(), |h| format!("{h}p"))),
        codec: None,
        language: Some(track_label.clone()),
        size_bytes: None,
        season: None,
        episode: None,
        mirrors: vec![SourceMirror {
            label: format!("{server} {track_label}"),
            resolver_url: url,
            headers,
            direct_file: true,
        }],
        resource_id: None,
    })
}

impl AniFamClient {
    /// Page 1 is the app's home rows; later pages continue through the full library.
    pub async fn homepage(&self, page: usize) -> Result<Vec<CatalogItem>, ProviderError> {
        let mut out = Vec::new();
        if page <= 1 {
            let data = call("home", &[], None).await?;
            for row in HOME_ROWS {
                collect(&data[row], &mut out);
            }
        } else {
            let page = (page - 1).to_string();
            let data = call("browse", &[("page", &page)], None).await?;
            collect(&data["data"], &mut out);
        }
        Ok(out)
    }
}

impl Provider for AniFamClient {
    fn id(&self) -> ProviderKind {
        ProviderKind::AniFam
    }

    fn capabilities(&self) -> ProviderCapabilities {
        ProviderCapabilities {
            supports_homepage: true,
            supports_subtitles: false,
            ..Default::default()
        }
    }

    async fn search(&self, query: &str, page: usize) -> Result<Vec<CatalogItem>, ProviderError> {
        if query.trim().is_empty() {
            return Ok(Vec::new());
        }
        let page = page.max(1).to_string();
        let data = call("search", &[("q", query.trim()), ("page", &page)], None).await?;
        let mut out = Vec::new();
        collect(&data["data"], &mut out);
        Ok(out)
    }

    async fn details(&self, value: &str) -> Result<MediaDetails, ProviderError> {
        let item = call(&format!("anime/{value}"), &[], None).await?;
        let movie = is_movie(&item);
        let mut seasons = Vec::new();
        if !movie {
            let list = episodes(value).await?;
            seasons.push(Season {
                number: 1,
                episodes: list
                    .into_iter()
                    .map(|(number, _, title)| Episode {
                        season: 1,
                        number,
                        title,
                        overview: None,
                    })
                    .collect(),
            });
        }
        Ok(MediaDetails {
            id: ProviderMediaId { provider: ProviderKind::AniFam, value: value.to_string() },
            title: title_of(&item).unwrap_or_else(|| "AniFam".into()),
            media_type: if movie { MediaType::Movie } else { MediaType::Series },
            year: None,
            description: text(&item, "synopsis"),
            tagline: None,
            imdb_rating: item["score"].as_f64().filter(|s| *s > 0.0).map(|s| format!("{s:.1}")),
            director: None,
            stars: None,
            prints: None,
            audios: None,
            poster_url: text(&item, "poster").map(absolute),
            duration: text(&item, "duration"),
            genres: item["genres"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|g| text(g, "name"))
                .collect(),
            seasons,
            dubs: Vec::new(),
        })
    }
}

impl ReleaseProvider for AniFamClient {
    async fn episode_streams(
        &self,
        value: &str,
        season: usize,
        episode: usize,
    ) -> Result<Vec<Release>, ProviderError> {
        let list = episodes(value).await?;
        let Some(episode_id) = list.iter().find(|e| e.0 == episode.max(1)).map(|e| e.1) else {
            return Ok(Vec::new());
        };
        let path = format!("episodes/{episode_id}/play");
        let first = call(&path, &[], Some(json!({ "track": "sub" }))).await?;
        let has_dub = first["tracks"]
            .as_array()
            .is_some_and(|t| t.iter().any(|v| v.as_str() == Some("dub")));
        let mut plays = vec![("sub", first)];
        if has_dub && let Ok(dub) = call(&path, &[], Some(json!({ "track": "dub" }))).await {
            plays.push(("dub", dub));
        }
        let mut out = Vec::new();
        for (track, play) in &plays {
            // A few servers per track keeps the request count low.
            for source in play["sources"].as_array().into_iter().flatten().take(4) {
                if let Some(mut found) = release(episode_id, track, source).await {
                    found.season = (season > 0).then_some(season);
                    found.episode = (episode > 0).then_some(episode);
                    out.push(found);
                }
            }
        }
        Ok(out)
    }
}
