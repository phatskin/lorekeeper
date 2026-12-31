# Lorekeeper beta distribution

The first public beta uses package `com.phatskin.lorekeeper`, version `0.1.0`,
version code `67`, and the permanent owner-managed certificate:

```text
49:63:0F:40:27:0F:30:30:C1:E5:80:A9:AB:17:0E:5A:56:30:A4:7E:25:05:16:23:0C:6E:CF:8D:7D:46:BB:DB
```

The development package remains `local.oss.chronicle.dev`. Do not install a
distributable build over the development installation.

## Local signing material

The keystore is owner-managed and must remain outside the repository:

```text
~/.config/lorekeeper/lorekeeper-distribution.jks
```

The build script reads the keystore and key passwords from interactive input
when they are not already supplied through an approved local credential
mechanism. Passwords must never be placed in Git, scripts, command-line
arguments, or Codex messages.

## Build the first candidate

Run from a clean checkout after reviewing the exact source revision:

```bash
INITIAL_PUBLIC_RELEASE=true \
FEEDBACK_API_BASE_URL='https://script.google.com/macros/s/<approved-deployment>/exec' \
./scripts/build-beta.sh
```

The script prompts for the keystore and key passwords, verifies the approved
certificate before building, passes credentials only through the local process
environment, and fails closed if the worktree is dirty, the endpoint is not
HTTPS, or the APK identity is wrong.

Generated files:

```text
distribution/beta/Lorekeeper-0.1.0-beta.apk
distribution/beta/Lorekeeper-0.1.0-beta.apk.sha256
distribution/beta/Lorekeeper-0.1.0-beta.json
```

The metadata file records the package, version, version code, APK size and
checksum, certificate fingerprint, minimum Android version, build timestamp,
source revision, and dirty-worktree/reproducibility status.

For later releases, place the previous candidate metadata at
`distribution/previous-release-metadata.json` or set
`PREVIOUS_RELEASE_METADATA_FILE` to its path. The new version code must be
higher than the recorded value.

## Publication

Review the APK, checksum, metadata and certificate fingerprint. Upload those
exact files to a draft GitHub Release in `phatskin/lorekeeper`; do not rebuild
the APK during publication. GitHub Actions does not receive or reconstruct the
private signing key.

The GitHub publication repository remains private until separately approved.

## Digital Asset Links

The repository configuration includes both the legacy Chronicle package and
the Lorekeeper package in `pages/.well-known/assetlinks.json`. The separate
website deployment must publish that file at:

```text
https://auth.chronicleapp.net/.well-known/assetlinks.json
```

Website deployment is a separate approval and is not performed by the Android
build.

## Licensing

The source is GPLv3. Before public distribution, confirm redistribution rights
for the Lorekeeper artwork and any remaining Chronicle assets listed by the
project licensing documentation.
