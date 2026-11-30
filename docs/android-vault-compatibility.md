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
