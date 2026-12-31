<div align="center">

# MovieBox TV

**A clean, remote-friendly Android TV app for streaming movies, TV series, and live television.**

<p>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest">
    <img src="https://img.shields.io/github/v/release/MrGodFavourite/MovieBox-Tv?style=for-the-badge&logo=github&color=7c3aed&labelColor=18181b" alt="Latest Release" />
  </a>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/releases">
    <img src="https://img.shields.io/github/downloads/MrGodFavourite/MovieBox-Tv/total?style=for-the-badge&color=0ea5e9&labelColor=18181b" alt="Total Downloads" />
  </a>
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/MrGodFavourite/MovieBox-Tv/build.yml?style=for-the-badge&logo=githubactions&logoColor=white&label=Build&labelColor=18181b" alt="Build Status" />
  </a>
  <img src="https://img.shields.io/badge/Android-7.0%2B-3ddc84?style=for-the-badge&logo=android&logoColor=white&labelColor=18181b" alt="Android 7.0+" />
  <a href="LICENSE">
    <img src="https://img.shields.io/github/license/MrGodFavourite/MovieBox-Tv?style=for-the-badge&color=10b981&labelColor=18181b" alt="MIT License" />
  </a>
  <a href="https://t.me/+zaQZHojweZA2Zjll">
    <img src="https://img.shields.io/badge/Telegram-Community-26A5E4?style=for-the-badge&logo=telegram&logoColor=white&labelColor=18181b" alt="Telegram Group" />
  </a>
</p>

<p>
  <a href="#features">Features</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#installation">Installation</a> ·
  <a href="#remote-controls">Remote Controls</a> ·
  <a href="#credits">Credits</a> ·
  <a href="https://github.com/MrGodFavourite/MovieBox-Tv/issues">Report an Issue</a>
</p>

<br />

<img src="docs/screenshots/overview.png" alt="MovieBox TV Overview" width="100%" />

</div>

> [!NOTE]
> **MovieBox TV** is an independent, community-built Android TV edition inspired by [MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui) by **mesamirh**, with Live TV features adapted from [AnyFilm](https://github.com/solo12345689/AnyFilm) by **solo12345689**. It is actively developed as a hobby project, so occasional bugs may occur.

---

## Features

### Movies & TV Series
- **All-in-one catalog:** Discover trending and popular movies and shows, or search across multiple built-in sources and compatible streaming add-ons from a single interface.
- **Continue Watching & Favorites:** Automatically keeps track of what you are watching and lets you save favorite titles and channels to your home screen for quick access.
- **Flexible playback:** Watch using your preferred video player—including **mpv**, **Nova**, **VLC**, or **MX Player**—with subtitle support and automatic resume right where you left off.
- **Offline downloads:** Save movies and episodes to your device's internal storage or a connected USB drive / SD card to watch later.

### Built-In Live TV
- **Ready-to-watch channels:** Stream live Indian and international channels right inside the app, browse channels by country, or add your own playlists.
- **TV-style viewing:** Flip through channels with your remote, switch audio languages, adjust screen fit, pin your favorite channels, lock the screen, or use Picture-in-Picture mode.

### Made for the Big Screen
- **Remote-first design:** Built specifically for Android TV and Fire TV with crisp artwork, smooth D-pad navigation, and customizable themes (including pure-black OLED and Mocha).
- **Phone-assisted setup:** Add long streaming add-on links from your phone's web browser instead of typing them out with a TV remote.
- **Backup & automatic updates:** Back up and restore your settings, favorites, watch history, and add-ons anytime, and update the app directly from the Settings menu when a new version is released.

---

## Screenshots

| Home | Search & Quick Menu |
| :---: | :---: |
| ![Home](docs/screenshots/home.png) | ![Search and Quick Menu](docs/screenshots/search.png) |
| **Live TV** | **Settings** |
| ![Live TV](docs/screenshots/livetv.png) | ![Settings](docs/screenshots/settings.png) |

---

## Installation

1. Download the right installer (`.apk`) for your device from the **[Latest Release](https://github.com/MrGodFavourite/MovieBox-Tv/releases/latest)**:

   | Version | Best For |
   | :--- | :--- |
   | `armeabi-v7a` | Most 32-bit Android TV boxes and Fire TV Sticks (such as Mi TV) |
   | `arm64-v8a` | Newer 64-bit Android TVs and modern Android phones |
   | `x86_64` | Windows Subsystem for Android and Intel/AMD Android devices |
   | `universal` | Any Android device—choose this if you are unsure |

2. Transfer the APK to your TV, allow **Install unknown apps** when prompted, and install it.
3. Once installed, you can install future updates right inside the app under **Settings → Storage & Updates**.

### Getting Started

1. Open **MovieBox TV** and head to **Settings** (or press <kbd>Menu</kbd> on your remote).
2. Choose your preferred video player (such as **mpv**, **Nova**, **VLC**, or **MX Player**) and set a download folder if you plan to save videos offline.
3. Optionally add extra streaming add-ons from your phone browser under **Sources & Addons**.
4. Browse the home screen, search for a title, or open **Live TV** to start watching.

---

## Remote Controls

| Button | Action |
| :--- | :--- |
| <kbd>↑</kbd> <kbd>↓</kbd> <kbd>←</kbd> <kbd>→</kbd> | Move across menus, rows, and categories (hold to scroll faster) |
| <kbd>OK</kbd> / <kbd>Enter</kbd> *(short press)* | Select an item or open details |
| <kbd>Menu</kbd> · <kbd>OK</kbd> *(long press)* | Open the quick menu |
| <kbd>Search</kbd> | Jump straight to search |
| <kbd>Back</kbd> | Go back or close overlays (press again on Home to exit) |
| <kbd>CH+</kbd> / <kbd>CH-</kbd> | Switch to the next or previous channel in Live TV |
| <kbd>Play / Pause</kbd> | Pause or resume playback in Live TV |

---

## Good to Know

- **Stream availability:** Live channels and third-party add-ons rely on external providers and may vary by region or internet provider.
- **USB drive limits:** USB drives formatted as FAT32 cannot store individual downloaded files larger than 4 GB.
- **Feedback:** If you run into a problem or have a suggestion, please [open an issue](https://github.com/MrGodFavourite/MovieBox-Tv/issues).

---

## Community

Join the **[MovieBox TV Telegram group](https://t.me/+zaQZHojweZA2Zjll)** for release announcements, tips, and community discussion.

## Credits

- **[MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui)** by **mesamirh** — original project and core concept.
- **[AnyFilm](https://github.com/solo12345689/AnyFilm)** by **solo12345689** — inspiration and adapted code for Live TV features (MIT License).

> This is an unofficial Android TV edition. Please report any issues for this app in this repository rather than to the original projects.

## License

Released under the **[MIT License](LICENSE)**. Original work © **mesamirh** (MovieBox-Tui) and © **solo12345689** (AnyFilm); modifications © **MrGodFavourite**.

## Disclaimer

MovieBox TV is solely a media client and player. It does **not** host, store, or distribute any media content. Users are solely responsible for the content they stream or download and for complying with applicable laws in their jurisdiction.
