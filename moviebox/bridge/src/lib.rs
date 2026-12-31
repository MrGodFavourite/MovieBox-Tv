//! Full JNI bridge exposing MovieBox core directly to Android/Kotlin
//! without a terminal emulator or file-based IPC.

use std::panic::{self, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jstring};
use moviebox_tui::badges::extract_nuvio_badges;
use moviebox_tui::config::Config;
use moviebox_tui::favorites::{FavoriteItem, FavoritesManager};
use moviebox_tui::history::{HistoryManager, WatchHistoryItem};
use moviebox_tui::language::format_subtitle_label;
use moviebox_tui::models::{
    BrowsePreset, MediaDetails, ProviderKind, Release, SearchResult, SubjectIdentity,
    SubtitleOption,
};
use moviebox_tui::providers::addons::models::{InstalledAddon, curated_catalog_presets};
use moviebox_tui::providers::models::ResolutionIntent;
use moviebox_tui::search::SearchPage;
use moviebox_tui::service::MovieBoxService;
use serde::Serialize;
use serde_json::{Value, json};

struct CachedDetailsSession {
    provider: ProviderKind,
    subject_id: String,
    details: MediaDetails,
    season: usize,
    episode: usize,
    streams: Vec<Release>,
    subtitles: Vec<SubtitleOption>,
}

#[derive(Debug, Clone)]
enum DownloadStateKind {
    Running,
    Done(String),
    Error(String),
    Cancelled,
}

struct ActiveDownload {
    title: String,
    cancel: Arc<AtomicBool>,
    progress_bps: Arc<AtomicU64>,
    state: Arc<Mutex<DownloadStateKind>>,
}

struct BridgeRuntime {
    runtime: tokio::runtime::Runtime,
    service: MovieBoxService,
    active_proxy: Mutex<Option<tokio::task::JoinHandle<()>>>,
    last_details: Mutex<Option<CachedDetailsSession>>,
    active_download: Mutex<Option<ActiveDownload>>,
    /// Only the newest details request may replace `last_details`.
    details_seq: AtomicU64,
    /// Bumped by every play and stop, so a late resolve cannot touch a newer one.
    play_seq: AtomicU64,
    last_stop: AtomicU64,
}

static BRIDGE: OnceLock<Result<BridgeRuntime, String>> = OnceLock::new();

#[derive(Debug, Serialize)]
struct BridgeCard {
    id: String,
    provider: String,
    title: String,
    year: String,
    series: bool,
    image: Option<String>,
    progress: Option<f32>,
    rating: Option<String>,
    duration: Option<String>,
    genres: Option<String>,
    season: usize,
    episode: usize,
}

impl From<SearchResult> for BridgeCard {
    fn from(item: SearchResult) -> Self {
        Self {
            id: item.id,
            provider: item.provider.label().to_string(),
            title: item.title,
            year: item.release_year,
            series: item.stype == 2,
            image: item.cover_url,
            progress: None,
            rating: None,
            duration: None,
            genres: None,
            season: item.season,
            episode: item.episode,
        }
    }
}

#[derive(Debug, Serialize)]
struct BridgeSearchResponse {
    ok: bool,
    provider: String,
    query: String,
    page: usize,
    exhausted: bool,
    results: Vec<BridgeCard>,
}

impl From<SearchPage> for BridgeSearchResponse {
    fn from(page: SearchPage) -> Self {
        Self {
            ok: true,
            provider: page.provider.label().to_string(),
            query: page.query,
            page: page.page,
            exhausted: page.exhausted,
            results: page.results.into_iter().map(BridgeCard::from).collect(),
        }
    }
}

#[derive(Debug, Serialize)]
struct BridgeErrorResponse {
    ok: bool,
    error: String,
}

fn error_json(message: impl Into<String>) -> String {
    serde_json::to_string(&BridgeErrorResponse {
        ok: false,
        error: message.into(),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"Serialization error"}"#.to_string())
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn init_bridge_env(
    files_dir: &str,
    config_dir: &str,
    data_dir: &str,
    cache_dir: &str,
    download_dir: &str,
    proxy_cache_mb: &str,
) {
    // SAFETY: Called once inside OnceLock before the Tokio runtime spawns worker threads.
    unsafe {
        if !files_dir.is_empty() {
            std::env::set_var("HOME", files_dir);
            std::env::set_var("MOVIEBOX_FILES", files_dir);
        }
        if !config_dir.is_empty() {
            std::env::set_var("MOVIEBOX_CONFIG_DIR", config_dir);
        }
        if !data_dir.is_empty() {
            std::env::set_var("MOVIEBOX_DATA_DIR", data_dir);
        }
        if !cache_dir.is_empty() {
            std::env::set_var("MOVIEBOX_CACHE_DIR", cache_dir);
        }
        if !download_dir.is_empty() {
            std::env::set_var("MOVIEBOX_DOWNLOAD_DIR", download_dir);
        }
        if !proxy_cache_mb.is_empty() {
            std::env::set_var("MOVIEBOX_PROXY_MAX_CACHE_MB", proxy_cache_mb);
        }
    }
}

fn get_or_init_bridge(
    files_dir: Option<&str>,
    config_dir: Option<&str>,
    data_dir: Option<&str>,
    cache_dir: Option<&str>,
    download_dir: Option<&str>,
    proxy_cache_mb: Option<&str>,
) -> Result<&'static BridgeRuntime, String> {
    let result = BRIDGE.get_or_init(|| {
        init_bridge_env(
            files_dir.unwrap_or(""),
            config_dir.unwrap_or(""),
            data_dir.unwrap_or(""),
            cache_dir.unwrap_or(""),
            download_dir.unwrap_or(""),
            proxy_cache_mb.unwrap_or(""),
        );
        moviebox_tui::logging::init();
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|e| format!("Failed to create Tokio runtime: {e}"))?;

        let service = MovieBoxService::new();
        let cfg = moviebox_tui::config::load();
        service.set_moviebox_extended_compat(cfg.moviebox_extended_compat);

        runtime.spawn(async {
            moviebox_tui::cache::clean_old_cache_background();
            let _ = tokio::task::spawn_blocking(moviebox_tui::download::sweep_stale_partials).await;
        });

        Ok(BridgeRuntime {
            runtime,
            service,
            active_proxy: Mutex::new(None),
            last_details: Mutex::new(None),
            active_download: Mutex::new(None),
            details_seq: AtomicU64::new(0),
            play_seq: AtomicU64::new(0),
            last_stop: AtomicU64::new(0),
        })
    });
    result.as_ref().map_err(Clone::clone)
}

/// The initialized bridge. Only `nativeInit` may create it, because only it has the app folders.
fn bridge() -> Result<&'static BridgeRuntime, String> {
    match BRIDGE.get() {
        Some(result) => result.as_ref().map_err(Clone::clone),
        None => Err("MovieBox is still starting.".to_string()),
    }
}

fn read_jstring(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, String> {
    if value.is_null() {
        return Ok(String::new());
    }
    env.get_string(value)
        .map(|s| s.to_string_lossy().into_owned())
        .map_err(|e| format!("JNI string decode failed: {e}"))
}

fn into_jstring(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    env.new_string(value)
        .map(JString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

fn enabled_providers_from_config(cfg: &Config) -> Vec<ProviderKind> {
    let mut out = Vec::new();
    for p in ProviderKind::ENABLED {
        let on = match p {
            ProviderKind::MovieBox => cfg.moviebox_enabled,
            ProviderKind::FourKHdHub => cfg.fourkhdhub_enabled,
            ProviderKind::Dramachi => cfg.dramachi_enabled,
            ProviderKind::MxPlayer => cfg.mxplayer_enabled,
            ProviderKind::AniFam => cfg.anifam_enabled,
            ProviderKind::BdixCircleFtp => cfg.bdix_circleftp_enabled,
            ProviderKind::BdixDhakaFlix => cfg.bdix_dhakaflix_enabled,
            ProviderKind::Addons => cfg.addons_enabled,
        };
        if on {
            out.push(p);
        }
    }
    let addons = moviebox_tui::config::load_addons();
    if cfg.addons_enabled || addons.iter().any(|a| a.enabled) {
        out.push(ProviderKind::Addons);
    }
    if out.is_empty() {
        out.push(ProviderKind::MovieBox);
    }
    out
}

fn providers_json() -> String {
    let cfg = moviebox_tui::config::load();
    let labels: Vec<&'static str> = enabled_providers_from_config(&cfg)
        .into_iter()
        .map(ProviderKind::label)
        .collect();
    serde_json::to_string(&labels).unwrap_or_else(|_| r#"["MovieBox"]"#.to_string())
}

fn history_card(item: &WatchHistoryItem) -> BridgeCard {
    let provider = ProviderKind::parse(&item.provider).unwrap_or(ProviderKind::MovieBox);
    BridgeCard {
        id: item.subject_id.clone(),
        provider: provider.label().to_string(),
        title: item.title.clone(),
        year: item.release_year.clone(),
        series: item.stype == 2,
        image: item.cover_url.clone(),
        progress: item.progress_percentage(),
        rating: None,
        duration: None,
        genres: None,
        season: item.season,
        episode: item.episode.max(1),
    }
}

fn history_cards() -> Vec<BridgeCard> {
    let history = HistoryManager::new();
    history.recent.iter().rev().take(30).map(history_card).collect()
}

fn is_finished(item: &WatchHistoryItem) -> bool {
    item.completed
        || item.duration_seconds.is_some_and(|d| {
            d > 0 && item.progress_seconds >= (d as f64 * 0.90) as u64
        })
}

fn next_episode(details: &MediaDetails, season: usize, episode: usize) -> Option<(usize, usize)> {
    details
        .seasons
        .iter()
        .flat_map(|s| s.episodes.iter().map(move |e| (s.number, e.number)))
        .filter(|&pair| pair > (season, episode))
        .min()
}

/// Continue Watching: finished movies drop out, finished episodes move on to the next one.
fn continue_card(item: &WatchHistoryItem) -> Option<BridgeCard> {
    let mut card = history_card(item);
    if !is_finished(item) {
        return Some(card);
    }
    if item.stype != 2 {
        return None;
    }
    card.progress = None;
    let provider = ProviderKind::parse(&item.provider).unwrap_or(ProviderKind::MovieBox);
    // Without cached details the card keeps its episode; opening it advances.
    if let Some(details) =
        moviebox_tui::cache::get_provider_details_cache_stale(provider, &item.subject_id)
    {
        let (season, episode) = next_episode(&details, item.season, item.episode)?;
        card.season = season;
        card.episode = episode;
    }
    Some(card)
}

fn continue_cards() -> Vec<BridgeCard> {
    let history = HistoryManager::new();
    let mut items: Vec<&WatchHistoryItem> = history.recent.iter().collect();
    items.sort_by_key(|item| std::cmp::Reverse(item.timestamp));
    items.into_iter().filter_map(continue_card).take(30).collect()
}

fn favorite_cards() -> Vec<BridgeCard> {
    let favorites = FavoritesManager::new();
    favorites
        .items
        .iter()
        .rev()
        .map(|item| {
            let provider = ProviderKind::parse(&item.provider).unwrap_or(ProviderKind::MovieBox);
            BridgeCard {
                id: item.subject_id.clone(),
                provider: provider.label().to_string(),
                title: item.title.clone(),
                year: item.release_year.clone(),
                series: item.stype == 2,
                image: item.cover_url.clone(),
                progress: None,
                rating: None,
                duration: None,
                genres: None,
                season: 0,
                episode: if item.stype == 2 { 1 } else { 0 },
            }
        })
        .collect()
}

fn execute_home_json(provider: &str, tab_id: &str, page: usize) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    let page_num = page.max(1);
    let tab = if tab_id.trim().is_empty() { "2" } else { tab_id.trim() };

    let cw = continue_cards();
    let favs = favorite_cards();
    let cfg = moviebox_tui::config::load();
    let providers: Vec<&'static str> = enabled_providers_from_config(&cfg)
        .into_iter()
        .map(ProviderKind::label)
        .collect();

    if provider_kind == ProviderKind::Addons {
        let addons = moviebox_tui::config::load_addons();
        let catalogs = curated_catalog_presets(&addons);
        let cat_idx = tab
            .strip_prefix("addon:")
            .and_then(|s| s.parse::<usize>().ok())
            .unwrap_or(0);
        let target = catalogs.get(cat_idx).or_else(|| catalogs.first()).cloned();
        if let Some(cat) = target {
            match bridge.runtime.block_on(bridge.service.fetch_addon_catalog(
                &cat.manifest_url,
                &cat.r#type,
                &cat.catalog_id,
            )) {
                Ok(items) => {
                    let results: Vec<BridgeCard> =
                        moviebox_tui::search::dedup_search_items(&mut [], items, provider_kind)
                            .into_iter()
                            .map(BridgeCard::from)
                            .collect();
                    return json!({
                        "ok": true,
                        "provider": provider_kind.label(),
                        "providers": providers,
                        "title": cat.label,
                        "continueWatching": cw,
                        "favorites": favs,
                        "results": results,
                        "error": Value::Null,
                    })
                    .to_string();
                }
                Err(err) => {
                    return json!({
                        "ok": true,
                        "provider": provider_kind.label(),
                        "providers": providers,
                        "title": "Addons",
                        "continueWatching": cw,
                        "favorites": favs,
                        "results": [],
                        "error": err,
                    })
                    .to_string();
                }
            }
        }
        return json!({
            "ok": true,
            "provider": provider_kind.label(),
            "providers": providers,
            "title": "Addons",
            "continueWatching": cw,
            "favorites": favs,
            "results": [],
            "error": "No enabled addon catalog. Press Menu -> Addons & Sources.",
        })
        .to_string();
    }

    let browse_preset = tab
        .strip_prefix("preset:")
        .and_then(|s| s.parse::<usize>().ok())
        .and_then(|idx| BrowsePreset::ALL.get(idx).copied());
    let effective_tab = if browse_preset.is_some() || tab.starts_with("addon:") {
        "2"
    } else {
        tab
    };

    match bridge
        .runtime
        .block_on(bridge.service.homepage(provider_kind, effective_tab, page_num))
    {
        Ok((items, metrics)) => {
            let mut deduped = moviebox_tui::search::dedup_search_items(&mut [], items, provider_kind);
            if let Some(preset) = browse_preset {
                let metric = preset.metric();
                deduped.sort_by(|a, b| {
                    let av = metrics
                        .get(&a.id)
                        .and_then(|m| m.value(metric))
                        .unwrap_or(f64::NEG_INFINITY);
                    let bv = metrics
                        .get(&b.id)
                        .and_then(|m| m.value(metric))
                        .unwrap_or(f64::NEG_INFINITY);
                    bv.total_cmp(&av)
                });
            }
            let results: Vec<BridgeCard> = deduped
                .into_iter()
                .map(|r| {
                    let rating = metrics
                        .get(&r.id)
                        .and_then(|m| m.rating)
                        .filter(|v| *v > 0.0)
                        .map(|v| format!("{v:.1}"));
                    let image = r.cover_url.as_deref().map(|u| {
                        moviebox_tui::service::upgrade_poster_url(u).into_owned()
                    });
                    BridgeCard {
                        id: r.id,
                        provider: r.provider.label().to_string(),
                        title: r.title,
                        year: r.release_year,
                        series: r.stype == 2,
                        image,
                        progress: None,
                        rating,
                        duration: None,
                        genres: None,
                        season: r.season,
                        episode: r.episode,
                    }
                })
                .collect();
            let title = if let Some(preset) = browse_preset {
                preset.label().to_string()
            } else {
                match provider_kind {
                    ProviderKind::MovieBox => "Trending Now".to_string(),
                    ProviderKind::FourKHdHub => "Latest on 4KHDHub".to_string(),
                    ProviderKind::Dramachi => "Browse Dramachi".to_string(),
                    ProviderKind::MxPlayer => "MX Player".to_string(),
                    ProviderKind::AniFam => "AniFam".to_string(),
                    other => other.label().to_string(),
                }
            };
            json!({
                "ok": true,
                "provider": provider_kind.label(),
                "providers": providers,
                "title": title,
                "continueWatching": cw,
                "favorites": favs,
                "results": results,
                "error": Value::Null,
            })
            .to_string()
        }
        Err(err) => json!({
            "ok": true,
            "provider": provider_kind.label(),
            "providers": providers,
            "title": provider_kind.label(),
            "continueWatching": cw,
            "favorites": favs,
            "results": [],
            "error": err,
        })
        .to_string(),
    }
}

fn execute_search_json(provider: &str, query: &str, page: usize, force_refresh: bool) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let trimmed = query.trim();
    if trimmed.eq_ignore_ascii_case("/favorites") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/favorites",
            "page": 1,
            "exhausted": true,
            "results": favorite_cards(),
        })
        .to_string();
    }
    if trimmed.eq_ignore_ascii_case("/history") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/history",
            "page": 1,
            "exhausted": true,
            "results": history_cards(),
        })
        .to_string();
    }

    if trimmed.eq_ignore_ascii_case("/continue") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/continue",
            "page": 1,
            "exhausted": true,
            "results": continue_cards(),
        })
        .to_string();
    }

    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    match bridge.runtime.block_on(moviebox_tui::search::search(
        &bridge.service,
        provider_kind,
        trimmed,
        page,
        force_refresh,
    )) {
        Ok(search_page) => {
            let response = BridgeSearchResponse::from(search_page);
            serde_json::to_string(&response).unwrap_or_else(|e| error_json(e.to_string()))
        }
        Err(err) => error_json(err),
    }
}

fn serialize_details_session(session: &CachedDetailsSession, stream_error: Option<String>) -> String {
    let d = &session.details;
    let favorites = FavoritesManager::new();
    let stype = if d.is_series() { 2 } else { 1 };
    let year = d.year.as_deref().unwrap_or("");
    let prov_key = session.provider.cache_key();
    let ident = SubjectIdentity {
        provider: prov_key,
        subject_id: &session.subject_id,
        title: &d.title,
        stype,
        release_year: year,
    };
    let is_fav = favorites.is_favorite(&ident);

    let seasons: Vec<usize> = d.seasons.iter().map(|s| s.number).collect();
    let season_index = seasons
        .iter()
        .position(|&n| n == session.season)
        .unwrap_or(0);
    let episodes: Vec<usize> = d
        .seasons
        .get(season_index)
        .map(|s| s.episodes.iter().map(|e| e.number).collect())
        .unwrap_or_default();
    let episode_index = episodes
        .iter()
        .position(|&n| n == session.episode)
        .unwrap_or(0);

    let languages: Vec<&str> = d.dubs.iter().map(|x| x.label.as_str()).collect();
    let language_index = d
        .dubs
        .iter()
        .position(|x| x.subject_id == session.subject_id)
        .unwrap_or(0);

    let streams: Vec<Value> = session
        .streams
        .iter()
        .enumerate()
        .map(|(idx, r)| {
            let badges = extract_nuvio_badges(r);
            let server = r.source_label();
            let addon = moviebox_tui::providers::addons::extract_addon_name_from_label(server);
            let addon = if addon.is_empty() { server } else { addon };
            json!({
                "index": idx,
                "resolution": badges.resolution,
                "codec": badges.codec,
                "source": badges.source,
                "hdr": badges.hdr,
                "imax": moviebox_tui::providers::moviebox::title::has_imax_tag(&r.filename)
                    || moviebox_tui::providers::moviebox::title::has_imax_tag(server),
                "language": badges.language,
                "size": r.size_bytes.unwrap_or(0),
                "server": server,
                "addon": addon,
                "https": r.direct_url().is_some_and(|u| u.starts_with("https://")),
            })
        })
        .collect();

    let subtitles: Vec<String> = session
        .subtitles
        .iter()
        .map(|s| format_subtitle_label(&s.name))
        .collect();

    let image = d
        .poster_url
        .as_deref()
        .map(|u| moviebox_tui::service::upgrade_poster_url(u).into_owned());

    json!({
        "ok": true,
        "id": session.subject_id,
        "provider": session.provider.label(),
        "title": d.title,
        "year": d.year,
        "duration": d.duration,
        "rating": d.imdb_rating,
        "genres": d.genres,
        "description": d.description,
        "image": image,
        "series": d.is_series(),
        "favorite": is_fav,
        "seasons": seasons,
        "seasonIndex": season_index,
        "episodes": episodes,
        "episodeIndex": episode_index,
        "languages": languages,
        "languageIndex": language_index,
        "streams": streams,
        "streamIndex": 0,
        "subtitles": subtitles,
        "fetching": false,
        "error": stream_error,
    })
    .to_string()
}

/// Loads another audio version of a title, keeping the metadata the dub page lacks.
fn load_variant(
    bridge: &BridgeRuntime,
    provider: ProviderKind,
    base: &MediaDetails,
    subject_id: &str,
    force_refresh: bool,
) -> Result<MediaDetails, String> {
    let mut details = bridge.runtime.block_on(moviebox_tui::details::fetch_details(
        &bridge.service,
        provider,
        subject_id,
        force_refresh,
    ))?;
    if details.dubs.is_empty() {
        details.dubs = base.dubs.clone();
    }
    if details.seasons.is_empty() {
        details.seasons = base.seasons.clone();
    }
    details.title = base.title.clone();
    details.description = base.description.clone().or(details.description);
    details.poster_url = base.poster_url.clone().or(details.poster_url);
    Ok(details)
}

/// The audio version to open: one already watched or favorited, else original, else English.
fn preferred_subject(
    history: &HistoryManager,
    provider: ProviderKind,
    details: &MediaDetails,
    subject_id: &str,
) -> String {
    let same_provider =
        |p: &str| ProviderKind::parse(p).unwrap_or(ProviderKind::MovieBox) == provider;
    let watched = |id: &str| {
        history
            .recent
            .iter()
            .any(|i| i.subject_id == id && same_provider(&i.provider))
    };
    if watched(subject_id) {
        return subject_id.to_string();
    }
    let siblings = details.sibling_ids();
    if let Some(item) = history
        .recent
        .iter()
        .filter(|i| siblings.contains(&i.subject_id) && same_provider(&i.provider))
        .max_by_key(|i| i.timestamp)
    {
        return item.subject_id.clone();
    }
    if FavoritesManager::new()
        .items
        .iter()
        .any(|i| i.subject_id == subject_id && same_provider(&i.provider))
    {
        return subject_id.to_string();
    }
    // Whole words only, so "Bengali" does not count as "eng".
    let find = |wanted: [&str; 2]| {
        details.dubs.iter().find(|dub| {
            format!("{} {}", dub.language, dub.label)
                .to_ascii_lowercase()
                .split(|c: char| !c.is_ascii_alphanumeric())
                .any(|word| wanted.contains(&word))
        })
    };
    find(["original", "orig"])
        .or_else(|| find(["english", "eng"]))
        .map(|dub| dub.subject_id.clone())
        .filter(|id| !id.is_empty())
        .unwrap_or_else(|| subject_id.to_string())
}

/// Picks the episode to show. A season of 0 means "resume from history".
fn resume_point(
    history: &HistoryManager,
    provider: ProviderKind,
    subject_id: &str,
    details: &MediaDetails,
    season: usize,
    episode: usize,
) -> (usize, usize) {
    let mut probe = WatchHistoryItem::from_details(provider.cache_key(), details, 0, 0);
    probe.subject_id = subject_id.to_string();
    let Some(item) = history
        .recent
        .iter()
        .find(|i| HistoryManager::is_same_show(i, &probe))
    else {
        return (season, episode);
    };
    let requested_last = season == item.season && episode == item.episode;
    if item.season == 0 || !(season == 0 || requested_last) {
        return (season, episode);
    }
    if is_finished(item)
        && let Some(next) = next_episode(details, item.season, item.episode)
    {
        return next;
    }
    (item.season, item.episode.max(1))
}

/// Fetches streams and saves the session, unless a newer request has started since `ticket`.
fn load_session(
    bridge: &BridgeRuntime,
    ticket: u64,
    provider: ProviderKind,
    subject_id: String,
    details: MediaDetails,
    season: usize,
    episode: usize,
) -> String {
    let (streams, subtitles, stream_err) = match bridge.runtime.block_on(
        moviebox_tui::details::fetch_streams(
            &bridge.service,
            &details,
            &subject_id,
            season,
            episode,
        ),
    ) {
        Ok((s, subs)) => (s, subs, None),
        Err(err) => (Vec::new(), Vec::new(), Some(err)),
    };

    let session = CachedDetailsSession {
        provider,
        subject_id,
        details,
        season,
        episode,
        streams,
        subtitles,
    };
    let out = serialize_details_session(&session, stream_err);
    if let Ok(mut guard) = bridge.last_details.lock()
        && bridge.details_seq.load(Ordering::SeqCst) == ticket
    {
        *guard = Some(session);
    }
    out
}

fn execute_details_json(
    provider: &str,
    subject_id: &str,
    season: usize,
    episode: usize,
    force_refresh: bool,
) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let ticket = bridge.details_seq.fetch_add(1, Ordering::SeqCst) + 1;
    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    let mut details = match bridge.runtime.block_on(moviebox_tui::details::fetch_details(
        &bridge.service,
        provider_kind,
        subject_id,
        force_refresh,
    )) {
        Ok(d) => d,
        Err(err) => return error_json(err),
    };

    let history = HistoryManager::new();
    let mut target_id = subject_id.to_string();
    let preferred = preferred_subject(&history, details.id.provider, &details, subject_id);
    if preferred != target_id
        && let Ok(variant) = load_variant(
            bridge,
            details.id.provider,
            &details,
            &preferred,
            force_refresh,
        )
    {
        details = variant;
        target_id = preferred;
    }

    let (eff_season, eff_episode) = if details.is_series() {
        // A card for another audio version has no usable episode of its own.
        let (season, episode) = if target_id == subject_id {
            (season, episode)
        } else {
            (0, 0)
        };
        let (season, episode) = resume_point(
            &history,
            details.id.provider,
            &target_id,
            &details,
            season,
            episode,
        );
        let s = if season > 0 {
            season
        } else {
            details.seasons.first().map(|x| x.number).unwrap_or(1)
        };
        let first = details
            .seasons
            .iter()
            .find(|x| x.number == s)
            .and_then(|x| x.episodes.first().map(|ep| ep.number))
            .unwrap_or(1);
        // Search results carry episode 1 with no season, which is not a real choice.
        let e = if season > 0 && episode > 0 { episode } else { first };
        (s, e)
    } else {
        (0, 0)
    };

    let provider = details.id.provider;
    load_session(bridge, ticket, provider, target_id, details, eff_season, eff_episode)
}

fn execute_switch_episode_json(season: usize, episode: usize) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let ticket = bridge.details_seq.fetch_add(1, Ordering::SeqCst) + 1;
    let (provider, subject_id, details) = {
        let guard = match bridge.last_details.lock() {
            Ok(g) => g,
            Err(_) => return error_json("Details lock poisoned"),
        };
        let Some(sess) = guard.as_ref() else {
            return error_json("No active title loaded.");
        };
        (sess.provider, sess.subject_id.clone(), sess.details.clone())
    };

    let eff_episode = if episode > 0 {
        episode
    } else {
        details
            .seasons
            .iter()
            .find(|s| s.number == season)
            .and_then(|s| s.episodes.first().map(|e| e.number))
            .unwrap_or(1)
    };

    load_session(bridge, ticket, provider, subject_id, details, season, eff_episode)
}

fn execute_switch_language_json(language_index: usize) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let ticket = bridge.details_seq.fetch_add(1, Ordering::SeqCst) + 1;
    let (provider, base, target_id, season, episode) = {
        let guard = match bridge.last_details.lock() {
            Ok(g) => g,
            Err(_) => return error_json("Details lock poisoned"),
        };
        let Some(sess) = guard.as_ref() else {
            return error_json("No active title loaded.");
        };
        let Some(dub) = sess.details.dubs.get(language_index) else {
            return error_json("Invalid language selection.");
        };
        (
            sess.provider,
            sess.details.clone(),
            dub.subject_id.clone(),
            sess.season,
            sess.episode,
        )
    };
    match load_variant(bridge, provider, &base, &target_id, false) {
        Ok(details) => {
            load_session(bridge, ticket, provider, target_id, details, season, episode)
        }
        Err(err) => error_json(err),
    }
}

/// A resolve that was cancelled or replaced: clean up only if nothing newer is playing.
fn abandoned_playback(bridge: &BridgeRuntime) -> String {
    if bridge.last_stop.load(Ordering::SeqCst) == bridge.play_seq.load(Ordering::SeqCst) {
        stop_active_torrent_if_idle(bridge);
    }
    error_json("Playback was cancelled.")
}

fn execute_resolve_playback_json(stream_index: usize, subtitle_index: i32) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let ticket = bridge.play_seq.fetch_add(1, Ordering::SeqCst) + 1;

    let (provider, subject_id, details, season, episode, release, subtitles) = {
        let guard = match bridge.last_details.lock() {
            Ok(g) => g,
            Err(_) => return error_json("Details lock poisoned"),
        };
        let Some(sess) = guard.as_ref() else {
            return error_json("No active title loaded.");
        };
        let Some(rel) = sess.streams.get(stream_index).cloned() else {
            return error_json("Selected stream is no longer available.");
        };
        (
            sess.provider,
            sess.subject_id.clone(),
            sess.details.clone(),
            sess.season,
            sess.episode,
            rel,
            sess.subtitles.clone(),
        )
    };

    let sub_opt = if subtitle_index >= 0 {
        Some(subtitle_index as usize)
    } else {
        None
    };

    let remote_sub_url = if !subtitles.is_empty() {
        let chosen = match sub_opt {
            Some(idx) => subtitles.get(idx),
            None => subtitles
                .iter()
                .find(|s| {
                    let lower = s.name.to_ascii_lowercase();
                    lower.contains("english") || lower == "en" || lower.starts_with("en ")
                })
                .or_else(|| subtitles.first()),
        };
        chosen
            .map(|s| s.url.clone())
            .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
    } else {
        None
    };

    let source = match bridge.runtime.block_on(moviebox_tui::details::resolve_release(
        &bridge.service,
        &release,
        ResolutionIntent::Playback,
        &subtitles,
        sub_opt,
    )) {
        Ok(s) => s,
        Err(err) => {
            if bridge.play_seq.load(Ordering::SeqCst) != ticket {
                return abandoned_playback(bridge);
            }
            stop_active_torrent_if_idle(bridge);
            return error_json(err);
        }
    };
    if bridge.play_seq.load(Ordering::SeqCst) != ticket {
        return abandoned_playback(bridge);
    }

    let needs_proxy = !source.headers.is_empty()
        || moviebox_tui::player::is_dash_url(&source.url);

    let proxy_sub = source
        .subtitle
        .as_ref()
        .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
        .cloned()
        .or(remote_sub_url);
    let (final_url, final_headers) = if needs_proxy {
        match bridge.runtime.block_on(moviebox_tui::proxy::start_in_process_proxy(
            source.url.clone(),
            source.headers.clone(),
            proxy_sub,
            source.max_height,
        )) {
            Ok((proxied_url, handle)) => {
                if let Ok(mut guard) = bridge.active_proxy.lock() {
                    if bridge.play_seq.load(Ordering::SeqCst) != ticket {
                        handle.abort();
                        drop(guard);
                        return abandoned_playback(bridge);
                    }
                    if let Some(prev) = guard.replace(handle) {
                        prev.abort();
                    }
                }
                (proxied_url, Vec::new())
            }
            Err(_) => (source.url.clone(), source.headers.clone()),
        }
    } else {
        if let Ok(mut guard) = bridge.active_proxy.lock()
            && let Some(prev) = guard.take()
        {
            prev.abort();
        }
        (source.url.clone(), source.headers.clone())
    };

    // Record playback start in watch history.
    let mut history = HistoryManager::new();
    let mut item = WatchHistoryItem::from_details(provider.cache_key(), &details, season, episode);
    item.subject_id = subject_id.clone();
    item.stream_filename = Some(release.filename.clone());
    history.record_start(&item, 0);

    let header_pairs: Vec<[String; 2]> = final_headers
        .into_iter()
        .map(|(k, v)| [k, v])
        .collect();

    json!({
        "ok": true,
        "url": final_url,
        "headers": header_pairs,
        "subtitleUrl": source.subtitle,
        "provider": provider.label(),
        "subjectId": subject_id,
        "title": details.title,
        "year": details.year.as_deref().unwrap_or(""),
        "series": details.is_series(),
        "season": season,
        "episode": episode,
        "coverUrl": details.poster_url,
    })
    .to_string()
}

#[allow(clippy::too_many_arguments)]
fn execute_record_progress(
    provider: &str,
    subject_id: &str,
    title: &str,
    year: &str,
    series: bool,
    season: usize,
    episode: usize,
    cover_url: &str,
    progress_secs: u64,
    duration_secs: u64,
    completed: bool,
) -> bool {
    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    let mut history = HistoryManager::new();
    let item = WatchHistoryItem {
        provider: provider_kind.cache_key().to_string(),
        subject_id: subject_id.to_string(),
        title: title.to_string(),
        cover_url: (!cover_url.trim().is_empty()).then(|| cover_url.to_string()),
        stype: if series { 2 } else { 1 },
        release_year: year.to_string(),
        season,
        episode,
        timestamp: now_unix_secs(),
        duration_seconds: (duration_secs > 0).then_some(duration_secs),
        progress_seconds: progress_secs,
        completed,
        stream_filename: None,
    };
    history.update_progress(
        item,
        progress_secs,
        (duration_secs > 0).then_some(duration_secs),
        completed,
    );
    true
}

fn execute_toggle_favorite(
    provider: &str,
    subject_id: &str,
    title: &str,
    year: &str,
    series: bool,
    cover_url: &str,
) -> bool {
    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    let mut favs = FavoritesManager::new();
    let item = FavoriteItem {
        provider: provider_kind.cache_key().to_string(),
        subject_id: subject_id.to_string(),
        title: title.to_string(),
        cover_url: (!cover_url.trim().is_empty()).then(|| cover_url.to_string()),
        stype: if series { 2 } else { 1 },
        release_year: year.to_string(),
        added_at: now_unix_secs(),
    };
    favs.toggle(item)
}

fn execute_start_download_json(
    stream_index: usize,
    subtitle_index: i32,
    custom_dir: &str,
) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };

    let (details, season, episode, release, subtitles) = {
        let guard = match bridge.last_details.lock() {
            Ok(g) => g,
            Err(_) => return error_json("Details lock poisoned"),
        };
        let Some(sess) = guard.as_ref() else {
            return error_json("No active title loaded.");
        };
        let Some(rel) = sess.streams.get(stream_index).cloned() else {
            return error_json("Selected stream is no longer available.");
        };
        (
            sess.details.clone(),
            sess.season,
            sess.episode,
            rel,
            sess.subtitles.clone(),
        )
    };

    let cancel = Arc::new(AtomicBool::new(false));
    let progress_bps = Arc::new(AtomicU64::new(0));
    let state = Arc::new(Mutex::new(DownloadStateKind::Running));
    let title = details.title.clone();

    if let Ok(mut guard) = bridge.active_download.lock() {
        if let Some(prev) = guard.as_ref() {
            prev.cancel.store(true, Ordering::Relaxed);
        }
        *guard = Some(ActiveDownload {
            title: title.clone(),
            cancel: Arc::clone(&cancel),
            progress_bps: Arc::clone(&progress_bps),
            state: Arc::clone(&state),
        });
    }

    let custom_path = (!custom_dir.trim().is_empty()).then(|| PathBuf::from(custom_dir.trim()));
    let service = bridge.service.clone();
    bridge.runtime.spawn(async move {
        let pbps = Arc::clone(&progress_bps);
        let result = moviebox_tui::details::download_media(
            &service,
            &details,
            &release,
            season,
            episode,
            custom_path.as_deref(),
            &subtitles,
            subtitle_index,
            Arc::clone(&cancel),
            move |p| {
                let pct = match p.total {
                    Some(total) if total > 0 => {
                        ((p.downloaded as f64 / total as f64) * 10000.0)
                            .clamp(0.0, 10000.0) as u64
                    }
                    _ => 0,
                };
                pbps.store(pct, Ordering::Relaxed);
            },
        )
        .await;

        if let Ok(mut st) = state.lock() {
            *st = match result {
                Ok(path) => {
                    progress_bps.store(10000, Ordering::Relaxed);
                    DownloadStateKind::Done(path.to_string_lossy().into_owned())
                }
                Err(_) if cancel.load(Ordering::Relaxed) => DownloadStateKind::Cancelled,
                Err(err) => DownloadStateKind::Error(err),
            };
        }
    });

    json!({ "ok": true, "title": title }).to_string()
}

fn execute_download_status_json() -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(_) => return json!({ "active": false }).to_string(),
    };
    let guard = match bridge.active_download.lock() {
        Ok(g) => g,
        Err(_) => return json!({ "active": false }).to_string(),
    };
    let Some(dl) = guard.as_ref() else {
        return json!({ "active": false }).to_string();
    };
    let pct = dl.progress_bps.load(Ordering::Relaxed) as f64 / 100.0;
    let st = dl
        .state
        .lock()
        .map(|s| s.clone())
        .unwrap_or(DownloadStateKind::Running);
    match st {
        DownloadStateKind::Running => json!({
            "active": true,
            "status": "running",
            "title": dl.title,
            "progress": pct,
        })
        .to_string(),
        DownloadStateKind::Done(path) => json!({
            "active": false,
            "status": "done",
            "title": dl.title,
            "progress": 100.0,
            "path": path,
        })
        .to_string(),
        DownloadStateKind::Cancelled => json!({
            "active": false,
            "status": "cancelled",
            "title": dl.title,
            "progress": pct,
        })
        .to_string(),
        DownloadStateKind::Error(err) => json!({
            "active": false,
            "status": "error",
            "title": dl.title,
            "progress": pct,
            "error": err,
        })
        .to_string(),
    }
}

fn execute_cancel_download() -> bool {
    let Ok(bridge) = bridge() else {
        return false;
    };
    if let Ok(guard) = bridge.active_download.lock()
        && let Some(dl) = guard.as_ref()
    {
        dl.cancel.store(true, Ordering::Relaxed);
        return true;
    }
    false
}

fn execute_settings_get_json() -> String {
    let cfg = moviebox_tui::config::load();
    let addons = moviebox_tui::config::load_addons();
    let sources: Vec<Value> = ProviderKind::ENABLED
        .iter()
        .map(|p| {
            let enabled = match p {
                ProviderKind::MovieBox => cfg.moviebox_enabled,
                ProviderKind::FourKHdHub => cfg.fourkhdhub_enabled,
                ProviderKind::Dramachi => cfg.dramachi_enabled,
                ProviderKind::MxPlayer => cfg.mxplayer_enabled,
                ProviderKind::AniFam => cfg.anifam_enabled,
                ProviderKind::BdixCircleFtp => cfg.bdix_circleftp_enabled,
                ProviderKind::BdixDhakaFlix => cfg.bdix_dhakaflix_enabled,
                ProviderKind::Addons => cfg.addons_enabled,
            };
            json!({ "label": p.label(), "key": p.cache_key(), "enabled": enabled })
        })
        .collect();
    let addon_rows: Vec<Value> = addons
        .iter()
        .map(|a| {
            json!({
                "name": a.name,
                "url": a.manifest_url,
                "enabled": a.enabled,
            })
        })
        .collect();
    let browse_presets: Vec<&'static str> = BrowsePreset::ALL.iter().map(|p| p.label()).collect();
    let addon_catalogs: Vec<Value> = curated_catalog_presets(&addons)
        .into_iter()
        .map(|c| {
            json!({
                "label": c.label,
                "manifestUrl": c.manifest_url,
                "type": c.r#type,
                "catalogId": c.catalog_id,
            })
        })
        .collect();
    let download_dir = cfg
        .download_dir
        .clone()
        .unwrap_or_else(|| {
            moviebox_tui::service::resolve_download_dir(None)
                .to_string_lossy()
                .into_owned()
        });

    json!({
        "ok": true,
        "autoUpdate": cfg.auto_update,
        "movieboxExtendedCompat": cfg.moviebox_extended_compat,
        "theme": if cfg.active_theme.is_empty() { "OLED" } else { cfg.active_theme.as_str() },
        "downloadDir": download_dir,
        "sources": sources,
        "addons": addon_rows,
        "browsePresets": browse_presets,
        "addonCatalogs": addon_catalogs,
    })
    .to_string()
}

fn execute_settings_action_json(action: &str, value: &str) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let mut cfg = moviebox_tui::config::load();
    match action {
        "toggle_source" => {
            if let Some(p) = ProviderKind::parse(value) {
                match p {
                    ProviderKind::MovieBox => cfg.moviebox_enabled = !cfg.moviebox_enabled,
                    ProviderKind::FourKHdHub => cfg.fourkhdhub_enabled = !cfg.fourkhdhub_enabled,
                    ProviderKind::Dramachi => cfg.dramachi_enabled = !cfg.dramachi_enabled,
                    ProviderKind::MxPlayer => cfg.mxplayer_enabled = !cfg.mxplayer_enabled,
                    ProviderKind::AniFam => cfg.anifam_enabled = !cfg.anifam_enabled,
                    ProviderKind::BdixCircleFtp => {
                        cfg.bdix_circleftp_enabled = !cfg.bdix_circleftp_enabled
                    }
                    ProviderKind::BdixDhakaFlix => {
                        cfg.bdix_dhakaflix_enabled = !cfg.bdix_dhakaflix_enabled
                    }
                    ProviderKind::Addons => cfg.addons_enabled = !cfg.addons_enabled,
                }
                moviebox_tui::config::save(&cfg);
                json!({ "ok": true, "message": format!("Updated {}", p.label()) }).to_string()
            } else {
                error_json("Unknown provider.")
            }
        }
        "toggle_compat" => {
            cfg.moviebox_extended_compat = !cfg.moviebox_extended_compat;
            bridge
                .service
                .set_moviebox_extended_compat(cfg.moviebox_extended_compat);
            moviebox_tui::config::save(&cfg);
            let mode = if cfg.moviebox_extended_compat {
                "Extended"
            } else {
                "Classic"
            };
            json!({ "ok": true, "message": format!("MovieBox compatibility: {mode}") }).to_string()
        }
        "set_theme" => {
            cfg.active_theme = value.trim().to_string();
            moviebox_tui::config::save(&cfg);
            json!({ "ok": true, "message": format!("Theme set to {}", cfg.active_theme) }).to_string()
        }
        "set_download_dir" => {
            let trimmed = value.trim();
            cfg.download_dir = (!trimmed.is_empty()).then(|| trimmed.to_string());
            moviebox_tui::config::save(&cfg);
            json!({ "ok": true, "message": "Download folder updated." }).to_string()
        }
        "clear_cache" => match moviebox_tui::cache::clear_all_cache() {
            Ok(()) => json!({ "ok": true, "message": "Disk cache cleared." }).to_string(),
            Err(e) => error_json(e),
        },
        "clear_history" => {
            let mut history = HistoryManager::new();
            history.clear();
            json!({ "ok": true, "message": "Watch history cleared." }).to_string()
        }
        "toggle_addon" => {
            let mut addons = moviebox_tui::config::load_addons();
            if let Some(addon) = addons.iter_mut().find(|a| a.manifest_url == value) {
                addon.enabled = !addon.enabled;
                let msg = format!(
                    "{}: {}",
                    addon.name,
                    if addon.enabled { "Enabled" } else { "Disabled" }
                );
                moviebox_tui::config::save_addons(&addons);
                json!({ "ok": true, "message": msg }).to_string()
            } else {
                error_json("Addon not found.")
            }
        }
        "add_addon" => {
            let normalized =
                moviebox_tui::providers::addons::AddonClient::normalize_manifest_url(value);
            match bridge
                .runtime
                .block_on(bridge.service.addon_client.fetch_manifest(&normalized))
            {
                Ok(manifest) => {
                    let mut addons = moviebox_tui::config::load_addons();
                    let installed = InstalledAddon::from_manifest(normalized.clone(), &manifest);
                    let name = installed.name.clone();
                    addons.retain(|a| a.manifest_url != normalized);
                    addons.push(installed);
                    moviebox_tui::config::save_addons(&addons);
                    json!({ "ok": true, "message": format!("Installed addon: {name}") }).to_string()
                }
                Err(e) => error_json(format!("Addon install failed: {e}")),
            }
        }
        "remove_addon" => {
            let mut addons = moviebox_tui::config::load_addons();
            let before = addons.len();
            addons.retain(|a| a.manifest_url != value);
            if addons.len() < before {
                moviebox_tui::config::save_addons(&addons);
                json!({ "ok": true, "message": "Addon removed." }).to_string()
            } else {
                error_json("Addon not found.")
            }
        }
        "self_test" => {
            let report = bridge
                .runtime
                .block_on(bridge.service.client.run_self_test());
            let text = report.format_text();
            if let Some(data_dir) = moviebox_tui::config::data_dir() {
                let log_dir = data_dir.join("logs");
                let _ = std::fs::create_dir_all(&log_dir);
                let _ = std::fs::write(log_dir.join("moviebox_selftest.txt"), &text);
            }
            json!({
                "ok": true,
                "passed": report.all_passed(),
                "report": text,
            })
            .to_string()
        }
        _ => error_json(format!("Unknown settings action: {action}")),
    }
}

fn has_running_download(bridge: &BridgeRuntime) -> bool {
    let Ok(guard) = bridge.active_download.lock() else {
        return false;
    };
    let Some(dl) = guard.as_ref() else {
        return false;
    };
    dl.state
        .lock()
        .is_ok_and(|st| matches!(*st, DownloadStateKind::Running))
}

fn stop_active_torrent_if_idle(bridge: &BridgeRuntime) {
    moviebox_tui::torrent_engine::end_session();
    if !has_running_download(bridge) {
        let _guard = bridge.runtime.enter();
        moviebox_tui::torrent_engine::pause_all_background();
    }
}

fn execute_stop_playback() {
    let Some(Ok(bridge)) = BRIDGE.get() else {
        return;
    };
    let stopped = bridge.play_seq.fetch_add(1, Ordering::SeqCst) + 1;
    bridge.last_stop.store(stopped, Ordering::SeqCst);
    if let Ok(mut guard) = bridge.active_proxy.lock()
        && let Some(handle) = guard.take()
    {
        handle.abort();
    }
    stop_active_torrent_if_idle(bridge);
}

fn execute_shutdown() {
    let Some(Ok(bridge)) = BRIDGE.get() else {
        moviebox_tui::torrent_engine::end_session();
        moviebox_tui::torrent_engine::cleanup();
        return;
    };
    if let Ok(mut guard) = bridge.active_proxy.lock()
        && let Some(handle) = guard.take()
    {
        handle.abort();
    }
    if let Ok(mut guard) = bridge.active_download.lock()
        && let Some(dl) = guard.take()
    {
        dl.cancel.store(true, Ordering::Relaxed);
    }
    moviebox_tui::torrent_engine::end_session();
    {
        let _guard = bridge.runtime.enter();
        moviebox_tui::torrent_engine::pause_all_background();
    }
    moviebox_tui::torrent_engine::cleanup();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    files_dir: JString<'local>,
    config_dir: JString<'local>,
    data_dir: JString<'local>,
    cache_dir: JString<'local>,
    download_dir: JString<'local>,
    proxy_cache_mb: JString<'local>,
) -> jboolean {
    let Ok(files) = read_jstring(&mut env, &files_dir) else {
        return JNI_FALSE;
    };
    let Ok(config) = read_jstring(&mut env, &config_dir) else {
        return JNI_FALSE;
    };
    let Ok(data) = read_jstring(&mut env, &data_dir) else {
        return JNI_FALSE;
    };
    let Ok(cache) = read_jstring(&mut env, &cache_dir) else {
        return JNI_FALSE;
    };
    let Ok(dl) = read_jstring(&mut env, &download_dir) else {
        return JNI_FALSE;
    };
    let Ok(proxy_mb) = read_jstring(&mut env, &proxy_cache_mb) else {
        return JNI_FALSE;
    };

    let init_ok = panic::catch_unwind(AssertUnwindSafe(|| {
        get_or_init_bridge(
            Some(&files),
            Some(&config),
            Some(&data),
            Some(&cache),
            Some(&dl),
            Some(&proxy_mb),
        )
        .is_ok()
    }))
    .unwrap_or(false);

    if init_ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeHome<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    tab_id: JString<'local>,
    page: jint,
) -> jstring {
    let provider_str = read_jstring(&mut env, &provider).unwrap_or_default();
    let tab_str = read_jstring(&mut env, &tab_id).unwrap_or_default();
    let page_num = page.max(1) as usize;
    let payload = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_home_json(&provider_str, &tab_str, page_num)
    }))
    .unwrap_or_else(|_| error_json("Native bridge panicked loading home"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSearch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    query: JString<'local>,
    page: jint,
    force_refresh: jboolean,
) -> jstring {
    let provider_str = match read_jstring(&mut env, &provider) {
        Ok(s) => s,
        Err(err) => return into_jstring(&mut env, &error_json(err)),
    };
    let query_str = match read_jstring(&mut env, &query) {
        Ok(s) => s,
        Err(err) => return into_jstring(&mut env, &error_json(err)),
    };
    let page_num = page.max(1) as usize;
    let refresh = force_refresh != 0;

    let payload = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_search_json(&provider_str, &query_str, page_num, refresh)
    }))
    .unwrap_or_else(|_| error_json("Native bridge panicked during search"));

    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeDetails<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    season: jint,
    episode: jint,
    force_refresh: jboolean,
) -> jstring {
    let provider_str = read_jstring(&mut env, &provider).unwrap_or_default();
    let id_str = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let s = season.max(0) as usize;
    let e = episode.max(0) as usize;
    let refresh = force_refresh != 0;
    let payload = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_details_json(&provider_str, &id_str, s, e, refresh)
    }))
    .unwrap_or_else(|_| error_json("Native bridge panicked loading details"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSwitchEpisode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    season: jint,
    episode: jint,
) -> jstring {
    let s = season.max(0) as usize;
    let e = episode.max(0) as usize;
    let payload = panic::catch_unwind(AssertUnwindSafe(|| execute_switch_episode_json(s, e)))
        .unwrap_or_else(|_| error_json("Native bridge panicked switching episode"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSwitchLanguage<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    language_index: jint,
) -> jstring {
    let idx = language_index.max(0) as usize;
    let payload = panic::catch_unwind(AssertUnwindSafe(|| execute_switch_language_json(idx)))
        .unwrap_or_else(|_| error_json("Native bridge panicked switching language"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeResolvePlayback<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream_index: jint,
    subtitle_index: jint,
) -> jstring {
    let idx = stream_index.max(0) as usize;
    let payload = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_resolve_playback_json(idx, subtitle_index)
    }))
    .unwrap_or_else(|_| error_json("Native bridge panicked resolving stream"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeRecordProgress<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    title: JString<'local>,
    year: JString<'local>,
    series: jboolean,
    season: jint,
    episode: jint,
    cover_url: JString<'local>,
    progress_secs: jlong,
    duration_secs: jlong,
    completed: jboolean,
) -> jboolean {
    let prov = read_jstring(&mut env, &provider).unwrap_or_default();
    let id = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let t = read_jstring(&mut env, &title).unwrap_or_default();
    let y = read_jstring(&mut env, &year).unwrap_or_default();
    let cov = read_jstring(&mut env, &cover_url).unwrap_or_default();
    let ok = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_record_progress(
            &prov,
            &id,
            &t,
            &y,
            series != 0,
            season.max(0) as usize,
            episode.max(0) as usize,
            &cov,
            progress_secs.max(0) as u64,
            duration_secs.max(0) as u64,
            completed != 0,
        )
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeToggleFavorite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    title: JString<'local>,
    year: JString<'local>,
    series: jboolean,
    cover_url: JString<'local>,
) -> jboolean {
    let prov = read_jstring(&mut env, &provider).unwrap_or_default();
    let id = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let t = read_jstring(&mut env, &title).unwrap_or_default();
    let y = read_jstring(&mut env, &year).unwrap_or_default();
    let cov = read_jstring(&mut env, &cover_url).unwrap_or_default();
    let fav = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_toggle_favorite(&prov, &id, &t, &y, series != 0, &cov)
    }))
    .unwrap_or(false);
    if fav { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeStartDownload<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream_index: jint,
    subtitle_index: jint,
    custom_dir: JString<'local>,
) -> jstring {
    let idx = stream_index.max(0) as usize;
    let dir = read_jstring(&mut env, &custom_dir).unwrap_or_default();
    let payload = panic::catch_unwind(AssertUnwindSafe(|| execute_start_download_json(
        idx,
        subtitle_index,
        &dir,
    )))
        .unwrap_or_else(|_| error_json("Native bridge panicked starting download"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeDownloadStatus<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = panic::catch_unwind(AssertUnwindSafe(execute_download_status_json))
        .unwrap_or_else(|_| r#"{"active":false}"#.to_string());
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeCancelDownload<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    let cancelled = panic::catch_unwind(AssertUnwindSafe(execute_cancel_download)).unwrap_or(false);
    if cancelled { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSettingsGet<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = panic::catch_unwind(AssertUnwindSafe(execute_settings_get_json))
        .unwrap_or_else(|_| error_json("Native bridge panicked reading settings"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSettingsAction<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    action: JString<'local>,
    value: JString<'local>,
) -> jstring {
    let act = read_jstring(&mut env, &action).unwrap_or_default();
    let val = read_jstring(&mut env, &value).unwrap_or_default();
    let payload = panic::catch_unwind(AssertUnwindSafe(|| {
        execute_settings_action_json(&act, &val)
    }))
    .unwrap_or_else(|_| error_json("Native bridge panicked executing settings action"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeProviders<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = panic::catch_unwind(AssertUnwindSafe(providers_json))
        .unwrap_or_else(|_| r#"["MovieBox"]"#.to_string());
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeStopPlayback<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = panic::catch_unwind(AssertUnwindSafe(execute_stop_playback));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeShutdown<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = panic::catch_unwind(AssertUnwindSafe(execute_shutdown));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_error_json_envelope() {
        let json = error_json("network failed");
        let parsed: serde_json::Value = serde_json::from_str(&json).expect("valid json");
        assert_eq!(parsed["ok"], false);
        assert_eq!(parsed["error"], "network failed");
    }

    #[test]
    fn test_providers_json_contains_moviebox() {
        let json = providers_json();
        let parsed: Vec<String> = serde_json::from_str(&json).expect("valid provider list");
        assert!(parsed.iter().any(|p| p == "MovieBox"));
    }

    #[test]
    fn test_search_response_serialization() {
        let page = SearchPage {
            provider: ProviderKind::MovieBox,
            query: "dune".to_string(),
            page: 1,
            raw_count: 1,
            exhausted: true,
            results: vec![SearchResult {
                id: "123".to_string(),
                title: "Dune".to_string(),
                stype: 1,
                release_year: "2021".to_string(),
                cover_url: Some("https://example.com/dune.jpg".to_string()),
                season: 0,
                episode: 1,
                provider: ProviderKind::MovieBox,
            }],
        };

        let response = BridgeSearchResponse::from(page);
        let parsed = serde_json::to_value(&response).expect("serialize response");
        assert_eq!(parsed["ok"], true);
        assert_eq!(parsed["provider"], "MovieBox");
        assert_eq!(parsed["results"][0]["id"], "123");
        assert_eq!(parsed["results"][0]["series"], false);
        assert_eq!(parsed["results"][0]["image"], "https://example.com/dune.jpg");
    }
}
