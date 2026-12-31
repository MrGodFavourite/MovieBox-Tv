use super::*;

pub(super) fn read_jstring(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, String> {
    if value.is_null() {
        return Ok(String::new());
    }
    env.get_string(value)
        .map(|s| s.to_string_lossy().into_owned())
        .map_err(|e| format!("JNI string decode failed: {e}"))
}

pub(super) fn into_jstring(env: &mut JNIEnv<'_>, value: &str) -> jstring {
    env.new_string(value)
        .map(JString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    files_dir: JString<'local>,
    config_dir: JString<'local>,
    data_dir: JString<'local>,
    cache_dir: JString<'local>,
    download_dir: JString<'local>,
    proxy_cache_mb: JString<'local>,
) -> jboolean {
    let Ok(files) = read_jstring(&mut env, &files_dir) else {
        return JNI_FALSE;
    };
    let Ok(config) = read_jstring(&mut env, &config_dir) else {
        return JNI_FALSE;
    };
    let Ok(data) = read_jstring(&mut env, &data_dir) else {
        return JNI_FALSE;
    };
    let Ok(cache) = read_jstring(&mut env, &cache_dir) else {
        return JNI_FALSE;
    };
    let Ok(dl) = read_jstring(&mut env, &download_dir) else {
        return JNI_FALSE;
    };
    let Ok(proxy_mb) = read_jstring(&mut env, &proxy_cache_mb) else {
        return JNI_FALSE;
    };

    let init_ok = guarded("init", || {
        get_or_init_bridge(
            Some(&files),
            Some(&config),
            Some(&data),
            Some(&cache),
            Some(&dl),
            Some(&proxy_mb),
        )
        .is_ok()
    })
    .unwrap_or(false);

    if init_ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeHome<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    tab_id: JString<'local>,
    page: jint,
) -> jstring {
    let provider_str = read_jstring(&mut env, &provider).unwrap_or_default();
    let tab_str = read_jstring(&mut env, &tab_id).unwrap_or_default();
    let page_num = page.max(1) as usize;
    let payload = guarded("home", || {
        execute_home_json(&provider_str, &tab_str, page_num)
    })
    .unwrap_or_else(|_| error_json("Native bridge panicked loading home"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSearch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    query: JString<'local>,
    page: jint,
    force_refresh: jboolean,
) -> jstring {
    let provider_str = match read_jstring(&mut env, &provider) {
        Ok(s) => s,
        Err(err) => return into_jstring(&mut env, &error_json(err)),
    };
    let query_str = match read_jstring(&mut env, &query) {
        Ok(s) => s,
        Err(err) => return into_jstring(&mut env, &error_json(err)),
    };
    let page_num = page.max(1) as usize;
    let refresh = force_refresh != 0;

    let payload = guarded("search", || {
        execute_search_json(&provider_str, &query_str, page_num, refresh)
    })
    .unwrap_or_else(|_| error_json("Native bridge panicked during search"));

    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeDetails<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    season: jint,
    episode: jint,
    force_refresh: jboolean,
) -> jstring {
    let provider_str = read_jstring(&mut env, &provider).unwrap_or_default();
    let id_str = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let s = season.max(0) as usize;
    let e = episode.max(0) as usize;
    let refresh = force_refresh != 0;
    let payload = guarded("details", || {
        execute_details_json(&provider_str, &id_str, s, e, refresh)
    })
    .unwrap_or_else(|_| error_json("Native bridge panicked loading details"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativePollStreams<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = guarded("poll_streams", execute_poll_streams_json)
        .unwrap_or_else(|_| error_json("Native bridge panicked loading streams"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSwitchEpisode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    season: jint,
    episode: jint,
) -> jstring {
    let s = season.max(0) as usize;
    let e = episode.max(0) as usize;
    let payload = guarded("switch_episode", || execute_switch_episode_json(s, e))
        .unwrap_or_else(|_| error_json("Native bridge panicked switching episode"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSwitchLanguage<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    language_index: jint,
) -> jstring {
    let idx = language_index.max(0) as usize;
    let payload = guarded("switch_language", || execute_switch_language_json(idx))
        .unwrap_or_else(|_| error_json("Native bridge panicked switching language"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeResolvePlayback<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream_index: jint,
    subtitle_index: jint,
) -> jstring {
    let idx = stream_index.max(0) as usize;
    let payload = guarded("resolve_playback", || {
        execute_resolve_playback_json(idx, subtitle_index)
    })
    .unwrap_or_else(|_| error_json("Native bridge panicked resolving stream"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeRecordProgress<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    title: JString<'local>,
    year: JString<'local>,
    series: jboolean,
    season: jint,
    episode: jint,
    cover_url: JString<'local>,
    progress_secs: jlong,
    duration_secs: jlong,
    completed: jboolean,
) -> jboolean {
    let prov = read_jstring(&mut env, &provider).unwrap_or_default();
    let id = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let t = read_jstring(&mut env, &title).unwrap_or_default();
    let y = read_jstring(&mut env, &year).unwrap_or_default();
    let cov = read_jstring(&mut env, &cover_url).unwrap_or_default();
    let ok = guarded("record_progress", || {
        execute_record_progress(
            &prov,
            &id,
            &t,
            &y,
            series != 0,
            season.max(0) as usize,
            episode.max(0) as usize,
            &cov,
            progress_secs.max(0) as u64,
            duration_secs.max(0) as u64,
            completed != 0,
        )
    })
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeToggleFavorite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    provider: JString<'local>,
    subject_id: JString<'local>,
    title: JString<'local>,
    year: JString<'local>,
    series: jboolean,
    cover_url: JString<'local>,
) -> jboolean {
    let prov = read_jstring(&mut env, &provider).unwrap_or_default();
    let id = read_jstring(&mut env, &subject_id).unwrap_or_default();
    let t = read_jstring(&mut env, &title).unwrap_or_default();
    let y = read_jstring(&mut env, &year).unwrap_or_default();
    let cov = read_jstring(&mut env, &cover_url).unwrap_or_default();
    let fav = guarded("toggle_favorite", || {
        execute_toggle_favorite(&prov, &id, &t, &y, series != 0, &cov)
    })
    .unwrap_or(false);
    if fav { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeStartDownload<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream_index: jint,
    subtitle_index: jint,
    custom_dir: JString<'local>,
) -> jstring {
    let idx = stream_index.max(0) as usize;
    let dir = read_jstring(&mut env, &custom_dir).unwrap_or_default();
    let payload = guarded("start_download", || execute_start_download_json(
        idx,
        subtitle_index,
        &dir,
    ))
        .unwrap_or_else(|_| error_json("Native bridge panicked starting download"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeDownloadStatus<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = guarded("download_status", execute_download_status_json)
        .unwrap_or_else(|_| r#"{"active":false}"#.to_string());
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeCancelDownload<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    let cancelled = guarded("cancel_download", execute_cancel_download).unwrap_or(false);
    if cancelled { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSettingsGet<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = guarded("settings_get", execute_settings_get_json)
        .unwrap_or_else(|_| error_json("Native bridge panicked reading settings"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeSettingsAction<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    action: JString<'local>,
    value: JString<'local>,
) -> jstring {
    let act = read_jstring(&mut env, &action).unwrap_or_default();
    let val = read_jstring(&mut env, &value).unwrap_or_default();
    let payload = guarded("settings_action", || {
        execute_settings_action_json(&act, &val)
    })
    .unwrap_or_else(|_| error_json("Native bridge panicked executing settings action"));
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeProviders<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = guarded("providers", providers_json)
        .unwrap_or_else(|_| r#"["MovieBox"]"#.to_string());
    into_jstring(&mut env, &payload)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeStopPlayback<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = guarded("stop_playback", execute_stop_playback);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_moviebox_tv_nativeui_NativeBridge_nativeShutdown<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = guarded("shutdown", execute_shutdown);
}
