mod helpers;
mod profile;

pub use profile::{SelfTestReport, SelfTestStep};
use helpers::{are_links_withheld, is_cacheable_play_info, is_safe_method, limits_streams_by_location};
use profile::{EscalationState, RequestHeaderOverrides};

use crate::providers::moviebox::crypto::{DEFAULT_REGION, build_signed_headers_with_options};
use crate::providers::moviebox::session::{
    MovieBoxSession, clear_persisted_session, load_persisted_session, save_session,
};
use reqwest::Response;
use serde_json::Value;
use std::collections::HashMap;
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

pub const CLASSIC_HOST_POOL: &[&str] = &[
    "https://api6.aoneroom.com",
    "https://api5.aoneroom.com",
    "https://api4.aoneroom.com",
    "https://api4sg.aoneroom.com",
    "https://api3.aoneroom.com",
    "https://api6sg.aoneroom.com",
    "https://api.inmoviebox.com",
];

pub const EXTENDED_EXTRA_HOST: &str = "https://apig.inmoviebox.com";

const HOST_FAILURE_COOLDOWN: Duration = Duration::from_secs(60);
const RETRY_STATUS_CODES: &[u16] = &[406, 407, 429, 500, 502, 503, 504];
const REGION_BLOCK_MESSAGE: &str = "Service not available in current region";
const REQUEST_DEADLINE: Duration = Duration::from_secs(15);
const ESCALATION_STATE_TTL: Duration = Duration::from_secs(5 * 60);
const ESCALATION_MAX_HOSTS: usize = 3;
const RESPONSE_BODY_CAP_BYTES: usize = 16 * 1024 * 1024;
const ERROR_BODY_CAP_BYTES: usize = 64 * 1024;
const UGC_SUBJECT_CACHE_CAPACITY: usize = 64;
const PLAY_INFO_CACHE_CAPACITY: usize = 32;
const PLAY_INFO_CACHE_TTL: Duration = Duration::from_secs(2 * 60);

#[derive(thiserror::Error, Debug)]
pub enum ScraperError {
    #[error("Reqwest error: {0}")]
    Reqwest(#[from] reqwest::Error),
    #[error("API error status: {0}")]
    ApiStatus(u16),
    #[error("All hosts exhausted")]
    HostsExhausted,
    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("Missing expected token")]
    MissingToken,
}

#[derive(Clone)]
pub struct MovieBoxClient {
    client: reqwest::Client,
    session: Arc<RwLock<Option<MovieBoxSession>>>,
    init_lock: Arc<tokio::sync::Mutex<()>>,
    active_base_idx: Arc<AtomicUsize>,
    user_agent: String,
    client_info: String,
    spoofed_ip: String,
    base_region: Arc<RwLock<String>>,
    extended_compat: Arc<AtomicBool>,
    escalation: Arc<Mutex<EscalationState>>,
    escalation_ttl: Duration,
    request_deadline: Duration,
    custom_hosts: Option<Arc<Vec<String>>>,
    host_cooldowns: Arc<Mutex<HashMap<String, Instant>>>,
    ugc_uploads_cache: Arc<Mutex<lru::LruCache<String, Value>>>,
    play_info_cache: Arc<Mutex<lru::LruCache<String, (Instant, Value)>>>,
}

impl Default for MovieBoxClient {
    fn default() -> Self {
        Self::new()
    }
}

impl MovieBoxClient {
    pub fn new() -> Self {
        let cfg = crate::config::load();
        let initial_region = crate::config::resolved_moviebox_region(cfg.moviebox_region.as_deref());
        Self::build_internal(
            initial_region,
            cfg.moviebox_extended_compat,
            None,
            REQUEST_DEADLINE,
            ESCALATION_STATE_TTL,
        )
    }

    pub fn with_hosts_and_options(
        hosts: Vec<String>,
        extended_compat: bool,
        request_deadline: Duration,
        escalation_ttl: Duration,
    ) -> Self {
        Self::build_internal(
            DEFAULT_REGION.to_string(),
            extended_compat,
            Some(hosts),
            request_deadline,
            escalation_ttl,
        )
    }

    fn build_internal(
        initial_region: String,
        extended_compat: bool,
        custom_hosts: Option<Vec<String>>,
        request_deadline: Duration,
        escalation_ttl: Duration,
    ) -> Self {
        let client = crate::net::build_http_client(|| {
            crate::net::http_client_builder()
                .redirect(reqwest::redirect::Policy::none())
                .timeout(Duration::from_secs(12))
                .connect_timeout(Duration::from_secs(3))
                .tcp_keepalive(Duration::from_secs(30))
                .pool_idle_timeout(Duration::from_secs(90))
                .pool_max_idle_per_host(4)
        });

        let (user_agent, client_info) =
            crate::providers::moviebox::crypto::generate_client_info_and_ua_for_region(
                &initial_region,
            );
        let spoofed_ip = crate::providers::moviebox::crypto::random_spoofed_ip();
        let ugc_cap = NonZeroUsize::new(UGC_SUBJECT_CACHE_CAPACITY).unwrap_or(NonZeroUsize::MIN);
        let play_info_cap =
            NonZeroUsize::new(PLAY_INFO_CACHE_CAPACITY).unwrap_or(NonZeroUsize::MIN);

        Self {
            client,
            session: Arc::new(RwLock::new(None)),
            init_lock: Arc::new(tokio::sync::Mutex::new(())),
            active_base_idx: Arc::new(AtomicUsize::new(0)),
            user_agent,
            client_info,
            spoofed_ip,
            base_region: Arc::new(RwLock::new(initial_region)),
            extended_compat: Arc::new(AtomicBool::new(extended_compat)),
            escalation: Arc::new(Mutex::new(EscalationState::default())),
            escalation_ttl,
            request_deadline,
            custom_hosts: custom_hosts.map(Arc::new),
            host_cooldowns: Arc::new(Mutex::new(HashMap::new())),
            ugc_uploads_cache: Arc::new(Mutex::new(lru::LruCache::new(ugc_cap))),
            play_info_cache: Arc::new(Mutex::new(lru::LruCache::new(play_info_cap))),
        }
    }

    pub fn http_client(&self) -> &reqwest::Client {
        &self.client
    }

    pub fn user_agent(&self) -> &str {
        &self.user_agent
    }

    pub fn is_extended_compat(&self) -> bool {
        self.extended_compat.load(Ordering::Relaxed)
    }

    pub fn set_extended_compat(&self, enabled: bool) {
        self.extended_compat.store(enabled, Ordering::Relaxed);
        self.clear_play_info_cache();
        self.reset_escalation();
    }

    pub fn active_region(&self) -> String {
        if let Some(fallback) = self
            .escalation
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .active_fallback_region(Instant::now())
        {
            return fallback.to_string();
        }
        self.base_region
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    pub fn reset_escalation(&self) {
        self.escalation
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .reset();
    }

    pub fn is_region_escalated(&self) -> bool {
        self.escalation
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .active_fallback_region(Instant::now())
            .is_some()
    }

    fn host_pool(&self) -> Vec<String> {
        if let Some(custom) = &self.custom_hosts {
            return (**custom).clone();
        }
        let mut hosts: Vec<String> = CLASSIC_HOST_POOL.iter().map(|s| (*s).to_string()).collect();
        if self.is_extended_compat() {
            hosts.push(EXTENDED_EXTRA_HOST.to_string());
        }
        hosts
    }

    fn mark_host_unhealthy(&self, host: &str) {
        self.host_cooldowns
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(host.to_string(), Instant::now() + HOST_FAILURE_COOLDOWN);
    }

    fn clear_host_cooldown(&self, host: &str) {
        self.host_cooldowns
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(host);
    }

    fn ordered_hosts(&self, max_hosts: Option<usize>) -> Vec<(usize, String)> {
        let pool = self.host_pool();
        if pool.is_empty() {
            return Vec::new();
        }
        let start_idx = self.active_base_idx.load(Ordering::Relaxed) % pool.len();
        let now = Instant::now();
        let cooldowns = self
            .host_cooldowns
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let mut healthy = Vec::with_capacity(pool.len());
        let mut cooling = Vec::new();
        for offset in 0..pool.len() {
            let idx = (start_idx + offset) % pool.len();
            let host = &pool[idx];
            if cooldowns.get(host).is_some_and(|&until| now < until) {
                cooling.push((idx, host.clone()));
            } else {
                healthy.push((idx, host.clone()));
            }
        }
        healthy.extend(cooling);
        if let Some(limit) = max_hosts {
            healthy.truncate(limit);
        }
        healthy
    }

    pub(crate) fn cached_ugc_upload(&self, subject_id: &str) -> Option<Value> {
        let mut cache = self
            .ugc_uploads_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        cache.get(subject_id).cloned()
    }

    pub(crate) fn cache_ugc_upload(&self, subject_id: &str, upload: Value) {
        let mut cache = self
            .ugc_uploads_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        cache.put(subject_id.to_string(), upload);
    }

    fn play_info_cache_full_key(&self, base_key: &str) -> String {
        let token_prefix = self
            .session
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .map(|s| {
                s.token.chars().take(12).collect::<String>()
            })
            .unwrap_or_else(|| "anon".to_string());
        let mode = if self.is_extended_compat() {
            "ext"
        } else {
            "classic"
        };
        let region = self.active_region();
        format!("{token_prefix}:{mode}:{region}:{base_key}")
    }

    pub(crate) fn cached_play_info(&self, key: &str) -> Option<Value> {
        let full_key = self.play_info_cache_full_key(key);
        let mut cache = self
            .play_info_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some((stored_at, val)) = cache.get(&full_key) {
            if stored_at.elapsed() < PLAY_INFO_CACHE_TTL {
                return Some(val.clone());
            }
            cache.pop(&full_key);
        }
        None
    }

    pub(crate) fn cache_play_info(&self, key: &str, payload: Value) {
        if !is_cacheable_play_info(&payload) {
            return;
        }
        let full_key = self.play_info_cache_full_key(key);
        let mut cache = self
            .play_info_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        cache.put(full_key, (Instant::now(), payload));
    }

    pub(crate) fn clear_play_info_cache(&self) {
        self.play_info_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
    }

    pub async fn init(&self) -> Result<(), ScraperError> {
        self.ensure_session().await.map(|_| ())
    }

    pub async fn ensure_session(&self) -> Result<String, ScraperError> {
        if let Some(session) = self
            .session
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            if session.is_valid() {
                return Ok(session.token.clone());
            }
        }

        if self.custom_hosts.is_none()
            && let Some(persisted) = load_persisted_session()
            && persisted.is_valid()
        {
            let mut write_guard = self.session.write().unwrap_or_else(|e| e.into_inner());
            *write_guard = Some(persisted.clone());
            return Ok(persisted.token);
        }

        let _guard = self.init_lock.lock().await;

        if let Some(session) = self
            .session
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
        {
            if session.is_valid() {
                return Ok(session.token.clone());
            }
        }

        let session = self.fetch_fresh_session().await?;
        let token = session.token.clone();

        let mut write_guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        *write_guard = Some(session.clone());
        drop(write_guard);
        if self.custom_hosts.is_none() {
            save_session(&session);
        }

        Ok(token)
    }

    async fn fetch_fresh_session(&self) -> Result<MovieBoxSession, ScraperError> {
        let path = "/wefeed-mobile-bff/user-api/visitor-login";
        let body_str = "{}";
        let deadline = Instant::now() + self.request_deadline;
        let overrides = self.baseline_overrides();
        let val = self
            .request_hosts_with_options("POST", path, Some(body_str), None, &overrides, deadline, None)
            .await?;

        let token = val
            .get("token")
            .and_then(|t| t.as_str())
            .filter(|t| !t.trim().is_empty())
            .ok_or(ScraperError::MissingToken)?;

        let explicit_uid = val.get("uid").or_else(|| val.get("userId")).and_then(|v| {
            v.as_str()
                .map(|s| s.to_string())
                .or_else(|| v.as_i64().map(|n| n.to_string()))
        });

        Ok(MovieBoxSession::from_token_and_payload(
            token.to_string(),
            explicit_uid,
        ))
    }

    pub fn invalidate_session(&self) {
        let mut write_guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        *write_guard = None;
        drop(write_guard);
        self.clear_play_info_cache();
        self.reset_escalation();
        if self.custom_hosts.is_none() {
            clear_persisted_session();
        }
    }

    fn invalidate_if_matches(&self, sent_token: &str) {
        let mut write_guard = self.session.write().unwrap_or_else(|e| e.into_inner());
        let still_current = write_guard.as_ref().is_some_and(|s| s.token == sent_token);
        if still_current {
            *write_guard = None;
        }
        drop(write_guard);
        if still_current {
            self.clear_play_info_cache();
            self.reset_escalation();
            if self.custom_hosts.is_none() {
                clear_persisted_session();
            }
        }
    }

    pub fn has_session(&self) -> bool {
        self.session
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .is_some()
    }

    async fn absorb_x_user(&self, headers: &reqwest::header::HeaderMap) {
        let Some(x_user_val) = headers.get("x-user") else {
            return;
        };
        let Ok(x_user_str) = x_user_val.to_str() else {
            return;
        };
        let Ok(json): Result<Value, _> = serde_json::from_str(x_user_str) else {
            return;
        };
        let Some(token) = json.get("token").and_then(|t| t.as_str()) else {
            return;
        };
        if !token.is_empty() {
            {
                let guard = self.session.read().unwrap_or_else(|e| e.into_inner());
                if guard.as_ref().is_some_and(|s| s.token == token) {
                    return;
                }
            }
            let uid = json
                .get("uid")
                .or_else(|| json.get("userId"))
                .and_then(|v| {
                    v.as_str()
                        .map(|s| s.to_string())
                        .or_else(|| v.as_i64().map(|n| n.to_string()))
                });
            let session = MovieBoxSession::from_token_and_payload(token.to_string(), uid);
            let mut write_guard = self.session.write().unwrap_or_else(|e| e.into_inner());
            let stale = match (&*write_guard, session.expires_at) {
                (Some(current), Some(new_exp)) => {
                    current.expires_at.is_some_and(|cur| new_exp < cur)
                }
                _ => false,
            };
            if stale {
                return;
            }
            *write_guard = Some(session.clone());
            drop(write_guard);
            if self.custom_hosts.is_none() {
                save_session(&session);
            }
        }
    }

    fn baseline_overrides(&self) -> RequestHeaderOverrides {
        let extended = self.is_extended_compat();
        let now = Instant::now();
        let active_fallback = self
            .escalation
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .active_fallback_region(now);
        if let Some(fallback_region) = active_fallback {
            RequestHeaderOverrides::region_fallback(&self.spoofed_ip, fallback_region, extended)
        } else {
            let region = self
                .base_region
                .read()
                .unwrap_or_else(|e| e.into_inner())
                .clone();
            RequestHeaderOverrides::baseline(&self.spoofed_ip, &region, extended)
        }
    }

    pub async fn get(&self, path_and_query: &str) -> Result<Value, ScraperError> {
        self.request("GET", path_and_query, None).await
    }

    pub async fn post(&self, path_and_query: &str, body: &Value) -> Result<Value, ScraperError> {
        let body_str = serde_json::to_string(body)?;
        self.request("POST", path_and_query, Some(&body_str)).await
    }

    async fn request(
        &self,
        method: &str,
        path_and_query: &str,
        body: Option<&str>,
    ) -> Result<Value, ScraperError> {
        let token = self.ensure_session().await?;

        match self
            .dispatch_request(method, path_and_query, body, Some(&token))
            .await
        {
            Err(ScraperError::ApiStatus(401 | 403)) => {
                self.invalidate_if_matches(&token);
                let fresh_token = self.ensure_session().await?;
                self.dispatch_request(method, path_and_query, body, Some(&fresh_token))
                    .await
            }
            result => result,
        }
    }

    async fn dispatch_request(
        &self,
        method: &str,
        path_and_query: &str,
        body: Option<&str>,
        auth_token: Option<&str>,
    ) -> Result<Value, ScraperError> {
        let deadline = Instant::now() + self.request_deadline;

        // Step 1: Baseline Classic (or Extended if user opted in), or active TTL-bounded region fallback.
        let baseline = self.baseline_overrides();
        let data = self
            .request_hosts_with_options(
                method,
                path_and_query,
                body,
                auth_token,
                &baseline,
                deadline,
                None,
            )
            .await?;

        // Step 3: Only if links came back withheld/empty on a stream/resource endpoint, try ONE
        // location-withheld profile capped at ESCALATION_MAX_HOSTS within the remaining deadline.
        if is_safe_method(method)
            && limits_streams_by_location(path_and_query)
            && are_links_withheld(path_and_query, &data)
            && Instant::now() < deadline
        {
            let region = self.active_region();
            let withheld = RequestHeaderOverrides::withheld(
                path_and_query,
                &region,
                self.is_extended_compat(),
            );
            log::info!(
                "moviebox: links withheld on baseline, escalating once with withheld profile"
            );
            match self
                .request_hosts_with_options(
                    method,
                    path_and_query,
                    body,
                    auth_token,
                    &withheld,
                    deadline,
                    Some(ESCALATION_MAX_HOSTS),
                )
                .await
            {
                Ok(escalated) if !are_links_withheld(path_and_query, &escalated) => {
                    self.escalation
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .mark_withheld(Instant::now(), self.escalation_ttl);
                    return Ok(escalated);
                }
                Ok(_) | Err(_) => {}
            }
        }

        Ok(data)
    }

    async fn send_single_host(
        &self,
        method: &str,
        url: &str,
        body: Option<&str>,
        auth_token: Option<&str>,
        overrides: &RequestHeaderOverrides,
        remaining: Duration,
    ) -> Result<Response, reqwest::Error> {
        let headers = build_signed_headers_with_options(
            method,
            url,
            body,
            auth_token,
            &self.user_agent,
            &self.client_info,
            overrides.as_signed_options(),
        );

        let mut builder = match method {
            "POST" => self.client.post(url),
            _ => self.client.get(url),
        };
        builder = builder.headers(headers).timeout(remaining.min(Duration::from_secs(12)));
        if let Some(b) = body {
            builder = builder.body(b.to_string());
        }
        builder.send().await
    }

    #[allow(clippy::too_many_arguments)]
    async fn request_hosts_with_options(
        &self,
        method: &str,
        path_and_query: &str,
        body: Option<&str>,
        auth_token: Option<&str>,
        overrides: &RequestHeaderOverrides,
        deadline: Instant,
        max_hosts: Option<usize>,
    ) -> Result<Value, ScraperError> {
        let host_order = self.ordered_hosts(max_hosts);
        let pool_len = self.host_pool().len().max(1);
        let mut backoff_ms: u64 = 50;
        let mut region_fallback_used = false;

        for (i, (idx, base)) in host_order.into_iter().enumerate() {
            let now = Instant::now();
            if now >= deadline {
                log::warn!("moviebox: request deadline exceeded before host {idx}");
                return Err(ScraperError::HostsExhausted);
            }
            if i > 0 {
                let sleep_dur = Duration::from_millis(backoff_ms).min(deadline.saturating_duration_since(now));
                if !sleep_dur.is_zero() {
                    tokio::time::sleep(sleep_dur).await;
                }
                backoff_ms = 50;
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(ScraperError::HostsExhausted);
            }

            let url = format!("{base}{path_and_query}");
            let started = Instant::now();

            match self
                .send_single_host(method, &url, body, auth_token, overrides, remaining)
                .await
            {
                Ok(resp) => {
                    let elapsed_ms = started.elapsed().as_millis();
                    self.absorb_x_user(resp.headers()).await;
                    let status = resp.status().as_u16();
                    log::info!(
                        "moviebox req host_idx={idx} profile={} status={status} ms={elapsed_ms} region={}",
                        overrides.profile.label(),
                        overrides.region
                    );

                    if resp.status().is_redirection() {
                        self.active_base_idx
                            .store((idx + 1) % pool_len, Ordering::Relaxed);
                        continue;
                    }

                    if status == 403 {
                        let resp_body =
                            crate::net::read_capped_text(resp, ERROR_BODY_CAP_BYTES)
                                .await
                                .unwrap_or_default();
                        if resp_body.contains(REGION_BLOCK_MESSAGE) && !region_fallback_used {
                            region_fallback_used = true;
                            let next_region = self
                                .escalation
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .next_fallback_region(
                                    &overrides.region,
                                    Instant::now(),
                                    self.escalation_ttl,
                                );
                            if let Some(fallback_region) = next_region {
                                let rem = deadline.saturating_duration_since(Instant::now());
                                if !rem.is_zero() {
                                    let retry_overrides = RequestHeaderOverrides::region_fallback(
                                        &self.spoofed_ip,
                                        fallback_region,
                                        self.is_extended_compat(),
                                    );
                                    let retry_started = Instant::now();
                                    if let Ok(retry_resp) = self
                                        .send_single_host(
                                            method,
                                            &url,
                                            body,
                                            auth_token,
                                            &retry_overrides,
                                            rem,
                                        )
                                        .await
                                    {
                                        let retry_status = retry_resp.status().as_u16();
                                        log::info!(
                                            "moviebox req host_idx={idx} profile={} status={retry_status} ms={} region={fallback_region}",
                                            retry_overrides.profile.label(),
                                            retry_started.elapsed().as_millis()
                                        );
                                        self.absorb_x_user(retry_resp.headers()).await;
                                        if retry_resp.status().is_success() {
                                            self.active_base_idx.store(idx, Ordering::Relaxed);
                                            self.clear_host_cooldown(&base);
                                            if let Ok(val) = self.parse_response(retry_resp).await {
                                                return Ok(val);
                                            }
                                        }
                                    }
                                }
                            }
                            self.active_base_idx
                                .store((idx + 1) % pool_len, Ordering::Relaxed);
                            continue;
                        }
                        return Err(ScraperError::ApiStatus(403));
                    }

                    if RETRY_STATUS_CODES.contains(&status) {
                        self.mark_host_unhealthy(&base);
                        self.active_base_idx
                            .store((idx + 1) % pool_len, Ordering::Relaxed);
                        if status == 429 {
                            backoff_ms = resp
                                .headers()
                                .get(reqwest::header::RETRY_AFTER)
                                .and_then(|v| v.to_str().ok())
                                .and_then(|v| v.parse::<u64>().ok())
                                .map(|secs| secs.saturating_mul(1000).min(3000))
                                .unwrap_or(400);
                        }
                        continue;
                    }

                    self.active_base_idx.store(idx, Ordering::Relaxed);

                    match self.parse_response(resp).await {
                        Ok(val) => {
                            self.clear_host_cooldown(&base);
                            return Ok(val);
                        }
                        Err(e @ ScraperError::ApiStatus(code)) => {
                            log::warn!(
                                "moviebox host {idx} returned terminal status {code}: {}",
                                crate::logging::sanitize_url(&url)
                            );
                            return Err(e);
                        }
                        Err(error) => {
                            log::warn!(
                                "moviebox host {idx} parse failed: {error} [{}]",
                                crate::logging::sanitize_url(&url)
                            );
                            continue;
                        }
                    }
                }
                Err(error) => {
                    let elapsed_ms = started.elapsed().as_millis();
                    log::info!(
                        "moviebox req host_idx={idx} profile={} status=ERR ms={elapsed_ms} region={}",
                        overrides.profile.label(),
                        overrides.region
                    );
                    log::warn!(
                        "moviebox host {idx} request failed: {error} [{}]",
                        crate::logging::sanitize_url(&url)
                    );
                    self.mark_host_unhealthy(&base);
                    self.active_base_idx
                        .store((idx + 1) % pool_len, Ordering::Relaxed);
                    continue;
                }
            }
        }

        log::error!("moviebox: all hosts exhausted for [redacted]");
        Err(ScraperError::HostsExhausted)
    }

    async fn parse_response(&self, resp: Response) -> Result<Value, ScraperError> {
        let status = resp.status();
        if !status.is_success() {
            return Err(ScraperError::ApiStatus(status.as_u16()));
        }

        let raw_text = match crate::net::read_capped_text(resp, RESPONSE_BODY_CAP_BYTES).await {
            Ok(t) => t,
            Err(e) => {
                log::warn!("moviebox response read failed: {e}");
                return Err(ScraperError::HostsExhausted);
            }
        };

        if raw_text.trim().eq_ignore_ascii_case("ok") {
            return Ok(serde_json::json!({ "ok": true }));
        }

        let body_val: Value =
            match tokio::task::spawn_blocking(move || serde_json::from_str(&raw_text)).await {
                Ok(Ok(v)) => v,
                Ok(Err(e)) => return Err(ScraperError::Json(e)),
                Err(_) => {
                    return Err(ScraperError::HostsExhausted);
                }
            };

        if let Some(code) = body_val
            .get("code")
            .and_then(|c| c.as_u64().or_else(|| c.as_str().and_then(|s| s.parse().ok())))
        {
            if code == 401 || code == 403 {
                return Err(ScraperError::ApiStatus(code as u16));
            }
        }

        if let Some(data) = body_val.get("data") {
            Ok(data.clone())
        } else {
            Ok(body_val)
        }
    }

    pub async fn run_self_test(&self) -> SelfTestReport {
        let mode = if self.is_extended_compat() {
            "Extended"
        } else {
            "Classic"
        };
        let region = self.active_region();
        let mut steps = Vec::new();

        // Step 1: visitor-login
        let t0 = Instant::now();
        let login_ok = match self.fetch_fresh_session().await {
            Ok(sess) => {
                let mut guard = self.session.write().unwrap_or_else(|e| e.into_inner());
                *guard = Some(sess);
                steps.push(SelfTestStep {
                    name: "visitor-login",
                    passed: true,
                    elapsed_ms: t0.elapsed().as_millis(),
                    detail: format!(
                        "host_idx={} ok",
                        self.active_base_idx.load(Ordering::Relaxed)
                    ),
                });
                true
            }
            Err(e) => {
                steps.push(SelfTestStep {
                    name: "visitor-login",
                    passed: false,
                    elapsed_ms: t0.elapsed().as_millis(),
                    detail: format!(
                        "host_idx={} error={e}",
                        self.active_base_idx.load(Ordering::Relaxed)
                    ),
                });
                false
            }
        };

        if !login_ok {
            return SelfTestReport {
                mode,
                region,
                steps,
            };
        }

        // Step 2: search "avatar"
        let t1 = Instant::now();
        let first_subject: Option<(String, usize, usize)> = match self.search("avatar", 1).await {
            Ok(json) => {
                let items = crate::providers::moviebox::adapt::moviebox_search_json_to_catalog(
                    &json,
                );
                if let Some(first) = items.first() {
                    let (se, ep) = if first.media_type
                        == crate::providers::models::MediaType::Series
                    {
                        (1, 1)
                    } else {
                        (0, 0)
                    };
                    steps.push(SelfTestStep {
                        name: "search \"avatar\"",
                        passed: true,
                        elapsed_ms: t1.elapsed().as_millis(),
                        detail: format!("{} results (first: {})", items.len(), first.title),
                    });
                    Some((first.id.value.clone(), se, ep))
                } else {
                    steps.push(SelfTestStep {
                        name: "search \"avatar\"",
                        passed: false,
                        elapsed_ms: t1.elapsed().as_millis(),
                        detail: "0 results returned".to_string(),
                    });
                    None
                }
            }
            Err(e) => {
                steps.push(SelfTestStep {
                    name: "search \"avatar\"",
                    passed: false,
                    elapsed_ms: t1.elapsed().as_millis(),
                    detail: format!(
                        "host_idx={} error={e}",
                        self.active_base_idx.load(Ordering::Relaxed)
                    ),
                });
                None
            }
        };

        let Some((subject_id, season, episode)) = first_subject else {
            return SelfTestReport {
                mode,
                region,
                steps,
            };
        };

        // Step 3: subject details
        let t2 = Instant::now();
        match self.get_details(&subject_id).await {
            Ok(json) => {
                let title = json
                    .get("title")
                    .and_then(Value::as_str)
                    .unwrap_or("unknown");
                steps.push(SelfTestStep {
                    name: "subject details",
                    passed: true,
                    elapsed_ms: t2.elapsed().as_millis(),
                    detail: format!("loaded \"{title}\""),
                });
            }
            Err(e) => {
                steps.push(SelfTestStep {
                    name: "subject details",
                    passed: false,
                    elapsed_ms: t2.elapsed().as_millis(),
                    detail: format!(
                        "host_idx={} error={e}",
                        self.active_base_idx.load(Ordering::Relaxed)
                    ),
                });
            }
        }

        // Step 4: play-info
        let t3 = Instant::now();
        match self.get_play_info(&subject_id, season, episode).await {
            Ok(json) => {
                let releases = crate::providers::moviebox::adapt::moviebox_play_info_json_to_releases(
                    &json,
                    season,
                    episode,
                    self.user_agent(),
                );
                let passed = !releases.is_empty();
                steps.push(SelfTestStep {
                    name: "play-info",
                    passed,
                    elapsed_ms: t3.elapsed().as_millis(),
                    detail: format!("{} stream(s) parsed", releases.len()),
                });
            }
            Err(e) => {
                steps.push(SelfTestStep {
                    name: "play-info",
                    passed: false,
                    elapsed_ms: t3.elapsed().as_millis(),
                    detail: format!(
                        "host_idx={} error={e}",
                        self.active_base_idx.load(Ordering::Relaxed)
                    ),
                });
            }
        }

        SelfTestReport {
            mode,
            region: self.active_region(),
            steps,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn test_client_in_memory_session_reuse() {
        let client = MovieBoxClient::new();
        let session = MovieBoxSession::new(
            "token_123".to_string(),
            Some("u1".to_string()),
            Some(u64::MAX),
        );
        {
            let mut write_guard = client.session.write().unwrap();
            *write_guard = Some(session.clone());
        }

        let token1 = client.ensure_session().await.expect("ensure session 1");
        assert_eq!(token1, "token_123");

        let token2 = client.ensure_session().await.expect("ensure session 2");
        assert_eq!(token2, "token_123");
    }

    #[tokio::test]
    async fn test_client_invalidation_clears_session_and_play_info_cache() {
        let client = MovieBoxClient::new();
        let session = MovieBoxSession::new("token_abc".to_string(), None, Some(u64::MAX));
        {
            let mut write_guard = client.session.write().unwrap();
            *write_guard = Some(session);
        }
        let valid_play_info = json!({
            "streams": [{
                "url": "https://cdn.example.com/movie.mp4",
                "resolutions": "1080"
            }]
        });
        client.cache_play_info("1:0:0", valid_play_info);
        assert!(client.cached_play_info("1:0:0").is_some());

        client.invalidate_session();
        assert!(client.session.read().unwrap().is_none());
        assert!(client.cached_play_info("1:0:0").is_none());
    }

    #[tokio::test]
    async fn test_client_concurrent_session_reuse() {
        let client = MovieBoxClient::new();
        let session = MovieBoxSession::new("concurrent_token".to_string(), None, Some(u64::MAX));
        {
            let mut write_guard = client.session.write().unwrap();
            *write_guard = Some(session);
        }

        let mut handles = Vec::new();
        for _ in 0..10 {
            let c = client.clone();
            handles.push(tokio::spawn(async move { c.ensure_session().await }));
        }

        for h in handles {
            let res = h.await.expect("task join").expect("token result");
            assert_eq!(res, "concurrent_token");
        }
    }

    #[test]
    fn test_host_pool_classic_vs_extended() {
        let classic = MovieBoxClient::build_internal(
            "US".to_string(),
            false,
            None,
            REQUEST_DEADLINE,
            ESCALATION_STATE_TTL,
        );
        let classic_hosts = classic.host_pool();
        assert_eq!(classic_hosts[0], "https://api6.aoneroom.com");
        assert!(!classic_hosts.iter().any(|h| h == EXTENDED_EXTRA_HOST));

        classic.set_extended_compat(true);
        let extended_hosts = classic.host_pool();
        assert_eq!(extended_hosts[0], "https://api6.aoneroom.com");
        assert_eq!(extended_hosts.last().map(String::as_str), Some(EXTENDED_EXTRA_HOST));
    }

    #[test]
    fn test_escalation_region_advances_and_expires() {
        let mut esc = EscalationState::default();
        let t0 = Instant::now();
        let ttl = Duration::from_secs(60);
        assert_eq!(esc.next_fallback_region("US", t0, ttl), Some("SG"));
        assert_eq!(esc.next_fallback_region("SG", t0, ttl), Some("GB"));
        assert_eq!(esc.next_fallback_region("GB", t0, ttl), None);
        assert_eq!(esc.active_fallback_region(t0 + Duration::from_secs(30)), Some("GB"));
        assert_eq!(esc.active_fallback_region(t0 + Duration::from_secs(61)), None);
    }

    #[test]
    fn test_play_info_cache_rejects_throttled_preview_and_placeholder() {
        assert!(!is_cacheable_play_info(&json!({
            "cdnThrottleLevel": 1,
            "streams": [{"url": "https://cdn.example.com/movie.mp4"}]
        })));
        assert!(!is_cacheable_play_info(&json!({
            "streams": [{"url": "https://cdn.example.com/preview/clip.mp4"}]
        })));
        assert!(!is_cacheable_play_info(&json!({
            "streams": [{"url": "https://macdn.aoneroom.com/other/2026/upgrade.mp4"}]
        })));
        assert!(is_cacheable_play_info(&json!({
            "streams": [{"url": "https://cdn.example.com/movie.mp4"}]
        })));
    }
}
