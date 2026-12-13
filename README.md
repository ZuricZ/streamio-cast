# Stremio Cast patches for Morphe

Morphe patches that restore Chromecast casting in Stremio for Android phones
(`com.stremio.one` 2.7.0). Casting existed in Stremio 1.x and was never rebuilt in the 2.x rewrite.

**Status:** in development. No patches are published yet. See [CLAUDE.md](CLAUDE.md) for the
findings, the patch design and the order of work.

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/xyz-user/xyz-patches

<a href="https://morphe.software/add-source?github=xyz-user/xyz-patches">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## 🩹 Patches list

<!-- PATCHES_START -->
<!-- Do not modify this section by hand. The patch list is generated when release.yml creates a new release. -->

#### The list of patches appears here after the first release.
<!-- PATCHES_END -->

## Repository layout

- `patches/`: the patches (Kotlin, Morphe patcher API). Target app in `patches/.../shared/Constants.kt`.
- `extensions/extension/`: code merged into the patched app (the Cast hook and `CastActivity` go here).
- `receiver-test/`: throwaway sender app to test the Cast receiver ID (step 1). Not part of the patches.

## Development

Requires a JDK (17 or newer) and the Android SDK (`ANDROID_HOME`). Build the patches file with

```
./gradlew buildAndroid
```

The output is `patches/build/libs/patches-*.mpp`. Apply it with Morphe Desktop or Morphe Manager.

Based on [morphe-patches-template](https://github.com/MorpheApp/morphe-patches-template). Release
workflow notes from the template:

- Make changes on the `dev` branch and use semantic commits (`feat:`, `fix:`, `chore:`).
  `feat:` and `fix:` create pre-releases; merge `dev` into `main` (merge, not squash) for a stable release.
- Releases are created only by `.github/workflows/release.yml`. Do not edit generated files
  (`patches-list.json`, `patches-bundle.json`, `PATCHES.md`, `CHANGELOG.md`) by hand.
- In the GitHub repo settings, enable Settings > Actions > General > "Allow GitHub Actions to create and approve pull requests".
