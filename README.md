&lt;div align=&quot;center&quot;&gt;

# MovieBox TV

**A remote-first Android TV streaming app — a fast Rust terminal UI for movies & series, paired with a native Media3 Live TV experience.**

&lt;p&gt;
  &lt;a href=&quot;https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest&quot;&gt;
    &lt;img src=&quot;https://img.shields.io/github/v/release/MrGodFavourite/MovieBox-Tv?style=for-the-badge&amp;logo=github&amp;color=7c3aed&amp;labelColor=18181b&quot; alt=&quot;Latest Release&quot; /&gt;
  &lt;/a&gt;
  &lt;a href=&quot;https://github.com/MrGodFavourite/MovieBox-Tv/releases&quot;&gt;
    &lt;img src=&quot;https://img.shields.io/github/downloads/MrGodFavourite/MovieBox-Tv/total?style=for-the-badge&amp;color=0ea5e9&amp;labelColor=18181b&quot; alt=&quot;Total Downloads&quot; /&gt;
  &lt;/a&gt;
  &lt;a href=&quot;https://github.com/MrGodFavourite/MovieBox-Tv/actions/workflows/build.yml&quot;&gt;
    &lt;img src=&quot;https://img.shields.io/github/actions/workflow/status/MrGodFavourite/MovieBox-Tv/build.yml?style=for-the-badge&amp;logo=githubactions&amp;logoColor=white&amp;label=Build&amp;labelColor=18181b&quot; alt=&quot;Build Status&quot; /&gt;
  &lt;/a&gt;
  &lt;img src=&quot;https://img.shields.io/badge/Android-7.0%2B-3ddc84?style=for-the-badge&amp;logo=android&amp;logoColor=white&amp;labelColor=18181b&quot; alt=&quot;Android 7.0+&quot; /&gt;
  &lt;a href=&quot;LICENSE&quot;&gt;
    &lt;img src=&quot;https://img.shields.io/github/license/MrGodFavourite/MovieBox-Tv?style=for-the-badge&amp;color=10b981&amp;labelColor=18181b&quot; alt=&quot;MIT License&quot; /&gt;
  &lt;/a&gt;
  &lt;a href=&quot;https://t.me/+zaQZHojweZA2Zjll&quot;&gt;
    &lt;img src=&quot;https://img.shields.io/badge/Telegram-Community-26A5E4?style=for-the-badge&amp;logo=telegram&amp;logoColor=white&amp;labelColor=18181b&quot; alt=&quot;Telegram Group&quot; /&gt;
  &lt;/a&gt;
&lt;/p&gt;

&lt;p&gt;
  &lt;a href=&quot;#install&quot;&gt;Install&lt;/a&gt; ·
  &lt;a href=&quot;#features&quot;&gt;Features&lt;/a&gt; ·
  &lt;a href=&quot;#screenshots&quot;&gt;Screenshots&lt;/a&gt; ·
  &lt;a href=&quot;#remote-controls&quot;&gt;Remote Controls&lt;/a&gt; ·
  &lt;a href=&quot;#architecture--builds&quot;&gt;Build&lt;/a&gt; ·
  &lt;a href=&quot;#credits&quot;&gt;Credits&lt;/a&gt; ·
  &lt;a href=&quot;https://github.com/MrGodFavourite/MovieBox-Tv/issues&quot;&gt;Issues&lt;/a&gt;
&lt;/p&gt;

&lt;br /&gt;

&lt;img src=&quot;docs/screenshots/overview.png&quot; alt=&quot;MovieBox TV Overview&quot; width=&quot;100%&quot; /&gt;

&lt;/div&gt;

> [!WARNING]
> **Vibe-coded project.** Built with AI assistance and based on [MovieBox-Tui](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fmesamirh%2FMovieBox-Tui) by **mesamirh**, with Live TV code adapted from [AnyFilm](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fsolo12345689%2FAnyFilm) by **solo12345689**. Full credit for the original concepts and code goes to their creators. Expect occasional rough edges.

---

## Features

### Native Live TV (Media3 ExoPlayer)
- **India geo-locked (`IN_GEO`) default catalog:** JioTV (multi-worker M3U, Manish Worker and `zio.m3u` fallbacks, dynamic tokens, ClearKey DRM), Sony LIV, FanCode, Cricket Live, SunXT, DishTV, Waves, and LG TV.
- **Global catalogs:** AnyFilm TV (1,088+ channels plus FAST categories) and `iptv-org` playlists for countries worldwide via the Country Selector.
- **Built-in TV player:** HLS and DASH with ClearKey DRM, multi-language audio picker (Hindi and English first), live resolution badge, aspect ratio toggle (`FIT` / `ZOOM` / `STRETCH`), Picture-in-Picture, screen lock, quick channel drawer, and channel surfing via &lt;kbd&gt;CH+&lt;/kbd&gt; / &lt;kbd&gt;CH-&lt;/kbd&gt; or double-tap.
- **Fast & resilient:** Cloudflare DNS-over-HTTPS (`AppDohDns`) with system DNS fallback, 6-hour memory + disk channel cache, and automatic stream reconnect.
- **TUI Live TV mode:** Load your own M3U URLs/files and `iptv-org` presets under **Menu → Live TV (TUI / M3U)**.

### Movies, Series & Multi-Provider Streaming
- **Multiple providers:** MovieBox (concurrent CloudFront host racing, `LinkProfile` rotation, regional/UGC fallback, H.264/HEVC selection, subtitles), 4KHDHub, Dramachi, BDIX (CircleFTP / DhakaFlix), and Stremio-compatible addons (Torrentio, Nuvio, etc.).
- **External player bridge:** Stream in **mpv**, **Nova**, **VLC**, or **MX Player** with per-stream HTTP header forwarding (`User-Agent`, `Referer`, custom headers) and automatic **resume sync** back to watch history.
- **Downloads & USB storage:** Save to internal storage or removable USB / SD drives via the Quick Menu folder picker, with free-space readout and write verification.

### In-App Auto-Updater
- Checks GitHub Releases on launch (at most once every 6 hours) or manually via **Menu → Check for updates**.
- Automatically matches your device ABI (`armeabi-v7a` / `arm64-v8a`, falling back to `universal`), downloads the smaller split APK with a progress dialog, and hands off to Android's package installer.

### Built for Android TV & Fire TV
- **Crisp posters:** Native Android `ImageView` overlay replaces blurry terminal halfblock art.
- **Synced themes:** Pure-black **OLED** (default on TV) and **Catppuccin Mocha**, kept in sync between the Rust core and Android UI.
- **Remote-first navigation:** Full D-pad control with accelerated hold-scroll, native search dialog on Fire TV / Android TV, and an on-screen key bar on phones.
- **Lightweight footprint:** R8-minified, resource-shrunk split-ABI APKs tuned for 1.5–2 GB RAM TV boxes.

---

## Screenshots

| Android TV Launcher | Remote-Friendly Search |
| :---: | :---: |
|  |  |
| **Provider Picker** | **Quick Menu** |
|  |  |
| **TUI Live TV (M3U / iptv-org)** | **Native Live TV (1,500+ Channels)** |
|  |  |

---

## Install

1. Download the APK for your device from the **[Latest Release](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2FMrGodFavourite%2FMovieBox-Tv%2Freleases%2Flatest)**:

   | APK Variant | Best For |
   | :--- | :--- |
   | `armeabi-v7a` | 32-bit boxes (e.g., Mi TV, 32-bit Fire TV Stick) |
   | `arm64-v8a` | 64-bit Android TVs and modern Android phones |
   | `universal` | Any device, if you're unsure which ABI to pick |

2. Sideload the APK onto your TV, enable **Install unknown apps**, and install.
3. Future updates install directly in-app via **Menu → Check for updates**.

### First-Time Setup

1. Launch **MovieBox** and press &lt;kbd&gt;Menu&lt;/kbd&gt; (or long-press &lt;kbd&gt;OK&lt;/kbd&gt;) to open the **Quick Menu**.
2. Configure your preferences:
   - **Live TV:** Built-in India geo-locked, AnyFilm TV, and global channels.
   - **Default video player:** mpv, Nova, VLC, or MX Player.
   - **Download folder:** Internal storage or a connected USB drive.
   - **Addons / TV sources** (`/config`): Stremio addons and custom M3U playlists.
3. Switch providers (MovieBox, 4KHDHub, Dramachi, Addons) with &lt;kbd&gt;Ctrl&lt;/kbd&gt;+&lt;kbd&gt;P&lt;/kbd&gt; or the provider picker, then start searching.

---

## Remote Controls

| Button | Action |
| :--- | :--- |
| &lt;kbd&gt;↑&lt;/kbd&gt; &lt;kbd&gt;↓&lt;/kbd&gt; &lt;kbd&gt;←&lt;/kbd&gt; &lt;kbd&gt;→&lt;/kbd&gt; | Navigate menus, lists, and categories (hold to scroll fast) |
| &lt;kbd&gt;OK&lt;/kbd&gt; / &lt;kbd&gt;Enter&lt;/kbd&gt; *(short)* | Select item · open native search dialog on search fields |
| &lt;kbd&gt;OK&lt;/kbd&gt; *(long)* · &lt;kbd&gt;Menu&lt;/kbd&gt; · &lt;kbd&gt;Info&lt;/kbd&gt; | Open the Quick Menu |
| &lt;kbd&gt;Back&lt;/kbd&gt; | Go back / close overlay (press again on home to exit) |
| &lt;kbd&gt;TV&lt;/kbd&gt; · &lt;kbd&gt;Guide&lt;/kbd&gt; · &lt;kbd&gt;Green&lt;/kbd&gt; | Open Native Live TV |
| &lt;kbd&gt;Search&lt;/kbd&gt; · &lt;kbd&gt;Red&lt;/kbd&gt; | Open quick text / command input |
| &lt;kbd&gt;Yellow&lt;/kbd&gt; | Favorite / unfavorite current title |
| &lt;kbd&gt;CH+&lt;/kbd&gt; / &lt;kbd&gt;CH-&lt;/kbd&gt; | Page up/down in TUI · next/previous channel in Live TV |

---

## Architecture & Builds

| Path | Role |
| :--- | :--- |
| `moviebox/` | Rust core (`moviebox-tui`) compiled as `libmoviebox.so` for `armeabi-v7a` and `arm64-v8a` |
| `android-tv/` | Android wrapper: Termux `TerminalView`, native poster overlay, player/resume bridge, Compose + Media3 Live TV (`LiveTvActivity`), auto-updater (`UpdateManager`) |

&lt;details&gt;
&lt;summary&gt;&lt;b&gt;Build from source (local scripts &amp; GitHub Actions)&lt;/b&gt;&lt;/summary&gt;

#### Local Scripts
```bash
# 1. Cross-compile libmoviebox.so for armeabi-v7a and arm64-v8a (requires Android NDK)
./build-rust.sh

# 2. Build the release APK inside android-tv/
./build-apk.sh
```

#### CI/CD (GitHub Actions)
Trigger the **Build MovieBox TV APK** workflow (`.github/workflows/build.yml`) in GitHub Actions. It compiles the Rust libraries, builds R8-minified per-ABI and universal signed APKs, and publishes a GitHub Release automatically.

&lt;/details&gt;

---

## Known Issues

- Third-party addons, IPTV playlists, and geo-locked streams depend on external providers and your ISP/region.
- FAT32-formatted USB drives cannot store single files larger than 4 GB.
- Hobby project: not guaranteed to be bug-free. Found something broken? [Open an issue](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2FMrGodFavourite%2FMovieBox-Tv%2Fissues).

## Community

Join the **[MovieBox TV Telegram group](https://www.google.com/search?q=https%3A%2F%2Ft.me%2F%2BzaQZHojweZA2Zjll)** for updates, announcements, and discussion.

## Credits

- **[MovieBox-Tui](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fmesamirh%2FMovieBox-Tui)** by **mesamirh** — original concept and Rust TUI core.
- **[AnyFilm](https://www.google.com/search?q=https%3A%2F%2Fgithub.com%2Fsolo12345689%2FAnyFilm)** by **solo12345689** — portions of code adapted for Live TV, IPTV parsing, and streaming features (MIT License).

> This is an unofficial, modified Android TV edition. Please report issues for this version in this repository rather than upstream.

## License

Released under the **[MIT License](https://www.google.com/search?q=LICENSE)**. Original code © **mesamirh** (MovieBox-Tui) and © **solo12345689** (AnyFilm); modifications © **MrGodFavourite**.

## Disclaimer

This app is solely a media client/player. It does **not** host, store, or distribute any media content. You are solely responsible for what you stream or download and for complying with the laws in your jurisdiction.
