# Changelog

Notable user-facing changes to Vesper are recorded here. Versions follow the application's configured version name.

## [Unreleased]

## [0.1.2] — 2026-12-12

### Security · Dependency maintenance
- Updated Android Gradle Plugin to 9.5.3 and patched vulnerable build-classpath dependencies: Guava, Bouncy Castle, jose4j, JDOM2, Commons Lang and Apache HttpClient.
- Updated the Android Guava dependency and the unit-test JSON-java dependency to patched versions.
- Enabled weekly GitHub Actions dependency updates alongside Gradle updates.
- No changes to playback, streaming, downloads, authentication or UI logic.

## [0.1.1] — 2026-12-11

### New · Playback
- True crossfade: choose a 3–12 second overlap for smooth transitions between tracks. Adaptive crossfade can analyze available local and downloaded audio to choose the overlap.
- Native gapless playback when crossfade is off, with next-track preloading where supported by the audio format and buffering.
- Sleep timer with 15, 30 and 60 minute options.
- Mood sessions: choose a mood and target duration, build a playlist from listening history, saved tags and optional online picks, then play or save it.

### New · Offline downloads
- Download individual songs, entire albums, playlists, liked songs and smart picks based on listening history.
- Choose low, medium or high quality; available formats and actual bitrates are shown in track lists and quality details.
- Persistent download queue with pause, resume, cancel, retry, reorder, duplicate prevention, progress notifications and support for two simultaneous downloads.
- Dedicated Downloads manager with storage breakdown, quality and automation settings, saved copies, integrity checks and damaged-file removal.
- Downloads include available cover artwork and synchronized lyrics. Healthy saved copies are preferred for offline playback.
- Interrupted downloads resume from validated byte ranges or completed media segments. Supported HLS and SABR streams can be saved when available; compatible plain audio files can use parallel ranges.
- Download compatible HTTPS audio or HLS links, with Wi-Fi-only options and provider/account availability checks.

### New · Audio & sound
- Per-output equalizer profiles remember your settings for different audio devices, with automatic or manual selection and a default fallback.
- Improved volume normalization with adjustable strength and peak protection, preserving musical dynamics without boosting quiet audio.
- Adaptive overlap handling for short tracks, buffering, seeking, focus changes and queue edits.

### New · Sharing
- Share song links, optionally at the current playback position, through supported apps.
- Create music-story clips with customizable player artwork and lyrics, when the required audio and timings are available. Export and sharing depend on device and source compatibility.

### Improved · Appearance & devices
- Responsive layouts for compact phones, landscape, tablets, foldables and large windows. A compatibility layout is available for watches and TV; dedicated device testing is still ongoing.
- Lightweight Liquid Glass rendering is the default, with the original full backdrop refraction available in Settings → Background.
- Liquid backgrounds mix from black into the current artwork colors, blend between songs, and dissolve back to black when playback is dismissed.
- Paused backgrounds settle instead of continuously rendering. Existing solid, gradient and monochrome options remain available.
- Improved album banner contrast, simpler album controls, and compact quality information.
- Cover-art editing is reserved for your own Vesper playlists rather than albums or generated mixes.

### Improved · Performance
- Lower graphics workload and memory usage through a lightweight glass pipeline and adaptive fluid frame pacing.
- Reduced unnecessary UI recomposition, cached Home shelf calculations and size-aware artwork decoding for small thumbnails.
- Shared artwork decoding and bounded caches reduce repeated work.
- Playback position updates stop when paused or the interface is in the background.
- Independent stream requests no longer wait on one global resolution lock, helping playback and preloading coexist.

### Fixed · Reliability
- More resilient download resume when server validators are missing, improved failure feedback and safe handling of incomplete or damaged files.
- Better crossfade recovery when incoming audio is not ready; safe fallback to normal playback when needed.
- Fixed a catalog cache race that could reuse a completed request during a forced refresh.
- Smoother liquid color transitions without abrupt flashes, including interrupted transitions.
- Improved playback and download diagnostics, with account-scoped stream validation preserved.

### New · Updates
- Update checks now use the Vesper Music GitHub repository.
- In-app release notes show version tags, categories and complete changelog history, including an automatic What's new screen after an update.
- Release notes are bundled for offline viewing.
- Vesper checks for updates once when launched, downloads available verified APKs into private app storage, and offers an in-app Install update button. Android handles installation confirmation; downloaded updates do not install silently.

### Notes
- Online playback, download formats, lyrics and sharing depend on source availability and authorization.
- Crossfade and gapless playback depend on compatible audio, buffering and device support.
- Full glass refraction uses more graphics resources; lightweight mode is recommended for lower-end hardware.
- Haptic JSON import and recording are experimental debug-only tools, not part of the stable user feature set.

## [0.1.0] — Initial release

### Added
- Manual GitHub update checks with release notes and signed-release APK links.
- Native Android playback of imported audio and supported authorized online audio.
- Customizable Home, search, library, saved music, editable playlists and listening history.
- Liquid Glass-inspired controls and artwork-reactive backgrounds.
- Vinyl, Classic and Immersive player layouts, plus three mini-player styles.
- Player and mini-player gestures, animated disc exchanges and player collapse transitions.
- Liquid glass seek bars, including a circular vinyl seek control.
- Synchronized lyrics with provider-supplied timing and appearance customization.
- Adaptive home-screen widget with playback controls and optional synchronized lyrics.
- Playback quality controls, equalizer, balance, volume leveling, skip silence, speed and pitch.
- On-device listening insights and personalized local mixes.
- First-launch spotlight onboarding, contextual tips and a replay option.

### Changed
- Home song rows no longer show three-dot menus; hold a song to open its options.
- Clarified GPLv3 licensing and upstream contribution guidelines.

### Release notes
- Downloads and Sleep timer are hidden pending completion; previously imported audio remains available.
- Online services, account login and lyric availability depend on their providers.
- Widgets and older Android devices use simplified visual effects.
- True crossfade is not included.
