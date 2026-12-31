# Third-party notices

Lorekeeper includes open-source libraries declared in
gradle/libs.versions.toml. The Android build applies Google's OSS Licenses
Gradle plugin, and Settings exposes its generated licence activity under
“Licenses”. The generated notices must be checked in the final release
candidate or otherwise made available with the distributed source and APK
according to each dependency's licence.

The current development checkout contains the reconciled release-runtime
inventory at `docs/THIRD_PARTY_DEPENDENCIES.generated.md`. It records 172
resolved artifacts from the release notice task. The exact generated outputs
were produced from this checkout at:

- `app/build/generated/third_party_licenses/release/dependencies.json`
- `app/build/generated/resources/releaseOssLicensesTask/raw/third_party_licenses`
- `app/build/generated/resources/releaseOssLicensesTask/raw/third_party_license_metadata`

Those `app/build/` files are generated and ignored; regenerate them from the
approved release candidate rather than treating a stale build directory as the
source of truth.

Reproduction command:

```bash
./gradlew :app:releaseOssDependencyTask :app:releaseOssLicensesTask
```

The source tree also contains Apache-licensed upstream source files with their
original headers. Those headers must remain intact.

Bundled fonts have separate notices under licenses/fonts/:

- Atkinson Hyperlegible Next — SIL Open Font License 1.1
- Inter — SIL Open Font License 1.1
- Lato and Lato Bold — SIL Open Font License 1.1, based on the embedded licence
  metadata and recorded in licenses/fonts/LATO-OFL.txt
- Manrope — SIL Open Font License 1.1
- Roboto — SIL Open Font License 1.1

Before publication, regenerate or inspect the dependency licence output from
the exact release candidate and confirm that transitive dependencies are
represented. This document is not a substitute for the generated notices.
