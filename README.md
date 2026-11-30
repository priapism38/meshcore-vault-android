# MeshCore Vault for Android

MeshCore Vault for Android is an independent fork of [MeshCore Hardened by thatSFguy](https://github.com/thatSFguy/meshcore-mobile-app). Both clients encrypt message history. This fork changes what happens when the database key is unavailable: it preserves existing history and pauses the radio service so new messages cannot start a separate plaintext history on the phone. It also verifies encrypted upgrades before retiring the original database and keeps queued commands tied to the radio you selected.

**[Fork changelog](FORK_CHANGELOG.md)** · **[Compare with upstream](https://github.com/priapism38/meshcore-vault-android/tree/hardening/android-upstream-0.11.7#what-this-fork-changes)** · **[Android test results](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459)**

**Tested Android checkpoint · November 30, 2026.** Commit [ccd255d](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21) includes the MeshCore Hardened 0.11.7 repeater fixes and correctly reopens an authenticated empty secret. The vault opened on Android API 36.1 and 37.0 emulators with a PIN. It stayed closed on API 36.0 and on all three versions without a secure screen lock. [Compatibility evidence](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-vault-compatibility.md)

**For security reviewers:** Read the [Android security design and evidence](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-security.md) for the database and identity key policies, migration failure handling, background access, backups, diagnostics and remaining exposure. See the [fork disclosure policy](SECURITY.md) for reporting guidance. An independent app password and automatic locking remain planned.

The current Android code lives on [the hardening branch](https://github.com/priapism38/meshcore-vault-android/tree/hardening/android-upstream-0.11.7). The default branch retains the original application baseline and hosts the fork overview, changelog and upstream monitor.

### How we follow MeshCore updates

GitHub runs the [upstream check](https://github.com/priapism38/meshcore-vault-android/actions/workflows/upstream-monitor.yml) every Monday at 14:23 UTC. To check sooner, open the workflow and choose **Run workflow** on `main`. It compares [MeshCore Hardened](https://github.com/thatSFguy/meshcore-mobile-app) with the Android revision and release we last reviewed. It tracks [official companion firmware releases](https://github.com/meshcore-dev/MeshCore/releases) and also compares official `main` with our last reviewed firmware revision. Changes to the companion protocol, phone command handlers, message handling or monitored connection interfaces can therefore flag a review before a release ships.

A green check means the comparison completed and found nothing in scope awaiting review. A red check means an update needs attention or GitHub could not complete the comparison. Open the run summary for the reason and links. Notifications follow your GitHub Actions settings.

The check is read-only. A maintainer reviews flagged changes, tests any Android adaptation on a hardening branch, then updates the [reviewed revisions](tools/upstream_monitor.py). A flag persists until the comparison clears or the reviewed revision advances. Tested updates appear in the [fork changelog](FORK_CHANGELOG.md).

## Installation and project history

The fork currently publishes development checkpoints. The Android CI run for [the tested debug build](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621076) includes the build steps and any retained APK artifact. Artifacts expire. For a reproducible starting revision, use the [tested source](https://github.com/priapism38/meshcore-vault-android/tree/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21). The app installs on its own. Off-grid radio messaging requires a MeshCore companion radio.

MeshCore Hardened by thatSFguy supplies the Android client this fork builds on. Its [original README, installation guide and release information](https://github.com/thatSFguy/meshcore-mobile-app/blob/a7e6c66a3926a66ed8e3999d73f26ca3381141d0/README.md) describe upstream builds. Official MeshCore maintains the [radio firmware and companion protocol](https://github.com/meshcore-dev/MeshCore). This fork is distributed under the [repository license](LICENSE).
