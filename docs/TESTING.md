# Testing and Android Device Safety

## Personal-device incident

On 30 December 2026, the project ran:

```text
./gradlew :app:connectedDebugAndroidTest \
  -PfeedbackApiBaseUrl=<configured endpoint> \
  -Pandroid.testInstrumentationRunnerArguments.class=<test class>
```

The task was run while the normal Lorekeeper Dev package was
`local.oss.chronicle.dev`. After the task, that package was no longer present for the
active Android user. The available Gradle output does not show the internal teardown
operation. We therefore do not assert whether the task used an uninstall, test-service
cleanup, or another mechanism. No explicit `adb uninstall` or `pm clear` command was
issued by the agent. The app was later installed with `adb install -r`.

There was no complete pre-test data inventory. The preservation of existing user
reports, downloads, bookmarks, settings, and local playback progress therefore cannot
be proven. This is treated as a serious testing safety incident.

## Hard prohibitions

Never run any of these against a personal Lorekeeper installation:

```text
./gradlew :app:connectedDebugAndroidTest
./gradlew :app:connectedBetaAndroidTest
./gradlew :app:connectedReleaseAndroidTest
adb uninstall <Lorekeeper package>
adb shell pm clear <Lorekeeper package>
adb shell pm uninstall <Lorekeeper package>
```

The Gradle task-graph guard rejects normal connected Android-test tasks. This is
intentional and fail-closed. Do not bypass it with a new property or by invoking the
Android test runner manually.

Do not install, replace, or clear application data on a physical device unless the user
explicitly authorizes that exact operation in the current task. A non-destructive
`adb install -r` upgrade is allowed only for the intended matching package and a
matching signing identity.

## Safe test hierarchy

1. Prefer JVM unit tests, Robolectric tests, lint, and debug assembly.
2. Use an Android emulator for lifecycle or instrumentation tests that may install,
   replace, or clean app state.
3. Use the isolated `instrumentation` build type for Android instrumentation. Its
   application ID is `local.oss.chronicle.instrumentation`, separate from `.dev` and
   `.beta`, and therefore has independent application storage.

Run isolated instrumentation only through:

```bash
./scripts/run-isolated-instrumentation.sh <emulator-serial>
```

The script verifies that the selected target reports emulator characteristics, rejects
the personal Lorekeeper Dev package, and passes the required explicit Gradle opt-in.
The direct Gradle task is guarded as well, but the script is the required entry point.

## Permitted debug upgrade

With explicit user authorization and a verified matching package/signature:

```bash
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

This command must not be combined with uninstall, `pm clear`, data-directory deletion,
or a test-runner cleanup operation. If package identity or signing identity is unclear,
stop and ask for direction.

## Validation without a physical device

Use:

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
git diff --check
```

Do not add a connected-device command to automation unless it targets the isolated
emulator-only variant and passes the fail-closed safeguards above.
