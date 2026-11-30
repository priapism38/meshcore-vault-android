# Security policy for MeshCore Vault for Android

This fork maintains an Android client for MeshCore companion radios. The current implementation and test evidence are on the [Android hardening branch](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-security.md). Include the exact commit when discussing a finding. The application source on the default branch is the historical baseline.

## Reporting a finding

For an issue specific to this fork, check the [fork’s Security page](https://github.com/priapism38/meshcore-vault-android/security) for a **Report a vulnerability** button. As of November 30, 2026, GitHub private vulnerability reporting is disabled on this fork. If the button is absent and you have no established private contact with the maintainer, keep the sensitive details private until a reporting channel is available. Public issues, pull requests and commit comments are visible to everyone.

For an issue you independently confirm in **MeshCore Hardened**, follow [that project’s disclosure policy](https://github.com/thatSFguy/meshcore-mobile-app/blob/main/SECURITY.md). For an issue in official MeshCore firmware, consult the [firmware project’s Security page](https://github.com/meshcore-dev/MeshCore/security). Each project manages its own reports and response timelines.

## Information for reviewers

Include the commit or APK source, Android API and device model, whether a secure screen lock was configured, whether the app process was already running, and whether the test used a fresh install or an upgrade. Describe the expected protection, the observed behavior and the impact. Use a synthetic account, radio identity and message history. Redact message contents, location, peer identifiers, passwords, private keys and key material from diagnostics.

Areas of interest include preservation of history after a failed open or interrupted upgrade, use of keys while the device is locked, background access after session revocation, commands crossing radio sessions, exposed backups or diagnostics, and malformed inbound frames. The [Android security guide](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/docs/android-security.md) describes the design and residual risks. The [historical upstream audit](SECURITY_REVIEW.md) records findings for an earlier revision.
