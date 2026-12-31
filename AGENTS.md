# Repository Agent Safety Rules

These rules are mandatory for every agent and automation session in this repository.

## Personal Android device protection

The connected Lorekeeper Dev device contains real user data. Do not run
`connectedDebugAndroidTest`, `connectedBetaAndroidTest`, `connectedReleaseAndroidTest`,
or any normal connected instrumentation task against it. Do not use `adb uninstall`,
`adb shell pm clear`, `adb shell pm uninstall`, `run-as` file deletion, or equivalent
operations against a Lorekeeper package unless the user explicitly authorizes that
exact destructive action.

An `adb install -r` upgrade is permitted only when all of the following are true:

- The user explicitly requested the installation or authorized the current testing cycle.
- The package ID is the intended matching package.
- The APK signing identity matches the installed application.
- No application data is cleared or replaced as part of the operation.

Connected instrumentation is isolated to the `instrumentation` build type, whose package
is `local.oss.chronicle.instrumentation` with independent application storage. It is
intended for an emulator only and is blocked unless the Gradle opt-in properties are
present. Use `scripts/run-isolated-instrumentation.sh`; do not invoke the Gradle task
directly.

Prefer unit tests, Robolectric tests, static checks, and emulators. Physical-device
validation must stop before any install or test-runner action if the target identity is
unclear.

## Incident record

On 30 December 2026, `:app:connectedDebugAndroidTest` was run while the normal debug
package was `local.oss.chronicle.dev`. After the task, that package was no longer
present for the active Android user. The execution log did not expose the internal
teardown operation, so this repository does not claim whether the task used uninstall,
test-service cleanup, or another mechanism. No explicit `adb uninstall` or `pm clear`
command was issued by the agent. The package was later installed with `adb install -r`.

Because there was no pre-test application-data inventory, preservation of existing
reports, downloads, bookmarks, settings, or playback progress cannot be established.
Treat the incident as a data-safety failure and do not repeat it.

See [`docs/TESTING.md`](docs/TESTING.md) for the complete procedure and restrictions.
