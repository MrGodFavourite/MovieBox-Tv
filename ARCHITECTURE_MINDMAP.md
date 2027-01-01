# MovieBox TV — Architecture Mind Map & Context Blueprint

Commit this file to your rewrite branch (for example `docs/ARCHITECTURE_MINDMAP.md` or repo root `ARCHITECTURE_MINDMAP.md`). Any AI coding assistant working on this branch must read this file first to understand the full system, migration mapping, protocol rules, and troubleshooting paths.

## 1. Branch & Git Workflow Strategy

Keep `main` completely untouched as a working fallback and reference archive while building the Pure Kotlin rewrite on a separate branch.

Create and switch to the rewrite branch:

```bash
git checkout main && git pull origin main && git checkout -b kotlin-rewrite
```

Inspect any old Rust or Compose file from `main` without switching branches:

```bash
git show main:moviebox/src/providers/moviebox/crypto.rs
```

Push the rewrite branch to GitHub:

```bash
git push -u origin kotlin-rewrite
```

## 2. Project Identity & Hardware Target

- **App Name**: MovieBox TV
- **Package / App ID**: `com.vasim.moviebox` (namespace `com.moviebox.tv`)
- **Target Platform**: **Android TV only** (budget 1–2 GB RAM Android TV boxes such as Mi TV, Fire TV, and `x86_64` Windows Subsystem for Android)
- **SDK Levels**: `minSdk = 24`, `targetSdk = 28` (intentionally kept at 28 for direct USB/external storage download access; `ExpiredTargetSdkVersion` lint disabled), `compileSdk = 34`
- **Primary Goals**:
  1. **Smoothest 60fps performance** and lowest RAM footprint on 1–2 GB TV boxes.
  2. **Easy maintenance**: 1 language (**Pure Kotlin**), 1 build tool (**Gradle**), zero Rust/NDK/JNI cross-compilation.
  3. **Full feature parity** with the current `main` branch while fixing all known bugs.

## 3. High-Level System Mind Map (Before vs. After)

### Old Architecture (`main` branch — ~49,845 lines across 114 files)
- **Kotlin UI & Shell (`android-tv/`, 12,049 lines)**
  - Jetpack Compose (`NativeUi.kt`, `Screens.kt`, `SettingsScreen.kt`, `Chrome.kt`) with custom `dispatchKeyEvent` cursor & `2576f` coordinates (no `.clickable{}`).
  - Classic Android Views (`DialogManager.kt`) duplicating Search, TV keyboard, and Left Menu.
  - Separate Compose Live TV (`LiveTvScreen.kt`, `LiveTvPlayer.kt`, `LiveTvRepository.kt`) using `FocusRequester` + `delay()` hacks.
  - Untyped JSON-over-JNI bridge (`NativeBridge.kt`, 18 `external` methods parsed manually via `org.json`).
- **Rust Backend (`moviebox/`, 37,246 lines)**
  - `bridge/src/` (2,400 lines): 18 JNI exports, 2-worker Tokio runtime, `block_on` blocking calls.
  - Core (`src/`, ~15,600 lines): `proxy.rs` (2,604 lines), `player.rs` (2,577 lines — 99% dead desktop code), `tracker.rs` (283 lines — 100% dead mpv Lua), `download.rs` (1,883 lines), `cache.rs` (1,190 lines), `torrent_engine.rs` (`librqbit`, 814 lines), `net.rs` (`hickory-resolver`), `history.rs` & `favorites.rs` (unlocked JSON files).
  - Providers (`src/providers/`, 19,182 lines): `moviebox/` (8,721 lines), `addons/` (3,463 lines), `fourkhdhub/` (2,381 lines), `tv/` (1,231 lines — 100% duplicate of Kotlin Live TV), `bdix/` (1,078 lines), `dramachi/` (1,019 lines), `anifam.rs` (320 lines), `mxplayer.rs` (311 lines).

### New Architecture (`kotlin-rewrite` branch — Target ~15,000–20,000 lines, Pure Kotlin)
- **`core/`**
  - `network/`: Single shared `OkHttpClient` (system Private DNS/VPN by default + optional Cloudflare/Google DoH toggle, SSRF guard, redirect downgrade blocker).
  - `storage/`: `Room` SQLite database (`WatchHistoryDao`, `FavoriteDao`, `LiveTvFavoriteDao`, `CacheDao`) + `SettingsStore` + `BackupManager` (compatible with existing `Documents/MovieBox-backup` JSON files).
  - `model/`: Strongly typed `@Serializable` models (`MediaCard`, `MediaDetails`, `Season`, `Episode`, `StreamSource`, `SubtitleTrack`, `ProviderKind`) + unified `MetadataParser` (quality, codec, HDR, language, Nuvio pill badges).
  - `theme/`: `ThemePalette.kt` (all 12 flat zero-blur themes + View drawable/color helpers).
  - `util/`: `UpdateManager` (Coroutines-based GitHub Releases self-updater), `AddonWebServer` (local port `8765` phone web form), `AppLogger` (rotating file logs).
- **`providers/`**
  - `MediaProvider` interface + `ProviderRegistry` (single source of truth).
  - `moviebox/`: `MovieBoxCrypto`, `MovieBoxClient`, `MovieBoxAdapter`, `MovieBoxWebsite`, `MovieBoxLegacy`, `MovieBoxUgc`, `MovieBoxProvider`.
  - `addons/`: `AddonClient` (SWR manifest cache), `AddonAggregator` (progressive `channelFlow`), `AddonAdapter` (stream sorting + torrent/magnet parsing).
  - `fourkhdhub/`: `FourKHdHubClient` (`Range: bytes=0-8191` mirror racing), `FourKHdHubParser` (`Jsoup`), `HubCloudExtractor`.
  - `dramachi/`, `mxplayer/`, `anifam/`, `bdix/` (`CircleFtpProvider`, `DhakaFlixProvider`).
- **`playback/`**
  - `Media3PlayerActivity`: Built-in ExoPlayer (HLS, DASH, ClearKey DRM, custom `OkHttpDataSource` headers, subtitle tracks, audio tracks, refresh rate matching, 10 MB low-RAM buffer cap).
  - `PlayerBridge`: External player handoff (mpv, mpvNova, MX Player, VLC, Just Player) with `FileProvider` subtitles and resume position tracking.
  - `LocalRelayProxy`: Minimal (~150-line) localhost HTTP header/DASH relay started *only* when handing header-protected/DASH streams to external players.
  - `KeepAliveService`: Foreground service + wake lock during external playback.
  - `DownloadManager`: Coroutine multi-segment Range downloader + USB/SD `StorageManager` picker.
  - `TorrentEngine` (interface): Default magnet handoff / TorrServe (zero `.so` files), optional `libtorrent4j` Maven drop-in later.
- **`livetv/`**
  - `LiveTvRepository` (cleaned up, using shared `OkHttpClient` & `Room` favorites), `LiveTvModels`, `LiveTvActivity` / `LiveTvFragment`, `LiveTvPlayerActivity` (unified with `Media3PlayerActivity` or dedicated thin wrapper).
- **`ui/` (100% Android Views + `RecyclerView` + `ViewBinding`)**
  - `MainActivity`: Auto-hiding left navigation sidebar (`translationX` animation on D-pad Left), fragment/view container, global key handling.
  - `home/`: Vertical `RecyclerView` of horizontal `RecyclerView` rows (6 posters visible when sidebar hidden) + `Select Source` popup + `HoldMenuDialog`.
  - `search/`: Native `EditText` + provider filter pills + `RecyclerView` grid.
  - `details/`: Metadata header, season/episode horizontal list, stream filter bar, progressive `RecyclerView` stream list (`Quality -> Codec -> Format -> Language` + wrapped filename on line 2).
  - `livetv/`: Top search bar, country switcher at bottom of left sidebar, right categories rail, 4-col TV / 3-col phone `RecyclerView` grid.
  - `settings/`: Appearance (12 themes + Home toggles), Providers & Addons, Video Player, Downloads/USB, Network (DoH), Backup/Restore, Updates & Diagnostics.

## 4. Migration Map (Exact File Disposition)

| Old Path (`main`) | Action | New Target (`kotlin-rewrite`) | Notes |
|---|---|---|---|
| `moviebox/bridge/*` | **DELETE** | Removed | Replaced by direct Kotlin calls (zero JNI) |
| `moviebox/src/player.rs`, `tracker.rs` | **DELETE** | Removed | Dead desktop mpv/VLC/IINA code |
| `moviebox/src/providers/tv/*` | **DELETE** | `livetv/LiveTvRepository.kt` | Duplicate of Kotlin Live TV |
| `moviebox/src/proxy.rs` (2,604 lines) | **REPLACE** | `Media3 OkHttpDataSource` + tiny `LocalRelayProxy.kt` | Media3 handles headers/DASH/subs natively |
| `moviebox/src/providers/moviebox/*` | **PORT** | `providers/moviebox/*.kt` | Keep exact signing, host pools, escalation & trap filters |
| `moviebox/src/providers/addons/*` | **PORT** | `providers/addons/*.kt` | Progressive `Flow`, SWR cache, stream sorting |
| `moviebox/src/providers/fourkhdhub/*` | **PORT** | `providers/fourkhdhub/*.kt` | Use `Jsoup` + Coroutines mirror preflight racing |
| `moviebox/src/providers/{dramachi,mxplayer,anifam,bdix}/*` | **PORT** | `providers/<name>/*.kt` | Keep AnyFilm MIT credit in `mxplayer` |
| `moviebox/src/{download,cache,history,favorites,net}.rs` | **REPLACE** | `DownloadManager.kt`, `Room` DB, `NetworkModule.kt` | Fix unlocked disk JSON races & Android DNS bypass |
| `moviebox/src/torrent_engine.rs` | **OPTIONAL** | `TorrentEngine` interface | External handoff by default; `libtorrent4j` optional |
| `android-tv/.../nativeui/*` & `DialogManager.kt` | **REWRITE** | `ui/` (`RecyclerView` + `ViewBinding`) | Unifies Views + Compose + Focus into one system |
| `android-tv/.../livetv/*` | **REFACTOR** | `livetv/` + `ui/livetv/` | Convert Compose UI to `RecyclerView`; fix 5 bugs |
| `android-tv/.../{ThemePalette,PlayerBridge,KeepAliveService,AddonWebServer,UpdateManager,BackupManager}.kt` | **KEEP & FIX** | `core/` & `playback/` | Fix `UpdateManager` regex + thread cancellation |
| `build-rust.sh`, `.github/workflows/build.yml` | **SIMPLIFY** | Pure Gradle CI | Remove Rust/NDK jobs; keep `v<run_number>` release tags |

## 5. Critical Domain & Protocol Specs (Must Preserve Exactly)

### MovieBox Provider (`providers/moviebox/`)
- **Crypto (`crypto.rs`)**: Uses **HMAC-MD5** and **MD5** only (no AES). Signs requests with `DEFAULT_SECRET_BYTES`, `x-client-token` (`ts,md5(reverse(ts))`), `x-client-build` (`stamp.md5(STOCK_CERT_SHA256 + "oneroom" + stamp)-`), spoofs `com.community.oneroom` (`versionCode = 50020139`, legacy `50020121`), and attaches 45-country IP prefixes for `X-Forwarded-For` / `cloudfront-viewer-address`.
- **Resilience Ladder**:
  1. `CLASSIC_HOST_POOL` (7 hosts) + `TV_HOST_POOL` (4 hosts) with 60s failure cooldowns, 3s connect timeout, 12s per-host timeout, 15s deadline, redirects disabled.
  2. Deprecation/upgrade notice -> rotate `device_id` once and retry.
  3. Withheld links -> iterate `LinkProfile` (`AddressWithheld`, `ViewerNl`, `ViewerDe`, `ViewerEs`) with 10m cooldowns.
  4. `cdnThrottleLevel > 0` -> retry with BD IP prefix.
  5. Region-block HTTP 403 -> escalate `US -> SG -> GB`.
  6. Unpaced CDN racing -> launch healthy hosts in parallel (`5s` budget), take first unpaced winner, cancel remaining coroutines immediately.
- **Fallback Sources**: Mobile details + `play-info/v2` + `resource/v2` + dual H5 web API (`h5.aoneroom.com` / `h5-api.aoneroom.com`) + legacy v1 (`50020121`) + UGC collection binary search + `resource-position/v2->v1` + TV BFF.
- **Filtering**: Strip deprecation/upgrade notice hashes, trap clips (`<= 30s` and `< 10 MB`), `/preview/`, and `/low/{h}p/`. Parse `CloudFront-Policy=` and `Edge-Cache-Cookie=urlprefix=...` into `{base}/index.mpd`. Prefer H.264 over H.265 at equal resolution.

### Addons, 4KHDHub & Secondary Providers
- **Addons**: 16 default Stremio/Nuvio addons, SWR manifest cache, progressive emission in install order, 45s per-addon deadline + 1 retry (700ms backoff), fallback `:` -> `%3A` on 400/404, tolerate Flix-Streams HTTP 400 `{"streams":[]}`. Stream sorting: `Quality bracket -> HTTPS URLs -> good torrents -> bad torrents`.
- **4KHDHub**: Host failover (`4khdhub.lol/.fans/.dad/.one`), `Range: bytes=0-8191` mirror preflight racing, magic-byte sniffing to reject ZIP/RAR/7z/HTML/XML/JSON, HubCloud multi-hop JS unpacker (`base64 -> base64 -> ROT13 -> base64 -> JSON .o -> base64`), PixelDrain & `play4u`/`pages.dev` unwrappers, SSRF checks.
- **AniFam**: `https://anifam.net/api/v1/app/{path}`, `User-Agent: okhttp/4.12.0`, `x-app-version: 20`, `x-app-platform: android`, preserve subtitle URL extraction.
- **MX Player**: `https://api.mxplayer.in/v1/web`, CDN rewrite to `d3sgzbosmwirao.cloudfront.net` (retain AnyFilm MIT License credit).
- **Dramachi**: `https://api.nodeobjects.com/`, thumbnail base `static.nodeobjects.com/thumbnail/`.
- **BDIX**: CircleFTP (`http://new.circleftp.net:5000/api`) + DhakaFlix (RFC1918 LAN IPs `172.16.50.7/.14/.12/.9` with 60s dead-host circuit breaker).

### UI, Themes & UX Contracts
- **12 Flat Zero-Blur Themes**: `OLED`, `OLED Crimson`, `OLED Emerald`, `OLED Gold`, `Mocha`, `Cinema Crimson`, `Emerald Noir`, `Amber Gold`, `Nord Frost`, `Tokyo Night`, `Dracula`, `Rose Pine`.
- **Home Layout**: Auto-hiding left sidebar (6 full posters per row when collapsed); provider tab (`MovieBox ▾`) opens direct `Select Source` popup; Settings -> Appearance toggles for `Show Watch History on Home`, `Show Favorites on Home`, and `Show Live TV in Home Favorites` (1.75:1 cards).
- **Hold Menu**: Long-press OK on any poster -> Header with title, `Favorite / Unfavorite` focused first, `Remove from History`, `Video Player` (with active player badge), `Download`, `Check for Updates`.
- **Stream Row Format**: Line 1: `Quality -> Codec -> Format -> Language` (with Nuvio pill badges); Line 2: wrapped filename.

## 6. Known Bugs from `main` (Do NOT Carry Over)

| Old Location | Bug | Required Fix in `kotlin-rewrite` |
|---|---|---|
| `bridge/src/home.rs:14–23` | `ProviderKind::Addons` pushed twice | Register each provider once in `ProviderRegistry` |
| `src/proxy.rs:778, 1378–1400` | Synchronous file logging on async worker threads | Use async/buffered logging off I/O hot path |
| `src/history.rs` & `favorites.rs` | Unlocked concurrent JSON disk reads/writes + desktop mpv scan | Use `Room` SQLite DAOs (thread-safe, zero disk scans) |
| `src/net.rs:55–56` | Hardcodes `1.1.1.1`/`8.8.8.8`/`9.9.9.9`, bypassing Android Private DNS/VPN | Default to `Dns.SYSTEM`; make DoH an optional toggle |
| `src/config.rs:110–115` | `is_termux_environment()` always `true` on Android | Remove Termux path probing completely |
| `bdix/circleftp/client.rs:157–189` | Bare `"tc"` substring matches `"Switch"`/`"Catch"` as `"HDTC"`; manual `%20` replace | Use word-boundary regex & `URLDecoder` |
| `LiveTvScreen.kt:153` | Uses 6h expiry instead of `cacheExpiryMsForCountry` (90m for `IN_GEO`) | Always call `cacheExpiryMsForCountry(countryCode)` |
| `LiveTvScreen.kt:790` | `qualityTag(channel.name)?.let { "HD" }` hardcodes `"HD"` for 4K/FHD | Return the matched tag (`4K`, `FHD`, `HD`) |
| `LiveTvPlayer.kt:570` | Builds a new `OkHttpClient` on every channel switch | Reuse single shared `OkHttpClient` |
| `LiveTvPlayer.kt:113, 1493` | Deprecated `defaultDisplay`; error-overlay Next Channel skips `attemptCount = 1` | Use modern display API; centralize `switchToChannel()` |
| `UpdateManager.kt:169` | Regex `(\d+)` grabs first digit (fails on semver tags) + uncancellable thread | Parse release build number safely; use Coroutines cancelled in `onDestroy()` |
| `MainActivity.kt:307–323` | `onDestroy()` leaks updater, active download, and proxy | Tie all jobs to `lifecycleScope` / explicit cleanup in `onDestroy()` |
| `Screens.kt` | Zero `.clickable{}` modifiers (breaks mouse/touch) | Set `isFocusable = true`, `setOnClickListener`, and `setOnLongClickListener` on all ViewHolders |

## 7. Troubleshooting Decision Tree (For AI Context Recovery)

- **D-pad focus jumps to the wrong row or gets lost**:
  - Check `RecyclerView` `descendantFocusability = FOCUS_AFTER_DESCENDANTS`, ensure `setHasStableIds(true)` on adapters, disable change animations (`(itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false`) so focus is not dropped during `DiffUtil` updates, and use `nextFocusLeftId` / `nextFocusRightId` explicitly between the left sidebar and main content.
- **Stream returns HTTP 403 / 429 or plays a short "upgrade app" trap video**:
  - Check `MovieBoxCrypto` headers (`x-client-token`, `x-client-build`, `versionCode`), verify `LinkProfile` escalation and region fallback (`US -> SG -> GB`), and confirm `MovieBoxAdapter` filters out clips `<= 30s` & `< 10 MB` and `/preview/` paths.
  - If an external player gets 403, verify `LocalRelayProxy` is active and forwarding `Referer` / `User-Agent` / `Cookie` headers.
- **Live TV channel fails to load or token expires mid-session**:
  - Verify `IN_GEO` 90-minute cache TTL and `__hdnea__` `exp=` check; verify `ClearKeyHelper` JSON format for DRM channels; verify `LiveTvNetwork` DoH fallback if ISP blocks IPTV domains.
- **App OOM or sluggish scrolling on 1–2 GB RAM Android TV**:
  - Check Coil `allowRgb565(true)` and `maxSizePercent(0.15)`; verify ExoPlayer `DefaultLoadControl` caps buffer at 10 MB when `activityManager.isLowRamDevice || totalMem < 2.2 GB`; ensure `onTrimMemory` clears image memory caches; verify zero Compose dependencies crept back in.
- **USB drive download fails with permission denied**:
  - Confirm `targetSdk = 28` and `requestLegacyExternalStorage = true` in `AndroidManifest.xml`, and verify `StorageManager` writability probe before writing `.part` files.
- **GitHub Actions release won't auto-update existing TV installs**:
  - Confirm `applicationId = "com.vasim.moviebox"`, release signed with `KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` (`alias = moviebox`), `versionCode` strictly greater than prior release, and release tag matches `v<GITHUB_RUN_NUMBER>`.

## 8. Live Decision Log (Update as You Build)

- **2027-01-01**: Decided to rewrite MovieBox TV on a separate branch (`kotlin-rewrite`) as an **Android TV-only, 100% Pure Kotlin + Android Views (`RecyclerView` + `ViewBinding`) + Media3** app, dropping Rust/JNI/Compose for maximum smoothness on 1–2 GB TVs and easiest maintenance.

- **2027-01-01 (Phases 0–6 Complete)**: Completed full Pure Kotlin + Android Views (`RecyclerView` + `ViewBinding`) + Room + Media3 rewrite on branch `kotlin-rewrite` (`appVersion=0.2.0`).
  - **Build & Test Verification**:
    - [x] `gradle testDebugUnitTest` — all unit tests passing (MovieBoxCrypto signing, MovieBoxAdapter trap/preview/DASH/H.264 filtering, MetadataParser word-boundary regexes fixing bare `"tc"` bug, AddonAdapter sorting, HubCloudExtractor magic-byte sniffing & multi-hop unpacker, LiveTV 4K/FHD/HD quality tags & `IN_GEO` 90m cache expiry, UpdateManager CI/semver tag parsing, ProviderRegistry deduplication).
    - [x] `gradle assembleDebug` — passed (9.0 MB debug APK).
    - [x] `gradle assembleRelease` — passed with R8 minification & resource shrinking (2.9 MB universal APK, **zero `.so` native libraries**, **zero Compose dependencies**).
    - [x] `MainActivity.onDestroy()` cancels updater, active download, proxy, addon web server, and coroutines cleanly; `MovieBoxApp` configures Coil `RGB_565`, 15% memory cache cap, and `onTrimMemory` eviction; `Media3PlayerActivity` enforces 10 MB low-RAM buffer cap.
  - **Final Source Tree (`android-tv/app/src/main/java/com/moviebox/tv/`)**:
    - `MovieBoxApp.kt`
    - `core/`: `network/NetworkModule.kt`, `storage/{AppDatabase,SettingsStore,BackupManager}.kt`, `model/{DomainModels,MetadataParser}.kt`, `theme/ThemePalette.kt`, `util/{AppLogger,UpdateManager,AddonWebServer}.kt`
    - `providers/`: `MediaProvider.kt`, `ProviderRegistry.kt`, `moviebox/{MovieBoxCrypto,MovieBoxClient,MovieBoxAdapter,MovieBoxProvider}.kt`, `addons/{AddonClient,AddonAdapter,AddonProvider}.kt`, `fourkhdhub/{FourKHdHubProvider,HubCloudExtractor}.kt`, `dramachi/DramachiProvider.kt`, `mxplayer/MxPlayerProvider.kt`, `anifam/AniFamProvider.kt`, `bdix/BdixProviders.kt`
    - `livetv/`: `LiveTvModels.kt`, `LiveTvRepository.kt`
    - `playback/`: `Media3PlayerActivity.kt`, `PlayerBridge.kt`, `LocalRelayProxy.kt`, `KeepAliveService.kt`, `DownloadManager.kt`, `TorrentEngine.kt`
    - `ui/`: `MainActivity.kt`, `home/{HomeAdapters,HoldMenuDialog}.kt`, `details/DetailsActivity.kt`, `livetv/LiveTvActivity.kt`
