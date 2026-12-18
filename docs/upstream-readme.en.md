# DeepKey

<p align="center">
  <a href="docs/branding/cover-16x9.png"><img src="docs/branding/cover-16x9.png" alt="DeepKey — Minimalist Offline Native IME for Android" width="100%"></a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-v1.3.1-007AFF" alt="v1.3.1">
  <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white" alt="Android 9+">
  <img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/offline-100%25-success" alt="100% Offline">
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

A minimalist, 100% offline native Android Input Method Editor (IME) modeled on the classic **iOS 18 flat** style. Built with pure Kotlin and Android Views on a single custom `Canvas` — no Jetpack Compose, no internet permission, designed for standard slab phones.

| Item | Details |
|---|---|
| **Version** | `v1.3.1` |
| **Package** | `com.copydeep.deepkey` |
| **Android Support** | Android 9+ (`minSdk 28` / `targetSdk 36`) |
| **ABI** | `arm64-v8a` (64-bit slab phones) |
| **License** | [GNU GPL v3.0](LICENSE) |

---

## Previews

| Dark · English (Long-Press Accents) | Light · Simplified Chinese |
|---|---|
| <img src="docs/screenshots/keyboard-dark.png" alt="Dark English Keyboard" width="420"> | <img src="docs/screenshots/keyboard-light.png" alt="Light Chinese Keyboard" width="420"> |

60-second promo video: [deepkey-promo-1080p60.mp4](docs/media/deepkey-promo-1080p60.mp4) (1080p60, playable directly on GitHub)

---

## Highlights

### 100% Offline Privacy
- **Zero network access**: no `INTERNET` permission; all input engines, local learning, and clipboard history run and stay entirely on-device.
- **No cloud backup or transfer**: cloud backup and device-transfer extraction are disabled; password and incognito fields automatically opt out of learning and sensitive clipboard capture.
- **Transparent local data**: inspect and clear English/Chinese dictionaries, emoji, kaomoji, and clipboard data individually or all at once in **Personal Data**.

### Bilingual English & Chinese Input
- **English QWERTY**: letters / numbers / symbols planes with offline QuickType predictions, local learning, raw-token cell, apostrophe-free contraction suggestions (`dont → don't`, `im → I'm`), fallback 1-edit spelling suggestions, and smart auto-capitalization (never auto-rewrites unchosen words).
- **Chinese Full Pinyin (QWERTY)**: powered by `librime 1.18.0` and precompiled `rime-ice` (ready out of the box with no on-device compile); supports bidirectional `zh/z`, `ch/c`, `sh/s` and `en/eng`, `in/ing` fuzzy pinyin, touch-aware 26-key pinyin correction (transposition, adjacent-key, and double-tap typos — both toggleable independently in settings), expandable candidate grid, prefix commits, and offline next-word prediction.
- **Chinese 9-Key (T9)**: mutually exclusive with Chinese QWERTY in **Keyboards**; supports portrait and split-pane landscape layouts, cascading pinyin locking and syllable cycling, 4-way flicks and cross long-press popups, punctuation tap cycling, and a numeric More page.
- **Field-aware adaptation**: adapts keyboard layout, capitalization, predictions, and Return actions cleanly across password, email, URL, numeric/phone, multiline, and terminal fields.

### Gestures & Built-in Tools
- **Spacebar trackpad**: long-press Space on both QWERTY and T9 to glide the cursor smoothly by grapheme cluster without losing editor focus at text boundaries.
- **Full gesture suite**: tap Globe to switch languages or long-press for Clipboard / Emoji / Hide; Shift tap/Caps/chord/slide, temporary page slides and 2-finger chords, accelerating grapheme-safe Backspace, and seamless rotation state continuity.
- **Emoji, Kaomoji & Local Clipboard**: full-page Unicode 17.0 emoji picker (filtered by system glyph support) and kaomoji strip; two-tab Favorites / Recent clipboard with full-text reader, inline delete confirmation, and a floating quick-paste capsule above the keyboard (automatically hidden in password fields).
- **Dedicated Settings**: independent EN/ZH app UI language, keyboard layout selector, sound/haptic/quick-paste/fuzzy-pinyin/pinyin-correction toggles, live portrait/landscape bottom-margin and font-size sliders, and offline open-source licenses.

---

## Installation & Setup

1. Download the latest APK (`deepkey-v1.3.1-arm64-v8a-release.apk`) from [Releases](https://github.com/CopyDeep/deepkey/releases).
2. Open **DeepKey**, tap **Enable Keyboard** in Android Settings, and select DeepKey in the input method picker.
3. Optional `adb` install (`--no-streaming` is required on some OEM ROMs such as ColorOS):
   ```bash
   adb install --no-streaming -r deepkey-v1.3.1-arm64-v8a-release.apk
   adb shell ime enable com.copydeep.deepkey/.ime.DeepKeyService
   adb shell ime set com.copydeep.deepkey/.ime.DeepKeyService
   ```

---

## Building from Source

### Requirements
- JDK 25 (Java 17 bytecode target), Android SDK (`compileSdk 37`, `build-tools 36.0.0`).
- Prebuilt `libdeepkey_rime.so` and `rime-ice-prebuilt.zip` are included; standard builds need no NDK/CMake.

### Build & Test
```bash
# Run all JVM unit tests
./gradlew :app:testDebugUnitTest --console=plain

# Build arm64-v8a debug APK (or use tools/build-apk.sh to output into dist/)
./gradlew :app:assembleDebug --console=plain
tools/build-apk.sh
```

With an unlocked `arm64-v8a` device connected (kept in the foreground), run instrumentation tests:
```bash
./gradlew :app:connectedDebugAndroidTest --console=plain
```

### Signed Release APK
Copy [keystore.properties.example](keystore.properties.example) to `keystore.properties` and fill it in (or set `DEEPKEY_STORE_FILE`, `DEEPKEY_STORE_PASSWORD`, `DEEPKEY_KEY_ALIAS`, and `DEEPKEY_KEY_PASSWORD`), then run:
```bash
tools/build-apk.sh release
```

> Optional rebuilds: only needed when upgrading `librime` or regenerating offline dictionaries/icons; see scripts under `tools/rime/`, `tools/prediction/`, `tools/emoji/`, `tools/kaomoji/`, and `tools/icon/`.

---

## License & Disclaimer

- Source code is licensed under the **GNU General Public License v3.0**; see [LICENSE](LICENSE).
- Full third-party attributions are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and viewable offline in **About → Open Source Licenses**.
- **Disclaimer**: DeepKey is an independent open-source project and is not affiliated with, authorized, or endorsed by Apple Inc. No proprietary Apple fonts, sounds, images, or code are bundled; all fonts, emoji glyphs, and key sounds are provided by the host Android system.
