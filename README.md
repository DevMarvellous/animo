# Animo 🎬

A professional 2D frame-by-frame animation app for Android, built to run smoothly
even on low-end phones (2 GB RAM). Inspired by RoughAnimator.

## 📲 How to install on your phone

1. Open this repository's **Releases** page in your phone browser:
   `https://github.com/<owner>/animo/releases`
2. Download the latest `Animo-vX.Y.Z.apk`
3. Tap the downloaded file and allow "install from unknown sources" if asked
4. Done — updates install right over the old version

## Features (V1)

- Frame-by-frame drawing: pencil, pen, marker, eraser
- Layers with opacity, reorder, merge
- Timeline with onion skin, frame holds, multi-select, loop playback
- Audio import with waveform and synced playback
- Export to MP4 (with audio), GIF, and PNG sequence
- Autosave and crash recovery — never lose work
- Dark theme, built for touch

## Development

All APKs are built in the cloud by GitHub Actions (see `.github/workflows/build.yml`).
Versions are pinned in `gradle/libs.versions.toml` — do not bump casually.

Architecture: single `:app` module, Kotlin + Jetpack Compose UI with a custom
hardware-accelerated drawing View. See the phase plan in the project docs.
