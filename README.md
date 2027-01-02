# Lorekeeper

Lorekeeper is an independent, open-source Android audiobook player for Plex libraries. It is a fork of [Chronicle](https://github.com/fabiogermann/chronicle), with ongoing changes maintained under the Lorekeeper name. Lorekeeper is not affiliated with or endorsed by Plex.

Website: <https://noplayall.work/lorekeeper/>

## Features

- Browse audiobook libraries and collections from a Plex server.
- Download audiobooks for offline playback.
- Save and synchronize playback progress with Plex.
- Navigate chapters and create bookmarks.
- Adjust playback speed and use a sleep timer.
- Configure supported story-completion endpoints.
- Choose from multiple appearance themes.
- Use Android Auto playback controls and voice-search integration where supported.
- Submit optional in-app feedback and diagnostic reports.

Lorekeeper is beta software. Features, compatibility and diagnostic behaviour may change between releases; no reliability guarantee is implied.

## Android compatibility

The current distribution configuration targets Android 11 and newer. The public package identifier is `com.phatskin.lorekeeper`.

## Installing a beta

Approved APKs are distributed through the GitHub Releases page of the public Lorekeeper repository after publication. For each release:

1. Read the release notes and confirm the beta or stable designation.
2. Download the version-specific APK and its SHA-256 checksum.
3. Verify the checksum before opening the APK.
4. On Android, allow installation only for the browser or file manager used to open the trusted APK if Android requests that permission.
5. Install a compatible signed update over an existing Lorekeeper installation. Do not uninstall the app or clear its data to work around an update problem.

Beta builds can contain unfinished features, bugs and migration issues. Keep backups of anything important and report problems through GitHub Issues or the in-app feedback flow after the relevant service has been approved.

## Building locally

For a normal development build, use Java 17 and an Android SDK configured through `ANDROID_HOME`, `ANDROID_SDK_ROOT` or an uncommitted `local.properties` file:

```bash
./gradlew :app:assembleDebug
```

The current public beta candidate is version `0.1.1`, version code `68`, on the beta channel. A distributable candidate must be built from a clean, reviewed checkout with the owner-managed release keystore and an approved HTTPS feedback endpoint:

```bash
PREVIOUS_RELEASE_METADATA_FILE='distribution/beta/Lorekeeper-0.1.0-beta.json' \
FEEDBACK_API_BASE_URL='https://<approved-feedback-endpoint>' \
./scripts/build-beta.sh
```

The build script verifies the package identity, version, non-debuggable state, signing certificate, configured feedback endpoint and SHA-256 metadata. It never stores signing passwords in the repository or command history.

## GitHub Releases procedure

An approved release should contain:

- The signed, version-specific APK.
- The generated SHA-256 checksum and release metadata.
- Release notes and the minimum Android version.
- A Git tag pointing to the exact source revision used for the APK.
- GitHub prerelease status for beta builds.

Do not publish an APK from an unreviewed or dirty checkout. The APK, checksum, source revision, signing identity and release notes must be reviewed together before publication. Ordinary pushes and local builds do not publish releases.

## Feedback and issues

Use GitHub Issues for source-code bugs and feature discussion once the public repository is available. The optional in-app feedback flow is configured with an approved public HTTPS endpoint; its server-side credentials and storage configuration are never part of the Android source or APK.

## Licence and attribution

Lorekeeper source code is released under the [GNU General Public License v3.0](LICENSE). Chronicle provenance and upstream attribution are documented in [`docs/FORK_BASELINE.md`](docs/FORK_BASELINE.md). Third-party dependency notices and asset permissions must be reviewed before public distribution. Some inherited branding, promotional artwork and audiobook artwork have separate licensing or redistribution requirements; see [`ASSETS-LICENSE`](ASSETS-LICENSE) and the publication documentation.

Lorekeeper is an independent project and is not affiliated with Plex, Chronicle's original maintainers, or the authors and publishers represented by audiobook artwork used in development materials.
