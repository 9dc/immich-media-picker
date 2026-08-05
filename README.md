# Immich Media Picker

Immich Media Picker connects a self-hosted Immich library to Android's system Photo Picker. Apps that launch `ACTION_PICK_IMAGES` can browse Immich alongside on-device photos without receiving broad access to the library.

The project targets Android 14+ and takes advantage of Android 16's cloud search and media-category APIs. It is designed for the OPPO Find X9 Pro / ColorOS 16, while remaining compatible with other Android 14+ devices that use the Android system Photo Picker.

## What works

- Reverse-chronological Immich photo and video timeline with pagination
- Immich albums, including shared-album asset queries
- Immich smart search in the Android 16 Photo Picker
- Named people as an Android 16 “People & pets” category and search suggestions
- Local-first selection: exact filename/byte-size matches are linked to their existing `MediaStore` URI
- Cached Immich thumbnails and full-resolution originals downloaded only when Android requests them
- API-key storage encrypted with AES-GCM using a non-exportable Android Keystore key
- Immich sync-stream updates and deletions, with a periodic full-refresh fallback for restricted API keys
- Immich v2 and v3 response compatibility

## Platform limitation

Android currently limits cloud media providers to apps nominated through its OEM pilot program. A self-installed build therefore needs a one-time ADB `device_config` override. This is an Android platform restriction, not an Immich restriction. See [Android's cloud media provider eligibility notes](https://developer.android.com/guide/topics/providers/cloud-media-provider#eligibility).

Only one cloud media provider can be active per Android profile. Enabling this app may replace Google Photos or another current cloud provider until the override is removed.

## Build and install

Requirements: JDK 17 and Android SDK 36.

```bash
./gradlew testDebugUnitTest assembleDebug lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug application ID is `io.github.immichmediapicker.debug`; release builds use `io.github.immichmediapicker`.

## Install with Obtainium

Signed APKs are attached to versioned GitHub releases. Add this repository URL to Obtainium:

```text
https://github.com/9dc/immich-media-picker
```

Because the repository is private, create a fine-grained GitHub personal access token that can access this repository with read-only **Contents** permission. Paste it under Obtainium's **Settings → Source-specific settings → GitHub API token**, then add the repository URL. Keep the token private.

The release and debug builds are separate Android apps. To move from a debug installation, install and configure the release first, switch the ADB allowlist to `io.github.immichmediapicker`, and make `io.github.immichmediapicker.cloudmedia` the active provider before uninstalling the debug app.

## Set up on an OPPO Find X9 Pro

1. Open **Immich Media Picker**.
2. Enter the Immich server URL and a dedicated API key, then tap **Connect**.
3. Grant full photo and video access. This is optional for cloud access but required to prefer matching originals already on the phone.
4. Enable Developer options and USB debugging (or Wireless debugging) in ColorOS.
5. Copy the commands shown by the app and run them from a computer with ADB. The app inserts its exact debug or release package name automatically.
6. Reboot, open the app, and tap **Test system picker**. Choose Immich in the Photo Picker's cloud-media settings if it is not selected automatically.

The Android 16 commands configure both DeviceConfig namespaces used by AOSP:

```bash
adb shell device_config override mediaprovider allowed_cloud_providers io.github.immichmediapicker.debug
adb shell device_config override mediaprovider cloud_media_feature_enabled true
adb shell device_config override storage_native_boot allowed_cloud_providers io.github.immichmediapicker.debug
adb shell device_config override storage_native_boot cloud_media_feature_enabled true
adb reboot
```

Verify the allowlist with:

```bash
adb shell device_config get mediaprovider allowed_cloud_providers
adb shell device_config get storage_native_boot allowed_cloud_providers
```

If a ColorOS build does not recognize `device_config override`, replace `override` with `put` in the first four commands. If OPPO removes the AOSP cloud-provider hook from a regional firmware build, a regular app cannot restore it; capture `adb logcat -s PhotoPicker MediaProvider ImmichCloudProvider` when reporting the issue.

## Immich API-key permissions

Create a dedicated key rather than reusing an administrative key. These permissions cover the main features:

- `asset.read`, `asset.view`, `asset.download`
- `album.read`
- `person.read`
- `user.read`

For efficient change and deletion tracking, also grant `sync.stream` and `syncCheckpoint.update`. Without those optional permissions, the provider changes its collection generation every 15 minutes so Android performs a safe full refresh.

The app never embeds a key in source or BuildConfig, never logs it, and excludes credentials and cache files from Android backup/device transfer. HTTPS is strongly recommended. Cleartext and user-installed certificate authorities are permitted to support LAN-only and private-PKI Immich deployments; the setup screen warns for HTTP URLs.

## Local-first matching and caching

The provider returns `CloudMediaProviderContract.MediaColumns.MEDIA_STORE_URI` when an Immich asset has an exact local filename and byte-size match. If Immich does not expose file size, a unique filename plus a capture-time match within two seconds is accepted. Android can then use the local item and suppress a duplicate cloud row.

Remote preview cache is capped at 256 MiB and selected originals at 2 GiB, using least-recently-used eviction. Disconnecting removes the connection and both caches.

## Project layout

- `data/ImmichApi.kt` — authenticated Immich v2/v3 HTTP calls
- `data/ImmichRepository.kt` — paging, sync state, local-first opening, and disk caching
- `local/LocalMediaIndex.kt` — permission-aware `MediaStore` matching
- `provider/ImmichCloudMediaProvider.kt` — Android 14–16 cloud picker contract
- `ui/SetupActivity.kt` — connection, permission, activation, and picker test UI

This project is not affiliated with or endorsed by Immich or OPPO.
