use super::*;
use moviebox_tui::providers::models::{Episode, MediaType, ProviderMediaId, Season};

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

fn show() -> MediaDetails {
    let episode = |season, number| Episode {
        season,
        number,
        title: None,
        overview: None,
    };
    MediaDetails {
        id: ProviderMediaId {
            provider: ProviderKind::MovieBox,
            value: "42".to_string(),
        },
        title: "Show".to_string(),
        media_type: MediaType::Series,
        year: Some("2024".to_string()),
        description: None,
        tagline: None,
        imdb_rating: None,
        director: None,
        stars: None,
        prints: None,
        audios: None,
        poster_url: None,
        duration: None,
        genres: Vec::new(),
        seasons: vec![
            Season {
                number: 1,
                episodes: vec![episode(1, 1), episode(1, 2)],
            },
            Season {
                number: 2,
                episodes: vec![episode(2, 1)],
            },
        ],
        dubs: Vec::new(),
    }
}

fn watched(season: usize, episode: usize, progress: u64) -> WatchHistoryItem {
    let mut item = WatchHistoryItem::from_details("moviebox", &show(), season, episode);
    item.duration_seconds = Some(1000);
    item.progress_seconds = progress;
    item
}

#[test]
fn test_next_episode_crosses_seasons_and_stops_at_the_end() {
    assert_eq!(next_episode(&show(), 1, 1), Some((1, 2)));
    assert_eq!(next_episode(&show(), 1, 2), Some((2, 1)));
    assert_eq!(next_episode(&show(), 2, 1), None);
}

#[test]
fn test_is_finished_at_ninety_percent() {
    assert!(!is_finished(&watched(1, 1, 899)));
    assert!(is_finished(&watched(1, 1, 900)));
}

#[test]
fn test_finished_movie_leaves_continue_watching() {
    let mut movie = watched(0, 0, 950);
    movie.stype = 1;
    assert!(continue_card(&movie).is_none());
}

#[test]
fn test_resume_point() {
    let resume = |item: WatchHistoryItem, season, episode| {
        let mut history = HistoryManager::default();
        history.recent.push(item);
        resume_point(
            &history,
            ProviderKind::MovieBox,
            "42",
            &show(),
            season,
            episode,
        )
    };
    // Half watched: stay. Finished: move on. Explicit other episode: respect it.
    assert_eq!(resume(watched(1, 1, 500), 0, 0), (1, 1));
    assert_eq!(resume(watched(1, 2, 950), 0, 0), (2, 1));
    assert_eq!(resume(watched(1, 2, 950), 1, 1), (1, 1));
}

#[test]
fn test_redact_strips_paths_tokens_and_credentials() {
    assert_eq!(
        redact("request for (https://u:p@a.com/x?token=s): timeout"),
        "request for (https://a.com): timeout"
    );
    assert_eq!(
        redact("http://a.com/1 and http://b.com:8080/2"),
        "http://a.com and http://b.com:8080"
    );
    assert_eq!(redact("no links here"), "no links here");
}

#[test]
fn test_guarded_returns_value_and_contains_panics() {
    assert_eq!(guarded("test", || 7).ok(), Some(7));
    assert!(guarded("test", || -> u8 { panic!("expected") }).is_err());
}
