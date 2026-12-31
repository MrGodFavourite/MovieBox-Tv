//! Full JNI bridge exposing MovieBox core directly to Android/Kotlin
//! without a terminal emulator or file-based IPC.

use std::cell::Cell;
use std::panic::{self, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jstring};
use moviebox_tui::badges::extract_nuvio_badges;
use moviebox_tui::config::Config;
use moviebox_tui::favorites::{FavoriteItem, FavoritesManager};
use moviebox_tui::history::{HistoryManager, WatchHistoryItem};
use moviebox_tui::language::format_subtitle_label;
use moviebox_tui::models::{
    BrowsePreset, MediaDetails, ProviderKind, Release, SearchResult, SubjectIdentity,
    SubtitleOption,
};
use moviebox_tui::providers::addons::models::{InstalledAddon, curated_catalog_presets};
use moviebox_tui::providers::models::ResolutionIntent;
use moviebox_tui::search::SearchPage;
use moviebox_tui::service::MovieBoxService;
use serde::Serialize;
use serde_json::{Value, json};

mod cards;
mod details;
mod diag;
mod downloads;
mod ffi;
mod home;
mod playback;
mod runtime;
mod search;
mod settings;

use cards::*;
use details::*;
use diag::*;
use downloads::*;
use home::*;
use playback::*;
use runtime::*;
use search::*;
use settings::*;

#[cfg(test)]
mod tests;
