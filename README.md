# 📺 MovieBox TV

A lightweight, remote-first Android TV app for streaming, built with a Rust core.

> ⚠️ **Vibe-coded project.** This app was made with AI assistance ("vibe coding") and is **based on the original [MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui) by [mesamirh](https://github.com/mesamirh)**. All credit for the original idea and code goes to the original creator. Expect rough edges and bugs.

---

## ✨ Features

- Fully controllable with the TV remote (Up / Down / Left / Right / OK / Back)
- Press Back again to exit
- High-contrast focus highlights, easy to see from the couch
- Stremio-compatible addon support
- Favorites (movies, series, and Live TV channels)
- Built-in Live TV with default **Hindi (iptv-org)** playlist, iptv-org country & language presets, custom M3U URLs/files, favorites, recent channels, channel up/down switching, and stream failover
- Improved MovieBox provider with multi-host health cooldowns, automatic device region detection & fallback, H.264/H.265 stream selection, and play-info subtitles
- Choose an external player (mpv, VLC, Nova, MX Player) with per-channel HTTP header forwarding
- Low memory use, made for TV boxes with 1.5–2 GB RAM

## 📥 Install

1. Go to the [**Releases**](../../releases/latest) page.
2. Download the latest `.apk` file.
3. Copy it to your TV (USB drive, or download it directly on the TV).
4. On your TV, allow **Install unknown apps** for your file manager or browser.
5. Open the APK and install it.

## 🚀 First use

1. Open the app.
2. Go to **Settings** and add your addons.
3. Pick your preferred player.
4. Search, browse, or open **Live TV** from the menu (comes preloaded with **Hindi (iptv-org)**; add more countries, languages, or custom M3U URLs under **Live TV sources**).

## 🛠️ How it's built

Every time the source is updated in this repo, GitHub Actions builds the Rust core and the Android TV app automatically, then publishes a new APK in Releases.

## 🐞 Known issues

- Some addons or streams may not work on every device.
- Posters may be blurry on some TVs.
- This is a hobby project and is not guaranteed to be stable.

Found a bug? Open an [Issue](../../issues).

## Credits

Based on [mesamirh/MovieBox-Tui](https://github.com/mesamirh/MovieBox-Tui)
by mesamirh. This is an unofficial, modified version, built with the help of
AI. Bug reports for this version go to this repo's Issues, not the original
project.

## License

Licensed under the MIT License, the same as the original project.
See the [LICENSE](LICENSE) file. Original code © mesamirh; modifications
© MrGodFavourite.

## ⚖️ Disclaimer

This app is only a player/client. It does **not** host, store or distribute any content. You are fully responsible for what you watch and for following the laws in your country. Please respect copyright.
