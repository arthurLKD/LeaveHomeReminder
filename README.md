<img src="assets/icon/preview.png" width="96" alt="Lingxing icon: an open door with a warm arrow" />

# 临行 · Lingxing

**A reminder for the things you would otherwise leave behind.**

Formerly LeaveHomeReminder. Version **0.1.1** introduces a new name and original icon; the package ID and local data remain compatible. [Download the upgrade APK](https://github.com/arthurLKD/LeaveHomeReminder/releases/tag/v0.1.1) · [CI & signing](docs/CI.md) · [Icon sources](docs/ICON.md).

[中文说明](README-zh-CN.md)

An Android app that keeps a short checklist for leaving home: when your home Wi‑Fi network disappears and location confirms you are away, it shows the items you still have to take with you. No account and no developer‑operated server.

> **0.1.0 · experimental first release.** The project builds, 49 JVM tests and 52 API 36 emulator tests passed on the development machine. Real departure detection, HyperOS background behavior, lock‑screen notifications, sound/vibration, battery use and reboot recovery have **not** been validated on a physical phone. It is not a medical‑grade reminder and must not replace a reliable alarm for critical tasks.

<p align="center">
  <img src="docs/verification/home.png" width="270" alt="Home screen: monitoring unavailable until a home network is configured" />
  <img src="docs/verification/task-editor.png" width="270" alt="Task editor: weekday selection and independent time windows" />
</p>

## What it does

- **Departure checklist:** one home BSSID plus a geofence (150 m by default) provides a departure signal; while the home network is still connected, geofence exits caused by location drift are ignored.
- **Per‑task schedule:** enable/disable, weekdays, multiple independent time windows, edit and delete. Each window completes and expires independently for each local day.
- **One reminder per round:** a round of reminders is a single notification; if you are still away with applicable unfinished items, at most one follow‑up is raised about five minutes later.
- **Privacy on the lock screen:** the notification uses generic wording, contains no task names and offers no complete/ignore shortcut. You handle the list after unlocking the app.
- **Explicit availability:** missing permissions, no usable Google Play services or an unavailable notification channel are shown as unavailable — “configured” is never presented as “working”.
- **Stored on device:** no account, analytics, ads, cloud sync or export; Android cloud backup and device‑transfer backup are disabled.

## Requirements and limits

- Android 7.0 / API 24 or newer; compile/target SDK 36.
- **Usable Google Play services (GMS)** are required for fused location and geofencing. They are not open‑source parts of this repository; without GMS monitoring is unavailable.
- Grant precise location, background location and notifications, and keep system location on. Permission flows differ between Android versions.
- Background and battery restrictions are up to the user and the device vendor. Doze, vendor power saving, force‑stop, Wi‑Fi events and location error can all delay or miss a reminder; a foreground service cannot guarantee delivery.
- Only **one BSSID** is stored. Bands, Mesh nodes or a replaced router may expose different identifiers; new access points are not learned automatically.

The app declares **no `INTERNET` permission** and has no upload endpoint of its own. GMS, system network location and system Wi‑Fi services may communicate over the network under their own settings and terms; “stored on device” does not mean the whole phone is offline. See [privacy](docs/PRIVACY.md).

## Getting started

1. Install the upgrade-compatible Debug APK from [GitHub Releases](https://github.com/arthurLKD/LeaveHomeReminder/releases/tag/v0.1.1), or build your own. The temporary-signed Actions APK is an intermediate artifact, not an upgrade package. The repository contains no private key, personal data or production signing configuration; there is no store release.
2. Create a task and choose weekdays and time windows. No background monitoring runs while no task is enabled.
3. At home, connect to the Wi‑Fi network you want to bind, tap “set home network”, grant precise location and record both BSSID and position. The app never reads the Wi‑Fi password.
4. Follow the home screen prompts for background location and notifications and allow the app to run in the background.
5. After the home BSSID and a reliable home position stay stable for about two minutes, the round is armed. A later departure candidate waits for location confirmation before notifying.
6. Unlock and open the list to complete or ignore the current round. A window expires at its end; completed items cannot be undone for that day.

Uninstalling or clearing app data deletes all configuration and completion records; there is no backup/restore. Do not run instrumented tests on a phone that holds personal home data — use a dedicated emulator.

## Reminder rules in brief

| Situation | Behavior |
| --- | --- |
| Home BSSID + home position stable for ~120 s | Arms the next departure |
| Armed, home network lost, radio still on | Request/verify location; notify only once outside, with no artificial 30 s delay |
| Position still home / position unknown | No notification / wait for a valid result |
| Still connected to the home BSSID, geofence reports exit | Wi‑Fi wins; the geofence signal is ignored |
| Wi‑Fi radio switched off | Silently cancels the whole round; location does not substitute. Rearms only after home stability again |
| Never connected to the bound home Wi‑Fi before leaving | Geofence alone cannot arm, so this departure may not notify |
| Dismissing the notification or ignoring in the app | Ends this round only, not a completion; the next round may notify again |
| Returning home / reboot / process restart | Ends the old round; rearms after home network and position conditions are met, without replaying old notifications |

**A window's start time is a guideline, not the earliest trigger.** For example, `07:00–09:00` can trigger on a departure any time from `00:00` to before `09:00` on applicable days, and expires at `09:00`. Multiple windows may therefore surface together on one early departure; this suits packing/preparation lists, not strict medication timing. Windows do not cross midnight, and reaching the start time does not send a separate timed reminder. See the [specification](docs/SPECIFICATION.md).

## Build from source

Verified combination: **JDK 17 · Gradle 9.1.0 · AGP 9.0.1 · Kotlin/Compose compiler plugin 2.3.20 · SDK 36 · Build Tools 36.0.0**. Use the bundled Gradle Wrapper; no global Gradle installation is needed.

Import the project into Android Studio, install SDK 36 and let the IDE create `local.properties`. From the command line, set `ANDROID_HOME` as described in [BUILDING](docs/BUILDING.md):

```sh
python3 scripts/verify_source.py
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/verify_results.py \
  --require TaskRulesTest --require MonitorStateMachineTest \
  app/build/test-results/testDebugUnitTest
```

Artifact: `app/build/outputs/apk/debug/app-debug.apk`. Debug signing keys are generated by the local build environment, so signatures may differ between machines; do not uninstall a data‑holding app just to resolve a signature conflict.

For instrumented tests, use a dedicated emulator/test device:

```sh
adb devices -l
./gradlew --no-daemon :app:connectedDebugAndroidTest
```

Environment details, APK verification and release‑signing boundaries are in [BUILDING](docs/BUILDING.md). First builds need network access to download dependencies; that is separate from the app's runtime network permissions.

## Verification status

| Check | First release record |
| --- | --- |
| JVM unit tests | 49 passed, 0 failed/error/skipped |
| API 36 emulator instrumented tests | 52 passed, 0 failed/error/skipped |
| Source gate / APK gate | 17 / 4 checks passed |
| Android Lint | 0 errors, 33 warnings, not suppressed |
| Physical‑phone departure, HyperOS, lock screen, sound, battery, reboot | **Not validated** |

These are development‑machine records for the first implementation, not a promise for every phone and not a GitHub Actions status. The open‑source cleanup was re‑run on a fresh copy; see [ACCEPTANCE](docs/ACCEPTANCE.md) for test coverage, known limits and the manual acceptance checklist.

## Layout

```text
app/src/main/kotlin/com/openminis/leavehome/
├── data/       pure state machine, time rules, local storage, capability checks
├── monitor/    Wi-Fi callback, location/geofence, foreground service, notification
└── ui/         Compose list, home setup and permission guidance
app/src/test/             JVM business-rule regression
app/src/androidTest/      isolated storage, notification construction, startup
scripts/                  source, JUnit XML and APK acceptance tools
```

A pure Kotlin reducer decides; the Android layer collects facts and performs side effects. See the [monitor notes](app/src/main/kotlin/com/openminis/leavehome/monitor/README.md).

## Contributing

Reproducible bug reports and focused improvements are welcome. Read [CONTRIBUTING](CONTRIBUTING.md) first; do not include real Wi‑Fi identifiers, coordinates, task text or credentials. For security issues follow [SECURITY](SECURITY.md).

## License and attribution

The project's own code is licensed under the **[Apache License 2.0](LICENSE)**. Files inherited from the Android Studio / Android Open Source Project template keep their original copyright headers. The Gradle Wrapper and other dependencies follow their own licenses; GMS and the SDK are external requirements and are not relicensed by this project. See [NOTICE](NOTICE) and [third‑party notices](docs/THIRD_PARTY_NOTICES.md).