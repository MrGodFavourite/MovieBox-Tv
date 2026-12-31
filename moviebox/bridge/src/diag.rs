//! Bridge logging. Log operations, outcomes and timings; never queries, titles or full URLs.

use super::*;

/// Calls slower than this are logged even at the default level.
const SLOW_CALL_MS: u128 = 5_000;

thread_local! {
    static CURRENT_OP: Cell<&'static str> = const { Cell::new("startup") };
}

/// Cuts every URL in `message` down to scheme and host, so tokens never reach the log.
pub(super) fn redact(message: &str) -> String {
    let mut out = String::with_capacity(message.len());
    let mut rest = message;
    while let Some(mark) = rest.find("://") {
        let start = rest[..mark]
            .rfind(|c: char| !(c.is_ascii_alphanumeric() || "+-.".contains(c)))
            .map_or(0, |i| i + rest[i..].chars().next().map_or(1, char::len_utf8));
        let end = rest[mark..]
            .find(|c: char| c.is_whitespace() || ")\"'<>,".contains(c))
            .map_or(rest.len(), |i| mark + i);
        out.push_str(&rest[..start]);
        out.push_str(&moviebox_tui::logging::sanitize_url(&rest[start..end]));
        rest = &rest[end..];
    }
    out.push_str(rest);
    out
}

pub(super) fn log_failure(message: &str) {
    let op = CURRENT_OP.get();
    log::warn!(target: "bridge", "{op} failed: {}", redact(message));
}

pub(super) fn install_panic_hook() {
    std::panic::set_hook(Box::new(|info| {
        log::error!(target: "panic", "{}", redact(&info.to_string()));
    }));
}

/// Runs one JNI call: a panic never crosses into Java, and crashes and slow calls are logged.
pub(super) fn guarded<T>(op: &'static str, call: impl FnOnce() -> T) -> std::thread::Result<T> {
    // Left set after the call, so the reply for a panic is logged under the same operation.
    CURRENT_OP.set(op);
    let started = Instant::now();
    let result = panic::catch_unwind(AssertUnwindSafe(call));
    let ms = started.elapsed().as_millis();
    if result.is_err() {
        log::error!(target: "bridge", "{op} panicked after {ms} ms");
    } else if ms >= SLOW_CALL_MS {
        log::warn!(target: "bridge", "{op} slow: {ms} ms");
    } else {
        log::debug!(target: "bridge", "{op} done in {ms} ms");
    }
    result
}
