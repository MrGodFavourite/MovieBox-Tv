use super::*;

#[derive(Debug, Serialize)]
pub(super) struct BridgeCard {
    pub(super) id: String,
    pub(super) provider: String,
    pub(super) title: String,
    pub(super) year: String,
    pub(super) series: bool,
    pub(super) image: Option<String>,
    pub(super) progress: Option<f32>,
    pub(super) rating: Option<String>,
    pub(super) duration: Option<String>,
    pub(super) genres: Option<String>,
    pub(super) season: usize,
    pub(super) episode: usize,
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
pub(super) struct BridgeSearchResponse {
    pub(super) ok: bool,
    pub(super) provider: String,
    pub(super) query: String,
    pub(super) page: usize,
    pub(super) exhausted: bool,
    pub(super) results: Vec<BridgeCard>,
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
pub(super) struct BridgeErrorResponse {
    pub(super) ok: bool,
    pub(super) error: String,
}

pub(super) fn error_json(message: impl Into<String>) -> String {
    let message = message.into();
    log_failure(&message);
    serde_json::to_string(&BridgeErrorResponse {
        ok: false,
        error: message,
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"Serialization error"}"#.to_string())
}

pub(super) fn history_card(item: &WatchHistoryItem) -> BridgeCard {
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

pub(super) fn history_cards() -> Vec<BridgeCard> {
    let history = HistoryManager::new();
    history.recent.iter().rev().take(30).map(history_card).collect()
}

pub(super) fn is_finished(item: &WatchHistoryItem) -> bool {
    item.completed
        || item.duration_seconds.is_some_and(|d| {
            d > 0 && item.progress_seconds >= (d as f64 * 0.90) as u64
        })
}

pub(super) fn next_episode(details: &MediaDetails, season: usize, episode: usize) -> Option<(usize, usize)> {
    details
        .seasons
        .iter()
        .flat_map(|s| s.episodes.iter().map(move |e| (s.number, e.number)))
        .filter(|&pair| pair > (season, episode))
        .min()
}

/// Continue Watching: finished movies drop out, finished episodes move on to the next one.
pub(super) fn continue_card(item: &WatchHistoryItem) -> Option<BridgeCard> {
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

pub(super) fn continue_cards() -> Vec<BridgeCard> {
    let history = HistoryManager::new();
    let mut items: Vec<&WatchHistoryItem> = history.recent.iter().collect();
    items.sort_by_key(|item| std::cmp::Reverse(item.timestamp));
    items.into_iter().filter_map(continue_card).take(30).collect()
}

pub(super) fn favorite_cards() -> Vec<BridgeCard> {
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
