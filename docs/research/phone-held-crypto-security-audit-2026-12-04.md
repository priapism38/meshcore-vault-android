# Phone-held cryptography security audit

Date: 2026-12-04

Branch: `research/phone-held-crypto`

Repository: `priapism38/meshcore-vault-android`

## Scope

This audit reviewed the opt-in phone-held cryptography foundation: identity lifetime,
standard MeshCore direct-message encoding and decoding, signed adverts, and the BLE
raw-packet boundary using `CMD_SEND_RAW_PACKET` (`65`). The reviewed history is:

- Research baseline: [`1beb446`](https://github.com/priapism38/meshcore-vault-android/commit/1beb446960b6c74cebca41d37fa4d8afbbcd1c49)
- Foundation: [`2c3fde2`](https://github.com/priapism38/meshcore-vault-android/commit/2c3fde263b5cf82261fc1f5eedf9d3189f7341f1)
- Security repair: [`2abd925`](https://github.com/priapism38/meshcore-vault-android/commit/2abd9254eb9eff4d8f97f7eab9aff4c3eed77770)

The audit did not authorize or exercise a merge, release, radio transmission, firmware
flash, key import, or key migration.

## Repaired finding: session replay and reflection

The standard direct-message MAC covers ciphertext but not the swappable outer address
bytes. The initial session also had no replay history. During an active session, a
previously observed valid packet could therefore be replayed, and locally minted
ciphertext could be reflected by swapping outer addresses, causing plaintext to be
released again.

The repair adds bounded, session-local duplicate and reflection rejection without
changing MeshCore wire bytes:

- One 128-entry FIFO stores SHA-256 fingerprints of the full authenticated peer public
  key followed by the two-byte MAC and ciphertext. Swappable outer address bytes are
  excluded so an address-swapped reflection has the same fingerprint.
- Successfully built outbound messages and only fully authenticated, successfully parsed
  inbound messages enter the shared history while holding the session lock.
- A duplicate is rejected before decryption and plaintext release. Duplicate builds do
  not refresh FIFO order.
- Malformed, unauthenticated, unsupported, or fingerprint-provider failures fail closed
  and cannot poison or evict history.
- Concurrent duplicate deliveries are serialized. The test suite verifies one plaintext
  release and one key-agreement invocation while two callers overlap.
- Revocation wipes the stored fingerprints and disables further session operations.

The implementation retains standard MeshCore packets. It adds no plaintext fallback,
additional encryption envelope, or forward-secrecy scheme.

## Other review results

No additional concrete implementation vulnerability was found in the reviewed
cryptography and identity code, packet/frame boundaries, or BLE transport boundary.
The review confirmed that caller-controlled copies are bounded before cryptographic work,
full authenticated peer keys are used for agreement and replay binding, authenticated
plaintext is not released on failure, and raw command `65` remains an explicit typed
boundary rather than a general plaintext sender.

The repository's committed files produced no high-confidence secret-pattern match. An
OSV query on 2026-12-04 returned no advisory for any of the 21 queried exact direct Maven
dependency versions. These checks are evidence for the reviewed snapshot, not a guarantee
against unknown or transitive vulnerabilities.

## Validation

- 35 focused phone-held tests: passed with zero failures, errors, or skips.
- 2,587 shared and Android app unit tests: passed with zero failures, errors, or skips.
- Android Lint: passed. It reported 89 maintenance results; zero rule IDs matched the
  security-focused categories checked.
- Debug Android assembly: passed.
- `git diff --check`: passed.
- Independent surface audit and critical security review: no remaining concrete finding
  in this scope.

Windows cannot execute the repository's iOS targets. Live radio and repeater behavior was
not part of these host checks.

## Residual security and integration limits

- Replay and reflection history is process-local and bounded. Protection ends after 128
  newer distinct entries, and process restart loses history. A valid authenticated peer
  can deliberately accelerate eviction.
- There is no durable replay state or trusted timestamp freshness enforcement.
- The legacy two-byte MAC, AES-ECB construction, static shared-secret model, lack of
  forward secrecy, and direction ambiguity for unseen ciphertext remain protocol limits.
- BLE receive notifications can be dropped under backpressure, which is an availability
  concern rather than a confidentiality fallback.
- Live RAK/repeater interoperability, ACK/retry behavior, vault lifecycle binding,
  durable phone-key storage, and key migration remain future integration gates.
