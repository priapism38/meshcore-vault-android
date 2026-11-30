# MeshCore Vault for Android

**[Download the latest tested Android APK](https://github.com/priapism38/meshcore-vault-android/actions/runs/46477103659/artifacts/15405599968)**

Sign in to GitHub, download the ZIP, then extract it and open the APK on your Android phone. This debug build passed [Android CI](https://github.com/priapism38/meshcore-vault-android/actions/runs/46477103659) and [all six emulator checks](https://github.com/priapism38/meshcore-vault-android/actions/runs/46477103593). GitHub keeps this download until December 7, 2026.

MeshCore Vault is an Android-focused MeshCore project for off-grid messaging with careful phone-side storage and recovery. It is built from [MeshCore Hardened by thatSFguy](https://github.com/thatSFguy/meshcore-mobile-app) and connects to radios running the [official MeshCore firmware](https://github.com/meshcore-dev/MeshCore). The project does not operate an account service, message server or cloud backend.

**[Project changelog](FORK_CHANGELOG.md)** · **[Current Android work](https://github.com/priapism38/meshcore-vault-android/tree/hardening/android-upstream-0.11.7)** · **[Android test evidence](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459)**

## Project at a glance

- Chat over a MeshCore companion radio using Bluetooth, USB or an explicitly enabled local TCP connection.
- Keep message history, contacts and radio information on the Android device rather than in an online account.
- Treat storage failure and interrupted upgrades as recovery events: preserve evidence, stop background access and avoid silently starting a second history.
- Keep radio commands attached to the connection that started them, especially during reconnects and radio switching.
- Record tested checkpoints and compatibility limits so an APK is not described more confidently than it has been tested.

<p align="center">
  <img src="docs/screenshots/01-chats.png" width="30%" alt="Chats screen">
  <img src="docs/screenshots/04-map.png" width="30%" alt="Mesh node map">
  <img src="docs/screenshots/05-settings.png" width="30%" alt="Settings screen">
</p>

## Current Android checkpoint

The current development work lives on [`hardening/android-upstream-0.11.7`](https://github.com/priapism38/meshcore-vault-android/tree/hardening/android-upstream-0.11.7). The default branch hosts this project overview, its changelog and the update monitor.

The November 30, 2026 checkpoint at [`ccd255d`](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21) was exercised on Android API 36.0, 36.1 and 37 emulators. Encrypted storage opened on 36.1 and 37 with a configured PIN. It remained closed on 36.0 and on each tested image without a secure screen lock. These were emulator checks with synthetic history, not a claim about every handset or Keystore implementation. See the [compatibility evidence](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-vault-compatibility.md).

Development checkpoints are not presented as finished consumer releases. A debug artifact can be installed without another MeshCore app, but radio messaging still requires compatible hardware.

## Security and recovery work

The Android branch uses SQLCipher for local history and Android Keystore wrapping for its database key. Storage must become ready before the activity or background radio service can use repositories, reconnect or drain messages. Database upgrades retain the original files until the encrypted result has passed integrity, schema and history checks.

The detailed boundaries matter as much as the features. The project does not yet provide an independent app password or automatic locking after the phone has already opened the database. It does not change MeshCore radio encryption, add forward secrecy or protect a compromised Android system. The [Android security guide](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-security.md) documents key policy, migration recovery, background access, backups, diagnostics, tests and remaining exposure.

## Following the MeshCore ecosystem

The [weekly update monitor](https://github.com/priapism38/meshcore-vault-android/actions/workflows/upstream-monitor.yml) watches MeshCore Hardened and official companion-firmware releases for new work that may affect Android integration. It also watches the protocol, phone command handlers, message handling and connection interfaces used by this project.

The monitor is read-only. A green run means it completed and found no tracked update awaiting review. A red run means something changed or the check could not finish; its summary contains the relevant revisions and links. A maintainer reviews flagged work on a hardening branch, runs the Android checks, and then advances the [reviewed revisions](tools/upstream_monitor.py). Completed checkpoints are recorded in the [project changelog](FORK_CHANGELOG.md).

## Builds, source and credit

The [tested Android CI run](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621076) records the build and unit-test jobs; retained APK artifacts eventually expire. The corresponding source remains available at [`ccd255d`](https://github.com/priapism38/meshcore-vault-android/tree/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21).

[MeshCore Hardened](https://github.com/thatSFguy/meshcore-mobile-app) provides the mobile client foundation and its own installation and release information. [MeshCore](https://github.com/meshcore-dev/MeshCore) provides the radio firmware and companion protocol. MeshCore Vault is an independent Android project and is distributed under the [repository license](LICENSE).
