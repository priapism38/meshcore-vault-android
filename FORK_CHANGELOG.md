# MeshCore Vault for Android changelog

These entries track changes made in this fork. Development checkpoints use commit IDs; a numbered Android release will have its own version, date, and [GitHub release notes](https://github.com/priapism38/meshcore-vault-android/releases). For changes inherited from MeshCore Hardened, see the [upstream changelog at the fork point](https://github.com/thatSFguy/meshcore-mobile-app/blob/ccc6cd0/CHANGELOG.md).

## 2026-11-30 — Android security review and stabilization

### Database migration and first-launch recovery

A message can be committed in SQLite's write-ahead log before it reaches the main database file. Copying only `meshcore.db` during an upgrade could therefore produce a valid encrypted database with missing messages. Migration now records SHA-256 digests for the database and its existing `-wal`, `-shm` and `-journal` files, then recovers and exports a verified working copy. After `sqlcipher_export`, the app copies `user_version`, compares table row counts, and requires both SQLite's `quick_check` and SQLCipher's `cipher_integrity_check` to pass. Cleanup waits until Room opens the promoted database with the expected key. The upgrade regression fixture includes a committed message present only in the WAL. [Migration implementation](https://github.com/priapism38/meshcore-vault-android/commit/51c660f) · [Recovery stages and tests](https://github.com/priapism38/meshcore-vault-android/blob/ffb79a3/docs/android-security.md#plaintext-migration-and-crash-recovery)

First launch had a different crash boundary. Creating the storage-permission directory and then writing its permit could leave an empty directory after process death. The app now writes and syncs the permit in a sibling directory before atomically publishing it. An interrupted first launch can retry before publication. Once the canonical directory exists, a missing or malformed permit keeps storage locked, including on a radio-service restart. [First-launch fix](https://github.com/priapism38/meshcore-vault-android/commit/5fa737a) · [Cold service restart tests](https://github.com/priapism38/meshcore-vault-android/commit/35f76dd)

### Repeater sign-in across reconnects

MeshCore login replies carry no request ID. If a user changed the password and retried after a disconnect, a delayed success for the earlier attempt could appear to validate the new password. Before transmitting a login, the app now persists the companion public key, repeater public key and outstanding request count. Within the running engine, a keyed fingerprint binds the pending attempt to its credential. Only the public identifiers and counts survive a restart. A record count and SHA-256 footer detect a truncated journal, and a failed journal write blocks transmission. After restart, the app waits for the outstanding replies before accepting a new password for that repeater. If a reply is permanently lost, sign-in to that repeater can remain blocked indefinitely. [Sign-in patch and regression tests](https://github.com/priapism38/meshcore-vault-android/commit/5fa737a) · [Journal format and recovery behavior](https://github.com/priapism38/meshcore-vault-android/blob/ffb79a3/docs/android-security.md#session-and-radio-ownership)

### Backup import, console history and release signing

- **Backup import.** A backup file supplies its own key-derivation parameters. The importer now enforces the v1 header, caps the encrypted section at 1 MiB and rejects requests above 1,200,000 PBKDF2 iterations before performing that work. Derivation runs off the UI thread and checks cancellation every 256 iterations. Concurrent restores previously shared temporary channel keys. Backup operations now run serially, and each restore clears its own key buffers on completion or cancellation. [Backup format and limits](https://github.com/priapism38/meshcore-vault-android/blob/ffb79a3/docs/android-security.md#backups-logs-and-notifications)
- **Console history.** A radio query can return a credential as a bare value. The engine and message repository now both exclude value-shaped replies from durable history while allowing the operator to see the live reply. Diagnostic redaction separately covers multiword passwords and bridge secrets. [Implementation and regression tests](https://github.com/priapism38/meshcore-vault-android/commit/5fa737a)
- **Release signing.** Gradle checks resolved artifacts against pinned SHA-256 digests. CI runs tests and lint before decoding the signing key, verifies the APK has exactly one signer matching the configured certificate, and checks the app bundle with strict `jarsigner` verification. Only the publish job receives repository write permission, and it checks the inventory and checksums of the four release files before upload. [Release workflow and verification boundaries](https://github.com/priapism38/meshcore-vault-android/blob/ffb79a3/docs/android-security.md#build-and-release-boundary)

Local validation passed 2,119 shared tests and 433 Android unit tests. At checkpoint `ffb79a3`, GitHub built the debug APK, passed the Android 17 vault tests with 16 KB pages, and passed all six first-launch and upgrade checks across Android 36.0, 36.1 and 37.0 with and without a PIN. [Build and vault results](https://github.com/priapism38/meshcore-vault-android/actions/runs/46477103659) · [Six emulator results](https://github.com/priapism38/meshcore-vault-android/actions/runs/46477103593)

## 2026-11-30 — Official firmware compatibility monitoring

The weekly monitor now compares official MeshCore source changes against the reviewed companion firmware revision as well as tracking stable releases. It flags changes to the monitored protocol, command handling and transport files for compatibility review. [Monitor change](https://github.com/priapism38/meshcore-vault-android/commit/3f67e7e3ba7cdac8c251fa2eb2ffb75a139ff466) · [First verified run](https://github.com/priapism38/meshcore-vault-android/actions/runs/46457035342)

## 2026-11-30 — Empty values in the Android secret vault

The secret vault could encrypt an empty value and then reject its own 29-byte record as too short. It now accepts that exact length and verifies the authentication tag before returning the empty value. The regression test also checks that a truncated record and a modified tag are rejected. [Fix and test](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21)

Validation covered 415 Android unit tests, the debug APK and all six first-launch and upgrade emulator configurations. The Android 17 vault job passed on its second attempt. Its first attempt exceeded the 45-second limit in the storage-session lifecycle test. [Vault run and attempts](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621076) · [Compatibility matrix](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459)

## 2026-11-30 — Repeater recovery and cancellable sign-in

Development checkpoint [`be71dd6`](https://github.com/priapism38/meshcore-vault-android/commit/be71dd6cc129beb145172186a5e7db32bc461dac) integrates [MeshCore Hardened Android 0.11.7](https://github.com/thatSFguy/meshcore-mobile-app/releases/tag/android-v0.11.7).

- Upstream fixed retries when a repeater stops answering. The app clears the stale route and resends the request without sending the saved repeater password. Upstream also improved sign-in timing, made sign-in cancellable, and fixed the routing shortcut.
- The fork keeps retries attached to the radio and request that started them. One request receiving a broadcast confirmation can no longer cause another request to skip recovery. Cancelling and immediately restarting sign-in keeps the new attempt active while the old one finishes cleaning up.
- The Android debug APK built locally. All 2,095 shared tests and 414 Android unit tests passed. GitHub also passed the Android 17 vault check with 16 KB pages and all six first-launch and upgrade checks. The vault opened on API 36.1 and 37.0 with a PIN. It stayed closed on API 36.0 and on all three versions without a secure screen lock. These checks used emulators and synthetic message history. [GitHub build and vault checks](https://github.com/priapism38/meshcore-vault-android/actions/runs/46447333717) · [First-launch and upgrade matrix](https://github.com/priapism38/meshcore-vault-android/actions/runs/46447333582)

## 2026-11-30 — Radio switching and screen-lock changes

**Release status:** Tested development checkpoint [`941c1e8`](https://github.com/priapism38/meshcore-vault-android/commit/941c1e8). The APK built by CI is a debug build.

- Fixed a race that could send a queued PIN or configuration change to a newly connected radio. A message received from the old radio also keeps its original identity if storage finishes processing it after the switch. [Radio session fixes](https://github.com/priapism38/meshcore-vault-android/commit/be5ffb5)
- Fixed a first-use race between two callers saving identity secrets. Both now use the same wrapping key, so the second save cannot make the first secret unreadable. [Key creation fix](https://github.com/priapism38/meshcore-vault-android/commit/dd8c93d)
- Clear retained message previews when access to encrypted storage is revoked, including previews posted before the app process restarted. [Notification changes](https://github.com/priapism38/meshcore-vault-android/commit/be5ffb5)
- Verified fresh installs and upgrades across six emulator configurations. On API 36.1 and 37.0, changing a PIN preserved readable history; removing it blocked access and preserved the database files and key wrapper byte for byte. API 36.0 remained blocked even with a PIN. [Compatibility results](https://github.com/priapism38/meshcore-vault-android/actions/runs/46382430870)

## 2026-11-29 — Encrypted storage foundation

- If the database key is unavailable, the app preserves existing history and waits to open storage. Upgrading a plaintext database verifies the encrypted copy before retiring the original files. [Storage changes](https://github.com/priapism38/meshcore-vault-android/commit/4787754) · [Failed-open and recovery fixes](https://github.com/priapism38/meshcore-vault-android/commit/51c660f)
- Added Android and shared unit tests to the build checks on hardening branch pushes, plus a manual emulator check for the vault. [CI changes](https://github.com/priapism38/meshcore-vault-android/commit/2d6f884)
