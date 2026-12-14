<p align="center"><img src="patches-bundle.png" alt="" width="96"></p>

# Stremio Cast

A [Morphe](https://morphe.software) patch that brings **Chromecast casting back to Stremio for
Android phones** (`com.stremio.one` 2.7.0). Stremio 1.x could cast; the 2.x rewrite never got it back
([Stremio/stremio-bugs#1329](https://github.com/Stremio/stremio-bugs/issues/1329)).

<a href="https://morphe.software/add-source?github=ZuricZ/streamio-cast">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## Features

- **A cast button in Stremio's player**, among its own controls, like Stremio 1.x had it. It works with
  every player engine (ExoPlayer, VLC, mpv) and casts from where you are in the video.
- **Torrents and debrid streams**: torrents stream from Stremio's server on your phone over Wi-Fi.
- **Subtitles**: the addon subtitle you picked in the player goes to the TV, with its timing. Change the
  timing (0.25 s steps) and size while casting.
- **Remote control** styled like Stremio's player: play/pause, skip 10 s, seek, and the TV's volume (also
  with the phone's volume buttons).
- **Stremio's own Chromecast receiver**, the one 1.x used, with Google's standard receiver as an automatic
  fallback when a TV cannot run it.
- When you close the cast screen, Stremio's player picks up where the TV stopped.

| Cast to | Cast screen | Subtitles |
|---|---|---|
| <img src="docs/screenshots/cast-devices-connected.png" width="240"> | <img src="docs/screenshots/cast-screen-portrait.png" width="240"> | <img src="docs/screenshots/cast-subtitles.png" width="240"> |

## Install

1. Install [Morphe Manager](https://morphe.software) and add this repository: tap **Add to Morphe**
   above, or add `https://github.com/ZuricZ/streamio-cast` as a patch source.
2. Get Stremio **2.7.0** for arm64-v8a phones, for example the APKMirror bundle.
3. **Uninstall the official Stremio first.** The patched app is signed with another key, so Android will
   not install it over the official one. Sign in again afterwards.
4. Patch it with **Cast to Chromecast** and install.

To cast, start a video and tap the cast icon in the player's bottom bar. Your phone and the Chromecast
need to be on the same Wi-Fi.

You can also turn on **Play in external player** in Stremio's settings: then every video opens the cast
screen first, with **Play on this phone** to play it on the phone instead.

### Known limits

- **Sign in with Google** does not work in a re-signed app; sign in with email and password.
- Embedded subtitles (inside the video file) cannot be cast, only addon subtitles.
- With Google's fallback receiver, subtitle timing is fixed when the video starts; set it in Stremio's
  player before casting.
- Only Stremio 2.7.0 is supported. A newer Stremio may need an updated patch.

## Patches

<!-- PATCHES_START -->
> **[v1.1.0](https://github.com/ZuricZ/streamio-cast/releases/tag/v1.1.0)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`main`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**Stremio**](PATCHES.md#stremio-comstremioone) | 1 | `2.7.0` | [`com.stremio.one`](https://play.google.com/store/apps/details?id=com.stremio.one) |
<!-- PATCHES_END -->

## Development

Requires a JDK (17 or newer) and the Android SDK (`ANDROID_HOME`). Build the patches file with

```
./gradlew buildAndroid
```

The output is `patches/build/libs/patches-*.mpp`. Apply it with Morphe Desktop or Morphe Manager.

To patch an APK or an APKMirror bundle directly and verify the DEX files with the SDK tools:

```
./gradlew :patches:patchApk -PpatchApkInput=/abs/path/stremio.apkm -PpatchApkOutput=/abs/path/out-unsigned.apk
apksigner sign --ks <keystore> --out stremio-cast.apk /abs/path/out-unsigned.apk
```

Unit tests: `./gradlew :extensions:extension:testDebugUnitTest`. [CLAUDE.md](CLAUDE.md) has the findings
on both Stremio versions and on the receiver, and what is tested on a device.

### Repository layout

- `patches/`: the patch (Kotlin, Morphe patcher API). Target app and signature in
  `patches/.../shared/Constants.kt`.
- `extensions/extension/`: code merged into the patched app: the cast button, `CastActivity` and its
  views, and the bundled Cast and MediaRouter libraries.
- `testing/stremio-stand-in/`: a small R8-minified app whose external player contract builds the same
  intent as Stremio 2.7.0, to test the patch without Stremio. Package `com.stremio.one.standin`, so it
  installs next to Stremio. It has no control bar, so it gets no cast button.
- `receiver-test/`: the throwaway sender app that checked Stremio's receiver on a Chromecast.
- `scripts/extract_library_values.py` (run with the mediarouter, cast-framework, cast, base and basement
  AARs): regenerates `patches/src/main/resources/stremio/cast/library-values.xml` after a library update.

### How it works

1. The bytecode hook finds Stremio's external player contract by its strings (`return_result`,
   `startfrom`, `position`, `video/*`) and passes every intent it returns through `CastHook.wrap`.
   The external player intent becomes an intent for `CastActivity`; others are left alone.
2. A cast button in Stremio's player control bar, after its external player button. Stremio draws
   those icons with one composable (`jn.c` in 2.7.0); `ControlBarButtonHook` finds the call that
   draws the external player icon (by its drawable id and the function's shape) and adds
   `CastButton.compose(composer)` after it, which draws one more icon with the same function: the
   patch's `streamiocast_cast` drawable, with `CastClick` as onClick (the patch gives `CastClick` the
   app's `Function0` type). So the button looks, hides and lays out like Stremio's own and covers
   nothing. The stream, position and subtitle come from `StremioPlayerHooks`, which finds Stremio's
   player interface (its ExoPlayer, libVLC, mpv and YouTube engines implement it) by the track class's
   `Track(type=…)` string and its signatures, and hooks load, track selection, the subtitle list,
   subtitle delay and release. A tap pauses the player and opens `CastActivity` at its
   position, with the addon subtitle it shows (embedded ones cannot be cast). Closing it moves the
   player to where casting stopped, and plays on if casting stopped.
3. `CastActivity` shows a device picker (framework dialog, MediaRouter routes for the receiver),
   starts the Cast session, rewrites `127.0.0.1` to the phone's Wi-Fi address, loads the stream at the
   start position, stays open as a remote control laid out like Stremio's player (back, title,
   subtitles and cast icons; skip back/forward by 10 s, play/pause; TV volume; seek bar; Stremio's icons
   and font) and returns the position to Stremio. "Play on this phone" opens the external player
   Stremio would have opened. A subtitle goes through the phone's
   Stremio server (`/subtitles.vtt?from=…`, which converts it and sends CORS headers): to Stremio's
   receiver as a message after the load, to Google's as a text track. If Stremio's receiver does not start
   or cannot play, it retries once with Google's Default Media Receiver, for that cast. When the
   device reports that it does not know Stremio's receiver, the default one is remembered; a "Use
   Stremio's receiver again" button undoes that.
4. Morphe drops an extension class when the app has one of the same name, and the app's copy is
   shrunk by R8. So the extension build gives the bundled libraries' classes their own names
   (`IconCompat` becomes `IconCompat$$sc`, same package). It keeps the names of what is found by
   name or cannot collide: Cast, R and platform classes, classes named in library manifests or looked
   up by name, classes with native methods, `android.support` Parcelables, and the types in their
   APIs. `extensions/extension/build/morphe/relocation.txt` lists them with the reason. The
   libraries' `META-INF/services` files are renamed the same way and added to the APK. For kept
   classes that the app also has, `SharedClasses` adds missing members when the app's copy is the
   extension's copy minus members (same flags and code), and logs the rest.
5. Morphe merges extension code but not library resources. The resource patch adds the manifest
   entries and the value resources of the Cast and MediaRouter libraries. The library R classes come with
   the extension, so their ids are wrong in Stremio; `LibraryResources.remap` sets them to Stremio's ids
   by name at runtime, before any Cast code runs. Library UI (layouts, drawables, styles) is not used.

Based on [morphe-patches-template](https://github.com/MorpheApp/morphe-patches-template). Release
workflow notes from the template:

- Make changes on the `dev` branch and use semantic commits (`feat:`, `fix:`, `chore:`).
  `feat:` and `fix:` create pre-releases; merge `dev` into `main` (merge, not squash) for a stable release.
- Releases are created only by `.github/workflows/release.yml`. Do not edit generated files
  (`patches-list.json`, `patches-bundle.json`, `PATCHES.md`, `CHANGELOG.md`) by hand.
- In the GitHub repo settings, enable Settings > Actions > General > "Allow GitHub Actions to create and approve pull requests".

## License

[GPLv3](LICENSE), with the Morphe [NOTICE](NOTICE). This project is not affiliated with Stremio, Google
or the Morphe project. Chromecast is a trademark of Google LLC.
