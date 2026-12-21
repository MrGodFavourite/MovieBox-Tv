&lt;div align=&quot;center&quot;&gt;

# 📺 MovieBox TV

**A remote-first Android TV streaming app: a fast Rust terminal UI for movies & series, plus a native Live TV experience.**




[Telegram](https://www.google.com/search?q=https%3A%2F%2Ft.me%2Fboost%2Fmovieboxtv253)

&lt;img src=&quot;docs/screenshots/overview.png&quot; alt=&quot;MovieBox TV screenshots&quot; width=&quot;100%&quot;&gt;

[Install](#-install) · [Features](#-features) · [Remote controls](#-remote-controls) · [Build](#%EF%B8%8F-architecture--builds) · [Telegram](https://www.google.com/search?q=https%3A%2F%2Ft.me%2Fboost%2Fmovieboxtv253) · [Issues](https://github.com/MrGodFavourite/MovieBox-Tv/issues)

&lt;/div&gt;

> [!WARNING]
> **Vibe-coded project.** Built with AI assistance and **based on [MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui) by [mesamirh](https://github.com/mesamirh)**. Full credit for the original concept and core goes to the original creator. Expect occasional rough edges.

## 📸 Screenshots

| | |
| :---: | :---: |
| &lt;img src=&quot;docs/screenshots/01-home.png&quot; width=&quot;420&quot;&gt;<br>**Android TV launcher** | &lt;img src=&quot;docs/screenshots/02-search.png&quot; width=&quot;420&quot;&gt;<br>**Native search keyboard** |
| &lt;img src=&quot;docs/screenshots/03-providers.png&quot; width=&quot;420&quot;&gt;<br>**Provider picker** | &lt;img src=&quot;docs/screenshots/04-quick-menu.png&quot; width=&quot;420&quot;&gt;<br>**Quick Menu** |
| &lt;img src=&quot;docs/screenshots/05-tui-livetv.png&quot; width=&quot;420&quot;&gt;<br>**TUI Live TV (M3U / iptv-org)** | &lt;img src=&quot;docs/screenshots/06-native-livetv.png&quot; width=&quot;420&quot;&gt;<br>**Native Live TV (1,500+ channels)** |

## ✨ Features

### 📡 Native Live TV (Media3 ExoPlayer)
- **India geo-locked (`IN_GEO`) default catalog:** JioTV (multi-worker M3U, Manish Worker and `zio.m3u` fallbacks, dynamic tokens, ClearKey DRM), Sony LIV, FanCode, Cricket Live, SunXT, DishTV, Waves and LG TV.
- **Global catalogs:** AnyFilm TV (1,088+ channels plus FAST categories) and iptv-org playlists for countries worldwide via the Country Selector.
- **Built-in player:** HLS and DASH with ClearKey DRM, multi-language audio picker (Hindi and English first), live resolution badge, aspect ratio toggle (`FIT` / `ZOOM` / `STRETCH`), Picture-in-Picture, screen lock, quick channel drawer, and channel surfing with `CH+` / `CH-` or double-tap.
- **Fast and resilient:** Cloudflare DNS-over-HTTPS (`AppDohDns`) with system DNS fallback, 6-hour memory + disk channel cache, and automatic stream reconnect.
- **TUI Live TV mode:** your own M3U URLs/files and iptv-org presets live under **Menu → Live TV (TUI / M3U)**.

### 🎬 Movies, Series & Multi-Provider Streaming
- **Providers:** MovieBox (concurrent CloudFront host racing, `LinkProfile` rotation, regional/UGC fallback, H.264/HEVC selection, subtitles), 4KHDHub, Dramachi, BDIX (CircleFTP / DhakaFlix), and Stremio-compatible addons (Torrentio, Nuvio, etc.).
- **External player bridge:** play in **mpv**, **Nova**, **VLC** or **MX Player** with per-stream header forwarding (`User-Agent`, `Referer`, custom) and automatic **resume sync** into watch history.
- **Downloads & USB storage:** save to internal storage or removable USB / SD drives via the Quick Menu folder picker, with free-space readout and write verification.

### 🔄 In-App Auto-Updater
- Checks GitHub Releases on launch (every 6 hours at most) or on demand via **Menu → Check for updates**.
- Detects `armeabi-v7a` / `arm64-v8a`, downloads the smaller matching split APK (falls back to `universal`) with a progress dialog, then hands off to Android's installer.

### 🖥️ Android TV, Fire TV & Polish
- **Sharp posters:** a native Android `ImageView` overlay replaces blurry terminal halfblock art.
- **Themes:** pure-black **OLED** (default on TV) and **Catppuccin Mocha**, synced between the Rust core and Android UI.
- **Remote-first:** full D-pad navigation with accelerated hold-scroll, native search dialog on Fire TV / Android TV, and an on-screen key bar on phones.
- **Lightweight:** R8-minified, resource-shrunk split-ABI APKs tuned for 1.5–2 GB RAM boxes.

## 🎮 Remote Controls

| Button | Action |
| :--- | :--- |
| **D-Pad (↑ ↓ ← →)** | Navigate menus, lists and categories (hold to scroll fast) |
| **OK / Enter** (short) | Select item · open the native search dialog on search fields |
| **OK** (long) / **Menu** / **Info** | Open the Quick Menu |
| **Back** | Go back / close overlay (press again on home to exit) |
| **TV / Guide / Green** | Open native Live TV |
| **Search / Red** | Open quick text / command input |
| **Yellow** | Favorite / unfavorite current title |
| **CH+ / CH-** | Page up/down in the TUI · next/previous channel in the Live TV player |

## 📥 Install

1. Open the [latest release](https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest).
2. Download the APK for your device:

   | APK | Use for |
   | :--- | :--- |
   | `armeabi-v7a` | 32-bit boxes (e.g. Mi TV, Fire TV Stick 32-bit) |
   | `arm64-v8a` | 64-bit Android TVs and modern phones |
   | `universal` | Any device, if you're unsure |

3. Copy the APK to your TV, enable **Install unknown apps**, and install.
4. Later updates install in-app via **Menu → Check for updates**.

## 🚀 First Use

1. Open **MovieBox**, then press **Menu** (or long-press **OK**) for the Quick Menu.
2. Set things up:
   - **Live TV**: built-in India geo-locked, AnyFilm TV and global channels.
   - **Default video player**: mpv, Nova, VLC or MX Player.
   - **Download folder**: internal storage or a USB drive.
   - **Addons / TV sources** (`/config`): Stremio addons and custom M3U playlists.
3. Pick a provider (MovieBox, 4KHDHub, Dramachi, Addons) with **Ctrl+P** or from the provider list, then search.

## 🛠️ Architecture & Builds

| Path | Purpose |
| :--- | :--- |
| `moviebox/` | Rust core (`moviebox-tui`) built as `libmoviebox.so` for `armeabi-v7a` and `arm64-v8a` |
| `android-tv/` | Android wrapper: Termux `TerminalView`, native poster overlay, player/resume bridge, Compose + Media3 Live TV (`LiveTvActivity`), auto-updater (`UpdateManager`) |

**CI/CD:** run the **Build MovieBox TV APK** workflow (`build.yml`) in GitHub Actions. It compiles the Rust libraries, builds R8-minified per-ABI and universal signed APKs, and publishes a GitHub Release.

## 🐞 Known Issues

- Third-party addons, IPTV playlists and geo-locked streams depend on external providers and your ISP/region.
- FAT32 USB drives can't store single files larger than 4 GB.
- Hobby project: not guaranteed to be bug-free. Found one? [Open an issue](https://github.com/MrGodFavourite/MovieBox-Tv/issues).

## 💬 Community

Join the [MovieBox TV Telegram channel](https://www.google.com/search?q=https%3A%2F%2Ft.me%2Fboost%2Fmovieboxtv253) for updates, announcements, and discussion.

## 🙏 Credits

Based on [mesamirh/MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui) by **mesamirh**. This is an unofficial, modified Android TV edition, so please report issues for this version here, not upstream.

## 📄 License

MIT. See [LICENSE](https://www.google.com/search?q=LICENSE). Original code © mesamirh; modifications © MrGodFavourite.

## ⚖️ Disclaimer

This app is solely a media client/player. It does **not** host, store or distribute any media content. You are responsible for what you stream or download and for complying with the laws in your jurisdiction.
