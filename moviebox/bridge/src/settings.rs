use super::*;

pub(super) fn execute_settings_get_json() -> String {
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

pub(super) fn execute_settings_action_json(action: &str, value: &str) -> String {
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
        "remove_history_item" => {
            let parsed: Value = match serde_json::from_str(value) {
                Ok(v) => v,
                Err(_) => return error_json("Invalid history item payload."),
            };
            let provider = parsed.get("provider").and_then(Value::as_str).unwrap_or("");
            let subject_id = parsed
                .get("subject_id")
                .and_then(Value::as_str)
                .unwrap_or("");
            if subject_id.is_empty() {
                return error_json("Missing history item id.");
            }
            let season = parsed.get("season").and_then(Value::as_u64).unwrap_or(0) as usize;
            let episode = parsed.get("episode").and_then(Value::as_u64).unwrap_or(0) as usize;
            let mut history = HistoryManager::new();
            let before = history.recent.len();
            history.remove(provider, subject_id, season, episode);
            if history.recent.len() == before {
                history.remove_subject(provider, subject_id);
            }
            json!({ "ok": true, "message": "Removed from Watch History." }).to_string()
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
