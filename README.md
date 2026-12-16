# PDF Folio

A PDF reader and editor for Android and Windows, with an AI assistant (Gemini),
cloud OCR and Office-to-PDF conversion (Nutrient), and read-aloud voices.

Downloads are on the [Releases](../../releases) page:
the Android APK (`PDF-Folio-<version>.apk`) and the Windows installer
(`PDF-Folio-<version>-Windows.exe`).

## Layout

- `android/` – Kotlin + Jetpack Compose app (Gradle).
- `windows/` – Electron app.

## Secrets

API keys and the signing keystore are **not** in this repository.
Each app reads them from a `local.properties` file that git ignores;
copy `local.properties.example` in `android/` or `windows/` and fill it in.

## Building

**Android:** `cd android && gradle assembleRelease` (needs the Android SDK, JDK 17).
Release builds are signed only when the `signing.*` values are set.

**Windows:** `cd windows && npm install && node tools/make-keys.js && npm run dist`
(see `package.json` for the scripts).

## AudioBooks (Android)

`audiobooks/` is a separate small Android app: upload a ZIP of MP3s and listen to it as an
audiobook, chapter after chapter, with your place saved. Build it like PDF Folio:
`cd audiobooks && gradle assembleRelease` (signing values in `audiobooks/local.properties`).
