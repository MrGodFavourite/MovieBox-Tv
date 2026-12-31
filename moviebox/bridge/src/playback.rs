use super::*;

/// A resolve that was cancelled or replaced: clean up only if nothing newer is playing.
pub(super) fn abandoned_playback(bridge: &BridgeRuntime) -> String {
    if bridge.last_stop.load(Ordering::SeqCst) == bridge.play_seq.load(Ordering::SeqCst) {
        stop_active_torrent_if_idle(bridge);
    }
    error_json("Playback was cancelled.")
}

pub(super) fn execute_resolve_playback_json(stream_index: usize, subtitle_index: i32) -> String {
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

    let plays_direct = matches!(
        release.provider,
        moviebox_tui::providers::models::ProviderKind::MxPlayer
    );
    let needs_proxy = moviebox_tui::player::is_dash_url(&source.url)
        || (!source.headers.is_empty() && !plays_direct);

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
    // Read the saved position before record_start rewrites the entry.
    let resume_secs = history
        .recent
        .iter()
        .find(|i| HistoryManager::is_same_show(i, &item))
        .filter(|i| i.season == season && i.episode == episode && !i.completed)
        .map_or(0, |i| i.progress_seconds);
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
        "resumeSecs": resume_secs,
    })
    .to_string()
}

#[allow(clippy::too_many_arguments)]
pub(super) fn execute_record_progress(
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

pub(super) fn execute_toggle_favorite(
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

pub(super) fn has_running_download(bridge: &BridgeRuntime) -> bool {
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

pub(super) fn stop_active_torrent_if_idle(bridge: &BridgeRuntime) {
    moviebox_tui::torrent_engine::end_session();
    if !has_running_download(bridge) {
        let _guard = bridge.runtime.enter();
        moviebox_tui::torrent_engine::pause_all_background();
    }
}

pub(super) fn execute_stop_playback() {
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

pub(super) fn execute_shutdown() {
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
    log::info!(target: "bridge", "shutdown complete");
    moviebox_tui::logging::flush();
}
