# XStream IPTV Android App

This is a **standalone Android application** project. It is intentionally separate from the CloudStream plugin modules in the parent repository.

## Targets

- Android phones and tablets
- Android TV
- One Kotlin + Jetpack Compose codebase
- Adaptive navigation: bottom navigation on compact screens, left navigation rail on TV / wide screens
- Visible focus borders and D-pad-friendly selectable cards

## Open in Android Studio

Open this folder itself:

`XStreamIPTVApp/`

Do not open the parent CloudStream plugin project when working on the standalone app.

## Build

From this folder:

```bash
./gradlew :app:assembleDebug
```

On Windows:

```bat
gradlew.bat :app:assembleDebug
```

The debug APK is created at:

`app/build/outputs/apk/debug/app-debug.apk`

## Current stage

The first commit establishes the standalone app structure and adaptive visual home-screen prototype. The cards currently use sample data. Xtream Codes login, M3U importing, persistent profiles, EPG data, live playback, favourites storage and phone-TV sync are not connected yet; these will be implemented as app features rather than CloudStream plugin settings.

## Separation from CloudStream

The parent repository's `settings.gradle.kts` explicitly excludes `XStreamIPTVApp` from the CloudStream multi-project build. Its source is also excluded from the parent provider validator. The CloudStream plugin publisher only packages `.cs3` files and `plugins.json`; this folder is not a plugin and will not be published as one.
