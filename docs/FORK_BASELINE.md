# Chronicle Epilogue Fork Baseline

## Lineage note

Historical project material contains references to both
`mattttvaughn/chronicle` and `fabiogermann/chronicle`. The latter is the
configured upstream baseline recorded below; the former remains a historical
attribution reference where it occurs in inherited project material. Both
references should be preserved where historically appropriate. This project
uses the GNU General Public License, version 3 (GPLv3), as provided by the root
`LICENSE`; applicable source copyright and modification notices remain in
place.

## Upstream

- Repository: https://github.com/fabiogermann/chronicle
- Remote: `origin` points directly to the upstream repository; no separate `upstream` remote was needed.
- Branch: `main`
- Commit: `7ad549192e3559d05a57505cd63d98414ebfb069`
- Commit date: 2026-08-11
- Baseline date: 2026-09-21
- Working tree before this document: clean (`main...origin/main`)

The repository was cloned into the previously empty project directory. No unrelated files were present and no push was performed.

## Local Build Environment

- OS: macOS Darwin 25.6.0, arm64
- Java: Temurin OpenJDK 17.0.20
- Gradle: 9.4.1 via the repository wrapper
- Git: 2.55.0
- Android SDK: not configured on this machine (`ANDROID_HOME` and `ANDROID_SDK_ROOT` are unset; no SDK directory was found at the standard user path)
- adb: not installed or available on `PATH`

Project-pinned versions:

- Android Gradle Plugin: 9.2.1
- Kotlin: 2.2.10
- KSP: 2.3.2
- Ktlint Gradle plugin: 12.1.2
- compileSdk / targetSdk: 36
- minSdk: 30
- Java/Kotlin target: 17

The repository also contains Gradle daemon toolchain metadata for Java 21, but the local build configuration explicitly targets Java 17 and the available Java 17 runtime was used for this baseline.

## Build Commands

Run from the repository root:

```bash
./gradlew tasks
./gradlew ktlintCheck
./gradlew test
./gradlew assembleDebug
```

The debug build needs a valid Android SDK exposed through `ANDROID_HOME`/`ANDROID_SDK_ROOT` or a non-committed `local.properties` file containing `sdk.dir=...`. Release-like signing is fail-closed: distributable builds require the owner-managed Lorekeeper keystore and never fall back to the Android debug certificate.

## Build Results

| Validation | Result | Details |
| --- | --- | --- |
| Gradle configuration (`./gradlew tasks`) | PASS | Configuration and task discovery succeeded. Gradle/AGP emitted deprecation warnings but no configuration failure. |
| Ktlint (`./gradlew ktlintCheck`) | FAIL — upstream baseline | Existing violations were reported in `app/src/test/**`, including comment placement, formatting, unused imports, missing newlines/trailing commas, and trailing whitespace. No files were formatted or changed. |
| Unit tests (`./gradlew test`) | NOT RUN — environment blocked | Gradle stopped before test execution because no Android SDK location was configured. |
| Debug build (`./gradlew assembleDebug`) | NOT RUN — environment blocked | Gradle stopped before compilation because no Android SDK location was configured. |

The unit-test task does not require real Plex credentials by design; most tests use mocks/fixtures. The screenshot/instrumentation documentation describes optional Plex credentials passed as instrumentation configuration, but those tests were not run here.

## APK

No APK was generated. The expected debug output path, if the build succeeds, is:

`app/build/outputs/apk/debug/app-debug.apk`

## Configuration Requirements

Required for a normal local debug build:

- Java 17
- Android SDK with the platform/build tools needed by compileSdk 36
- SDK location through `ANDROID_HOME`/`ANDROID_SDK_ROOT` or ignored `local.properties`
- Gradle wrapper network access on first use, unless Gradle and dependencies are already cached

Optional or task-specific configuration:

- the owner-managed local signing script and permanent Lorekeeper keystore for a real release signature
- `test-credentials.properties` only for tests or flows that explicitly use external Plex/Audiobookshelf servers
- Play Store credentials only for publishing tasks; publishing was not attempted

No local properties, keystore, Play credentials, or test-credentials file was present, and no secret values were added to this document.

## Architecture Overview

Paths below are relative to `app/src/main/java/local/oss/chronicle/`.

1. **Plex authentication** — `data/sources/plex/PlexLoginRepo.kt` coordinates the PIN/OAuth flow, user selection, server selection, library selection, and login state. `data/sources/plex/PlexService.kt` defines the Plex login endpoints; the UI orchestration is under `features/login/` and `features/auth/`.

2. **Plex account handling** — `features/account/AccountManager.kt` coordinates account/library lifecycle. `data/local/AccountRepository.kt`, `data/local/LibraryRepository.kt`, `data/local/AccountDatabase.kt`, `features/account/ActiveLibraryProvider.kt`, and `features/account/CredentialManager.kt` persist account state, active library state, and encrypted credentials.

3. **Plex server discovery** — `PlexLoginRepo.kt` obtains Plex resources through `PlexLoginService.resources()`. The selected server's connection list is persisted with the library and later probed by `ConnectionProber.kt` and `ServerConnectionResolver.kt`.

4. **Plex server connection selection** — `PlexConfig.kt` handles the legacy/global connection state and connection racing/retry. `ServerConnectionResolver.kt` resolves library-specific URL/token pairs, caches them, and can re-probe persisted connection candidates; `ConnectionRefreshCoordinator.kt` and `ScopedPlexServiceFactory.kt` support refresh and request-scoped services.

5. **Library synchronization** — `data/local/LibrarySyncRepository.kt` iterates the configured libraries and coordinates book, track, chapter, and collection refresh through the repositories and Plex services.

6. **Audiobook metadata** — `data/model/Audiobook.kt`, `MediaItemTrack.kt`, `Chapter.kt`, and `PlexLibrary.kt` hold the domain data. `BookRepository.kt`, `TrackRepository.kt`, `ChapterRepository.kt`, and `PlexMediaRepository.kt` merge Room data with Plex metadata from `PlexService.kt`.

7. **Local database/cache** — `BookDatabase.kt`, `TrackDatabase.kt`, `ChapterDatabase.kt`, `CollectionsDatabase.kt`, and `AccountDatabase.kt` provide Room persistence. Their repositories expose cached metadata and progress to feature ViewModels and the player.

8. **Audiobook downloads** — `data/sources/plex/CachedFileManager.kt` builds Fetch requests and tracks cached files. `features/download/DownloadNotificationWorker.kt`, `FetchFinishedListener.kt`, `FetchGroupStartFinishListener.kt`, and `MoveSyncLocationWorker.kt` handle background progress, completion, and storage-location operations.

9. **Downloaded-file tracking** — `MediaItemTrack.cached` and `Audiobook.isCached` are stored through `TrackRepository.kt` and `BookRepository.kt`. `CachedFileManager.kt` derives local filenames/directories, while the player also checks whether the expected local file exists to recover stale database flags.

10. **Offline-library handling** — cached-book queries in `BookRepository.kt` and the Android Auto branch in `MediaPlayerService.kt` expose downloaded content. Settings/ViewModels pass offline-mode state into library queries. The generic `data/sources/local/LocalMediaSource.kt` remains a stub, so current offline playback is based on Plex metadata plus cached track files rather than a complete standalone local-source implementation.

11. **Playback/player initialization** — `features/player/MediaPlayerService.kt` owns the Media3/MediaSession service and ExoPlayer lifecycle. `AudiobookMediaSessionCallback.kt` loads the book/tracks, detects cached files, prepares media items, sets the library context, and starts playback; `TrackListStateManager.kt` manages playlist/chapter state.

12. **Local-vs-streaming media source selection** — `AudiobookMediaSessionCallback.kt` prefers cached files for cached tracks and pre-resolves non-cached tracks through `PlaybackUrlResolver.kt`. `PlexHttpDataSourceFactory.kt` injects fresh library-aware Plex headers/tokens into ExoPlayer HTTP data sources. `data/sources/MediaSource.kt`, `LocalMediaSource.kt`, `PlexMediaSource.kt`, and `HttpMediaSource.kt` define a broader source abstraction, but several methods in the concrete source classes are currently unimplemented.

13. **Playback-position persistence** — `PlaybackStateController.kt` exposes synchronized playback state and debounced persistence. `ProgressUpdater.kt` calculates track/book positions and writes them through `TrackRepository.kt` and `BookRepository.kt`; `PlaybackState.kt` provides aggregate position/chapter calculations.

14. **Plex progress synchronization** — `ProgressUpdater.kt` periodically schedules `PlexSyncScrobbleWorker.kt` and sends immediate pause/final updates. `PlexProgressReporter.kt` creates library-scoped Plex services, reports timeline state, starts media sessions, and retries transient failures.

15. **Network/connectivity monitoring** — `util/NetworkMonitor.kt` exposes connected/disconnected Wi-Fi, cellular, metered, and VPN state through `StateFlow`. `PlexConfig.kt`, `ConnectionRefreshCoordinator.kt`, `ConnectionProber.kt`, `PlaybackErrorRecoveryHandler.kt`, and `MediaPlayerService.kt` react to server/network changes and playback errors.

16. **Android background/media service** — `features/player/MediaPlayerService.kt` is an exported foreground `MediaBrowserService` with `mediaPlayback` service type. Dagger's `ServiceComponent.kt` and `ServiceModule.kt` provide the player, session, data source, and notification dependencies.

17. **Android Auto** — Android Auto discovery is declared in `AndroidManifest.xml` and `res/xml/automotive_app_desc.xml`. `MediaPlayerService.kt` implements browse/search/root handling, while `AudiobookMediaSessionCallback.kt` handles transport and voice-search commands; the related tests are under `app/src/test/` and `app/src/androidTest/`.

18. **Notifications/media controls** — `MediaPlayerService.kt`, `NotificationBuilder.kt`, Media3/MediaSession integration, `MediaButtonReceiver`, `BecomingNoisyReceiver`, and `MediaMetadataCompatExt.kt` provide playback notifications, transport controls, headset/noisy-audio handling, and metadata. Download notifications are separate in `DownloadNotificationWorker.kt`.

## Existing Baseline Issues

- `ktlintCheck` fails on existing upstream test-source violations; this was recorded without auto-formatting.
- Unit tests and the debug build are blocked by the missing Android SDK, so compile/test health is not yet established.
- `AGENT.md` describes minSdk 26/targetSdk 34, while the current source configuration is minSdk 30/targetSdk 36; treat the Gradle configuration as authoritative for the current checkout.
- The generic `LocalMediaSource` and `PlexMediaSource` implementations contain explicit `UnsupportedOperationException` stubs. This is relevant to the planned playback/offline audit but was not changed.

## Next Step

The next stage should be a focused playback/network/offline architecture audit, especially the complete-local-copy decision path, player initialization ordering, connection probing/re-resolution, network transitions, offline metadata availability, download integrity, and asynchronous progress synchronization. No feature changes were made during this setup pass.
