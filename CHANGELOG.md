# Mobile Basic Tool change log

## 1.0.10 (2026-11-27)

- Added an Android emulator integration test that uses an isolated temporary AutoSync host to exercise pull, push, peer conflicts, both conflict choices, delete tombstones, offline queue retention, authentication recovery, and replay.
- The same emulator test verifies persisted Android AutoSync/AutoUpdate jobs, the 10-second foreground AutoSync cadence, and the 10-minute foreground AutoUpdate cadence; Android's supported background job interval remains 15 minutes.
- Added a debug-only cleartext exception for the emulator loopback address, with all other hosts remaining HTTPS-only.
- The instrumented test receives its temporary endpoint and token only through the test runner; generated apps continue to store real AutoSync credentials in Android Keystore-backed settings.
- Updated the reusable mobile template's AutoSync module label to 0.1.13 so its app metadata agrees with the verified module lock.

## 1.0.9 (2026-11-27)

- Pinned AutoSync module 0.1.13 and its exact manifest hash. The package fixes Windows host resolution by preferring the OS Windows PowerShell 5.1 executable over PATH-provided PowerShell.
- Updated the app metadata and project creation defaults to use the same module package.

## 1.0.8 (2026-11-26)

- Fixed the mobile creation launcher to invoke the shared Basic Tool project generator in DesktopBasicTool; the old path pointed to a script that does not exist in MobileBasicTool.
- Added a clear early error when the shared generator is missing.
- The shared generator now derives new Android app version defaults from the current Gradle template shape instead of an obsolete hard-coded expression.

## 1.0.7 (2026-11-26)

- Process a valid mandatory emergency package before parsing ordinary release fields, so a broken latest-release record cannot block its recovery patch.
- Raise the bounded update manifest size to 1 MiB so long rollback histories remain readable; emulator coverage now includes 580 selectable version records.

## 1.0.6 (2026-11-26)

- Show the publisher's emergency-update guidance in the required-update screen after the verified package is staged.
- Keep the requested user-facing names “롤백” and “긴급패치” while preserving automatic updates, every rollback version, and the stable-version marker.

## 1.0.5 (2026-11-26)

- Completed the generic AutoUpdate base workflow: startup and timed checks automatically hand verified updates to Android's installer, stable rollback sources appear in the app, and mandatory emergency patches block normal use until applied.
- Rollback commands now publish verified historical sources into the per-app rollback catalog. Stable promotions rebuild those sources with install versionCodes above the new release, keeping Android-compatible rollback options available.
- Candidate metadata now records its exact source commit and source version; release commands reserve versionCodes used by rollback and active emergency installs.
- Prevented repeated automatic reopening of Android's install-permission settings after a user returns without granting permission.
- Added a disposable AVD test for automatic launch update download, selected rollback APK verification/staging, emergency feed parsing, SHA rejection, and Android's installer permission boundary.

## 1.0.4 (2026-11-26)

- Added automatic PackageInstaller application after a verified update is downloaded; foreground checks run at launch and every ten minutes, with Android-managed background checks at its supported interval.
- Added an app-visible rollback list backed by verified, higher-versionCode rebuilds. Each promotion refreshes registered rollback sources above the new stable version so Android can install them without a downgrade.
- Added mandatory emergency patches. A verified emergency APK is downloaded automatically and the app is gated until it is applied; Android's installer remains the final permission and confirmation authority.
- Added release commands to register rollback sources, mark a tested source stable, publish a verified candidate as an emergency patch, and clear an emergency patch. Promotions preserve the stable marker and clear a superseded emergency patch.
- Release metadata now binds each APK to its exact source commit and source version; normal and emergency releases cannot reuse a versionCode reserved for rollback installation.
- Synchronized the template and packaged version metadata at 1.0.4 / versionCode 5.

## 1.0.3 (2026-11-25)

- Generated Android apps now receive the app-specific H255 AutoSync HTTPS endpoint and public trust certificate automatically.
- The local-only `.autosync.local.properties` file is excluded from Git; the build creates a provisioning asset only in its temporary output, and Android encrypts the app token into Keystore on first use.
- Added the AutoSync host certificate as an explicit trust anchor; apps still validate the configured host identity.
- Server-mode builds now fail closed if the app ID, HTTPS endpoint, local token profile, or trust certificate is missing or mismatched. The isolated Windows build staging step explicitly copies the ignored profile without printing its contents.
- Bumped the template version to 1.0.3 / versionCode 4; newly named apps still reset to their own 1.0.0 / versionCode 1.

## 1.0.2 (2026-11-21)

- Made schema-guard migration atomic and retryable, and protected old records when legacy hard deletes are followed by ID reuse.
- Preserved additive fields recursively inside JSON objects, treated arrays as replaceable leaves, and retained explicit JSON null values without confusing them with the string `"null"`.
- Added Android SQLite regression coverage for migration rollback/retry, nested merge behavior, stable array restoration, and legacy ID reuse.
- Corrected template release-feed guidance and removed the duplicate AutoSync URL property; new app generation still starts at version 1.0.0 / versionCode 1.

## 1.0.1 (2026-11-20)

- Added a rollback candidate command that rebuilds an older Git source at the next Android versionCode, keeping the stable update feed unchanged until promotion.
- Reject candidate versionCodes equal to or below the stable feed before contacting GitHub.
- Bumped the template app version to 1.0.1 (versionCode 2); the app generator explicitly resets new programs to 1.0.0 (versionCode 1).
- Verified the signed release build, release metadata, APK package/version identity, candidate promotion flow, and rollback version selection with local tests.

