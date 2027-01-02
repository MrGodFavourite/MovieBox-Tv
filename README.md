<div align="center">

# MovieBox TV

**A fast, pure-Kotlin Android TV client for streaming movies, TV series, anime, and live television — designed for 10-foot screens and lightweight TV boxes.**

<p>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest">
    <img src="https://img.shields.io/github/v/release/MrGodFavourite/MovieBox-Tv?style=for-the-badge&logo=github&color=7c3aed&labelColor=111318" alt="Latest Release" />
  </a>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/releases">
    <img src="https://img.shields.io/github/downloads/MrGodFavourite/MovieBox-Tv/total?style=for-the-badge&color=0ea5e9&labelColor=111318" alt="Total Downloads" />
  </a>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/MrGodFavourite/MovieBox-Tv/build.yml?style=for-the-badge&logo=githubactions&logoColor=white&label=Build&labelColor=111318" alt="Build Status" />
  </a>
  <img src="https://img.shields.io/badge/Kotlin-Compose_TV-7f52ff?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=111318" alt="Pure Kotlin & Compose" />
  <img src="https://img.shields.io/badge/Android-7.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white&labelColor=111318" alt="Android 7.0+" />
  <a href="LICENSE">
    <img src="https://img.shields.io/github/license/MrGodFavourite/MovieBox-Tv?style=for-the-badge&color=10b981&labelColor=111318" alt="MIT License" />
  </a>
  <a href="https://t.me/+zaQZHojweZA2Zjll">
    <img src="https://img.shields.io/badge/Telegram-Community-26A5E4?style=for-the-badge&logo=telegram&logoColor=white&labelColor=111318" alt="Telegram Community" />
  </a>
</p>

<p>
  <a href="#highlights">Highlights</a> ·
  <a href="#built-in-providers--stremio-addons">Providers</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#themes">Themes</a> ·
  <a href="#installation">Installation</a> ·
  <a href="#remote-controls">Controls</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#credits">Credits</a>
</p>

<br />

<img src="docs/screenshots/overview.png" alt="MovieBox TV Overview" width="100%" />

</div>

> [!NOTE]
> **MovieBox TV** is an independent, community-built Android TV application written in pure Kotlin + Jetpack Compose, inspired by [MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui) by **mesamirh** with Live TV integrations adapted from [AnyFilm](https://github.com/solo12345689/AnyFilm) by **solo12345689**.

---

## Highlights

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>Unified Multi-Source Catalog</h3>
      Browse trending movies, regional cinema, web series, and anime across <strong>4 built-in providers</strong> and <strong>Stremio addons</strong> (with Cinemeta pre-installed) from one D-pad interface.
    </td>
    <td width="50%" valign="top">
      <h3>Built-In Media3 + External Players</h3>
      Stream immediately with the integrated <strong>Media3 / ExoPlayer</strong> engine (subtitle tracks, audio switching, local HLS/DASH relay proxy, resume) or hand off seamlessly to <strong>mpv</strong>, <strong>Nova</strong>, <strong>VLC</strong>, or <strong>MX Player</strong>.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>TV-Grade Live TV</h3>
      Stream Indian and international live channels right inside the app, filter by country or category, pin favorites, switch audio tracks, adjust aspect ratio, lock the screen, or use Picture-in-Picture.
    </td>
    <td width="50%" valign="top">
      <h3>Fast &amp; Responsive on TV Hardware</h3>
      Engineered for smooth D-pad navigation with Compose Strong Skipping, AOT baseline profiles, uncompressed DEX fast-start, R8 full-mode optimization, persistent 50 MB poster disk caching, offline downloads (internal or USB), and in-app updates.
    </td>
  </tr>
</table>

---

## Built-In Providers & Stremio Addons

Switch sources anytime directly from the **Home Source Menu** or install any Stremio addon from **Settings → Sources & Addons → Stremio Addons**:

| Source | Focus | Highlights |
| :--- | :--- | :--- |
| **MovieBox** | Movies, Series, Global & Regional | Multi-audio dubs, high-bitrate streams, rich metadata |
| **4KHDHub** | High-Bitrate Movies & Series | Multi-mirror 1080p/4K direct streams with quality & codec badges |
| **MX Player** | Indian Movies, Web Series & Shows | Native catalog browsing and HLS stream playback |
| **AniFam** | Anime | Sub & dub anime catalog and episode playback |
| **Stremio Addons** | Catalogs, Metadata, Streams & Subtitles | Ships with **Cinemeta** ready out of the box; shows full multi-line addon stream details (cached status, filenames, audio/HDR info, size, seeders) alongside parsed badges; install any `https://.../manifest.json` or `stremio://...` addon from your phone browser (PIN-protected LAN bridge) or directly on TV |

---

## Screenshots

| Home | Search & Quick Menu |
| :---: | :---: |
| ![Home](docs/screenshots/home.png) | ![Search and Quick Menu](docs/screenshots/search.png) |
| **Live TV** | **Settings** |
| ![Live TV](docs/screenshots/livetv.png) | ![Settings](docs/screenshots/settings.png) |

---

## Themes

MovieBox TV includes **12 zero-overhead flat themes** synchronized across Home, Details, Search, Settings, Dialogs, Live TV, and the Built-in Player:

- **True Pure-Black OLED (`#000000` everywhere — backgrounds, rails, panels, cards, hero gradients, and overlays):** `OLED` · `OLED Crimson` · `OLED Emerald` · `OLED Gold`
- **Dark Cinema & Developer Palettes:** `Mocha` · `Cinema Crimson` · `Emerald Noir` · `Amber Gold` · `Nord Frost` · `Tokyo Night` · `Dracula` · `Rose Pine`

---

## Installation

1. Download the matching `.apk` for your device from the **[Latest Release](https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest)**:

   | ABI Variant | Recommended For |
   | :--- | :--- |
   | `armeabi-v7a` | 32-bit Android TV boxes & Fire TV Sticks (e.g. Mi TV, older Android TVs) |
   | `arm64-v8a` | Modern 64-bit Android TVs, Google TV streamers, and Android phones |
   | `x86_64` | Intel/AMD Android devices and emulators |
   | `universal` | Works on any Android device — choose this if unsure |

2. Sideload the APK onto your TV, allow **Install unknown apps** when prompted, and open **MovieBox TV**.
3. Future releases can be installed directly inside the app via **Settings → Storage & Updates**.

### Quick Setup
1. Open **Settings** (or press <kbd>Menu</kbd> on your remote).
2. Choose **Built-in Player (Media3)** or your preferred external player (**mpv**, **Nova**, **VLC**, **MX Player**).
3. Toggle your preferred built-in providers or install **Stremio Addons** under **Sources & Addons**.
4. Pick one of the 12 themes under **Appearance** and start watching.

---

## Remote Controls

| Remote Key | Action |
| :--- | :--- |
| <kbd>↑</kbd> <kbd>↓</kbd> <kbd>←</kbd> <kbd>→</kbd> | Navigate rails, rows, seasons, episodes, and streams (hold to scroll faster) |
| <kbd>OK</kbd> / <kbd>Enter</kbd> *(short press)* | Open title details, switch language/season/episode, or start playback |
| <kbd>Menu</kbd> · <kbd>OK</kbd> *(long press)* | Open the quick context menu |
| <kbd>Search</kbd> | Jump directly to global search |
| <kbd>Back</kbd> | Close overlays or navigate back (press twice on Home to exit) |
| <kbd>CH+</kbd> / <kbd>CH-</kbd> | Zap to the next or previous channel in Live TV |
| <kbd>Play / Pause</kbd> | Toggle playback pause in the built-in player and Live TV |

---

## Building from Source

Requires **JDK 17** and the Android SDK (`compileSdk 34`, `minSdk 24`):

```bash
git clone https://github.com/MrGodFavourite/MovieBox-Tv.git
cd MovieBox-Tv/android-tv
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Generated APKs are placed under `android-tv/app/build/outputs/apk/`.

---

## Community & Support

- **Telegram Group:** Join the **[MovieBox TV Telegram Community](https://t.me/+zaQZHojweZA2Zjll)** for release announcements, Stremio addon tips, and support.
- **Bug Reports & Feature Requests:** Open a ticket on **[GitHub Issues](https://github.com/MrGodFavourite/MovieBox-Tv/issues)**.
- **Storage Note:** USB drives formatted as FAT32 cannot store individual downloaded files larger than 4 GB.

---

## Credits

- **[MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui)** by **mesamirh** — original project and core concept.
- **[AnyFilm](https://github.com/solo12345689/AnyFilm)** by **solo12345689** — Live TV features (MIT License).
- **[Stremio Addon Protocol](https://github.com/Stremio/stremio-addon-sdk)** — open addon manifest, catalog, metadata, stream, and subtitle protocol.

> This is an unofficial Android TV project. Please report issues in this repository rather than to upstream projects.

## License

Released under the **[MIT License](LICENSE)**. Original work © **mesamirh** (MovieBox-Tui) and © **solo12345689** (AnyFilm); modifications © **MrGodFavourite**.

## Disclaimer

MovieBox TV is solely a media client and player. It does **not** host, store, or distribute any media content. Users are solely responsible for the content they stream or download and for complying with applicable laws in their jurisdiction.
