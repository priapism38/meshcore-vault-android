# Phone-held MeshCore identity: feasibility and implementation gates

Research date: 2026-12-04.

**Branch status.** The Android foundation implements fresh phone-held identities, signed zero-hop advertisements and encrypted zero-hop direct messages. A default-off service adapter now binds a temporary identity to one unlocked storage session and one current BLE connection and supports local dry runs. The app still uses its existing companion messaging flow. There is no UI switch or phone-held transmission path.

## Running the foundation locally

From this branch on Windows, run the focused tests with `.\gradlew.bat :shared:testAndroidHostTest --tests "*PhoneHeld*" --tests "*PassiveBleConnection*" :androidApp:testDebugUnitTest --tests "*PhoneHeld*"`. Run both host suites with `.\gradlew.bat :shared:testAndroidHostTest :androidApp:testDebugUnitTest`.

| Step | What the implementation does |
| --- | --- |
| Open an identity | `openPhoneHeldIdentity` requires explicit opt-in. Android generates a fresh Ed25519 seed in process memory. Callers can read the public key, sign a chat advert and exchange a DM with an independently authenticated peer public key. Revocation prevents further crypto operations and best-effort clears the owned seed. A process restart loses this identity. |
| Build a direct message | The first supported format is a v0 direct packet with zero hops and attempt zero. The Android provider validates the peer's full Ed25519 point and derives the standard X25519 secret. On receive the decoder checks the short MeshCore MAC before releasing text. The session rejects recently seen inbound messages and reflections of its outbound messages. The one-byte address hashes only help select the packet. |
| Cross the companion boundary | `PhoneHeldRadioFrames.prepareSend` takes a typed signed advert or encrypted DM. It emits `[65, priority, ...packet]` and checks the supplied write budget against the fork's 172-byte cap. `readReceived` bounds a `0x88` notification and reuses the existing signal metadata parser. Its packet bytes still require protocol validation. These functions have no radio, CLI, key import or ordinary DM sender. |
| Bind the experimental session | `MeshCoreService.enablePhoneHeldResearch` is an explicit, memory-only opt-in. It requires an active storage session, ready service and engine, connected BLE transport, and a measured write budget of at least 24 bytes (the smallest supported DM command). The service owns the private session; callers receive copied public identity bytes and local status metadata. Repeated enable calls on the same binding reuse that session. |
| Prepare a local dry run | `dryRunPhoneHeldAdvert` and `dryRunPhoneHeldDirectMessage` construct a typed standard packet and command frame in memory, enforce the actual BLE budget and 172-byte companion limit, then return metadata only. They neither return the frame nor call a transport sender. The caller must independently authenticate the complete peer key before a DM dry run; this adapter adds no peer-discovery trust or QR verification UI. |
| Check interoperability | Host tests exercise a fixed signed advert, a signed chat payload from the pinned meshcore-go suite, independent agreement and DM vectors, and an in-memory command-to-notification round trip. They also exercise bad signatures or MACs, malformed inputs, revoked sessions, frame limits, address-swapped reflections and bounded replay rejection. |

The fixed DM vectors use two synthetic Ed25519 seeds and public fixtures. OpenSSL produced the reference packets. A separate laptop check using libsodium 1.0.18 for key conversion/agreement and Python cryptography 46.0.5 for AES reproduced both directions byte for byte. The same check read the official test keypair directly from the pinned firmware's `src/Identity.cpp` and reproduced the agreement fixture.

### Service lifetime and passive capability checks

The service binds its experimental identity to the exact storage-session object/generation,
supervisor generation, transport instance and BLE connection lease. Every service API checks
that binding and current readiness again. Explicit revocation, vault-session revocation,
disconnect, radio replacement, reconnect, firmware handover and service shutdown revoke the
identity. BLE disconnect/error and ATT MTU changes end the lease and synchronously notify its
owner; a fresh connection requires fresh opt-in. The identity and toggle are never persisted.

`phoneHeldResearchSnapshot` is a moment-in-time local status, not permission to send later.
The public key is defensively copied. Dry-run results contain only frame size and status
metadata; exception messages, plaintext and packet bytes are not logged or returned. A dry-run
DM is locally built ciphertext and therefore enters the existing bounded outbound history.
TCP, USB, unknown transports and BLE links without a measured capacity are unavailable.

There is no passive companion query that establishes support for command `65`, and reported
firmware version strings are not an authenticated capability declaration. Every result retains
`UNVERIFIED` raw-command support, including `LOCAL_FRAME_FITS`. That successful local result
means only that the current vault/radio binding is usable and the standard command frame fits
the measured link budget; it proves neither firmware acceptance nor message delivery. The
adapter has no sending API. Hardware capability and interoperability remain future test gates.

These APIs are developer-facing groundwork. No settings control, automatic screen/background
lock, persistent phone-key vault, or receive-loop integration is added. Existing explicit
storage-session revocation is honored; this work does not claim that Android screen locking
automatically revokes storage or the phone identity.

For a zero-hop DM, 155 UTF-8 text bytes plus the five-byte timestamp/flags prefix fill ten AES blocks. The encoded RF packet is 166 bytes, the TX command 168 bytes and the raw RX notification 169 bytes. A 156th text byte adds an entire cipher block. A smaller negotiated BLE budget can reject even a supported packet. Public adverts expose their signed name and public key by design.

### Audit findings for live integration

The existing `MeshIdentity` and repeater provisioning flows can expose an expanded private key. The experiment owns a separate seed and uses the existing Ed25519 provider and advert codec. It bypasses the compatibility tiers of the persistent identity vault by keeping its experimental seed in memory only. The production engine still uses `Frames.sendTextMessage` and command 2 for companion-owned DMs. Its raw RX handler associates routes with the radio's own identity.

`BleTransport` requests MTU 247 and writes one complete companion frame per GATT operation. Its passive connection lease exposes the actual negotiated ATT write budget (`max(MTU - 3, 20)`) and ends when the link or measured capacity changes. Its receive flow can drop notifications under backpressure. `MeshCoreEngine.sendRaw` performs a real write and waits for a command response; the research adapter never invokes it. Before adding any sending path, establish firmware support and measure connected RAK4631 TX/RX limits with owned test hardware. Firmware acceptance, recipient authentication and message delivery are separate events.

The tests do not exercise a RAK, repeaters, ACK/retry handling, offline delivery or durable phone key storage. Each identity session now remembers up to 128 distinct SHA-256 fingerprints of the authenticated full peer public key followed by the two-byte MAC and ciphertext. The fingerprint excludes the swappable outer address bytes. Successfully built outbound messages and fully authenticated, successfully parsed inbound messages enter one FIFO cache under the session's existing lock. A duplicate is rejected before plaintext is released, duplicate builds do not refresh FIFO order, and malformed packets cannot add entries or evict history. Revocation clears the cache. No wire bytes change.

This is bounded session-local duplicate/reflection protection: an entry loses protection after 128 newer distinct entries, and a process restart loses all history along with the fresh session identity. There is no durable replay defense or timestamp freshness check. Identical messages with the same timestamp and peer produce identical ciphertext and are treated as duplicates while remembered. The standard two-byte MAC still covers only ciphertext; both endpoints share the same secret. An unseen ciphertext can therefore still be direction-ambiguous, and successful decoding alone establishes neither sender direction nor freshness. The feasibility analysis below records the original research at `1beb446`.

## Decision

Proceed with a bounded, opt-in proof of concept in which Android owns a fresh MeshCore messaging identity and the radio carries fully encoded packets. Preserve the existing MeshCore over-the-air format first. Do not begin by adding another encryption envelope or by designing a new ratchet.

This is technically plausible and has an existing MeshCore-specific implementation precedent. It is not a settings switch: the host must take responsibility for identity, cryptography, advertisements, routing decisions, acknowledgments and retries. Production viability on RAK4631 over BLE remains untested.

The first experiment should be connected, short-message direct messaging. Do not promise disconnected reception, full message capacity, seamless identity migration, or protection against phone compromise.

## Reviewed revisions and limits

| Component | Revision reviewed | Scope |
| --- | --- | --- |
| MeshCore Vault | `35f76ddd6f4bee808eb85fb5653bb52709cfc558` | Base of `research/phone-held-crypto`, taken from active `hardening/android-upstream-0.11.7`, not `main` |
| Official MeshCore firmware | `a2921870ce519bc05db29e1a8aa6d717ba19624c` | Command handler, framing limits, DM composition, identity/storage and raw-receive behavior |
| OwlShack/meshcore-go | `3e2cff6de0c31e1e760d301e19951cc7a0d89046` | README architecture, companion modem adapter and host shared-secret cache |

The reviewed firmware header identifies itself as v1.19.0, build date 3 Dec 2026 [F1]. This does **not** establish what firmware is installed on any particular radio. Capture its reported version, build and transport behavior before testing. Documentation and moving `main` branches can differ; pin test dependencies and fixtures to commits.

This review used source inspection, not an independent cryptographic audit. No Android build, firmware build, RF test, BLE capture, flash extraction or power measurement was performed for this document. Container-side cloning was unavailable because GitHub DNS resolution failed; source inspection used the connected GitHub interface and public primary documentation.

## 1. Has this been done before?

### MeshCore-specific precedent: meshcore-go

`OwlShack/meshcore-go` implements the MeshCore packet format, identity operations, encryption and a host node runtime. Its `CompanionModem` sends complete packets through `SendRawPacket` and subscribes to `PushLogRxData` to receive raw packets [G1, G2]. The node's shared-secret cache calls its own `LocalIdentity.SharedSecret(peer)` on the host [G3].

This is a concrete implementation precedent for separating the messaging identity from the companion radio's identity. It is not a completed Android integration, an audit, or evidence that every firmware/BLE combination works. Use it as an interoperability reference and possible test oracle; assess licensing, maintenance and dependency implications before copying code or embedding Go into Kotlin.

### Analogous architecture: Reticulum / Sideband / RNode

Sideband is an Android-capable Reticulum/LXMF client, and Reticulum supports RNode as a LoRa interface [R1, R2]. This is an established host-stack-plus-radio design. It is architectural precedent, not a drop-in way to use existing MeshCore repeaters: Reticulum and MeshCore are different protocols.

### Official KISS modem option

MeshCore also documents a KISS modem with raw packet TX/RX [F6]. It provides a potential alternate transport for a host stack. However, the documented modem generates a flash-stored identity and offers signing, key-exchange and encryption commands. Installing it does not automatically create a keyless radio. A phone-held implementation must not use modem crypto commands with confidential messaging keys. RAK4631 build availability and an appropriate mobile transport must be verified separately.

**Finding:** the basic architecture is already implemented elsewhere, including within the MeshCore ecosystem. A finished, verified drop-in implementation for this Android fork was not established by this review.

## 2. Threat model and intended boundary

Goal: compromise or theft of the companion radio alone must not reveal the new phone-held messaging private key, its derived DM secrets, or plaintext belonging to that mode.

Proposed data flow:

```text
Android: compose -> encrypt/authenticate -> encode normal MeshCore packet
    -> BLE/USB: encoded packet, not message plaintext or messaging secrets
RAK: queue/transmit packet
    -> existing MeshCore radio network
Receiving endpoint: authenticate/decrypt according to the normal protocol
```

For reception, the RAK passes the received encoded packet to Android, which authenticates and decrypts it. Device-reported metadata and received bytes are untrusted input.

A stock companion can retain an unrelated radio identity. That does not defeat this boundary if the phone identity is fresh, never imported into the radio, and not derivable from radio-held secrets. It does mean the product must say **"messaging key stays on the phone"**, not **"the radio contains no keys."**

Important limits:

- A stolen radio can still expose its own identity, configuration, contacts and metadata, and can disrupt service or transmit using its own identity. This design does not stop traffic analysis, jamming, RF location finding, packet replay or malicious input delivery.
- This does not protect a compromised or unlocked Android process. Phone keys and plaintext need their own lifecycle and storage policy.
- With unchanged static-key MeshCore DMs, compromise of the other endpoint's private key can also expose the shared secret. Moving only one participant's key off their radio is not protection against theft of the other participant's stock radio.
- Moving a key previously stored on a radio does not retroactively make it phone-only. Generate a new identity and authenticate its full public key with contacts. Ordinary key replacement or factory reset is not evidence of forensic erasure of old flash.
- Private channels require the same boundary: a channel key also installed on the radio is not phone-only. Public-channel contents are not confidential merely because processing moves to Android.

## 3. Which MeshCore interface to use

### Preferred experiment: complete normal packets

The reviewed firmware handles `CMD_SEND_RAW_PACKET` = 65 (`0x41`). Its input is `[command][priority][encoded mesh packet]`; it parses the packet, queues it and returns a command result [F2]. The raw receive feed is `PUSH_CODE_LOG_RX_DATA` = `0x88`, with signal metadata followed by the packet [F2, G2].

Use these to send ordinary `TXT_MSG`, `ADVERT`, `ACK` and `PATH` packets produced by a host implementation. The over-the-air packet types remain normal MeshCore types, rather than a new private format. Compatibility with unmodified peers and repeaters is therefore a plausible design target, not yet a hardware-tested claim.

A successful command response means the radio accepted the operation; it is not proof of delivery or remote authentication. The host must track the protocol's delivery state itself. Avoid firmware-generated advertisements or replies being confused with the separate phone identity.

### Do not confuse this with custom raw payloads

`CMD_SEND_RAW_DATA` = 25 is a different command. It builds a `PAYLOAD_TYPE_RAW_CUSTOM` packet. The reviewed mesh receive logic accepts this payload in direct routing and does not provide normal flood routing for it [F3]. It is not a transparent replacement for stock DMs with discovery and flood fallback.

This corrects the earlier assumption that merely using custom raw data would preserve all normal mesh behavior. The complete-packet interface is the stronger starting point for wire-compatible relocation of crypto.

### Alternative: application encryption inside existing messages

An inner encrypted payload can protect content while leaving ordinary radio functions intact. However, it consumes payload bytes, requires compatible applications at both ends, and retains an outer radio-held identity. Text encoding can add further expansion. It is a separate design choice, not equivalent to moving the existing encryption to the phone. It is not the preferred first experiment under the current byte-budget constraint.

## 4. Disconnected reception is not already solved

`logRxRaw` writes only while the companion interface is connected, and only when the raw packet plus its three-byte push prefix fits the frame. `onRawDataRecv` likewise does not queue a raw custom packet for an absent phone [F2]. The normal offline queue is a different path for messages the companion has processed.

Consequently, a phone-held identity using the raw feed must initially be treated as **online while the app and radio are connected**. The board cannot be assumed to save ciphertext until the phone returns. This corrects an earlier architectural possibility that was stated too confidently.

A later ciphertext inbox would require deliberately implemented firmware support: bounded queue, explicit overflow reporting, reconnect/drain semantics, duplicate handling, resource limits and a decision about whether it survives power loss. RAM-only buffering and persistent buffering have different privacy and availability tradeoffs. Do not let a board acknowledge a message as authenticated/read merely because it stored opaque bytes; standard DM ACK behavior needs a separate design review.

## 5. Packet capacity: unchanged RF format, possible transport bottleneck

Relocating the same crypto does not inherently add LoRa bytes. It does not follow that the currently exposed raw companion interface supports every normal message size and path.

Verified constants:

| Layer | Reviewed value / behavior |
| --- | --- |
| Firmware packet payload | `MAX_PACKET_PAYLOAD = 184` bytes [F4] |
| Firmware entire transmission unit | `MAX_TRANS_UNIT = 255` bytes [F4] |
| Firmware companion frame | `MAX_FRAME_SIZE = 176` bytes [F5] |
| Fork's current protocol constant | `MAX_FRAME_SIZE = 172` bytes [A2] |
| Full-packet TX wrapper | 2 bytes before raw packet [F2] |
| Raw RX wrapper | 3 bytes before raw packet; oversized pushes are omitted [F2] |

Thus the reviewed firmware's raw-RX frame permits at most **173 encoded-packet bytes**, not 184 plaintext bytes. The app's 172-byte constant must be traced through each parser and transport; do not assume it is or is not enforced everywhere. BLE MTU, characteristic limits, serial framing and packet limits are separate constraints.

For an ordinary v1 DM with attempt 0-3, no optional region codes, `T` UTF-8 text bytes and `P` path bytes, an illustrative encoded length is:

`2 header/path-length + P path + 2 source/destination hashes + 2 MAC + 16 * ceil((5 + T)/16)`

The five encrypted bytes before text are timestamp and flags [F7, F8]. Extra attempt data or region codes change the calculation. Path bytes depend on both hop count and hash width; floods accumulate path bytes in transit.

For example, 150 text bytes produce 160 ciphertext bytes, giving `166 + P` raw bytes. With a 176-byte RX frame, only seven path bytes fit. This is arithmetic for the stated format, not a measured end-to-end capacity guarantee. Reject unsupported sizes explicitly and test the actual builds. Do not silently truncate a packet or fall back to plaintext. A dedicated full-packet transport or firmware framing changes may be necessary for full-capacity operation.

## 6. Integration points in this fork

Paths are relative to the reviewed Android branch. The Kotlin prefix below is `shared/src/commonMain/kotlin/io/github/thatsfguy/meshcore/`.

| Existing component | What is already present | Proposed work, not implemented |
| --- | --- | --- |
| `protocol/MeshIdentity.kt` | Phone-side seed generation, public-key derivation and firmware expanded-key representation [A1] | Separate, persistent phone messaging identity; never pass its private material to radio import/CLI commands |
| `crypto/CryptoProvider.kt` | Hashes, HMAC, AES, Ed25519 and randomness; no ECDH method in the inspected interface [A3] | Reviewed MeshCore-compatible shared-secret derivation and strict key/peer validation, with cross-implementation vectors |
| `protocol/Codes.kt` | RX log push code and normal message constants; no raw-packet-send constant in the inspected file [A2] | Explicit command 65 support and version/transport-aware size limits |
| `protocol/Frames.kt` | Current DM builder sends plaintext using command 2 [A4] | Separate full-packet builder and a strict mode boundary that cannot call the plaintext builder |
| `engine/MeshCoreEngine` and service integration | Existing connection/session ownership documented in the security guide [A5] | Host routing, adverts, authentication, ACK/retry processing, duplicate handling and bounded shared-secret lifetime |
| Android vault/session layer | SQLCipher and Keystore wrapping, with documented limitations [A5] | Dedicated identity policy with durable persistence and revocation; do not inherit a weaker fallback silently |

Do not reuse the existing identity-import/repeater-rekey workflow as the phone-held messaging workflow. Sharing a seed representation is not the same as sharing its lifecycle or destination.

The initial mode should be separately labelled, opt-in, and off by default. Older/unsupported firmware, an unavailable identity vault, a malformed packet or an oversized frame must fail closed. No automatic fallback to radio-side DM encryption under the phone-only label.

## 7. Phone key protection and remaining cryptographic limits

Android Keystore can provide non-exportable keys, but hardware residence depends on the supported algorithm and actual key properties [K1]. Keeping a software Ed25519 seed encrypted under a Keystore wrapping key is not the same as performing every Ed25519/ECDH operation inside secure hardware: the unwrapped seed and derived secrets may enter app memory.

The current security guide explicitly says that automatic app locking is not implemented and that the existing identity vault has compatibility fallback tiers; the stricter database policy is different [A5]. Do not claim screen locking automatically wipes the proposed messaging identity. Decide whether locked-mode operation queues ciphertext, stops receiving, or continues a narrowly authorized session, and test that policy.

Preserving the existing wire format also preserves its limitations, including AES block encryption, the short two-byte MAC and static-key DM properties [F4, F6, G1]. This work improves key custody against radio theft; it does **not** add forward secrecy, modernize packet authentication, or make legacy channels strongly authenticated.

Limited packet space does not by itself prove forward secrecy impossible. A future protocol can amortize handshake costs and derive keys locally, but it still needs a reviewed design for authentication, lost packets, counters, recovery, skipped keys and secure deletion. Keep that work outside this first branch rather than inventing an unreviewed custom cipher or ratchet.

## 8. Staged validation and acceptance criteria

### Stage A: transport and identity separation

Use two owned radios and synthetic identities/messages. Record firmware, board target, app revision, transport, MTU, frame limits and LoRa settings. Start with short connected messages and no public-network flooding.

1. Establish raw TX/RX availability without importing any messaging key into the board. A capability probe must not accidentally transmit an RF packet.
2. Generate the identity on the phone. Compare captured companion commands against a denylist of private-key import, secret-bearing CLI and ordinary plaintext-DM sends for this mode.
3. Verify complete packets, including advertisements and acknowledgments, with an independent decoder/implementation. A radio's own unrelated identity must not replace the phone identity in UI, contacts or delivery tracking.
4. Test all packet-size boundaries, both transports in scope, multi-byte path hashes, region codes, and path growth. Unsupported cases must be visible failures.

### Stage B: interoperability and delivery

Run bidirectional DMs to a stock peer, then phone-held peers at both ends. Test direct/zero-hop operation, one repeater, learned paths, flood discovery, retries, duplicates, out-of-order data, corrupt MACs and advertisements with invalid signatures. Verify remote receipt independently of command-queue success. Treat normal-protocol security limitations honestly.

### Stage C: lifecycle and compromise boundary

Exercise phone lock, explicit session revocation, process death, reconnect, radio switching, unavailable Keystore, interrupted persistence and app restart. Stale operations must not publish plaintext, send through a successor radio, or repopulate a revoked session. Use test-only instrumented builds and authorized board inspection to check that the test identity, seeds, derived secrets and plaintext never reach radio persistent storage. Command capture alone is not proof about every memory location.

During phone disconnection, confirm the actual loss behavior rather than assuming an inbox. A later ciphertext queue needs separate firmware tests for overflow, power loss, replay, resource exhaustion and drain ordering.

### Stage D: release gate

The proof of concept is not a security release. Require reproducible host test vectors, Android tests, hardware evidence and independent review of crypto interoperability and key lifecycle before advertising radio-theft protection. Keep existing hardening tests and storage/session guarantees intact. No firmware flashing, key migration or release follows from this research document.

## Sources

### Official MeshCore firmware, pinned

- [F1: Companion version and build header](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/examples/companion_radio/MyMesh.h)
- [F2: Companion command handler, raw receive feed, offline queue and identity loading](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/examples/companion_radio/MyMesh.cpp)
- [F3: Mesh packet receive/routing and custom raw handling](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/src/Mesh.cpp)
- [F4: Packet, key and cipher constants](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/src/MeshCore.h)
- [F5: Companion frame limit](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/src/helpers/BaseSerialInterface.h)
- [F6: Official KISS modem protocol](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/docs/kiss_modem_protocol.md)
- [F7: DM construction and ACK inputs](https://github.com/meshcore-dev/MeshCore/blob/a2921870ce519bc05db29e1a8aa6d717ba19624c/src/helpers/BaseChatMesh.cpp)
- [F8: Official packet format](https://docs.meshcore.io/packet_format/)

### Existing host implementation

- [G1: meshcore-go architecture](https://github.com/OwlShack/meshcore-go/blob/3e2cff6de0c31e1e760d301e19951cc7a0d89046/README.md)
- [G2: Companion modem adapter](https://github.com/OwlShack/meshcore-go/blob/3e2cff6de0c31e1e760d301e19951cc7a0d89046/companion/client/modem.go)
- [G3: Host shared-secret cache](https://github.com/OwlShack/meshcore-go/blob/3e2cff6de0c31e1e760d301e19951cc7a0d89046/node/crypto.go)

### Reviewed fork

- [A1: MeshIdentity](https://github.com/priapism38/meshcore-vault-android/blob/35f76ddd6f4bee808eb85fb5653bb52709cfc558/shared/src/commonMain/kotlin/io/github/thatsfguy/meshcore/protocol/MeshIdentity.kt)
- [A2: Protocol codes and limits](https://github.com/priapism38/meshcore-vault-android/blob/35f76ddd6f4bee808eb85fb5653bb52709cfc558/shared/src/commonMain/kotlin/io/github/thatsfguy/meshcore/protocol/Codes.kt)
- [A3: CryptoProvider](https://github.com/priapism38/meshcore-vault-android/blob/35f76ddd6f4bee808eb85fb5653bb52709cfc558/shared/src/commonMain/kotlin/io/github/thatsfguy/meshcore/crypto/CryptoProvider.kt)
- [A4: Companion frame builders](https://github.com/priapism38/meshcore-vault-android/blob/35f76ddd6f4bee808eb85fb5653bb52709cfc558/shared/src/commonMain/kotlin/io/github/thatsfguy/meshcore/protocol/Frames.kt)
- [A5: Android security and session boundaries](https://github.com/priapism38/meshcore-vault-android/blob/35f76ddd6f4bee808eb85fb5653bb52709cfc558/docs/android-security.md)

### Related primary documentation

- [R1: Sideband](https://github.com/markqvist/Sideband)
- [R2: Reticulum RNode interface](https://markqvist.github.io/Reticulum/manual/interfaces.html#rnode-lora-interface)
- [K1: Android Keystore security and hardware-support limits](https://developer.android.com/privacy-and-security/keystore)
