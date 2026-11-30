# MeshCore Vault for Android

[![Android CI for this fork](https://github.com/priapism38/meshcore-vault-android/actions/workflows/android-ci.yml/badge.svg?branch=hardening%2Fandroid-upstream-0.11.7)](https://github.com/priapism38/meshcore-vault-android/actions/workflows/android-ci.yml?query=branch%3Ahardening%2Fandroid-upstream-0.11.7)

This fork builds on [thatSFguy’s MeshCore Android client](https://github.com/thatSFguy/meshcore-mobile-app) and its existing SQLCipher storage. The debug app installs on its own. You can open it and finish setup offline. Sending messages over LoRa requires a MeshCore companion radio.

This branch includes the [MeshCore Hardened Android 0.11.7 fixes](https://github.com/thatSFguy/meshcore-mobile-app/releases/tag/android-v0.11.7) for repeater sign-in and route recovery. The validated fork checkpoint is [`ccd255d`](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21). See the [fork changelog](https://github.com/priapism38/meshcore-vault-android/blob/main/FORK_CHANGELOG.md) for tested checkpoints and the [upstream check](https://github.com/priapism38/meshcore-vault-android/actions/workflows/upstream-monitor.yml) for pending reviews.

Read the [Android security model](docs/android-security.md) for the fork's storage and session controls, limits, and remaining work. [SECURITY.md](SECURITY.md) explains vulnerability reporting; [CONTRIBUTING.md](CONTRIBUTING.md) distinguishes fork reports from upstream reports.

## What this fork changes

Both versions use SQLCipher and Android Keystore. The biggest difference shows up **when encryption cannot be used**. Upstream prioritized keeping the app available. This fork prioritizes keeping new messages out of plaintext storage, even when that means the radio service must wait.

| When this happens | Upstream Android baseline | This fork |
| --- | --- | --- |
| Android cannot supply a usable database key | Preserves an existing encrypted database and opens a separate, empty plaintext database for the session. On a fresh install it can use plaintext storage and report a warning. | Requires a usable key with verified device-lock protection. If the check fails, storage stays closed and the service does not reconnect or drain the radio. New messages cannot start a second, unencrypted history on the phone. |
| An upgrade converts older plaintext history | Exports to SQLCipher and swaps the files. If migration reports failure, the app can continue using the plaintext database. | Includes committed messages still in SQLite’s write-ahead log, fingerprints the source files and encrypted export, and retains the originals until the app successfully opens the encrypted database. After an interruption it checks those fingerprints before continuing. |
| Two parts of the app save their first secret at once | Each vault instance can independently find the shared key missing and generate one under the same name. A second generation can leave the first saved secret unreadable. | Serializes key lookup and creation across instances. A regression test overlaps two first saves and verifies that a fresh vault can decrypt both. |
| You switch from radio A to radio B while a command is queued | A waiting command selects the current connection when its turn arrives. A PIN change intended for A could therefore reach B. | Binds the command to A before queuing it and cancels stale work on replacement. An already-received message keeps A’s identity even if it reaches storage after B connects. |

The fork also clears posted message previews when it revokes access to encrypted storage. That includes previews Android retained after an earlier app process stopped.

**How we checked:** The upgrade tests used both an upstream installation with encrypted history and a plaintext v20 fixture with one message present only in the write-ahead log. On supported configurations, both fixture messages survived conversion. Removing the screen PIN blocked access and preserved the encrypted files and saved key wrapper byte for byte. [Six-configuration test run at `ccd255d`](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459)

The comparison uses [upstream commit `ccc6cd0`](https://github.com/thatSFguy/meshcore-mobile-app/blob/ccc6cd0d3a48e670d66d36da4ce34130a2dcab1d/androidApp/src/main/kotlin/io/github/thatsfguy/meshcore/android/storage/MeshCoreDatabase.kt) as the storage baseline and [this fork’s tested checkpoint](https://github.com/priapism38/meshcore-vault-android/compare/ccc6cd0...ccd255d) as the endpoint. The fork also incorporates the Android 0.11.7 repeater fixes linked above; the installed-upgrade fixture still seeds from `ccc6cd0`.

The [Android CI rerun and debug build (attempt 2)](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621076/attempts/2) and [compatibility matrix](https://github.com/priapism38/meshcore-vault-android/actions/runs/46450621459) validate checkpoint [`ccd255d`](https://github.com/priapism38/meshcore-vault-android/commit/ccd255d8d2cd686e3c4cad8efaa5c94e66904c21). First-launch and upgrade tests opened storage on API 36.1 and 37.0 emulators with a PIN. API 36.0 refused access even with a PIN. See the [compatibility results](docs/android-vault-compatibility.md) before installing. These are debug artifacts; the upstream signing certificate below does not authenticate this fork.

This work protects data on the phone. An independent app password and automatic locking are planned. The fork retains the upstream radio protocol and has not added forward secrecy.

## Upstream project

The sections below preserve the upstream project's description, feature history, and installation instructions. **MeshCore Hardened / MCH** means thatSFguy's upstream app; this Android fork is **MeshCore Vault**. Upstream releases, signing identity, author statements, and support or donation links belong to upstream. They do not establish a fork release, endorsement, or support policy. The fork's current build instructions and documentation links are identified below.

*An independent, open-source [MeshCore](https://meshcore.co.uk/) client for Android. Text people
over LoRa radio with no cell service, no internet, no accounts and no servers — on a phone that
does not need Google Play Services.*

[![Android release](https://img.shields.io/github/v/release/thatSFguy/meshcore-mobile-app?label=android&sort=semver&filter=android-v*&color=blue)](https://github.com/thatSFguy/meshcore-mobile-app/releases/latest)
[![iOS release](https://img.shields.io/github/v/release/thatSFguy/meshcore-mobile-app?label=ios&sort=semver&filter=ios-v*&color=blue)](https://github.com/thatSFguy/meshcore-mobile-app/releases?q=ios-v)
[![Android CI](https://github.com/thatSFguy/meshcore-mobile-app/actions/workflows/android-ci.yml/badge.svg)](https://github.com/thatSFguy/meshcore-mobile-app/actions/workflows/android-ci.yml)
[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0--only-blue.svg)](LICENSE)

Pair the app with a MeshCore LoRa radio — Heltec, RAK, LilyGo T-Echo, Seeed and friends — over
**Bluetooth, USB-C or TCP**, and you have an encrypted messenger that works in the backcountry,
in a blackout, on a ridge, or anywhere the towers stop. Direct messages, group channels, a node
map, repeater administration, and **firmware updates flashed straight from your phone**.

**Setting up a local mesh?** The **[mesh settings QR generator](https://thatsfguy.github.io/meshcore-mobile-app/settings-qr/)**
makes a code with your area's radio settings for people to scan and join. It runs entirely in
the browser. See [Joining a local mesh by QR](#joining-a-local-mesh-by-qr).

| Chats | Nodes | Map |
|---|---|---|
| ![MeshCore Hardened chats screen on Android](docs/screenshots/01-chats.png) | ![MeshCore node list with contacts, repeaters and rooms](docs/screenshots/02-nodes.png) | ![LoRa mesh node map with GPS positions](docs/screenshots/04-map.png) |

| Repeaters | Node detail | Settings |
|---|---|---|
| ![MeshCore repeater admin hub](docs/screenshots/03-repeaters.png) | ![Node detail sheet with position and hops](docs/screenshots/07-contact-sheet.png) | ![Settings screen](docs/screenshots/05-settings.png) |

## Why use MeshCore Hardened? (upstream overview)

**Nothing phones home. Ever.** Two outbound connections exist and you trigger both: map tiles when
you open the Map tab, and the firmware image when you press the update button. No analytics, no
crash reporter, no Google Play Services, no Firebase, no account, no server of mine anywhere. It
is a promise you can check with a packet capture — which is exactly why there is no crash
reporter. One call home, unasked, would end it. Runs identically on GrapheneOS, CalyxOS,
LineageOS and any other de-Googled ROM.

**Your history is encrypted on the phone, not just on the air.** The message database is
SQLCipher-encrypted. Login passwords, channel keys, community secrets and your identity seed live
in the Android Keystore with the key in the TEE or StrongBox — and if the Keystore is unavailable
the app refuses to store them rather than quietly writing plaintext. Android Auto Backup is off,
so none of it is copied to anyone's cloud.

**Flash your radio's firmware from your phone, over Bluetooth.** Nordic DFU spoken natively in
the app: it picks the image for your board, confirms the board by name, checks the checksum and
paces the transfer. No cable, no desktop, no handoff to a separate DFU tool.

**See the route a message actually took.** *Arrived via* draws the real path a message travelled
across the mesh, hop by hop, on a map. Repeaters show their **neighbour links** as coloured lines
with the signal written on each one. A `↻` badge names which nodes were heard rebroadcasting the
message you sent — so "the mesh moved it and nobody answered" stops looking like "it never left
your radio".

**It says "I don't know" instead of guessing.** A route hop is named only when exactly one contact
matches its hash, and stays `(N matches)` otherwise. A delivery tick comes from a real end-to-end
ACK and nothing else. "Last heard" means when *your radio* heard the node, never what the node
claims. Channels are labelled *obfuscated, not secure* on every screen, because AES-ECB with a
2-byte MAC is what the protocol mandates and pretending otherwise would be a lie about your
privacy. Where the app cannot know something, it tells you.

**Forged adverts cannot become contacts.** Every advert's Ed25519 signature is verified before a
node is imported, mapped or even shown in the discovery inbox, so nobody can spoof an identity or
a GPS position into your contact list. Channel sender names are treated as what they are —
attacker-controllable display text — and never used for identity, contact changes or echo
suppression.

**It is a full client, not a cut-down one.** Direct messages and channels with real retry,
mentions, reactions, quoting and notifications; a tile-backed node map; per-contact routing with a
hop-by-hop path editor; repeater and room administration with a live settings editor and console;
QR sharing; backup and retention. Self-contained is not the same as feature-poor.

**Native Android, and yours to build.** Kotlin Multiplatform with a foreground service for a
persistent radio link and real system notifications — no Dart runtime, twelve mainstream Android
dependencies, no third-party SDKs. AGPL-3.0, built and signed by CI from a tagged commit, so what
you install matches what the release page advertises.

## Install the upstream release

The release downloads and Obtainium settings below install the upstream app. To test this fork, use the Android debug build linked above.

### Via Obtainium (recommended for ongoing updates)

<a href='obtainium://app/{"id":"io.github.thatsfguy.meshcore.native","url":"https://github.com/thatSFguy/meshcore-mobile-app","author":"thatSFguy","name":"MeshCore Hardened","preferredApkIndex":0,"additionalSettings":"{\"includePrereleases\":false,\"fallbackToOlderReleases\":true,\"filterReleaseTitlesByRegEx\":\"\",\"filterReleaseNotesByRegEx\":\"\",\"verifyLatestTag\":false,\"dontSortReleasesList\":false,\"useLatestAssetDateAsReleaseDate\":false,\"trackOnly\":false,\"versionExtractionRegEx\":\"\",\"matchGroupToUse\":\"\",\"versionDetection\":true,\"releaseDateAsVersion\":false,\"useVersionCodeAsOSVersion\":false,\"apkFilterRegEx\":\"MeshCoreHardened-Android-.*-release\\\\.apk\\\$\",\"invertAPKFilter\":false,\"autoApkFilterByArch\":true,\"appName\":\"MeshCore Hardened\",\"shizukuPretendToBeGooglePlay\":false,\"allowInsecure\":false,\"exemptFromBackgroundUpdates\":false,\"skipUpdateNotifications\":false,\"about\":\"\"}"}'>
  <img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="80">
</a>

[Obtainium](https://obtainium.imranr.dev/) pulls APKs straight from GitHub releases and notifies you
of updates, without going through Google Play.

**One-tap setup:** tap the badge above on a device that already has Obtainium installed, and accept
the import sheet.

**Manual setup** (Obtainium → **Add App**):

- **App source URL:** `https://github.com/thatSFguy/meshcore-mobile-app`
- **Filter APKs by Regex** (optional): `MeshCoreHardened-Android-.*-release\.apk$` — explicit; Obtainium
  skips the `.aab` regardless.
- Leave *Include prereleases* off.

### Manual APK

Download `MeshCoreHardened-Android-<version>-release.apk` from the
[latest release](https://github.com/thatSFguy/meshcore-mobile-app/releases/latest) and install it.
Every release is built and signed by CI from a tagged commit; `versionName` / `versionCode` are
derived from the git tag, so what you install matches what the release page advertises.

### Verifying the upstream signature

Every upstream release is signed with the same key. This certificate is upstream's identity, not the fork's. Before installing an upstream APK, you can check that it carries it:

- **Package:** `io.github.thatsfguy.meshcore.native`
- **Signing certificate SHA-256:**
  `4C:2D:84:71:EA:DA:13:A3:D5:AC:32:01:64:06:2A:DE:1A:16:10:43:09:05:2E:7D:E5:39:6F:48:41:EF:8B:2B`

Check it with `apksigner verify --print-certs <apk>` (Android SDK build-tools), or on the phone with
an app such as AppVerifier. Android will also refuse to install an update signed with any other key
over an existing install.

The fork APK declares **Android 8.0 (API 26)** as its installation minimum. The hardened vault
also requires a secure screen lock and a Keystore that can verify the wrapping key's
device-lock protection. Among the versions tested, API 36.1 and 37.0 opened the vault
with a PIN. API 36.0 refused to open it even with a PIN. [Android compatibility results](docs/android-vault-compatibility.md)

## Which LoRa radios does it work with?

**Any radio running MeshCore companion firmware**, over **Bluetooth LE** (Nordic UART),
**USB-C serial** (CDC-ACM / CP210x) or **TCP** to a networked base station. The app speaks the
MeshCore companion protocol, so hardware support is whatever the firmware supports — Heltec
(V3, T114, Mesh Solar), RAK WisBlock (4631, 3401, WisMesh Tag), LilyGo T-Echo and T-Echo Lite,
Seeed Xiao nRF52 and Wio Tracker L1, MeshTracker X1, and the rest of the MeshCore board list.

**Firmware updates over Bluetooth** are narrower: nRF52 boards on companion firmware v1.15 or
newer, which is where Nordic legacy DFU is available. ESP32 boards still flash over USB from a
desktop.

> MeshCore and **Meshtastic** are different protocols on the same kind of hardware and **do not
> interoperate** — a MeshCore node cannot message a Meshtastic node. Many boards can run either
> firmware, so a radio you already own may well work here after reflashing. This app is a
> MeshCore client only.

## Quick start

1. **Grant permissions** on MCH's first launch — Bluetooth (to reach the radio) and notifications.
2. **Connect your radio**: *Settings → Connection → Add / connect node* → pick your MeshCore radio
   from the BLE scan (or plug it in over USB-OTG). The app remembers it and reconnects
   automatically from then on.
3. **Message someone**: contacts appear on the **Nodes** tab as their adverts arrive; tap one →
   *Open conversation*. Nodes heard but not yet added show under the **New** tab — tap *Add*.
4. **Join a channel**: **Chats** tab → **+** → name it (a `#hashtag` name derives its own key), or
   scan a community QR.
5. **See the mesh**: the **Map** tab plots every node advertising GPS.

### Joining a local mesh by QR

A mesh only exists because every node agrees on four radio values, and typing them correctly
is a poor way to join one. **[Mesh settings QR generator →](https://thatsfguy.github.io/meshcore-mobile-app/settings-qr/)**
makes a code your area can print or post; scanning it in MCH shows the settings and asks
before applying anything.

The page runs entirely in your browser — nothing is uploaded, and it keeps working offline
once loaded. It starts on MeshCore's USA/Canada default and offers wide-bandwidth profiles
whose air characteristics match what Meshtastic calls *LongFast* and *MediumFast* (the
frequencies are MeshCore's; the two networks do not interoperate). Settings you build
yourself are remembered in that browser's local storage.

For an area using regions, build its tree widest first — `midwest`, then `mi`, `west`, `grr` —
and pick the default phones should use (`mi`, say). Someone scanning the code sees every level and can pick
another. Plugged into a repeater over USB, the page can also write the same tree to the node and
make the default its default region.

The code carries frequency, bandwidth, spreading factor, coding rate, path-hash width and an
optional region tree and default — and deliberately **not** transmit power or channel keys. Power is the
legal limit where the person scanning is standing, and a channel key would make the code a
secret rather than something safe to pin to a noticeboard. Format:
[`MESHCORE_PROTOCOL.md` §11](MESHCORE_PROTOCOL.md); source: [`docs/settings-qr/`](docs/settings-qr/).

## Features at a glance

The short version; the full inventory is **[`FEATURES.md`](FEATURES.md)**.

- **Transports** — BLE, USB serial and TCP, each with its own toggle. TCP is off by default behind
  a stern warning, and flagged for as long as it is connected. Auto-reconnect and a foreground
  service keep the radio link up.
- **Messaging** — direct and channel messages, retry on the firmware's documented terms, delivery
  ticks only from real ACKs, `@[Name]` **mentions** with autocomplete and a highlight when you are
  tagged, reactions in both conventions on the air, and **Arrived via**: the route a message
  actually took, drawn on a map.
- **Channels** — 16-byte PSKs, `#hashtag` derivation, community QR join. Labelled *obfuscated, not
  secure*, because AES-ECB with a 2-byte MAC is what the protocol mandates.
- **Nodes** — Contacts / Repeaters / Rooms / Sensors plus a discovery inbox of signature-verified
  adverts, search and sorting, QR share and import, **Who repeats me**, and a stale-node sweep that
  never touches favourites.
- **Routing** — Auto / Flood / Manual per contact, a hop-by-hop path editor, path history with
  quality labels, and traces showing each hop's SNR. A hop is named only on a unique match.
- **Map** — every node advertising GPS, and for a repeater the **neighbour links** it reports,
  coloured and weighted by signal with the quality written on the line.
- **Repeater and room administration** — a hub with decoded status, telemetry, neighbours, access
  list, regions, identity, a live settings editor, a console, and role-filtered command help.
- **Firmware updates over Bluetooth** — Nordic legacy DFU spoken in-app, board confirmed by name,
  checksum checked.
- **Settings** — the full companion-command surface as grouped pages with live subtitles, plus
  retention, backup, blocking, and a redaction-aware diagnostics log that is off by default.

## Security posture

This section records the inherited upstream posture and review history. For the fork's Android storage and session behavior and its validation limits, see [Android security](docs/android-security.md).

The protocol spec ([`MESHCORE_PROTOCOL.md`](MESHCORE_PROTOCOL.md)) is reverse-engineered, and §12
lists the client-side mistakes that a security review of
**[MeshCore Open](https://github.com/zjs81/meshcore-open)** (Flutter) turned up — a review this
project ran, and whose fixes it wrote and submitted back to that project rather than merely
noting them.

**To be explicit, because the next section compares this app to the official MeshCore Android
app: none of those findings are about that app.** It is closed source, so it has never been
security-reviewed here and could not be; only its *feature* surface was inventoried, from its
APK, for [`PARITY.md`](PARITY.md). Naming the reviewed client matters more than the tidier
sentence did — "an existing MeshCore client", sitting one paragraph above a comparison with
somebody else's app, is an accusation pointed in the wrong direction.

The list is here because it is the standing checklist for *this* app, not as a score against
anyone else's. Each item is enforced here in code, not just documented:

- **Advert Ed25519 signatures are verified** before any node is imported, mapped, or shown in the
  discovery inbox — an unsigned or forged advert can't spoof an identity or a GPS position.
- **Channel sender names are never trusted** for identity, contact mutation, or echo suppression;
  they're attacker-controllable display text.
- **Secrets live in the Android Keystore** (AES-GCM, key in the TEE/StrongBox): login passwords
  (separate admin and guest slots), channel PSKs, community secrets. If the Keystore is unavailable
  the app declines to store them rather than falling back to plaintext.
- **Every frame parse is bounds-checked** — truncated or hostile frames degrade to "unknown frame"
  instead of crashing the RX path, and the test suite sweeps every response code at every short
  length.
- **Delivery is never inferred** from anything but a well-formed ACK.
- **Channel crypto is presented as obfuscation, not security** — the protocol mandates AES-ECB with
  a 2-byte MAC, which the app labels plainly in the channel UI rather than implying privacy it
  can't provide.
- The diagnostics log **redacts** `set prv.key`, passwords, and long hex blobs before a line is
  stored, and it is off by default.
- Auto Backup is disabled so message history and identity never reach a cloud backup.

## How the upstream app compares

The official MeshCore Android app is treated as the **feature floor**: its surface was inventoried
from its own APK, and anything it does that MCH doesn't is counted as a gap unless there is a
reason on the record. MCH is a from-scratch native Kotlin client, not a fork — nothing is carried
over but the wire protocol.

**[`PARITY.md`](PARITY.md) is that comparison**, surface by surface, with dates and reasoning:
what is done, the handful of rows still open (§13), what is out of scope and why (§11), and the
places this app deliberately handles something differently rather than copying (§12).

The short version: the commercial layer, the crash reporter, the server-mediated map features and
the device-identity services are not here and never will be. RF coverage and line-of-sight
modelling are out by a **scope** decision — they need a terrain-elevation service, and this app's
whole promise is that it talks to two hosts you asked it to talk to. That is the real reason, and
it is not a claim that the feature cannot be built well: MeshCore Open queries a genuine elevation
API for exactly this, which is a better answer than a phone-sized approximation would be. What is
left open is listed honestly in PARITY rather than quietly dropped.

## Upstream FAQ

**Does it need Google Play Services?** No. There is no Play Services dependency, no Firebase and
no Google account. It runs the same on GrapheneOS, CalyxOS, LineageOS and other de-Googled ROMs.

**Is it on Google Play or F-Droid?** Neither. The signed APKs in
[upstream Releases](https://github.com/thatSFguy/meshcore-mobile-app/releases/latest) and the
[Obtainium configuration](#via-obtainium-recommended-for-ongoing-updates) install MeshCore Hardened.
For MeshCore Vault, use the fork debug artifact linked at the top of this page; the upstream signature does not authenticate it.

**Does it need internet or a mobile signal?** No. Messaging is entirely over your LoRa radio.
The only two things that ever reach the internet are map tiles and firmware downloads, both
only when you ask for them — and map tiles can be switched off, after which the map plots
markers on a blank canvas.

**Are my messages encrypted?** A direct message is encrypted to the recipient's identity key —
by the radio's firmware, not by this app, which never sees the plaintext go out. **Group channels
are a weaker thing entirely**: AES-ECB with a 2-byte MAC, which hides traffic from casual
listeners but is not a privacy guarantee, and the app labels it *obfuscated, not secure*
everywhere it appears. On the phone, message history is SQLCipher-encrypted and secrets are
sealed in the Android Keystore.

**Can it update my radio's firmware?** Yes, over Bluetooth, for nRF52 boards on companion
firmware v1.15+. The app picks the image for your board, confirms the board by name and verifies
the checksum before writing.

**Does it work with Meshtastic?** No — different protocol. See
[above](#which-lora-radios-does-it-work-with).

**Is it a fork of the official MeshCore app?** Upstream MeshCore Hardened is a from-scratch native Kotlin client that shares the wire protocol with the official app. MeshCore Vault is a fork of MeshCore Hardened.

**What does "Hardened" mean here?** This build's posture — a small network and dependency
surface, keystore-sealed secrets, encrypted local storage, verified adverts. It does **not** mean
the MeshCore protocol's own guarantees are changed; channels are still obfuscated rather than
secure, and the app says so.

**Is there an iOS version?** Yes — a first release, 0.1.0, sideloaded rather than from the App Store. See [iOS](#ios).

## Upstream project scope — personal app, shared in the open

The policy and first-person statements in this section are upstream's. For fork reports and contributions, see [CONTRIBUTING.md](CONTRIBUTING.md).

MCH is a **personal app, released in the open**. It does what I need an off-grid MeshCore client
to do, and it is deliberately **closed to new feature requests**. The goal is the opposite of feature
growth: the smallest, most static attack surface I can keep secure and reason about. You are very
welcome to:

- **Use it** — install the signed APK, attach your own MeshCore radio over BLE or USB, and message
  people. No account, no server, no telemetry.
- **Fork it** — it's [AGPL-3.0](LICENSE). Build your own version with whatever features you want;
  that's what the licence is for.
- **Report upstream security issues** — see **[upstream SECURITY.md](https://github.com/thatSFguy/meshcore-mobile-app/blob/main/SECURITY.md)**. Vulnerability reports are the
  one kind of report I actively want; please report privately rather than opening a public issue.
- **Report bugs** in the *existing* feature set — a focused bug report is welcome.

What I'm **not** taking: feature requests, "please add X" issues, or feature PRs — they'll be closed
unmerged. Not because they're bad ideas, but because every added surface works against the security
goal. Fork away instead. See [upstream CONTRIBUTING.md](https://github.com/thatSFguy/meshcore-mobile-app/blob/main/CONTRIBUTING.md) for the full upstream policy.

### What you give up

The official MeshCore Android app is the reference implementation: more complete, more widely used,
translated into 30+ languages, and where new MeshCore features land first. **MCH is English only**,
and for most people that is the biggest thing on this page. It is one person's app, closed to
feature requests, and its design goal is to stop growing.

If you want the fullest MeshCore client, theirs is the honest recommendation. Use this one if the
trade you want is the other one — fewer features, no telemetry, no billing, two outbound
connections you have to ask for, and secrets in the Keystore.

## Build this fork from source

```bash
git clone --branch hardening/android-upstream-0.11.7 https://github.com/priapism38/meshcore-vault-android
cd meshcore-vault-android
echo "sdk.dir=/path/to/android/sdk" > local.properties
./gradlew :shared:testAndroidHostTest :androidApp:testDebugUnitTest   # tests
./gradlew :androidApp:assembleDebug                                  # APK
```

Use JDK 21 and Android SDK Platform 37.1 to build and run the tests.

## Project docs

- **[`docs/android-security.md`](docs/android-security.md)** — the fork's Android threat model, storage and session controls, evidence, limits, and remaining work.
- **[`docs/android-vault-compatibility.md`](docs/android-vault-compatibility.md)** — tested Android runtimes and upgrade/credential-transition results for the fork.
- **[`SECURITY.md`](SECURITY.md)** — vulnerability reporting for the fork and upstream.
- **[`FEATURES.md`](FEATURES.md)** — the complete feature inventory, which this README only
  summarises, with inherited upstream features identified separately from fork changes.
- **[`CHANGELOG.md`](CHANGELOG.md)** — upstream release history. Upstream GitHub release notes are
  built from it, and the app carries the same text so it is readable with no network.
- **[`MESHCORE_PROTOCOL.md`](MESHCORE_PROTOCOL.md)** — the companion + over-the-air wire spec
  (frames, command/response/push codes, advert signatures, channel crypto, PSK derivation).
  Reverse-engineered, and it says so: where behaviour matters, the
  [MeshCore firmware](https://github.com/meshcore-dev/MeshCore) is the authority and this file
  loses to it.
- **[`LESSONS.md`](LESSONS.md)** — a post-mortem of shipping something complete and unusable, and
  **[`REBUILD-PLAYBOOK.md`](REBUILD-PLAYBOOK.md)** — the rules that came out of it. Both are about
  rebuilding an app people already like without wrecking the part they like.
- **[`SCOPE.md`](SCOPE.md)** — upstream's historical v1 feature set, and what it deliberately deferred or cut.
- **[`PARITY.md`](PARITY.md)** — surface-by-surface comparison against the mainstream MeshCore
  Android app, historically treated as upstream's minimum feature bar: what upstream recorded as done, outstanding,
  or out of scope, and where its handling differs.
- **[`REUSE.md`](REUSE.md)** — the file-by-file map of what was carried over from the sibling
  [reticulum-mobile-app](https://github.com/thatSFguy/reticulum-mobile-app), which is where the
  transports, foreground service and several screens come from.
- **[`SECURITY_REVIEW.md`](SECURITY_REVIEW.md)** — upstream's 2026-07-31 full-surface security review:
  findings, fixes, accepted risks, and what was verified sound.
- **[`CLAUDE.md`](CLAUDE.md)** — orientation for a fresh contributor (or agent).

## iOS

**iOS 0.1.0 is the first release** — get the unsigned `.ipa` from the
[releases page](https://github.com/thatSFguy/meshcore-mobile-app/releases?q=ios-v) and re-sign it with
your own Apple ID (Sideloadly or AltStore; a free Apple ID works, but its signature lasts 7 days —
re-sign and reinstall, your messages are kept). There is no App Store build: distributing one needs
an Apple developer account. Step-by-step sideloading, and building on a Mac:
[`iosApp/README.md`](iosApp/README.md). What changed in each version:
[`iosApp/CHANGELOG.md`](iosApp/CHANGELOG.md).

It runs the same rules as Android — most of the behaviour is literally the same Kotlin, shared and
tested on the JVM, with SwiftUI drawing it — and lays its screens out the same way. CI is the only
thing that compiles it, on every push, including the shared tests on the iOS simulator.

| | iOS 0.1.0 | Notes |
|---|---|---|
| Bluetooth to a radio | ✅ | Scan, connect, automatic reconnect to the last radio. Run on an iPhone against real radios. |
| TCP transport | ◐ | Behind the same off-by-default plaintext warning as Android. |
| USB serial | ❌ | Not practical on iOS for these radios. |
| Messaging | ✅ | DMs with the 3-attempt retry and flood fallback, channels, reactions, swipe-to-reply, `@` mentions, resend, "Message privately", message info with the route a message took. |
| History | ✅ | Per radio, under iOS Data Protection, excluded from backups; retention by arrival time. |
| Nodes, routing, map | ✅ | Search/sort/filters and reachability; manual routes, path history, trace, two-way check; map with neighbour links; "Who repeats me"; stale-node sweep. |
| Settings | ✅ | Android's tile layout: radio parameters and presets, settings QR in and out, PIN, clock, policies, flood scope and regions, auto-add, backup/restore (interchangeable with Android), Simple mode. |
| Repeater / room admin | ✅ | Sign-in, status, telemetry, neighbours, access list, console and help, remote settings, regions, maintenance. |
| Firmware updates, repeater rekey | ❌ | Deliberately not on iOS for now. |
| Everything else Android has (rooms, setup, search, links, units, community codes, …) | ◐ | Written since 0.1.0 (branch `ios-next`); in the next iOS release. Firmware updates and rekey stay Android-only. |

✅ = run on an iPhone against a radio, or the same shared code Android ships, with tests.
◐ = written and tested, not yet tried on hardware from iOS. Every decision taken during the port, and
why, is in [`IOS_DECISIONS.md`](IOS_DECISIONS.md).

## Licence

[AGPL-3.0-only](LICENSE). Third-party components keep their own licences: osmdroid and ZXing
(Apache-2.0), SQLCipher (BSD-3-Clause), Bouncy Castle (MIT), AndroidX/Room/Compose (Apache-2.0).

## About the name

This section explains the upstream name. The Android fork's name is **MeshCore Vault**; upstream's package namespace and signing information are retained here as provenance, not as the fork's release identity.

The app is **MeshCore Hardened**; **MCH** is shorthand, used above and in conversation. The full
name is what ships — the launcher, the releases and the app itself all say MeshCore Hardened — and
the word doing the work is *Hardened*, which is a claim about this build that the
[security posture](#security-posture) section qualifies. Worth knowing if you go looking: **MCH**
on its own is a crowded acronym (mostly a blood-test value), so searching for it will not find
this. Search for MeshCore Hardened.

**Not affiliated with the official MeshCore app.** This is an independent third-party client;
"Hardened" refers to this build's posture — small attack surface, keystore-sealed secrets,
encrypted local storage — not to any change in the MeshCore protocol's own guarantees.
