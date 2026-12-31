use super::*;

pub(super) fn execute_start_download_json(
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

pub(super) fn execute_download_status_json() -> String {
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

pub(super) fn execute_cancel_download() -> bool {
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
