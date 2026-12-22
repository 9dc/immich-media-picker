<img src="assets/icon.svg" width="64" height="64" alt="">

# Immich Media Picker for Android

A modern Android **CloudMediaProvider** & standalone media picker built with Kotlin and Jetpack Compose (targeting Android 16/17 / API 36, tested on **Oppo Find X9 Pro / ColorOS**) that unifies your self-hosted **Immich** server and your phone's **local storage** with zero duplicates.

## Features

- **Native Android System Photo Picker (`CloudMediaProvider`)**: Integrates directly into Android's built-in Photo Picker (WhatsApp, Instagram, Chrome, Telegram, Signal, etc.):
  - **All Immich media with zero duplicates**: Links cloud assets matching local files via `MediaColumns.MEDIA_STORE_URI` so Android deduplicates them natively.
  - **Favorites**: Syncs `IS_FAVORITE` directly into the Photo Picker's Favorites collection.
  - **Remote Albums**: Exposes owned and shared Immich albums (`onQueryAlbums` + `EXTRA_ALBUM_ID`).
  - **People**: Exposes Immich face clusters via `onQueryMediaCategories` (`PEOPLE_AND_PETS`), `onQueryMediaSets`, and `onQueryMediaInMediaSet` with real face thumbnails.
  - **Working Search**: Supports People/Album autocomplete (`onQuerySearchSuggestions`) and Immich Smart AI + Metadata + OCR search (`onSearchMedia`).
- **Built-in Photo Picker Test Button**: Launch Android's system Photo Picker directly from the app top bar (`▶ Test`) or Settings (`Test Photo Picker`) and inspect returned thumbnails, MIME types, file sizes, and `content://` URIs.
- **Full In-App Gallery, SAF `DocumentsProvider` & Picker Intents**:
  - Multi-layer deduplication engine (`deviceAssetId`, case-insensitive filename + size, lazy cached Base64 SHA-1 checksum, and timezone-aware timestamp matching).
  - Handles `ACTION_GET_CONTENT`, `ACTION_PICK`, `ACTION_PICK_IMAGES`, plus an Android Storage Access Framework `DocumentsProvider` and Standalone Share mode.
- **Self-Hosted Friendly Auth**: API Key (`x-api-key`) or Email & Password (`POST /api/auth/login`), encrypted in Android Keystore (AES-256-GCM), supporting LAN HTTP, user-installed CAs, and optional custom reverse-proxy headers (e.g. Cloudflare Access).

## Enable in Android Cloud Media Settings (ADB)

Android restricts third-party `CloudMediaProvider` apps via an allowlist. To enable **Immich Picker** in Android's **Cloud media settings**, run via ADB (USB or Wireless Debugging):

```bash
# For Release / Obtainium builds (com.immichpicker.app):
adb shell device_config override mediaprovider cloud_media_feature_enabled true
adb shell device_config override storage_native_boot cloud_media_feature_enabled true
adb shell device_config override mediaprovider allowed_cloud_providers com.immichpicker.app
adb shell device_config override storage_native_boot allowed_cloud_providers com.immichpicker.app
```

*(For local debug builds, use `com.immichpicker.app.debug`.)*

Then open **Cloud media settings** (or tap **Cloud Settings** inside the app's Settings screen) and select **Immich Picker**.

## Obtainium Auto-Updates

Add `https://github.com/9dc/immich-media-picker` in **Obtainium**. Every tagged release (`v*`) automatically builds and attaches a consistently signed `immich-media-picker-vX.Y.Z.apk` release asset.

## Build & Test

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
