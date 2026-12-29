# PdfViewer — Fire TV APK

[![CI](https://github.com/IamSRC12/FireTV-PDF-Viewer/actions/workflows/ci.yml/badge.svg)](https://github.com/IamSRC12/FireTV-PDF-Viewer/actions/workflows/ci.yml)
[![Latest Release](https://img.shields.io/github/v/release/IamSRC12/FireTV-PDF-Viewer?style=flat-square)](https://github.com/IamSRC12/FireTV-PDF-Viewer/releases/latest)
[![License](https://img.shields.io/github/license/IamSRC12/FireTV-PDF-Viewer?style=flat-square)](LICENSE)

Native Android TV PDF viewer (Kotlin, framework-only — no AndroidX/Leanback
dependencies, ~910 KB APK). Uses the platform `PdfRenderer` with an LRU bitmap
cache and background pre-rendering of neighbouring pages for instant turns on
Fire TV Stick Lite hardware.

- **[Download Latest Release (`v1.2.0`)](https://github.com/IamSRC12/FireTV-PDF-Viewer/releases/latest)** · [Changelog](CHANGELOG.md) · [MIT License](LICENSE)


## Preview (Fire TV Stick Lite)

![Fire TV PDF Viewer with On-Screen Options Menu](assets/preview.png)

| Reading View | On-Screen Menu (Real Capture) |
|---|---|
| ![Clean Reading View](assets/preview-reading.png) | ![Fire TV Menu Options](assets/preview-menu.png) |

### v1.2 — speed + last-page restore (Stick Lite tuning)

Root causes fixed: pages used to render **twice** (small preview, then a
full-size copy), prefetch work competed with the page being waited for, the
old page was blanked while a new one rendered, and a PDF opened from a file
manager could not be reopened next launch because the URI grant had expired.

- **One render per page**, sized to what's actually on screen (capped at
  3.2 Mpx / 2560 px wide), on a single priority worker thread: the requested
  page always jumps ahead of prefetch. Stale queued renders are dropped when
  you flip pages fast.
- **Next page pre-rendered while you read** (previous page after that), so
  normal turns are an instant bitmap blit. The page you're reading stays on
  screen while a cold page renders — no black flash.
- **Last document + exact page always restore**: the opened PDF is copied into
  app-private storage (on a background thread) and reopened from there on the
  next launch; the page is saved on every turn and committed on exit. Books
  last opened with v1.0 resume at their old page too (legacy per-file page
  fallback) the first time you reopen them.
- Verified on a real Fire TV Stick Lite (2 GB): prefetched turn shows the new
  page in the very next frame; force-stop + relaunch restores the exact page.
  A pathological page (thousands of vector shapes) can still take a few
  seconds the first time — that is `PdfRenderer` itself; ordinary text/image
  pages (notes, books) render in a fraction of a second and are then prefetched.

See `../pdf-viewer/README.md` for install-on-stick steps and the full remote
control list.

## Build

Requires JDK 17 and Android SDK platform 34 / build-tools 34.

```bat
gradlew.bat assembleDebug
```
Output: `app/build/outputs/apk/debug/app-debug.apk`
(a ready-to-install copy is at `PdfViewer.apk` in this folder).

Or open this folder in Android Studio and run the `app` configuration.

## Layout

- `MainActivity.kt` — fullscreen page view, D-pad handling (page turn / pan /
  zoom / Fit Page / Fit Width), menu overlay, immersive mode, SAF file picker,
  last-file + last-page persistence.
- `PdfEngine.kt` — `PdfRenderer` wrapper: single low-priority render thread,
  LRU bitmap cache keyed by page+scale, generation-based cancellation of stale
  renders, neighbour prefetch.
- Icons/banner generated into `res/drawable-*` (TV banner at `drawable-xhdpi/banner.png`).
