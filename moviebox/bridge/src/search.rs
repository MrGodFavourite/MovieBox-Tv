use super::*;

pub(super) fn execute_search_json(provider: &str, query: &str, page: usize, force_refresh: bool) -> String {
    let bridge = match bridge() {
        Ok(b) => b,
        Err(err) => return error_json(err),
    };
    let trimmed = query.trim();
    if trimmed.eq_ignore_ascii_case("/favorites") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/favorites",
            "page": 1,
            "exhausted": true,
            "results": favorite_cards(),
        })
        .to_string();
    }
    if trimmed.eq_ignore_ascii_case("/history") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/history",
            "page": 1,
            "exhausted": true,
            "results": history_cards(),
        })
        .to_string();
    }

    if trimmed.eq_ignore_ascii_case("/continue") {
        return json!({
            "ok": true,
            "provider": provider,
            "query": "/continue",
            "page": 1,
            "exhausted": true,
            "results": continue_cards(),
        })
        .to_string();
    }

    let provider_kind = ProviderKind::parse(provider).unwrap_or(ProviderKind::MovieBox);
    match bridge.runtime.block_on(moviebox_tui::search::search(
        &bridge.service,
        provider_kind,
        trimmed,
        page,
        force_refresh,
    )) {
        Ok(search_page) => {
            let response = BridgeSearchResponse::from(search_page);
            serde_json::to_string(&response).unwrap_or_else(|e| error_json(e.to_string()))
        }
        Err(err) => error_json(err),
    }
}
