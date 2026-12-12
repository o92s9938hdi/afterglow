# Vesper privacy policy

**Last updated:** 8 December 2026

This policy describes the data handling implemented in Vesper v0.1.0. It covers the Android application, not the independent services it connects to.

## Data stored on your device

Vesper stores application preferences, Home layout, onboarding progress, saved music, playlists, imported-audio metadata and artwork, playback queue and position, and listening history and statistics. It also caches catalog and artwork data to improve loading. Audio selected from your device is accessed using Android's document picker. Vesper does not request unrestricted storage access.

The app does not require a Vesper account. Listening insights are calculated on-device. Some preferences and library metadata may be included in Android's system backup when enabled. The configured backup exclusions cover the private WebView directory, account preferences, saved playback queue and listening history; the insights database and certain caches are kept in the app's no-backup directory. Vesper does not provide its own complete cloud backup service.

## Online services

Using online search, browsing or playback sends relevant requests to YouTube Music, Google and media/artwork hosts. Requests may include search terms, catalog or track identifiers, playback context, IP address and network or client information. Those services process requests under their own policies.

If you optionally connect a YouTube Music account, Google's sign-in page runs inside an app-private WebView. Session cookies and account context are used for Music-origin requests and account verification. Vesper does not provide its own password form, and the separate anonymous audio-resolution client does not receive the account cookies. Account display information may be shown in Settings.

When lyrics are requested, Vesper may send song title, artist, album, duration, track or video identifier and relevant catalog identifiers to YouTube Music/captions and community lyric services, including LRCLIB, Better Lyrics, Unison, SimpMusic, Paxsenix, iTunes search and LyricsPlus mirrors. QQ Music and KuGou results may be accessed through Better Lyrics. Each provider receives the information needed for its lookup; network requests also disclose ordinary connection information such as IP address. Account cookies are not forwarded to these external lyric services. Widget lyrics may trigger lookups independently of the full player.

Provider availability, retention and privacy practices are controlled by those providers. Vesper does not control how they handle requests.

Manual update checks send a request to GitHub’s public releases API. No account token, listening history or library information is sent; ordinary network connection information is visible to GitHub. Release downloads open externally.

## Permissions

| Android permission or capability | Purpose |
| --- | --- |
| Internet and network state | Online catalog, streaming, artwork, lyrics and network-aware audio quality |
| Media playback foreground service | Continue playback while the app is in the background |
| Notifications | Playback controls and media notifications where permitted |
| Document picker | Read audio, artwork and playlist files selected by you; write user-requested playlist exports |

Home-screen widgets display playback metadata and optionally lyrics on the launcher. Background motion can use device motion sensors. The current manifest does not request location, contacts, microphone or camera permissions.

## Diagnostics

Release builds disable Vesper's custom debug error reporter. Debug builds automatically queue and attempt to send sanitized error reports to the development HTTPS endpoint configured in the source code. These can contain a random event ID, component, operation, exception type, numeric error code, project-only stack frames, Android SDK and app version. The reporter is designed not to include song titles, search queries, user identifiers, exception messages, URLs, cookies or authorization headers.

Debug builds are for development only. Debug reports are bounded locally and the supplied receiver retains up to 5,000 unique reports. Network infrastructure may separately retain connection logs. Do not publish debug builds as the public release.

## Your choices

- Use imported local audio without connecting an online account. Lyrics and other online features can still make network requests when used.
- Disconnect YouTube Music in Settings to disable the session and clear the app's private WebView cookies and storage. This does not delete your Google account.
- Clear listening history from Library and listening statistics from Vesper Insights.
- Delete Vesper's local data through Android's application settings or uninstall it. Files exported or stored outside the application and existing system backups may remain.

There is no Vesper advertising SDK or custom production analytics reporter in the reviewed source. Third-party services may have their own data collection and policies.

## Questions and changes

For general privacy questions, use the repository's issue tracker without posting personal data. Report sensitive issues privately as described in [SECURITY.md](SECURITY.md).

This policy must be kept in sync with changes to data handling. Before public distribution, the maintainer must review it, provide an appropriate privacy contact and publish it at a stable public URL if required by the distribution channel.

### Optional FLACidal integration

Search Tidal sends the submitted song or artist query to the native core and its providers. Submitting a Tidal track link in Download audio passes its numeric ID to a third-party native core. The core can contact provider and relay servers, exposing network information and the requested recording to them. Vesper does not pass YouTube credentials to this interface. This native code runs with the app's permissions and its internal network and retention behavior has not been audited. Avoid using the integration if you do not trust the binary or relay operators.

The optional Tidal switch in Search sends search text (including partial queries after a typing pause) to the same providers. It stays on until switched off. Tapping a Tidal result starts a separate network transfer that may fetch the entire track, even when playback is paused. It uses the private cache, not the Downloads library or its Wi-Fi-only setting.
