# MeshCore Vault for Android changelog

These entries track changes made in this fork. Development checkpoints use commit IDs; a numbered Android release will have its own version, date, and [GitHub release notes](https://github.com/priapism38/meshcore-vault-android/releases). For changes inherited from MeshCore Hardened, see the [upstream changelog at the fork point](https://github.com/thatSFguy/meshcore-mobile-app/blob/ccc6cd0/CHANGELOG.md).

## 2026-11-30 — Radio switching and screen-lock changes

**Release status:** Tested development checkpoint [`941c1e8`](https://github.com/priapism38/meshcore-vault-android/commit/941c1e8). The APK built by CI is a debug build.

- Fixed a race that could send a queued PIN or configuration change to a newly connected radio. A message received from the old radio also keeps its original identity if storage finishes processing it after the switch. [Radio session fixes](https://github.com/priapism38/meshcore-vault-android/commit/be5ffb5)
- Fixed a first-use race between two callers saving identity secrets. Both now use the same wrapping key, so the second save cannot make the first secret unreadable. [Key creation fix](https://github.com/priapism38/meshcore-vault-android/commit/dd8c93d)
- Clear retained message previews when access to encrypted storage is revoked, including previews posted before the app process restarted. [Notification changes](https://github.com/priapism38/meshcore-vault-android/commit/be5ffb5)
- Verified fresh installs and upgrades across six emulator configurations. On API 36.1 and 37.0, changing a PIN preserved readable history; removing it blocked access and preserved the database files and key wrapper byte for byte. API 36.0 remained blocked even with a PIN. [Compatibility results](https://github.com/priapism38/meshcore-vault-android/actions/runs/46382430870)

## 2026-11-29 — Encrypted storage foundation

- If the database key is unavailable, the app preserves existing history and waits to open storage. Upgrading a plaintext database verifies the encrypted copy before retiring the original files. [Storage changes](https://github.com/priapism38/meshcore-vault-android/commit/4787754) · [Failed-open and recovery fixes](https://github.com/priapism38/meshcore-vault-android/commit/51c660f)
- Added Android and shared unit tests to the build checks on hardening branch pushes, plus a manual emulator check for the vault. [CI changes](https://github.com/priapism38/meshcore-vault-android/commit/2d6f884)
