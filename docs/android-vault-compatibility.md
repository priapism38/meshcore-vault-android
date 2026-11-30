# Android vault compatibility

These results describe **MeshCore Vault for Android**, the fork, rather than the upstream app's supported-device policy. See the [Android security model](android-security.md) for the storage/session controls and their limits.

API 36.1 was the earliest tested runtime that opened the hardened vault. API 37.0 also opened it. Both required a secure screen lock. The APK installation minimum is API 26. All six emulator configurations passed at checkpoint [`ccd255d`](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21), which includes the upstream Android 0.11.7 repeater fixes. [Compatibility matrix](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459) · [Validated Android CI rerun (attempt 2)](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621076/attempts/2)

| Android API | First launch with PIN | Plaintext v20 upgrade with PIN | Installed upstream upgrade with PIN | Without a screen lock, all three paths | Add PIN and retry retained v20 history |
| --- | --- | --- | --- | --- | --- |
| 36.0 | Blocked | Blocked, history preserved | Blocked, history and key wrapper preserved | Blocked | Still blocked; policy unavailable |
| 36.1 | Opened | Migrated both messages | Reopened the original message | Blocked | Opened both messages |
| 37.0 | Opened | Migrated both messages | Reopened the original message | Blocked | Opened both messages |

All six jobs passed their assertions. On 36.0 the public Keystore getter used to verify device-lock protection was absent. On all three versions, first launch without a secure screen lock created no message database or key wrapper. Blocked upgrades preserved the complete original database file set and bytes, and the installed-upgrade cases retained their existing wrapper.

## How the upgrade was tested

- The plaintext fixture used the upstream Room v20 schema. A main-file-only control excluded the second message, which existed in the write-ahead log. Successful migrations reopened both messages in encrypted storage.
- For the installed upgrade, the runner built upstream commit `ccc6cd0` and saved a synthetic message through its own database code. In every configuration the upstream app produced an encrypted database with its legacy key wrapper. Android replaced the APK in place with a same-signer debug build. Successful upgrades opened the same message with the strict wrapper and retired the legacy wrapper. The upstream debug build included x86_64 for the emulator.
- Each job verified the actual runtime minor version and screen-lock state. The six Google APIs x86_64 images used 4 KB pages. Storage was exercised on unlocked emulators with a configured PIN or no secure credential. The PIN recovery case retained the original files and started a new instrumentation process.

## Support decision

Use API 36.1 and 37.0 with a secure screen lock as the tested starting point for password-unlock development. Keep the runtime key-policy check. Retail handset Keystores, in-place Android OS updates, release signing and radio hardware need separate validation. These runs used synthetic histories in debug APKs and did not test user password unlocking or automatic locking.

## Credential changes tested at checkpoint `ccd255d`

The matrix assertions now enforce the table's outcomes directly. The independent Keystore probe must agree: API 36.1 and 37.0 with a PIN must support encrypted opening; an observed probe failure cannot redefine those cells as successful blocked cases. API 36.0 with a PIN must report unavailable policy, and every no-credential cell must report an unconfigured screen lock.

The upstream seed must return a 32-byte encryption key, persist only its legacy wrapper, and produce a database without the SQLite plaintext header before writing its upgrade marker. The replacement APK checks those preconditions again before testing the upgrade.

Additional host phases retain app data across separate instrumentation processes: adding a PIN after a failed fresh launch, changing the PIN of a supported encrypted install while preserving history and its strict wrapper, and removing that PIN while requiring blocked storage and exact database-family and wrapper preservation. Credential changes occur only on the disposable CI emulator. The database is closed and fingerprinted before each credential transition. After removal, the next scenario clears app data; recovery of an existing key after adding a PIN again is not asserted.

For the credential-transition fixture, `lock().await()` closes Room and durably denies the current app session. The test then explicitly restores only that fixture's app authorization through `FileStorageAuthorization`, verifies that this does not change database bytes or wrappers, and leaves the current in-memory owner locked. The next instrumentation process verifies the incoming durable permit before launching the Activity through the production cold-open path. This ensures PIN removal reaches and must fail the real device-lock policy rather than merely stopping at an app-session denial. No production authorization or key-policy code is changed by the fixture.

| Credential change | Observed result |
| --- | --- |
| Add a PIN after a blocked first launch | The app resumed from its original creation marker on 36.1 and 37.0. On 36.0 it preserved the marker and continued to refuse access. |
| Change the PIN on an existing encrypted installation | On 36.1 and 37.0 the next process reopened the original messages with the same key wrapper. |
| Remove the PIN from that installation | On 36.1 and 37.0 the next process refused access and preserved the database files and wrappers byte for byte. |

Physical Samsung handset behavior and connections to a real radio still need field testing. The [earlier compatibility run](https://github.com/priapism38/meshcore-vault-android/actions/runs/46372874762) records the baseline before the credential-change checks were added; the [session-stabilization run at `941c1e8`](https://github.com/priapism38/meshcore-vault-android/actions/runs/46382430870) records the preceding tested checkpoint.
