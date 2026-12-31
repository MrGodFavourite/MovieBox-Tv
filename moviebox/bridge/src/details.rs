use super::*;

pub(super) fn serialize_details_session(
    session: &CachedDetailsSession,
    stream_error: Option<String>,
    loading_more: bool,
) -> String {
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
        "loadingMore": loading_more,
        "error": stream_error,
    })
    .to_string()
}

/// Loads another audio version of a title, keeping the metadata the dub page lacks.
pub(super) fn load_variant(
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
pub(super) fn preferred_subject(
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
pub(super) fn resume_point(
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

/// Adds newly found releases to the end, so indexes already on screen never move.
fn append_new(shown: &mut Vec<Release>, found: &[Release]) {
    for release in found {
        let url = release.mirrors.first().map(|m| m.resolver_url.as_str());
        let known = shown.iter().any(|r| {
            r.filename == release.filename
                && r.mirrors.first().map(|m| m.resolver_url.as_str()) == url
        });
        if !known {
            shown.push(release.clone());
        }
    }
}

/// Starts an addon lookup in the background and returns once the first streams
/// arrive (or the lookup ends), so one slow addon does not hold up the rest.
fn start_addon_streams(
    bridge: &'static BridgeRuntime,
    ticket: u64,
    subject_id: String,
    details: MediaDetails,
    season: usize,
    episode: usize,
) -> (Vec<Release>, Option<String>, bool) {
    let progress = Arc::new(Mutex::new(StreamProgress::default()));
    let (first_tx, first_rx) = tokio::sync::oneshot::channel::<()>();
    let shared = Arc::clone(&progress);
    let task = bridge.runtime.spawn(async move {
        let mut first_tx = Some(first_tx);
        let result = moviebox_tui::details::fetch_streams(
            &bridge.service,
            &details,
            &subject_id,
            season,
            episode,
            |partial| {
                if let Ok(mut p) = shared.lock() {
                    append_new(&mut p.releases, &partial);
                }
                if let Some(tx) = first_tx.take() {
                    let _ = tx.send(());
                }
            },
        )
        .await;
        if let Ok(mut p) = shared.lock() {
            match result {
                Ok((releases, _)) => append_new(&mut p.releases, &releases),
                Err(err) => {
                    log_failure(&err);
                    p.error = Some(err);
                }
            }
            p.done = true;
        }
        if let Some(tx) = first_tx.take() {
            let _ = tx.send(());
        }
    });

    let _ = bridge.runtime.block_on(first_rx);
    let (releases, error, done) = match progress.lock() {
        Ok(p) => (p.releases.clone(), p.error.clone(), p.done),
        Err(_) => (Vec::new(), Some("Stream lookup failed.".to_string()), true),
    };

    if let Ok(mut pending) = bridge.pending_streams.lock() {
        if bridge.details_seq.load(Ordering::SeqCst) != ticket {
            task.abort();
        } else if !done {
            if let Some(old) = pending.replace(PendingStreams {
                ticket,
                progress,
                task,
            }) {
                old.task.abort();
            }
        }
    }
    (releases, error, !done)
}

/// Returns the open title with every stream found since the last call.
pub(super) fn execute_poll_streams_json() -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let Ok(mut pending) = bridge.pending_streams.lock() else {
        return error_json("Stream lock poisoned");
    };
    let Some(current) = pending.as_ref() else {
        return error_json("No stream lookup is running.");
    };
    if current.ticket != bridge.details_seq.load(Ordering::SeqCst) {
        return error_json("Stream lookup is out of date.");
    }
    let (found, error, done) = match current.progress.lock() {
        Ok(p) => (p.releases.clone(), p.error.clone(), p.done),
        Err(_) => return error_json("Stream lock poisoned"),
    };
    let out = {
        let Ok(mut guard) = bridge.last_details.lock() else {
            return error_json("Details lock poisoned");
        };
        let Some(session) = guard.as_mut() else {
            return error_json("No active title loaded.");
        };
        append_new(&mut session.streams, &found);
        serialize_details_session(session, error, !done)
    };
    if done {
        *pending = None;
    }
    out
}

/// Fetches streams and saves the session, unless a newer request has started since `ticket`.
pub(super) fn load_session(
    bridge: &'static BridgeRuntime,
    ticket: u64,
    provider: ProviderKind,
    subject_id: String,
    details: MediaDetails,
    season: usize,
    episode: usize,
) -> String {
    // A newer title or episode replaces any lookup still running.
    if let Ok(mut pending) = bridge.pending_streams.lock()
        && pending.as_ref().is_some_and(|p| p.ticket < ticket)
        && let Some(old) = pending.take()
    {
        old.task.abort();
    }

    let (streams, subtitles, stream_err, loading_more) = if provider == ProviderKind::Addons {
        let (streams, err, more) = start_addon_streams(
            bridge,
            ticket,
            subject_id.clone(),
            details.clone(),
            season,
            episode,
        );
        (streams, Vec::new(), err, more)
    } else {
        match bridge.runtime.block_on(moviebox_tui::details::fetch_streams(
            &bridge.service,
            &details,
            &subject_id,
            season,
            episode,
            |_| {},
        )) {
            Ok((s, subs)) => (s, subs, None, false),
            Err(err) => {
                log_failure(&err);
                (Vec::new(), Vec::new(), Some(err), false)
            }
        }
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
    let out = serialize_details_session(&session, stream_err, loading_more);
    if let Ok(mut guard) = bridge.last_details.lock()
        && bridge.details_seq.load(Ordering::SeqCst) == ticket
    {
        *guard = Some(session);
    }
    out
}

pub(super) fn execute_details_json(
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

pub(super) fn execute_switch_episode_json(season: usize, episode: usize) -> String {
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

pub(super) fn execute_switch_language_json(language_index: usize) -> String {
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
