use super::*;

pub(super) struct CachedDetailsSession {
    pub(super) provider: ProviderKind,
    pub(super) subject_id: String,
    pub(super) details: MediaDetails,
    pub(super) season: usize,
    pub(super) episode: usize,
    pub(super) streams: Vec<Release>,
    pub(super) subtitles: Vec<SubtitleOption>,
}

/// What a background addon lookup has found so far.
#[derive(Default)]
pub(super) struct StreamProgress {
    pub(super) releases: Vec<Release>,
    pub(super) error: Option<String>,
    pub(super) done: bool,
}

pub(super) struct PendingStreams {
    pub(super) ticket: u64,
    pub(super) progress: Arc<Mutex<StreamProgress>>,
    pub(super) task: tokio::task::JoinHandle<()>,
}

#[derive(Debug, Clone)]
pub(super) enum DownloadStateKind {
    Running,
    Done(String),
    Error(String),
    Cancelled,
}

pub(super) struct ActiveDownload {
    pub(super) title: String,
    pub(super) cancel: Arc<AtomicBool>,
    pub(super) progress_bps: Arc<AtomicU64>,
    pub(super) state: Arc<Mutex<DownloadStateKind>>,
}

pub(super) struct BridgeRuntime {
    pub(super) runtime: tokio::runtime::Runtime,
    pub(super) service: MovieBoxService,
    pub(super) active_proxy: Mutex<Option<tokio::task::JoinHandle<()>>>,
    pub(super) last_details: Mutex<Option<CachedDetailsSession>>,
    pub(super) active_download: Mutex<Option<ActiveDownload>>,
    /// Only the newest details request may replace `last_details`.
    pub(super) details_seq: AtomicU64,
    pub(super) pending_streams: Mutex<Option<PendingStreams>>,
    /// Bumped by every play and stop, so a late resolve cannot touch a newer one.
    pub(super) play_seq: AtomicU64,
    pub(super) last_stop: AtomicU64,
}

pub(super) static BRIDGE: OnceLock<Result<BridgeRuntime, String>> = OnceLock::new();

pub(super) fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

pub(super) fn init_bridge_env(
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
            std::env::set_var("TMPDIR", cache_dir);
        }
        if !download_dir.is_empty() {
            std::env::set_var("MOVIEBOX_DOWNLOAD_DIR", download_dir);
        }
        if !proxy_cache_mb.is_empty() {
            std::env::set_var("MOVIEBOX_PROXY_MAX_CACHE_MB", proxy_cache_mb);
        }
    }
}

pub(super) fn get_or_init_bridge(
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
        install_panic_hook();
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|e| format!("Failed to create Tokio runtime: {e}"))?;

        let service = {
            let _enter = runtime.enter();
            MovieBoxService::new()
        };
        let cfg = moviebox_tui::config::load();
        service.set_moviebox_extended_compat(cfg.moviebox_extended_compat);

        if cfg.moviebox_enabled {
            let client = service.client.clone();
            runtime.spawn(async move {
                let _ = client.init().await;
            });
        }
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
            pending_streams: Mutex::new(None),
            play_seq: AtomicU64::new(0),
            last_stop: AtomicU64::new(0),
        })
    });
    result.as_ref().map_err(Clone::clone)
}

/// The initialized bridge. Only `nativeInit` may create it, because only it has the app folders.
pub(super) fn bridge() -> Result<&'static BridgeRuntime, String> {
    match BRIDGE.get() {
        Some(result) => result.as_ref().map_err(Clone::clone),
        None => Err("MovieBox is still starting.".to_string()),
    }
}
