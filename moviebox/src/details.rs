//! Core details fetching, stream aggregation, mirror/torrent/subtitle resolution,
//! and direct media download orchestration for the native Android bridge.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::AtomicBool;

use crate::download::{DownloadOutcome, DownloadProgress};
use crate::providers::ReleaseProvider;
use crate::providers::addons::aggregator::{aggregate_streams_progressive, clean_addon_subject_id};
use crate::providers::models::{
    MediaDetails, PlaybackSource, ProviderError, ProviderKind, Release, ResolutionIntent,
    SubtitleOption,
};
use crate::service::MovieBoxService;

/// Fetches media details with fresh-cache lookup, write-through caching, and
/// stale-cache fallback on network errors.
pub async fn fetch_details(
    service: &MovieBoxService,
    provider: ProviderKind,
    subject_id: &str,
    force_refresh: bool,
) -> Result<MediaDetails, String> {
    if !force_refresh {
        let id = subject_id.to_string();
        if let Ok(Some(cached)) = tokio::task::spawn_blocking(move || {
            crate::cache::get_provider_details_cache_typed(provider, &id)
        })
        .await
        {
            return Ok(cached);
        }
    }

    match service.details_typed(provider, subject_id).await {
        Ok(details) => {
            let id = subject_id.to_string();
            let cached = details.clone();
            tokio::task::spawn_blocking(move || {
                crate::cache::set_provider_details_cache_typed(provider, &id, &cached);
            });
            Ok(details)
        }
        Err(error) => {
            let id = subject_id.to_string();
            let stale = tokio::task::spawn_blocking(move || {
                crate::cache::get_provider_details_cache_stale(provider, &id)
            })
            .await
            .ok()
            .flatten();
            if let Some(cached) = stale {
                Ok(cached)
            } else {
                Err(error.user_message(provider))
            }
        }
    }
}

/// Fetches playable streams and external subtitles for a title/episode across all providers.
pub async fn fetch_streams(
    service: &MovieBoxService,
    details: &MediaDetails,
    subject_id: &str,
    season: usize,
    episode: usize,
    mut on_partial: impl FnMut(Vec<Release>),
) -> Result<(Vec<Release>, Vec<SubtitleOption>), String> {
    let provider = details.id.provider;
    let is_series = details.is_series();

    let streams = match provider {
        ProviderKind::MovieBox => service
            .client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| e.user_message(provider))?,
        ProviderKind::FourKHdHub => {
            let fourk = service
                .fourk_client
                .as_ref()
                .ok_or_else(|| "4KHDHub client unavailable".to_string())?;
            fourk
                .episode_streams(subject_id, season, episode)
                .await
                .map_err(|e| e.user_message(provider))?
        }
        ProviderKind::Dramachi => service
            .dramachi_client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| ProviderError::from(e).user_message(provider))?,
        ProviderKind::MxPlayer => service
            .mx_client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| e.user_message(provider))?,
        ProviderKind::AniFam => service
            .anifam_client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| e.user_message(provider))?,
        ProviderKind::BdixCircleFtp => service
            .circleftp_client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| e.user_message(provider))?,
        ProviderKind::BdixDhakaFlix => service
            .dhakaflix_client
            .episode_streams(subject_id, season, episode)
            .await
            .map_err(|e| e.user_message(provider))?,
        ProviderKind::Addons => {
            let addons = tokio::task::spawn_blocking(crate::config::load_addons)
                .await
                .unwrap_or_default();
            if !addons.iter().any(|a| a.enabled && a.provides_stream) {
                return Err(
                    "No stream addons are enabled. Install one in Menu > Addons & Sources."
                        .to_string(),
                );
            }
            let agg = aggregate_streams_progressive(
                &service.addon_client,
                &addons,
                subject_id,
                season,
                episode,
                is_series,
                |partial, _remaining, _statuses| {
                    if !partial.is_empty() {
                        on_partial(partial);
                    }
                },
            )
            .await;
            if agg.releases.is_empty() {
                if agg.statuses.is_empty() {
                    let clean_id = clean_addon_subject_id(subject_id);
                    let kind = if is_series { "series" } else { "movie" };
                    return Err(format!(
                        "No enabled stream addon supports ID '{clean_id}' ({kind})."
                    ));
                }
                let mut reasons: Vec<String> = agg
                    .failed
                    .iter()
                    .map(|(name, reason)| format!("{name} ({reason})"))
                    .collect();
                reasons.extend(
                    agg.blocked
                        .iter()
                        .map(|name| format!("{name} (no playable streams)")),
                );
                return Err(if reasons.is_empty() {
                    "No addon returned streams for this title.".to_string()
                } else {
                    format!("No streams from: {}", reasons.join(", "))
                });
            }
            agg.releases
        }
    };

    let mut subtitles = Vec::new();
    if provider == ProviderKind::MovieBox {
        if let Some(res_id) = streams
            .iter()
            .find_map(|r| r.resource_id.as_deref())
            .filter(|s| !s.is_empty())
        {
            let siblings = details.sibling_ids();
            if let Ok(caps) = service
                .get_ext_captions(subject_id, res_id, &siblings, season, episode)
                .await
            {
                subtitles = caps;
            }
        }
    }

    Ok((streams, subtitles))
}

/// Resolves a `Release` into a playable or downloadable `PlaybackSource`
/// (including 4KHDHub mirrors, addon torrent gateways, and optional subtitle download).
pub async fn resolve_release(
    service: &MovieBoxService,
    release: &Release,
    intent: ResolutionIntent,
    subtitles: &[SubtitleOption],
    selected_subtitle_index: Option<usize>,
) -> Result<PlaybackSource, String> {
    let mut source = if release.provider == ProviderKind::FourKHdHub {
        let needs_resolve = release.mirrors.iter().any(|m| !m.direct_file);
        if needs_resolve {
            let fourk = service
                .fourk_client
                .as_ref()
                .ok_or_else(|| "4KHDHub resolver unavailable".to_string())?;
            fourk
                .resolve_release(release, intent)
                .await
                .map_err(|e| format!("Failed to resolve stream mirror: {e}"))?
        } else {
            direct_playback_source(release)?
        }
    } else {
        direct_playback_source(release)?
    };

    if release.provider == ProviderKind::Addons
        && crate::providers::addons::torrent::is_gateway_stream_url(&source.url)
    {
        crate::torrent_engine::begin_session();
        let prepared = tokio::time::timeout(
            std::time::Duration::from_secs(100),
            crate::providers::addons::torrent::prepare_playback_url(
                &source.url,
                release.season,
                release.episode,
            ),
        )
        .await
        .map_err(|_| "Torrent stream preparation timed out.".to_string())?
        .map_err(|e| format!("Torrent error: {e}"))?;
        source.url = prepared;
    }

    if source.subtitle.is_none() {
        if let Some(idx) = source
            .headers
            .iter()
            .position(|(k, _)| k.eq_ignore_ascii_case("X-Subtitle-Url"))
        {
            let (_, sub_url) = source.headers.remove(idx);
            if !sub_url.trim().is_empty() {
                source.subtitle = Some(sub_url);
            }
        }
    }

    if intent == ResolutionIntent::Playback && source.subtitle.is_none() && !subtitles.is_empty() {
        let chosen = match selected_subtitle_index {
            Some(idx) => subtitles.get(idx),
            None => subtitles
                .iter()
                .find(|s| {
                    let lower = s.name.to_ascii_lowercase();
                    lower.contains("english") || lower == "en" || lower.starts_with("en ")
                })
                .or_else(|| subtitles.first()),
        };

        if let Some(sub) = chosen {
            if let Ok(path) = service
                .download_subtitle_file(&sub.url, &source.headers, None)
                .await
            {
                source.subtitle = Some(path.to_string_lossy().into_owned());
            } else if !sub.url.is_empty() {
                source.subtitle = Some(sub.url.clone());
            }
        }
    }

    Ok(source)
}

fn direct_playback_source(release: &Release) -> Result<PlaybackSource, String> {
    let mirror = release
        .mirrors
        .first()
        .ok_or_else(|| "Selected stream has no playable URL.".to_string())?;
    if mirror.resolver_url.trim().is_empty() {
        return Err("Selected stream URL is empty.".to_string());
    }
    Ok(PlaybackSource {
        provider: release.provider,
        url: mirror.resolver_url.clone(),
        headers: mirror.headers.clone(),
        subtitle: None,
        source_label: release.source_label().to_string(),
        max_height: Some(release.resolution_u64()).filter(|&h| h > 0),
    })
}

/// The user's chosen folder, or an error. Never falls back to another drive silently.
fn require_download_dir(dir: &Path) -> Result<PathBuf, String> {
    let probe = dir.join(format!(".mb_probe_{}", std::process::id()));
    if std::fs::create_dir_all(dir).is_ok() && std::fs::write(&probe, b"ok").is_ok() {
        let _ = std::fs::remove_file(&probe);
        return Ok(crate::service::ensure_moviebox_subdir(dir));
    }
    Err("Download folder is disconnected or unwritable. Reconnect the drive or pick another folder.".to_string())
}

/// Saves a subtitle beside the video. Failure does not fail the download.
async fn save_subtitle(
    service: &MovieBoxService,
    url: &str,
    name: Option<&str>,
    headers: &[(String, String)],
    video: &Path,
) {
    let Ok(cached) = service.download_subtitle_file(url, headers, None).await else {
        log::warn!("subtitle download failed");
        return;
    };
    let ext = crate::service::subtitle_extension_from_url(url);
    let suffix = match name.and_then(crate::providers::moviebox::title::language_to_code) {
        Some(code) => format!("{code}.{ext}"),
        None => ext.to_string(),
    };
    if tokio::fs::copy(cached, video.with_extension(suffix))
        .await
        .is_err()
    {
        log::warn!("subtitle save failed");
    }
}

/// Downloads a resolved media stream to `custom_dir` (or the default download folder)
/// with progress reporting and cancellation support.
#[allow(clippy::too_many_arguments)]
pub async fn download_media<F>(
    service: &MovieBoxService,
    details: &MediaDetails,
    release: &Release,
    season: usize,
    episode: usize,
    custom_dir: Option<&Path>,
    subtitles: &[SubtitleOption],
    subtitle_index: i32,
    cancel: Arc<AtomicBool>,
    mut on_progress: F,
) -> Result<PathBuf, String>
where
    F: FnMut(DownloadProgress),
{
    let source = resolve_release(service, release, ResolutionIntent::Download, &[], None).await?;
    let lower_url = source.url.to_ascii_lowercase();
    let is_hls = lower_url
        .split(['?', '#'])
        .next()
        .is_some_and(|p| p.ends_with(".m3u8"));
    if is_hls || crate::player::is_dash_url(&source.url) {
        return Err(
            "Segmented (DASH/HLS) streams cannot be downloaded directly.".to_string(),
        );
    }

    let base_dir = match custom_dir {
        Some(dir) => require_download_dir(dir)?,
        None => crate::service::resolve_download_dir_checked(None)?,
    };
    let safe_title = crate::download::safe_file_stem(&details.title);
    let (target_dir, file_stem) = crate::download::resolve_media_target(
        &base_dir,
        &safe_title,
        details.is_series(),
        season,
        episode,
    );

    let mut tags = Vec::new();
    if let Some(lang) = release.language.as_deref().map(str::trim) {
        if !lang.is_empty() {
            tags.push(lang.to_string());
        }
    }
    let height = release.resolution_u64();
    if height > 0 {
        tags.push(format!("{height}p"));
    }
    let file_stem = if tags.is_empty() {
        file_stem.to_string()
    } else {
        let suffix = crate::download::safe_file_stem(&tags.join(" "));
        format!("{file_stem} - {suffix}")
    };
    tokio::fs::create_dir_all(&target_dir)
        .await
        .map_err(|e| format!("Cannot create download directory: {e}"))?;

    let ext = guess_extension(&source.url, &release.filename);
    let destination = target_dir.join(format!("{file_stem}.{ext}"));

    // No whole-request timeout here: a large file takes far longer than an API call.
    let headers = source.headers.clone();
    let user_agent = service.client.user_agent().to_string();
    let dl_client = crate::net::build_http_client(move || {
        let mut map = reqwest::header::HeaderMap::new();
        for (k, v) in &headers {
            if let (Ok(name), Ok(val)) = (
                reqwest::header::HeaderName::from_bytes(k.as_bytes()),
                reqwest::header::HeaderValue::from_str(v),
            ) {
                map.insert(name, val);
            }
        }
        if !map.contains_key(reqwest::header::USER_AGENT)
            && let Ok(val) = reqwest::header::HeaderValue::from_str(&user_agent)
        {
            map.insert(reqwest::header::USER_AGENT, val);
        }
        crate::net::http_client_builder_base()
            .no_gzip()
            .no_brotli()
            .default_headers(map)
    });

    let outcome = crate::download::download(
        &dl_client,
        &source.url,
        &destination,
        cancel,
        |progress| on_progress(progress),
    )
    .await
    .map_err(|e| e.user_message())?;

    match outcome {
        DownloadOutcome::Completed { .. } => {
            // -1 picks English or the first track; -2 means no subtitles.
            if subtitle_index != -2 {
                let chosen = match usize::try_from(subtitle_index) {
                    Ok(index) => subtitles.get(index),
                    Err(_) => subtitles
                        .iter()
                        .find(|s| {
                            let lower = s.name.to_ascii_lowercase();
                            lower.contains("english") || lower == "en" || lower.starts_with("en ")
                        })
                        .or_else(|| subtitles.first()),
                };
                if let Some(url) = source.subtitle.as_deref() {
                    save_subtitle(service, url, None, &source.headers, &destination).await;
                } else if let Some(sub) = chosen {
                    save_subtitle(
                        service,
                        &sub.url,
                        Some(&sub.name),
                        &source.headers,
                        &destination,
                    )
                    .await;
                }
            }
            Ok(destination)
        }
        DownloadOutcome::Paused { .. } => Err("Download cancelled.".to_string()),
    }
}

fn guess_extension(url: &str, filename: &str) -> &'static str {
    let combined = format!("{filename} {url}").to_ascii_lowercase();
    if combined.contains(".mkv") {
        "mkv"
    } else if combined.contains(".webm") {
        "webm"
    } else if combined.contains(".avi") {
        "avi"
    } else {
        "mp4"
    }
}
