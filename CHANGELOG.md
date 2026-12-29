# Changelog

All notable changes to **FireTV-PDF-Viewer** are documented in this file.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- Pure-JVM `PdfGeometry` and `ByteLruPolicy` helpers with JUnit 4 unit tests run in CI (`./gradlew testDebugUnitTest`).
- Weekly Dependabot updates for Gradle and GitHub Actions.

## [1.2.0] - 2026-12-26

### Changed
- Single-render-per-page pipeline capped at 3.2 Mpx / 2560 px wide on a single priority worker thread.
- Neighbor-page prefetching without blanking the currently displayed page during cold renders.
- App-private PDF copy and exact last-page restore across force-stops and relaunches on Fire TV Stick Lite.
