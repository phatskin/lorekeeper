# Lorekeeper 0.1.0 Beta

Proposed GitHub Release tag: `v0.1.0-beta`

Lorekeeper is an independent GPLv3 Android audiobook player for Plex
libraries. This first beta includes the B3.45A stability baseline.

## Included

- Plex connection recovery and validated-network selection.
- Durable playback-position persistence and reduced redundant writes.
- Offline playback and download safety improvements.
- Stable library refreshes without unnecessary artwork flashing.
- Safe artwork request handling for recycled library views.
- Feedback submission, diagnostics and report-management safeguards.
- Lorekeeper branding, adaptive launcher icons and six appearance palettes.

## Known limitations

- This is beta software and has not been validated on every Android device or
  Plex network topology.
- Some Plex authentication compatibility paths still use the inherited
  `auth.chronicleapp.net` host and `chronicle://auth` fallback.
- The release APK must be signed with the permanent Lorekeeper distribution
  certificate before installation or publication.

## Release files

- APK: `Lorekeeper-0.1.0-beta.apk`
- Checksum: `Lorekeeper-0.1.0-beta.apk.sha256`
- Metadata: `Lorekeeper-0.1.0-beta.json`
- Source tag: `v0.1.0-beta`

The checksum and metadata are generated from the exact signed APK and must be
reviewed before upload. GitHub Releases is the authoritative download source;
the website must not host a second copy.
