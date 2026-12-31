use super::*;

pub(super) fn enabled_providers_from_config(cfg: &Config) -> Vec<ProviderKind> {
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

pub(super) fn providers_json() -> String {
    let cfg = moviebox_tui::config::load();
    let labels: Vec<&'static str> = enabled_providers_from_config(&cfg)
        .into_iter()
        .map(ProviderKind::label)
        .collect();
    serde_json::to_string(&labels).unwrap_or_else(|_| r#"["MovieBox"]"#.to_string())
}

pub(super) fn execute_home_json(provider: &str, tab_id: &str, page: usize) -> String {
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
