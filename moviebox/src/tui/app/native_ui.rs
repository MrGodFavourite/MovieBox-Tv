//! State mirror for the native Android screens.
//!
//! The terminal UI stays the single source of truth for search, details, streams
//! and playback. After a draw, a small JSON snapshot is written to `ui.json`
//! (only when it changed). Native actions come back through `ui-cmd.txt`,
//! announced by the F12 key so nothing has to poll.

use super::App;
use crate::providers::models::ProviderKind;
use crate::tui::action::Action;
use crate::tui::state::{DetailsPane, HomeDeckTab, HomeTopFocus, InputMode, Screen};
use crate::tui::widgets::extract_nuvio_badges;
use serde_json::{Value, json};

const TRENDING_TAB: &str = "2";
const MAX_ITEMS: usize = 120;

fn image_ref(id: &str, url: Option<&str>) -> Value {
    match crate::cache::find_cached_image_path(id) {
        Some(path) => Value::String(path.to_string_lossy().into_owned()),
        None => url.map_or(Value::Null, |u| Value::String(u.to_string())),
    }
}

impl App {
    fn native_ui_visible(&self) -> bool {
        let s = &self.state;
        !(s.is_tv_mode
            || s.show_help
            || s.input_mode == InputMode::Editing
            || s.settings_download_dir_input.is_some()
            || s.has_active_modal())
    }

    /// Loads the trending row once whenever the home screen is empty.
    fn ensure_native_home_row(&mut self) {
        if !self.state.search_results.is_empty() {
            self.state.native_home_requested = false;
            return;
        }
        if self.state.native_home_requested
            || self.state.is_loading
            || self.state.active_screen != Screen::Home
            || self.state.active_provider != ProviderKind::MovieBox
            || !self.state.search_query.trim().is_empty()
            || !self.native_ui_visible()
        {
            return;
        }
        self.state.native_home_requested = true;
        self.action_sender
            .send(Action::FetchHomepage {
                tab_id: TRENDING_TAB.to_string(),
                page: 1,
            })
            .ok();
    }

    fn native_snapshot(&self) -> Value {
        let s = &self.state;
        let visible = self.native_ui_visible();
        if !visible {
            return json!({ "visible": false });
        }
        let providers: Vec<&str> = s.available_providers().iter().map(|p| p.label()).collect();
        let note = s
            .notifications
            .back()
            .map(|n| json!({ "title": n.title, "message": n.message }));
        let mut root = json!({
            "visible": true,
            "screen": if s.active_screen == Screen::Details { "details" } else { "home" },
            "provider": s.active_provider.label(),
            "providers": providers,
            "loading": s.is_loading,
            "resolving": s.is_resolving_playback,
            "status": if s.status_timer > 0 { s.status_message.as_str() } else { "" },
            "note": note,
            "download": s.download_progress.map(|p| json!({
                "progress": p,
                "title": s.download_title,
                "status": s.download_status,
            })),
        });
        if s.active_screen == Screen::Details {
            root["details"] = self.native_details();
        } else {
            root["home"] = self.native_home();
        }
        root
    }

    fn native_home(&self) -> Value {
        let s = &self.state;
        let continue_watching: Vec<Value> = s
            .continue_watching_items()
            .iter()
            .map(|i| {
                json!({
                    "title": i.title,
                    "year": i.release_year,
                    "series": i.stype == 2,
                    "season": i.season,
                    "episode": i.episode,
                    "progress": i.progress_percentage(),
                    "image": image_ref(&i.subject_id, i.cover_url.as_deref()),
                })
            })
            .collect();
        let favorites: Vec<Value> = s
            .favorites_landing_items()
            .iter()
            .map(|i| {
                json!({
                    "title": i.title,
                    "year": i.release_year,
                    "series": i.stype == 2,
                    "image": image_ref(&i.subject_id, i.cover_url.as_deref()),
                })
            })
            .collect();
        let results: Vec<Value> = s
            .search_results
            .iter()
            .take(MAX_ITEMS)
            .map(|r| {
                let preview = s.preview_cache.peek(&r.id);
                json!({
                    "title": r.title,
                    "year": r.release_year,
                    "series": r.stype == 2,
                    "image": image_ref(&r.id, r.cover_url.as_deref()),
                    "rating": preview.and_then(|p| p.imdb_rating.as_deref()),
                    "duration": preview.and_then(|p| p.duration.as_deref()),
                    "genres": preview.map(|p| p.genres.join(", ")),
                })
            })
            .collect();
        let query = s.search_query.trim();
        let title = if query.eq_ignore_ascii_case("/favorites") {
            "Favorites".to_string()
        } else if query.eq_ignore_ascii_case("/history") {
            "Watch History".to_string()
        } else if !query.is_empty() {
            format!("Results for \u{201c}{query}\u{201d}")
        } else if s.is_homepage_mode {
            "Trending Now".to_string()
        } else {
            "Results".to_string()
        };
        json!({
            "query": query,
            "title": title,
            "trending": s.is_homepage_mode && query.is_empty(),
            "continueWatching": continue_watching,
            "favorites": favorites,
            "results": results,
            "error": s.search_error,
        })
    }

    fn native_details(&self) -> Value {
        let s = &self.state;
        let Some(d) = s.selected_details.as_ref() else {
            return Value::Null;
        };
        let id = s
            .active_subject_id
            .as_deref()
            .unwrap_or(d.id.value.as_str());
        let seasons: Vec<usize> = s.available_seasons.iter().map(|x| x.number).collect();
        let season_index = s.season_list_state.selected().unwrap_or(0);
        let episodes: Vec<usize> = s
            .available_episode_numbers
            .get(season_index)
            .cloned()
            .unwrap_or_default();
        let languages: Vec<&str> = d.dubs.iter().map(|x| x.label.as_str()).collect();
        let streams: Vec<Value> = s
            .visible_resources()
            .iter()
            .enumerate()
            .map(|(idx, r)| {
                let badges = extract_nuvio_badges(r);
                let server = r.source_label();
                let addon = crate::providers::addons::extract_addon_name_from_label(server);
                let addon = if addon.is_empty() { server } else { addon };
                json!({
                    "index": idx,
                    "resolution": badges.resolution,
                    "codec": badges.codec,
                    "source": badges.source,
                    "hdr": badges.hdr,
                    "language": badges.language,
                    "size": r.size_bytes,
                    "server": server,
                    "addon": addon,
                    "https": r.direct_url().is_some_and(|u| u.starts_with("https://")),
                })
            })
            .collect();
        json!({
            "title": d.title,
            "year": d.year,
            "duration": d.duration,
            "rating": d.imdb_rating,
            "genres": d.genres,
            "description": d.description,
            "image": image_ref(id, d.poster_url.as_deref()),
            "series": d.is_series(),
            "favorite": s.is_selected_details_favorited(),
            "seasons": seasons,
            "seasonIndex": season_index,
            "episodes": episodes,
            "episodeIndex": s.episode_list_state.selected().unwrap_or(0),
            "languages": languages,
            "languageIndex": s.language_list_state.selected().unwrap_or(0),
            "streams": streams,
            "streamIndex": s.resource_list_state.selected().unwrap_or(0),
            "fetching": s.is_fetching_streams,
            "error": s.details_error.as_ref().or(s.stream_error.as_ref()),
        })
    }

    /// Writes `ui.json` and signals the wrapper through the window title.
    pub(super) fn sync_native_ui(&mut self) {
        self.ensure_native_home_row();
        let payload = self.native_snapshot().to_string();
        if payload == self.state.native_ui_last {
            return;
        }
        let Ok(files_dir) = std::env::var("MOVIEBOX_FILES") else {
            return;
        };
        let target = std::path::PathBuf::from(files_dir).join("ui.json");
        let tmp = target.with_extension("json.tmp");
        if std::fs::write(&tmp, &payload).is_ok() && std::fs::rename(&tmp, &target).is_ok() {
            self.state.native_ui_last = payload;
            self.state.native_ui_seq = self.state.native_ui_seq.wrapping_add(1);
            let title = format!("mb:ui:{}", self.state.native_ui_seq);
            let _ = crossterm::execute!(std::io::stdout(), crossterm::terminal::SetTitle(title));
        }
    }

    pub(super) fn run_native_commands(&mut self) {
        let Ok(files_dir) = std::env::var("MOVIEBOX_FILES") else {
            return;
        };
        let source = std::path::PathBuf::from(files_dir).join("ui-cmd.txt");
        let taken = source.with_extension("run");
        if std::fs::rename(&source, &taken).is_err() {
            return;
        }
        let text = std::fs::read_to_string(&taken).unwrap_or_default();
        let _ = std::fs::remove_file(&taken);
        for line in text.lines() {
            self.run_native_command(line);
        }
        self.state.dirty = true;
    }

    fn clear_native_focus(&mut self) {
        self.state.input_mode = InputMode::Normal;
        self.state.home_top_focus = HomeTopFocus::None;
        self.state.discover_focus = None;
        self.state.favorites_focus = false;
    }

    /// Selects a home card in the same way D-pad navigation would.
    fn select_native_card(&mut self, row: &str, index: usize) -> bool {
        self.clear_native_focus();
        match row {
            "cw" | "fav" => {
                self.state.home_deck_tab = if row == "cw" {
                    HomeDeckTab::ContinueWatching
                } else {
                    HomeDeckTab::Favorites
                };
                self.state.favorites_focus = true;
                self.state.favorites_landing_state.select(Some(index));
                true
            }
            "results" if index < self.state.search_results.len() => {
                self.state.search_list_state.select(Some(index));
                true
            }
            _ => false,
        }
    }

    fn run_native_command(&mut self, line: &str) {
        let (name, arg) = line.split_once(' ').unwrap_or((line, ""));
        let index = arg.trim().parse::<usize>().unwrap_or(0);
        match name {
            "open" | "preview" | "favorite-card" => {
                let Some((row, idx)) = arg.split_once(' ') else {
                    return;
                };
                let Ok(idx) = idx.trim().parse::<usize>() else {
                    return;
                };
                if self.state.active_screen != Screen::Home || !self.select_native_card(row, idx) {
                    return;
                }
                if name == "favorite-card" {
                    self.action_sender.send(Action::ToggleFavorite).ok();
                } else if name == "preview" {
                    if let Some(res) = self.state.search_results.get(idx)
                        && row == "results"
                    {
                        self.action_sender
                            .send(Action::FetchPreview(res.id.clone()))
                            .ok();
                        self.trigger_next_page_if_needed();
                    }
                } else if row == "cw" {
                    self.open_continue_watching(idx);
                } else if row == "fav" {
                    self.open_favorite(idx);
                } else {
                    self.action_sender.send(Action::Submit).ok();
                }
            }
            "search" => {
                let query = arg.trim();
                if query.is_empty() {
                    return;
                }
                self.clear_native_focus();
                self.state.active_screen = Screen::Home;
                if query.starts_with('/') {
                    self.state.search_query.clear();
                } else {
                    self.state.search_query.set_content(query);
                    self.state.is_loading = true;
                    self.state.has_search_settled = false;
                    self.state.search_error = None;
                }
                self.state.search_list_state.select(None);
                self.action_sender
                    .send(Action::Search {
                        query: query.to_string(),
                        force_refresh: false,
                    })
                    .ok();
            }
            "home" => {
                self.clear_native_focus();
                self.state.active_screen = Screen::Home;
                self.state.clear_details_state();
                self.state.clear_search_state();
                self.state.is_loading = false;
                self.state.native_home_requested = false;
            }
            "provider" => {
                if let Some(provider) = ProviderKind::parse(arg) {
                    self.state.native_home_requested = false;
                    self.switch_provider(provider);
                }
            }
            "browse" => {
                self.action_sender.send(Action::ShowBrowseMenu).ok();
            }
            "settings" => {
                self.action_sender.send(Action::ToggleSettingsPopup).ok();
            }
            "addons" => {
                self.action_sender.send(Action::ShowAddonManager).ok();
            }
            "favorites" => {
                self.action_sender.send(Action::ShowFavorites).ok();
            }
            "favorite" => {
                self.action_sender.send(Action::ToggleFavorite).ok();
            }
            "play" | "download" if self.state.active_screen == Screen::Details => {
                if index >= self.state.visible_resources().len() {
                    return;
                }
                self.state.details_pane = DetailsPane::Streams;
                self.state.resource_list_state.select(Some(index));
                let action = if name == "play" {
                    Action::PlayStream
                } else {
                    Action::DownloadEpisode
                };
                self.action_sender.send(action).ok();
            }
            "season" if index < self.state.available_seasons.len() => {
                self.state.season_list_state.select(Some(index));
                self.state.episode_list_state.select(Some(0));
                self.trigger_episode_fetch();
                self.state.details_pane = DetailsPane::Streams;
            }
            "episode" => {
                self.state.episode_list_state.select(Some(index));
                self.trigger_episode_fetch();
                self.state.details_pane = DetailsPane::Streams;
            }
            "language" => {
                self.action_sender.send(Action::SelectLanguage(index)).ok();
            }
            _ => {}
        }
    }
}
