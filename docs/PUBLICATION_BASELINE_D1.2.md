# Lorekeeper publication baseline plan

The intended destination is the private, empty repository
git@github.com:phatskin/lorekeeper.git. This document is a plan only; it does
not change remotes, initialize that repository, or publish anything.

## Establish a clean baseline

1. Finish or explicitly park all active feature work. Do not use reset, clean,
   checkout-overwrite, or a broad stash operation to obtain a clean tree.
2. Create a new review workspace from the chosen source commit, outside the
   active development tree. Copy only reviewed tracked source, documentation,
   GPLv3 licence files, approved Lorekeeper assets, and required Gradle
   wrapper/project files.
3. Exclude local databases, APKs, keystores, keystore.properties, Play
   credentials, diagnostic exports, private Plex configuration, IDE metadata,
   build outputs, and unreviewed generated files.
4. Run a secret scan against both the proposed tree and its history. Review
   every asset and third-party licence before changing the target repository's
   visibility.
5. Confirm package IDs, versioning, signing identity, and the approved public
   HTTPS feedback endpoint in a signed beta candidate. The endpoint is public
   configuration; credentials never belong in the APK.
6. Review the candidate artifact, checksum, release notes, GPLv3 source
   obligations, and branding/asset permissions. Only then add the target remote
   in the review workspace and request explicit approval to push.

## Release controls

- Normal pushes run CI only; they cannot publish APKs.
- Release candidates are created only by manual dispatch of the release
  workflow and require signing secrets.
- Publication uses an existing tag, the protected release-publication
  environment, and creates a draft prerelease. No workflow creates tags,
  modifies main, or pushes commits.
- Play Store deployment is a separate manual workflow protected by the
  play-publication environment. Configure required reviewers for that
  environment in GitHub before enabling distribution.
- The beta script requires FEEDBACK_API_BASE_URL and verifies the final APK's
  package ID, non-debuggable state, signature, and embedded endpoint.

## Remaining owner actions

Configure the two protected GitHub environments with required reviewers,
confirm the permanent release keystore and Play service-account permissions,
review any historical credential exposure for rotation, and approve the clean
baseline before pushing to phatskin/lorekeeper.
