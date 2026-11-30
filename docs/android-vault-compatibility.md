# Android vault compatibility

API 36.1 was the earliest tested runtime that opened the hardened vault. API 37.0 also opened it. Both required a secure screen lock. The app checked the actual Keystore authorization on the generated key. The APK installation minimum remains API 26. [Six-configuration test run](https://github.com/priapism38/meshcore-mobile-app/actions/runs/46372874762)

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

## Session-stabilization matrix requirements

The matrix assertions now enforce the table's outcomes directly. The independent Keystore probe must agree: API 36.1 and 37.0 with a PIN must support encrypted opening; an observed probe failure cannot redefine those cells as successful blocked cases. API 36.0 with a PIN must report unavailable policy, and every no-credential cell must report an unconfigured screen lock.

The upstream seed must return a 32-byte encryption key, persist only its legacy wrapper, and produce a database without the SQLite plaintext header before writing its upgrade marker. The replacement APK checks those preconditions again before testing the upgrade.

Additional host phases retain app data across separate instrumentation processes: adding a PIN after a failed fresh launch, changing the PIN of a supported encrypted install while preserving history and its strict wrapper, and removing that PIN while requiring blocked storage and exact database-family and wrapper preservation. Credential changes occur only on the disposable CI emulator. The database is closed and fingerprinted before each credential transition. After removal, the next scenario clears app data; recovery of an existing key after adding a PIN again is not asserted.

For the credential-transition fixture, `lock().await()` closes Room and durably denies the current app session. The test then explicitly restores only that fixture's app authorization through `FileStorageAuthorization`, verifies that this does not change database bytes or wrappers, and leaves the current in-memory owner locked. The next instrumentation process verifies the incoming durable permit before launching the Activity through the production cold-open path. This ensures PIN removal reaches and must fail the real device-lock policy rather than merely stopping at an app-session denial. No production authorization or key-policy code is changed by the fixture.

These additional phases and stricter assertions require a new isolated matrix run. The linked historical run above does not establish that the new phases passed.
