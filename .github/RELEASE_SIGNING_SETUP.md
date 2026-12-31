# Lorekeeper release signing policy

Lorekeeper distribution signing is local and owner-managed. GitHub Actions must
not receive, reconstruct, store, or use the private signing keystore.

## Permanent key

The approved keystore is outside the repository:

```text
~/.config/lorekeeper/lorekeeper-distribution.jks
```

Approved certificate SHA-256:

```text
49:63:0F:40:27:0F:30:30:C1:E5:80:A9:AB:17:0E:5A:56:30:A4:7E:25:05:16:23:0C:6E:CF:8D:7D:46:BB:DB
```

The alias is `lorekeeper-distribution`. Passwords must remain in the owner’s
password manager or an approved local credential mechanism. Never commit them,
put them in workflow files, pass them as command-line arguments, or paste them
into Codex.

## Local candidate build

From a clean checkout:

```bash
INITIAL_PUBLIC_RELEASE=true \
FEEDBACK_API_BASE_URL='https://script.google.com/macros/s/<approved-deployment>/exec' \
./scripts/build-beta.sh
```

The script prompts for missing passwords, verifies the keystore certificate,
builds `com.phatskin.lorekeeper`, checks the endpoint and APK signature, and
writes the APK, checksum and machine-readable metadata under
`distribution/beta/`.

The first public release may use `INITIAL_PUBLIC_RELEASE=true`. Later builds
must provide previous release metadata and use a strictly higher version code.

## GitHub Actions policy

GitHub Actions may run source validation, unit tests, lint, metadata checks, and
verification of an already-signed artifact. It must not:

- store `KEYSTORE_BASE64`;
- reconstruct a keystore;
- receive signing passwords;
- rebuild or re-sign the approved APK during publication.

Publication uses the exact locally signed APK, checksum and metadata reviewed by
the owner. The Play Store workflow remains disabled until a separate Play Store
approval establishes an approved signing and credential process.

## Recovery

Keep two encrypted backups of the keystore in separate locations and keep the
passwords separate from the key file. Test restoring a backup before the first
public release. Loss of the permanent key prevents future updates to
`com.phatskin.lorekeeper`.
