<div align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.webp" width="120" height="120" alt="UISystem Tuner Logo" />
  <h1>UISystem Tuner</h1>
  <p>A modern, lightweight Android system tweaker built with <b>Material 3 (Material You)</b> and powered by <b>Shizuku</b> — customize your display, animations, and system UI without root privileges.</p>
</div>


> *Some parts of this app were made using Gemini 4 Hydrogen.*

## ✨ Features

- **Shizuku Integration** — executes privileged `ADB Shell (UID 2000)` commands directly via Binder without requiring Magisk or unlocked bootloader.
- **Display & Density Tweaks** — change screen DPI on the fly (`wm density`) and adjust minimum/peak refresh rates (`Hz`).
- **Interface & Animation Control** — fine-tune system animation scales and restart SystemUI in a single tap.
- **Material You Expressive UI** — dynamic wallpaper theming built 100% with Jetpack Compose.
- **Zero Background Overhead** — clean, native architecture with instant response and no tracking.

## 📋 Requirements

- Android **12L (API 32)** or higher
- Installed and running **[Shizuku](https://github.com)** service

## 🚀 Quick Start

1. Download the latest APK from the **Releases** tab.
2. Install and start the **Shizuku** service via Wireless Debugging or ADB.
3. Open **UISystem Tuner** and grant Shizuku permission when prompted.
4. Apply your preferred DPI, refresh rate, or UI tweaks.

## 🙏 Credits

- **[RikkaApps / Shizuku](https://github.com)** — for the Binder IPC bridge that makes non-root system tweaking possible.
