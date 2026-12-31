# D1.4A publication inclusion and exclusion inventory

This inventory is for the clean Lorekeeper publication baseline. It does not
authorize publication and does not change the active development checkout.

## Include after review

- Reviewed Android application source and tests.
- Gradle wrapper, dependency declarations, build scripts, and release
  verification tooling.
- `LICENSE`, `CONTRIBUTING.md`, `ASSETS-LICENSE`, and approved attribution.
- `licenses/fonts/` after confirming every bundled font has the correct licence.
- Lorekeeper artwork and generated Android resources only after approval of
  `docs/LOREKEEPER_ASSET_LICENCE_PROPOSAL.md`.
- Accurate README, privacy, feedback, diagnostic, and release documentation.
- The existing in-app open-source licence integration.

## Exclude from publication

- `.codex-attachments/`, `.kotlin/`, IDE metadata, `local.properties`, and
  machine-specific configuration.
- `build/`, `app/build/`, APKs, checksums, generated reports, screenshots,
  diagnostic exports, databases, logs, and temporary archives.
- `backend/feedback/node_modules/` and other installed dependency trees.
- Chronicle logos, screenshots, store templates, launcher artwork, Play listing
  graphics, and example artwork covered by `ASSETS-LICENSE`.
- Unreviewed generated media under `generated_images/`.
- Signing material, Play credentials, test credentials, and private endpoint
  configuration.

## Requires an owner decision

- Redistribution permission for the Lorekeeper icon artwork.
- The correct Lato licence and provenance for the bundled font files.
- Continued use of `auth.chronicleapp.net` and the `chronicle://auth` fallback.
- Whether the inherited Plex client product identifier should remain for
  compatibility or be changed in a separately reviewed migration.
- The public contact address and deletion contact for the privacy policy.
