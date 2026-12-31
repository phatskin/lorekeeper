# GitHub Releases procedure

This is the proposed publication procedure for the first public Lorekeeper beta. It is intentionally manual: ordinary Git pushes, local APK builds and source-validation workflows must not publish an APK.

## Candidate preparation

1. Start from a clean review checkout of the approved source revision. Do not use the active development worktree while it contains unrelated changes.
2. Review the source tree, Git history, licences, public configuration and artwork permissions.
3. Confirm the approved release keystore, package identifier `com.phatskin.lorekeeper`, version name `0.1.0`, version code `67`, minimum Android version 11 and approved HTTPS feedback endpoint.
4. Build the candidate with `scripts/build-beta.sh`. The script requires `INITIAL_PUBLIC_RELEASE=true` for the first release and prompts for signing passwords without writing them to Git or command-line arguments.
5. Review the generated APK, checksum and JSON metadata. Verify the package, version, non-debuggable state, signing certificate and source revision.

## Publication

1. Create a version-specific Git tag on the exact source revision used to build the APK. The proposed initial designation is `0.1.0` on the beta channel; confirm the final tag naming convention before publication.
2. Create a GitHub Release for that tag and mark the first beta as a prerelease.
3. Upload the signed APK, SHA-256 checksum and generated metadata. Do not rebuild the APK during upload.
4. Add release notes covering verified changes, known limitations, minimum Android version and the source revision.
5. Review the published asset names, checksum and prerelease status from a separate read-only session.
6. Only after the release is approved, update the Lorekeeper website manifest with the actual GitHub Release URL, direct APK asset URL, byte count, checksum and publication date.

The website manifest must remain empty until these values correspond to a real approved GitHub Release. No APK is stored in the website repository or uploaded by the website build.

## Update compatibility

Every later release must use the same approved signing identity, a higher Android `versionCode`, the public package identifier and a tag pointing to the exact source revision used for the APK. Beta releases remain GitHub prereleases until explicitly promoted.
