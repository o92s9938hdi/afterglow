# Experimental Tidal track downloads

From the patched Vesper root, run `python3 scripts/install_flacidal.py` before `./gradlew :app:assembleDebug`. Requires Python 3, Android SDK 37 and Vesper's normal build dependencies. Alternatively pass a local universal APK as the installer argument. The installer checks the published SHA-256 and extracts only `libflacidal.so` for arm64-v8a, armeabi-v7a and x86_64. The files are ignored by Git; repeat on each build machine. Without them, the Tidal option will fail at runtime.

Source: https://github.com/kushiemoon-dev/flacidal-mobile/releases/tag/v0.8.0-beta.12 . The JNA interface follows that tag's lib/core/flac_ffi.dart and flac_core.dart, not the newer main branch. No Flutter engine is required. Verify rights to use and redistribute the third-party binary before distributing builds. The checksum pins an artifact, not its safety. Read PRIVACY.md.

Device check: Library → Downloads → Add a link, paste an authorized https://tidal.com/browse/track/NUMBER link. Choose Hi-Res or Lossless. Confirm the saved title appears and plays offline, try cancellation and retry, then verify a regular direct download still works. Native transfers restart rather than resume. Allow space for a temporary copy and final file. Vesper's 250 MiB cap applies. The native core may use third-party providers and lower quality; a FLAC header is not proof of bit depth or mastering. No live streaming, album, playlist, Qobuz URL or automatic YouTube matching is implemented.

Search Tidal in the same sheet accepts title and artist keywords. Copy URL copies a public track page, not a stream. Use link fills the download field without starting a download.

## Experimental playback

In Search → All or Songs enter a query, then turn on Tidal · Lossless. Subsequent queries also search Tidal after a 550 ms pause. Tap a Tidal card or its URL to play that exact ID via the existing player. Other results still use their original sources. Only use authorized tracks.

The URL shown is a catalog page, not a media URL. A Media3 progressive data source requests HI_RES via the same native download API, serialized with manual FLACidal downloads. It can start early only when the core writes a contiguous, readable FLAC in the requested directory and reports downloading events. If the file is hidden, encrypted or assembled at the end, it waits for completion. Native writes that are out of order or rewrite metadata in place can interrupt playback. Seeking may be unavailable or restart the transfer. A pending synchronous native call may delay cancellation. The 250 MiB limit remains. Full network usage is possible. No persistent offline copy is registered. This is not adaptive streaming or a guarantee of bit-perfect output.
