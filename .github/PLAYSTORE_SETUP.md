# Google Play publication status

Google Play publication is disabled for Lorekeeper. The approved distribution
channel for the first public beta is manual upload of the exact locally signed
APK to GitHub Releases.

Do not add a Play service-account key, keystore, signing password, or private
credential to GitHub Actions. A future Play Store workflow requires a separate
approval covering Play App Signing, service-account scope, and the permanent
`com.phatskin.lorekeeper` application identity.

The disabled workflow is retained as a visible guard at
`.github/workflows/deploy-playstore.yml` and performs no credential handling,
build, upload, or publication.
