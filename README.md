# 📺 MovieBox TV

A lightweight, remote-first Android TV (and Android phone) streaming app combining a Rust **MovieBox-Tui** core with a native Jetpack Compose + Media3 ExoPlayer **Live TV** experience.

> ⚠️ **Vibe-coded project.** This app was built with AI assistance and is **based on [MovieBox-Tui](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fmesamirh%2FMovieBox-Tui) by [mesamirh](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fmesamirh)**. Full credit for the original concept and core goes to the original creator. Expect occasional rough edges.

## ✨ Features

### 📡 Native Live TV (Built-in Media3 ExoPlayer)
- **India Geo-Locked (`IN_GEO`) default catalog:** JioTV (multi-worker M3U + Manish Worker + `zio.m3u` fallbacks, dynamic token handling, and ClearKey DRM), Sony LIV, FanCode, Cricket Live, SunXT, DishTV, Waves, and LG TV.
- **Global & Country Catalogs:** **AnyFilm TV** global catalog (1,088+ channels + FAST TV categories) plus **IPTV-org** playlists for countries worldwide via the Country Selector.
- **Built-in Player:** HLS & DASH with ClearKey DRM, multi-language audio track picker (Hindi & English prioritized), live resolution badge, aspect ratio toggle (`FIT` / `ZOOM` / `STRETCH`), Picture-in-Picture (PiP), screen lock, in-player quick channel drawer, and instant channel surfing (`CH+`/`CH-` or double-tap).
- **Fast & Resilient:** Built-in Cloudflare DNS-over-HTTPS (`AppDohDns`) with system DNS fallback, 6-hour in-memory + disk channel caching, and automatic stream reconnect.
- **TUI Live TV Mode:** Your custom M3U URLs/files and iptv-org TUI presets remain available under **Menu → Live TV (TUI / M3U)**.

### 🔄 In-App Auto-Updater
- Automatically checks GitHub Releases on launch (throttled every 6 hours) or on demand via **Menu → Check for updates**.
- Detects your device architecture (`armeabi-v7a` or `arm64-v8a`) and downloads the matching smaller split APK (with `universal` fallback) using an in-app progress dialog, then hands off directly to Android's package installer.

### 🎬 Movies, Series & Multi-Provider Streaming
- **Multiple Providers:** MovieBox (with concurrent CloudFront host racing, `LinkProfile` rotation, regional/UGC fallback, H.264/HEVC selection, and subtitles), 4KHDHub, Dramachi, BDIX (CircleFTP / DhakaFlix), and Stremio-compatible addons (Torrentio, Nuvio, etc.).
- **External Player Bridge:** Play VOD streams in **mpv**, **Nova**, **VLC**, or **MX Player** with per-stream HTTP header forwarding (`User-Agent`, `Referer`, custom headers) and automatic **resume progress sync** back into watch history.
- **Downloads & USB Storage:** Download movies and episodes to internal storage or removable **USB / SD drives** via the Quick Menu folder picker (with free-space readout and write verification).

### 🖥️ Android TV, Fire TV & Visual Polish
- **Sharp Native Posters:** Event-driven native Android `ImageView` poster overlay replaces blurry terminal halfblock artwork.
- **OLED & Mocha Themes:** Pure `#000000` **OLED** black theme (default on Android TV) and **Catppuccin Mocha**, synced automatically between the Rust core and Android UI.
- **Remote-First Controls:** Full D-pad navigation with accelerated hold-scrolling, Fire TV & Android TV native search dialog, and a touch key bar when used on phones.
- **Low RAM Footprint:** R8-minified, resource-shrunk split-ABI release APKs tuned for 1.5–2 GB RAM Android TV boxes.

## 🎮 Remote Controls

| Remote Button | Action |
| :--- | :--- |
| **D-Pad (↑ ↓ ← →)** | Navigate menus, lists, and categories (hold for fast scroll) |
| **OK / Enter (short press)** | Select item / open native search dialog on search fields |
| **OK (long press) / Menu / Info** | Open the Quick Menu |
| **Back** | Go back / close overlay (press again on home to exit) |
| **TV / Guide / Green** | Open Native Live TV directly |
| **Search / Red** | Open quick text/command input dialog |
| **Yellow** | Favorite / Unfavorite current title |
| **CH+ / CH-** | Page up/down in TUI, or next/previous channel in Live TV player |

## 📥 Install

1. Open the [Releases](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2FMrGodFavourite%2FMovieBox-Tv%2Freleases%2Flatest) page.
2. Download the APK matching your device:
   - `armeabi-v7a` — Most 32-bit Android TV boxes (e.g., Mi TV / Fire TV Stick 32-bit)
   - `arm64-v8a` — 64-bit Android TVs & modern phones
   - `universal` — Works on any Android device if you're unsure
3. Transfer or download the APK onto your TV, enable **Install unknown apps**, and install.
4. Future updates can be installed directly inside the app via **Menu → Check for updates**.

## 🚀 First Use

1. Open **MovieBox**.
2. Press **Menu** (or long-press **OK**) to open the Quick Menu:
   - Choose **Live TV** for built-in India Geo-Locked, AnyFilm TV, and global channels.
   - Choose **Default video player** to pick mpv, Nova, VLC, or MX Player for movies/series.
   - Choose **Download folder** to point downloads to internal storage or a plugged-in USB drive.
   - Choose **Addons / TV sources** (`/config`) to manage Stremio addons or custom M3U playlists.

## 🛠️ Architecture & Builds

- **`moviebox/`** — Rust core (`moviebox-tui`) compiled as `libmoviebox.so` for `armeabi-v7a` and `arm64-v8a`.
- **`android-tv/`** — Native Android wrapper hosting the Termux `TerminalView`, native poster overlay, player/resume bridge, Compose + Media3 Live TV (`LiveTvActivity`), and GitHub Releases auto-updater (`UpdateManager`).
- **CI/CD:** Trigger the **Build MovieBox TV APK** GitHub Actions workflow (`build.yml`) to compile the Rust libraries, build R8-minified per-ABI and universal signed APKs, and publish a GitHub Release automatically.

## 🐞 Known Issues

- Availability of third-party addons, IPTV playlists, and geo-locked streams depends on external providers and your ISP/region.
- FAT32-formatted USB drives cannot store single downloaded files larger than 4 GB.
- This is a hobby project and is not guaranteed to be bug-free.

Found a bug? Open an [Issue](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2FMrGodFavourite%2FMovieBox-Tv%2Fissues).

## 🙏 Credits

Based on [mesamirh/MovieBox-Tui](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fmesamirh%2FMovieBox-Tui) by **mesamirh**. This is an unofficial, modified Android TV edition. Please report issues for this version in this repository, not upstream.

## 📄 License

Licensed under the MIT License. See the [LICENSE](https://www.google.com/search?q=LICENSE) file for details. Original code © mesamirh; modifications © MrGodFavourite.

## ⚖️ Disclaimer

This app is solely a media client/player. It does **not** host, store, or distribute any media content. You are solely responsible for what you stream or download and for complying with the laws in your jurisdiction.
