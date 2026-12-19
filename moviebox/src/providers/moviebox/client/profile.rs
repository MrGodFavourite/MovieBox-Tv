use crate::providers::moviebox::crypto::{
    DEFAULT_LANG, SignedHeaderOptions, WITHHELD_FORWARDED_FOR,
};
use super::helpers::is_resource_position_path;
use std::time::{Duration, Instant};

const FALLBACK_REGIONS: &[&str] = &["US", "SG", "GB"];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum RequestProfile {
    Classic,
    Extended,
    RegionFallback,
    Withheld,
}

impl RequestProfile {
    pub(super) fn label(self) -> &'static str {
        match self {
            Self::Classic => "Classic",
            Self::Extended => "Extended",
            Self::RegionFallback => "region-fallback",
            Self::Withheld => "withheld",
        }
    }
}

#[derive(Debug, Clone)]
pub(super) struct RequestHeaderOverrides {
    pub(super) profile: RequestProfile,
    pub(super) forwarded_for: String,
    pub(super) withhold_carrier: bool,
    pub(super) region: String,
    pub(super) send_region_header: bool,
    pub(super) extended_headers: bool,
}

impl RequestHeaderOverrides {
    pub(super) fn baseline(spoofed_ip: &str, region: &str, extended_compat: bool) -> Self {
        Self {
            profile: if extended_compat {
                RequestProfile::Extended
            } else {
                RequestProfile::Classic
            },
            forwarded_for: spoofed_ip.to_string(),
            withhold_carrier: false,
            region: region.to_string(),
            send_region_header: extended_compat,
            extended_headers: extended_compat,
        }
    }

    pub(super) fn region_fallback(spoofed_ip: &str, region: &str, extended_compat: bool) -> Self {
        Self {
            profile: RequestProfile::RegionFallback,
            forwarded_for: spoofed_ip.to_string(),
            withhold_carrier: false,
            region: region.to_string(),
            send_region_header: true,
            extended_headers: extended_compat,
        }
    }

    pub(super) fn withheld(path_and_query: &str, region: &str, extended_compat: bool) -> Self {
        Self {
            profile: RequestProfile::Withheld,
            forwarded_for: WITHHELD_FORWARDED_FOR.to_string(),
            withhold_carrier: !is_resource_position_path(path_and_query),
            region: region.to_string(),
            send_region_header: extended_compat,
            extended_headers: extended_compat,
        }
    }

    pub(super) fn as_signed_options(&self) -> SignedHeaderOptions<'_> {
        SignedHeaderOptions {
            forwarded_for: &self.forwarded_for,
            viewer_address: None,
            withhold_carrier: self.withhold_carrier,
            region: &self.region,
            lang: DEFAULT_LANG,
            send_region_header: self.send_region_header,
            extended_headers: self.extended_headers,
        }
    }
}

#[derive(Debug, Default)]
pub(super) struct EscalationState {
    region_fallback_idx: Option<usize>,
    prefer_withheld: bool,
    expires_at: Option<Instant>,
}

impl EscalationState {
    fn clear_if_expired(&mut self, now: Instant) {
        if self.expires_at.is_some_and(|exp| now >= exp) {
            self.reset();
        }
    }

    pub(super) fn reset(&mut self) {
        self.region_fallback_idx = None;
        self.prefer_withheld = false;
        self.expires_at = None;
    }

    pub(super) fn next_fallback_region(&mut self, current_region: &str, now: Instant, ttl: Duration) -> Option<&'static str> {
        self.clear_if_expired(now);
        let start = match self.region_fallback_idx {
            Some(idx) => idx + 1,
            None => 0,
        };
        for idx in start..FALLBACK_REGIONS.len() {
            let candidate = FALLBACK_REGIONS[idx];
            if !candidate.eq_ignore_ascii_case(current_region) {
                self.region_fallback_idx = Some(idx);
                self.expires_at = Some(now + ttl);
                return Some(candidate);
            }
        }
        None
    }

    pub(super) fn active_fallback_region(&mut self, now: Instant) -> Option<&'static str> {
        self.clear_if_expired(now);
        self.region_fallback_idx
            .and_then(|idx| FALLBACK_REGIONS.get(idx).copied())
    }

    pub(super) fn mark_withheld(&mut self, now: Instant, ttl: Duration) {
        self.prefer_withheld = true;
        self.expires_at = Some(now + ttl);
    }
}

#[derive(Debug, Clone)]
pub struct SelfTestStep {
    pub name: &'static str,
    pub passed: bool,
    pub elapsed_ms: u128,
    pub detail: String,
}

#[derive(Debug, Clone)]
pub struct SelfTestReport {
    pub mode: &'static str,
    pub region: String,
    pub steps: Vec<SelfTestStep>,
}

impl SelfTestReport {
    pub fn all_passed(&self) -> bool {
        self.steps.iter().all(|s| s.passed)
    }

    pub fn format_text(&self) -> String {
        let mut out = String::new();
        out.push_str(&format!(
            "MovieBox Self-Test (mode: {}, region: {})\n",
            self.mode, self.region
        ));
        for step in &self.steps {
            let status = if step.passed { "PASS" } else { "FAIL" };
            out.push_str(&format!(
                "[{}] {} ({} ms) - {}\n",
                status, step.name, step.elapsed_ms, step.detail
            ));
        }
        out.push_str(&format!(
            "Overall: {}\n",
            if self.all_passed() { "PASS" } else { "FAIL" }
        ));
        out
    }
}
