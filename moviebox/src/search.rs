//! Core search fetching, caching, deduplication, and relevance sorting shared
//! between the TUI and the native Android JNI bridge.

use serde::{Deserialize, Serialize};

use crate::models::{CatalogItem, MediaType, ProviderKind, SearchResult};
use crate::service::MovieBoxService;

/// Threshold below which a provider page is considered the last page of results.
pub const SEARCH_PAGE_EXHAUSTED_THRESHOLD: usize = 15;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SearchPage {
    pub provider: ProviderKind,
    pub query: String,
    pub page: usize,
    pub raw_count: usize,
    pub exhausted: bool,
    pub results: Vec<SearchResult>,
}

/// Fetches a single search page from cache or network, writing fresh hits back
/// to disk cache and falling back to stale cache on network errors.
pub async fn fetch_search_page(
    service: &MovieBoxService,
    provider: ProviderKind,
    query: &str,
    page: usize,
    force_refresh: bool,
) -> Result<Vec<CatalogItem>, String> {
    if !force_refresh {
        let q = query.to_string();
        if let Ok(Some(cached)) = tokio::task::spawn_blocking(move || {
            crate::cache::get_provider_search_cache_typed(provider, &q, page)
        })
        .await
        {
            return Ok(cached);
        }
    }

    match service.search_typed(provider, query, page).await {
        Ok(items) => {
            let q = query.to_string();
            let cached = items.clone();
            tokio::task::spawn_blocking(move || {
                crate::cache::set_provider_search_cache_typed(provider, &q, page, &cached);
            });
            Ok(items)
        }
        Err(error) => {
            let q = query.to_string();
            let stale = tokio::task::spawn_blocking(move || {
                crate::cache::get_provider_search_cache_stale(provider, &q, page)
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

/// Deduplicates raw `CatalogItem` entries against `existing` search results
/// (backfilling placeholder titles where needed) and returns the newly accepted
/// `SearchResult` list.
pub fn dedup_search_items(
    existing: &mut [SearchResult],
    items: Vec<CatalogItem>,
    provider: ProviderKind,
) -> Vec<SearchResult> {
    let mut new_results = Vec::new();

    for item in items {
        let id = item.id.value.clone();
        let raw_title = item.title.clone();
        let clean_title = crate::providers::moviebox::clean_moviebox_title(&raw_title);
        let stype = if item.media_type == MediaType::Series {
            2
        } else {
            1
        };
        let release_year = item.year.clone().unwrap_or_default();
        let cover_url = item.poster_url.clone();

        if let Some(found) = existing.iter_mut().find(|r| r.id == id) {
            if found.title.is_empty() {
                found.title = clean_title.to_string();
                found.stype = stype;
                found.release_year = release_year;
                found.cover_url = cover_url;
            }
            continue;
        }

        let raw_lower = raw_title.to_lowercase();
        let is_dub = raw_lower.contains("[hindi]")
            || raw_lower.contains("[tamil]")
            || raw_lower.contains("[telugu]")
            || raw_lower.contains("[english]");

        if is_dub
            && (existing
                .iter()
                .any(|r| r.title == clean_title && r.stype == stype)
                || new_results
                    .iter()
                    .any(|r: &SearchResult| r.title == clean_title && r.stype == stype))
        {
            continue;
        }

        if existing.iter().any(|r| {
            r.title == clean_title && r.release_year == release_year && r.stype == stype
        }) || new_results.iter().any(|r: &SearchResult| {
            r.title == clean_title && r.release_year == release_year && r.stype == stype
        }) {
            continue;
        }

        if !id.is_empty() {
            new_results.push(SearchResult {
                id,
                title: clean_title.to_string(),
                stype,
                release_year,
                cover_url,
                season: 0,
                episode: 1,
                provider,
            });
        }
    }

    new_results
}

/// Sorts search results by relevance to `query`: exact normalized title match,
/// prefix match, series before movies, then newer release year first.
pub fn sort_search_results(results: &mut [SearchResult], query: &str) {
    let norm = |s: &str| -> String {
        s.to_lowercase()
            .replace(|c: char| !c.is_alphanumeric(), "")
    };
    let query_norm = norm(query);
    results.sort_by(|a, b| {
        let a_title = norm(&a.title);
        let b_title = norm(&b.title);

        let a_exact = !query_norm.is_empty() && a_title == query_norm;
        let b_exact = !query_norm.is_empty() && b_title == query_norm;

        let a_starts = !query_norm.is_empty() && a_title.starts_with(&query_norm);
        let b_starts = !query_norm.is_empty() && b_title.starts_with(&query_norm);

        b_exact
            .cmp(&a_exact)
            .then_with(|| b_starts.cmp(&a_starts))
            .then_with(|| b.stype.cmp(&a.stype))
            .then_with(|| b.release_year.cmp(&a.release_year))
    });
}

/// End-to-end search helper for native callers: fetches a page with caching,
/// deduplicates items, and sorts them by relevance.
pub async fn search(
    service: &MovieBoxService,
    provider: ProviderKind,
    query: &str,
    page: usize,
    force_refresh: bool,
) -> Result<SearchPage, String> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return Ok(SearchPage {
            provider,
            query: String::new(),
            page: page.max(1),
            raw_count: 0,
            exhausted: true,
            results: Vec::new(),
        });
    }

    let page_num = page.max(1);
    let items = fetch_search_page(service, provider, trimmed, page_num, force_refresh).await?;
    let raw_count = items.len();
    let mut results = dedup_search_items(&mut [], items, provider);
    sort_search_results(&mut results, trimmed);

    Ok(SearchPage {
        provider,
        query: trimmed.to_string(),
        page: page_num,
        raw_count,
        exhausted: raw_count < SEARCH_PAGE_EXHAUSTED_THRESHOLD,
        results,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::ProviderMediaId;

    fn catalog_item(id: &str, title: &str, media_type: MediaType, year: &str) -> CatalogItem {
        CatalogItem {
            id: ProviderMediaId {
                provider: ProviderKind::MovieBox,
                value: id.to_string(),
            },
            title: title.to_string(),
            media_type,
            year: (!year.is_empty()).then(|| year.to_string()),
            poster_url: None,
            season_count: None,
        }
    }

    #[test]
    fn test_dedup_removes_exact_duplicates_dubs_and_empty_ids() {
        let items = vec![
            catalog_item("1", "Inception", MediaType::Movie, "2010"),
            catalog_item("2", "Inception [Hindi]", MediaType::Movie, "2010"),
            catalog_item("3", "Inception", MediaType::Movie, "2010"),
            catalog_item("", "Ghost Entry", MediaType::Movie, "2020"),
            catalog_item("4", "Inception", MediaType::Series, "2010"),
        ];

        let mut existing = Vec::new();
        let deduped = dedup_search_items(&mut existing, items, ProviderKind::MovieBox);
        assert_eq!(deduped.len(), 2);
        assert_eq!(deduped[0].id, "1");
        assert_eq!(deduped[0].stype, 1);
        assert_eq!(deduped[1].id, "4");
        assert_eq!(deduped[1].stype, 2);
    }

    #[test]
    fn test_dedup_backfills_empty_existing_title() {
        let mut existing = vec![SearchResult {
            id: "42".to_string(),
            title: String::new(),
            stype: 1,
            release_year: String::new(),
            cover_url: None,
            season: 0,
            episode: 1,
            provider: ProviderKind::MovieBox,
        }];
        let items = vec![catalog_item("42", "Interstellar", MediaType::Movie, "2014")];

        let new_results = dedup_search_items(&mut existing, items, ProviderKind::MovieBox);
        assert!(new_results.is_empty());
        assert_eq!(existing[0].title, "Interstellar");
        assert_eq!(existing[0].release_year, "2014");
    }

    #[test]
    fn test_sort_prioritizes_exact_prefix_series_and_year() {
        let mut results = vec![
            SearchResult {
                id: "1".to_string(),
                title: "The Dark".to_string(),
                stype: 1,
                release_year: "2018".to_string(),
                cover_url: None,
                season: 0,
                episode: 1,
                provider: ProviderKind::MovieBox,
            },
            SearchResult {
                id: "2".to_string(),
                title: "Dark Matter".to_string(),
                stype: 2,
                release_year: "2024".to_string(),
                cover_url: None,
                season: 0,
                episode: 1,
                provider: ProviderKind::MovieBox,
            },
            SearchResult {
                id: "3".to_string(),
                title: "Dark".to_string(),
                stype: 2,
                release_year: "2017".to_string(),
                cover_url: None,
                season: 0,
                episode: 1,
                provider: ProviderKind::MovieBox,
            },
        ];

        sort_search_results(&mut results, "dark");
        let ids: Vec<&str> = results.iter().map(|r| r.id.as_str()).collect();
        assert_eq!(ids, vec!["3", "2", "1"]);
    }
}
