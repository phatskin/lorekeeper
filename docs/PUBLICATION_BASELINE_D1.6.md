# Lorekeeper 0.1.0 beta publication baseline

This directory is a curated, review-only export of the B3.45A development
working tree. It contains no Git history and no signed APK. The active
development checkout remains the source of truth until the owner approves a
public repository baseline.

## Recorded source state

- Development checkout commit: `a0322b1cb10f83b7a6560fa298b9ed0e44b5476e`
- Development branch: `feature/stage-2c-ui`
- The commit is accompanied by uncommitted B3.44A/B3.45A worktree changes;
  therefore the commit alone is not a complete source revision.
- Latest tested debug APK: `app-debug.apk`
- Latest tested debug APK SHA-256:
  `0f07827f757b3e079d1e7dd29664db2da3b96d8e83eb49983724433c1f6df445`
- The debug APK is not a public release artifact and must not be uploaded as
  the beta APK.
- Curated export tree SHA-256 (all files except this baseline document):
  `81be664de6591590e8d976352718de0fba754338e4a281933e911b458c5e3e4b`

## Distribution configuration

- Public package: `com.phatskin.lorekeeper`
- Development package: `local.oss.chronicle.dev`
- Version name: `0.1.0`
- Version code: `67`
- Release channel: beta
- Minimum Android version: 11 (API 30)
- Approved feedback endpoint:
  `https://script.google.com/macros/s/AKfycbxF7wbaTUqpfD7ol4c3V4pbZGlnPz4JHJDRO0h-E5w1KNOHtufpkEFx3wjrMyJw5_3f/exec`
- Public beta builds are non-debuggable and must be signed locally with the
  owner-managed Lorekeeper distribution keystore.

## Proposed release metadata

- Tag: `v0.1.0-beta`
- Release title: `Lorekeeper 0.1.0 Beta`
- APK filename: `Lorekeeper-0.1.0-beta.apk`
- Release checksum: generated only after the exact signed candidate is built;
  do not substitute the debug APK checksum above.
- Authoritative download: the GitHub Release in `phatskin/lorekeeper`.

## Review blockers

1. The Lorekeeper icon provenance note records that final redistribution
   permission is still awaiting owner confirmation.
2. The app and website retain the inherited `auth.chronicleapp.net` and
   `chronicle://auth` callback for Plex authentication compatibility. Confirm
   that this dependency is intended for the public beta, or complete a
   separately reviewed callback migration.
3. A signed public APK and its checksum do not exist in this export. Build one
   from this exact reviewed source state only after the owner approves the
   baseline and supplies the local keystore through the existing fail-closed
   script.

## Reproducible owner-side build

From this directory, after the review blockers are resolved and the checkout
has been committed by the owner:

```bash
INITIAL_PUBLIC_RELEASE=true \
FEEDBACK_API_BASE_URL='https://script.google.com/macros/s/AKfycbxF7wbaTUqpfD7ol4c3V4pbZGlnPz4JHJDRO0h-E5w1KNOHtufpkEFx3wjrMyJw5_3f/exec' \
./scripts/build-beta.sh
```

The script reads the signing key and passwords locally, fails closed when the
worktree, package identity, certificate, version or endpoint is wrong, and
writes the signed artifact only under `distribution/beta/`. Review the APK,
checksum and metadata together; upload those exact files without rebuilding.
