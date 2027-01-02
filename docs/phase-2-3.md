# Phase 2.3 - Secure family location synchronization

Updated: 2026-12-19. This document captures Phase 2.3 requirements and progress. The 2026-10-31 handoff is a historical snapshot; the dated progress entries below and the current acceptance gate supersede it. Phase 2.3.2 interactive family-management flows passed within the limited scope documented below, but Phase 2.3 as a whole is not accepted.

## 2027-01-01 native family location map

- Added a native MapLibre map to the family screen. It plots the currently received, freshness-filtered family locations and fits the initial view to the visible member locations.
- Android uses MapLibre's `TextureView` renderer because the map is embedded in a scrolling screen; a failed style load displays an in-map connection message instead of leaving an unexplained blank canvas.
- The basemap uses OpenFreeMap's OSM-derived Liberty style; no Google Maps key is required. OSM attribution is displayed over the map, and map requests identify the app with a distinct User-Agent.
- Opening the map sends the visible geographic tile requests to OpenFreeMap. This is separate from the end-to-end encrypted location relay. The map uses the provider's public service, so production-scale use may require a dedicated tile provider or self-hosting.
- **Not yet device-accepted:** rebuild the Android dev client after adding the native MapLibre config plugin, then confirm map rendering, labels, and camera framing on emulator and phone.

## 2026-11-24 Phase 2.3.2 two-device acceptance closeout

**Scope:** OPPO physical Android phone (Owner), Android emulator (Member), development LAN Relay. Acceptance observations reported from interactive device testing; these are not independent cryptographic or persistent-storage audits.

**Observed PASS (functional):**
- Owner creates a family and receives an invitation; Member joins and both report Family key Ready.
- Owner generates a replacement single-use invitation without dissolving the family.
- Owner removes Member; Member verifies signed revocation, shows removal alert and exits.
- Removed Member joins the same family again using a new invitation; both return to Ready.
- Member voluntarily leaves the family.
- Owner dissolves the family; after restarting the Relay with the new protocol, Member automatically receives the signed dissolution, shows the dissolution alert and exits.
- If the development Relay loses a family, both devices can use the explicit local reset flow.

**Not yet independently accepted:**
- Reopen/reboot after revoke, leave, and dissolve: old family must not reappear.
- Verify Android Keystore family-key deletion at the native level, including failed/partial cleanup and restart recovery.
- Relay persistence across process restarts: currently volatile; signed dissolution evidence also disappears on restart.
- Long-running/background location synchronization, peer decryption, and security review belong to later Phase 2.3 work.
- Security-negative tests are partial; CI protocol tests do not replace native/device verification.

**Acceptance decision:** Phase 2.3.2 interactive family-management flows **PASS within the above two-device test scope**. This is **not** an acceptance of all Phase 2.3, release readiness, or real-world location sharing. The older historical status tables below are retained as dated snapshots and should not override this newer closeout.

**Next work:** complete native restart/key-erasure acceptance, address Relay durability separately, then proceed to Phase 2.3.3 encrypted location synchronization. No README changes.

## 2026-11-25 Phase 2.3.3 kickoff — foreground encrypted location prototype

- `a470fc6`: added `locationSync.ts` for manual encrypted publishing and retrieval. Location JSON is AES-GCM encrypted through the existing native family-key API, with family, sender, message ID and timestamp bound as authenticated additional data. The Relay receives an encrypted envelope, not plaintext coordinates.
- `c7f4a16`: added two foreground-only test buttons: `Publish my location (test)` and `Read family locations (test)`. The latter displays decrypted peer coordinates without a map. These are diagnostic controls, not final product UI.
- **Not yet accepted:** CI and OPPO/emulator tests pending. The user must have an actual location fix and both devices must be Ready. No automatic background upload, download polling, stale-data expiry policy, replay defense across restarts, or durable Relay storage is implemented here.
- This is only the first Phase 2.3.3 slice. Do not share real sensitive family positions over the current development LAN Relay; the HTTP transport is not production-secure even though payloads are encrypted.

## 2026-11-27 Phase 2.3.3 security review and automated tests

- Review found missing freshness bounds on location fixes and decrypted snapshots. `a72ef4f` rejects stale local fixes and old/future encrypted snapshots.
- `f66a5c3` tightens Relay envelope shape, ciphertext/nonce formatting, timestamp and size checks. This is syntactic validation; the Relay **cannot** verify AES-GCM tags or encrypted contents.
- `38348f4`, `f1504aa`: new `tests/location.test.mjs` runs in `npm run test:relay`, covering authorized encrypted publication, replay/stale timestamp rejection, sender/family mismatch, malformed nonce, outsider denial, member leave and rotation gating.
- **Important gaps:** no automated native AES-GCM tamper/wrong-key tests yet; those require Android/native test coverage. Relay remains HTTP and in-memory. Manual foreground exchange has not been device-accepted. No background location synchronization is implemented. CI is pending.
- The Relay still cannot authenticate the *contents* of a location envelope; the receiver must verify AES-GCM integrity and sender metadata. Do not treat these Node tests as proof of end-to-end confidentiality.

## 2026-12-02 native periodic location sync implementation

- Native Android location sharing now can be paired with the configured Relay and current family ID through the Expo module.
- `FamilyLocationService` starts a 30-second foreground sync loop. It only publishes a fresh location when a location fix exists, it is within the existing 5-minute freshness window, and the native family AES key is ready.
- Native publishing uses Android Keystore identity signing and challenge authentication, AES-GCM family-key encryption, family/sender/message/timestamp AAD, and the existing `/locations` Relay endpoint.
- Native sync status and last error are persisted in the existing service preferences; explicit stop and verified leave/revoke/dissolve/local-reset paths clear the native family sync configuration.
- **Not yet accepted:** real-device OPPO/emulator periodic exchange, native AES-GCM tamper tests, peer snapshot polling/decryption in the native service, key-package pickup by the native service, network backoff tuning, durable Relay storage, and background/OEM restart acceptance.

## 2026-12-04 native peer location polling

- The native foreground sync loop now also requests the authorized family snapshot, validates envelope metadata and freshness, decrypts location payloads with the current family key, and exposes valid peer locations through the native snapshot. The peer-coordinate cache stays in process memory and is cleared on stop or family change.
- Invalid, stale, mismatched, or undecryptable individual entries are excluded without blocking other members' valid locations. The UI refreshes its peer-location display from this native snapshot.
- **Not yet implemented at this checkpoint:** native key-package retrieval/rotation handling, resilient retry/backoff beyond the fixed polling interval, automated Android crypto/integration tests, and OPPO/emulator acceptance with screen locked and React UI absent. The Relay remains volatile and development-only.

## 2026-12-07 native member key rotation pickup

- The native sync cycle now checks the authenticated Relay key epoch before publishing or reading locations. Members wait while rotation is in progress, and will not publish or decrypt using an outdated local epoch.
- Once the Relay reports rotation complete, the service validates the pinned Owner identity, Owner and local exchange-key bindings, and the recipient/sender/epoch of the single matching key package before importing it.
- Imported family key bytes and epoch are committed atomically. Replayed packages at the current or an older epoch cannot replace the local key. After import, the service submits the existing key confirmation before resuming location synchronization.
- Peer-location cache is cleared while waiting for rotation or a matching key, avoiding display of data decrypted under an obsolete epoch.
- **Not yet accepted:** native key-package validation/import needs Android automated tests and OPPO/emulator tests with the React UI absent. Owner-side key creation/distribution remains foreground-driven by design. Network retry/backoff, Relay durability, and real-device background/OEM acceptance remain open.

## 2026-12-08 native sync retry backoff

- Failed native synchronization now retries with exponential backoff starting near the 30-second normal interval, capped at five minutes, with jitter to avoid devices retrying in lockstep.
- A successful sync resets the delay. Rotation-pending and no-fresh-location states remain on the normal interval rather than being treated as transport failures.
- The next scheduled attempt is exposed in the native diagnostic snapshot and shown in the UI. Explicit stop clears the scheduled time and cancels future attempts.
- This is an in-process foreground-service schedule; it does not promise exact timing during Doze, OEM process restrictions, or device restart. Device behavior still needs acceptance testing.

## 2026-12-09 Android key-import instrumentation tests

- Added Android instrumentation coverage using the real Android Keystore-backed recipient exchange key and AES-GCM implementation: valid package import and key/epoch persistence, tampered ciphertext rejection, sender/recipient AAD binding, stale-epoch replay rejection, and preservation of the existing key/epoch after a failed newer-epoch import.
- Key import now rejects a mismatched local recipient ID and non-positive epochs before attempting ECDH or changing stored state.
- The `android-native` GitHub Actions job compiles the instrumentation tests with `:family-location:compileDebugAndroidTestKotlin`; it does not create an emulator or claim runtime test coverage.
- The first CI attempt failed during SDK setup because `setup-android@v3` defaults to installing the retired `tools` package; the workflow now requests only `platform-tools` explicitly.
- Attempts to run an emulator on GitHub-hosted Ubuntu and macOS runners both failed before instrumentation tests could run. CI therefore does not launch a virtual device; Android Keystore runtime tests and device acceptance remain for manual execution on the user's Android device.
- **Local verification:** `:family-location:compileDebugAndroidTestKotlin` passed. Runtime instrumentation and physical-device acceptance are still pending.

## 2026-12-11 CI build setup and temporary controls

- Validation run #106 failed before Gradle started because the workflow tried to `cd android`, but Expo's generated native project is ignored by Git and was absent from the clean GitHub checkout. The Android job now runs `expo prebuild --platform android --no-install` before invoking Gradle.
- Removed the temporary manual key-sync and location publish/read controls from the family screen. Native background sync status and automatically refreshed peer locations remain visible; the sync helper is still used by the automatic family lifecycle.
- Added a source-level UI regression test for the removed debug labels and retained native sync status.

## 2026-12-12 Relay challenge cleanup

- Expired 60-second authentication challenges are now pruned when new challenges are issued and once per minute while the Relay is running. An expired challenge presented for authentication is also discarded immediately.
- Added boundary and retention tests for the challenge cleanup helper; this is Relay memory hygiene, not a device-acceptance change.

## 2026-12-14 Relay invite cleanup

- Used and expired family invitations are now pruned during join requests and once per minute while the Relay is running. The join boundary uses `expiresAt <= now`, so an invitation is no longer accepted at its exact expiry instant.
- Added boundary and retention tests for the invite cleanup helper; this is Relay memory hygiene and does not replace real-device invitation acceptance.

## 2026-12-15 Relay location freshness cleanup

- Stale location entries are now pruned from Relay family snapshots, on location publication, and once per minute. Entries use the existing five-minute envelope freshness limit, and future or malformed timestamps are excluded.
- Added a regression test for fresh, boundary, stale, future, and malformed location-cache entries. This remains Relay memory hygiene and does not replace real-device location acceptance.

## 2026-12-19 native location crypto tests

- Added Android instrumentation coverage for a family location payload AES-GCM round-trip, ciphertext tampering, and mismatched authenticated data.
- Local `:family-location:compileDebugAndroidTestKotlin` passed. CI runs this compile task but does not execute instrumentation tests on a device; runtime Android Keystore and two-device acceptance remain outstanding.

## 2026-12-20 peer location empty state

- The family screen now explicitly reports when the active family has no fresh peer locations, instead of leaving an empty area below the sync status.
- This is a UI affordance only; automated UI checks do not prove that two devices exchange locations successfully.

## 2026-12-21 native Relay authentication diagnostics

- Native sync errors now include the HTTP method and endpoint path. The development Relay logs a sanitized authentication failure category (for example, expired challenge or invalid signature) without logging signatures, nonces, request bodies, or coordinates.
- These diagnostics distinguish the foreground service's Relay authentication from the UI's family-key Ready state; they do not themselves fix or verify device authentication.

## 2026-12-21 allow Owner native location sync

- Fixed a native sync guard that rejected every Owner before reaching the existing Owner key-epoch and exchange-key validation branch. Active Owner and Member memberships can now proceed; pending-removal and invalid-role memberships remain blocked.
- The Member device's `invalid_signature` report is a separate authentication failure and is not addressed by this role-guard fix.
- Added instrumentation coverage for Owner/Member acceptance and wrong-family, invalid-role, and pending-removal rejection. Native and Relay logs now emit a SHA-256 fingerprint of the canonical signature input on signature mismatch so client and server inputs can be compared without logging the signature or request body.

## 2026-12-23 split native membership diagnostics

- Background sync now reports the specific local membership gate that blocked it (family mismatch, invalid role, or verified removal pending) rather than one generic active-membership error.
- Device and Relay authentication logs include the device ID and a hash of the challenge nonce, allowing the same request to be paired across logs. The nonce, signature, request body, and coordinates are not logged.

## 2026-12-24 show signature comparison in app error

- On a development Relay signature rejection, the Relay now returns its canonical-input and nonce hashes and the client-reported hashes. Native sync compares them and appends `auth input match/MISMATCH` and `nonce match/MISMATCH` directly to the visible sync error.
- This removes the need to inspect Android Logcat to compare client/server request fingerprints. It is diagnostic metadata only and does not alter authentication acceptance.

## 2026-12-25 auth input mismatch investigation

- Matching nonce hashes and different signed-input hashes prove the client and Relay computed different authentication messages; they do not identify which field differed or establish a JSON-serialization cause.
- Family creation/join and key provisioning use the foreground `HttpFamilyRelay`; background sharing independently signs `key-read` from `FamilyLocationSync` using the persisted native Relay URL/family ID and `HttpURLConnection`. A Ready key therefore does not prove that the native background request uses the same runtime inputs.
- Source trace for native `key-read` finds both sides use action `key-read`, the challenged family ID, `GET`, the same `/v1/families/<familyId>/key-read` path, and the SHA-256 of an empty body. The family IDs generated by this Relay are URL-safe `fam_<UUID>` values, so URL encoding should not change this path.
- Per-field diagnostics from both devices report all six fields match while the aggregate input hashes differ. This isolates the defect to serialization rather than any business field.
- Android's platform `org.json.JSONStringer` escapes `/` as `\/`; Node's `JSON.stringify` does not. The first serializer change removed that difference, but Kotlin's `joinToString()` default separator is `", "` and inserted spaces after commas, which also differs from Node's compact JSON. The Android instrumentation test compiled but was not executed, so this assertion failure was not caught before device testing.
- Native auth now uses an explicit compact JSON encoder that preserves `/` and uses `","` between fields, matching Relay `JSON.stringify`. The regression vector pins the exact key-read message and its expected digest.
- Native requests retain per-field diagnostic hashes; the Relay reports field mismatches without exposing field values, signatures, or request bodies.
- After auth succeeds, native sync verifies each registered exchange-key binding locally. That binding also used Android `JSONArray.toString()`, while the foreground client signs it with JavaScript `JSON.stringify`; `/` in a Base64 exchange public key made the native verifier reject it as `Invalid member exchange-key binding`. This is a client-side rejection after the Relay key-read has succeeded, so no Relay failure log is expected.
- Native exchange-key binding verification now uses the same compact encoder as auth. Added a regression test with a slash-containing Base64 key.

## 2026-12-26 distinguish upload from peer receipt

- Device screenshot showed `SYNCED` while the peer list was empty. Code review found `publishLatest()` could skip upload when this device had no fresh location fix, but `synchronize()` ignored its `false` result and then overwrote the status with `SYNCED` after a successful snapshot read.
- Sync reports normal local fix acquisition and an empty peer snapshot as informational status, not an error. Actual upload failures and rejected peer entries remain errors.
- An empty peer snapshot is an expected state when other members have not enabled sharing or have not yet obtained a fresh location; `SYNCED` means the Relay snapshot request completed, not that every member is publishing.

## 2026-12-29 receive without sharing own location

- The native foreground location service previously performed both upload and snapshot polling, so a family member who had not enabled location sharing could not receive peer locations either.
- Added a receive-only native Relay snapshot operation. While the app is foregrounded, it polls and decrypts family locations when this device's sharing service is off; it does not request location permission, start the foreground service, or publish this device's position.
- Peer locations are now rendered from the native receive cache independently of this device's background-sharing status. The UI distinguishes local sharing from foreground family-location receiving.
- Receiving while the app is backgrounded or closed still requires a separately designed receive service; this implementation intentionally does not start background location sharing without the user's opt-in.

## 2026-12-27 peer location freshness mismatch

- Device reports showed a peer entry was present but periodically rejected after sharing had run for a while.
- Sender validation allows a location fix up to five minutes old, while the receiver additionally required the encrypted fix timestamp to be within 60 seconds of the envelope send time. Android's IDLE location request interval is five minutes, so valid cached fixes could pass upload/Relay checks but fail peer decryption validation.
- Receiver now enforces the same timestamp window as the sender (no more than five minutes older or 60 seconds newer than envelope send time), while retaining the independent receiver-clock freshness checks. Added instrumentation coverage for the age-window boundaries.

## 2026-12-29 primary and fallback location providers

- Device screenshots showed the Emulator's foreground service running and Relay snapshot reads succeeding, but the Emulator reported that it had no fresh local fix to upload. The physical device consequently had no Emulator location to display.
- In non-LIVE modes, native service previously subscribed only to `NETWORK_PROVIDER` whenever it was enabled. An enabled network provider is not guaranteed to produce a fix in the Emulator, where test coordinates are commonly injected through GPS.
- Keep the selected provider and its existing mode cadence as primary, and subscribe to the other enabled provider as a low-frequency fallback (at least once per minute). Ignore out-of-order location callbacks so a delayed fallback result cannot overwrite a newer fix.
- This closes the provider-selection gap in code; actual Emulator and physical-device behavior and battery impact still require user device acceptance.

## Confirmed product decisions

- Android-first, React Native UI and native Android foreground location service; no GMS dependency for core location or cryptography.
- Device identity: Android Keystore P-256 signing key; stable device ID derived from SHA-256 of public DER key. A separate P-256 ECDH key handles family key wrapping.
- Owner creates a family and invites members by short code / eventual QR. Member joins in person with both apps in the foreground. Pairing is only complete after **both devices** confirm usable matching family keys. No manual "Sync family key" action in final UX.
- Owner can revoke members or dissolve the family. Members can leave voluntarily, but cannot revoke other members or dissolve the family.
- Revocation or departure immediately removes Relay authorization, clears old location snapshots, and pauses publication until key rotation completes. Owner performs rotation upon opening the app; no background owner key distribution is required.
- Remaining members should obtain already-distributed new keys automatically through their **running native foreground service**, without opening the React UI. Native member-side pickup is now implemented but still requires device acceptance. Owner-side key creation/distribution remains foreground-driven.
- Ordinary location collection, encryption, upload, and background operation must work while the screen is locked and React UI is absent. Explicit stop / recent-app swipe should stop sharing as agreed during Phase 1 testing.
- Relay must not see plaintext coordinates or raw family content keys. The LAN HTTP relay is development-only and must not be exposed to the public internet.

## 2026-11-01 progress update

- Client now retains structured HTTP errors via `RelayHttpError` (`4d38681`).
- Development Relay now distinguishes revoked membership during challenge requests (`3b70998`).
- Client UI still retries after removal; no new device acceptance has been completed.
- Regression tests and a verifiable revocation-state protocol are still pending. Relay state is in memory, so a status code alone must not trigger local key deletion.
- Next: add tests, establish safe status verification, implement UI cleanup, then retest removal and dissolution.

## 2026-11-02 progress

- `6b638e1`: foreground key-sync UI now distinguishes a Relay `MEMBERSHIP_REVOKED` error from transient retry failures, displaying `Access revoked - verification required`.
- This is a non-destructive interim diagnostic: it does not automatically delete family keys or membership. The marker is not independently verified, and no new device acceptance or CI result has been confirmed.
- Regression test submission was blocked; add tests for revoked/unknown devices and temporary failures before relying on the status.
- Next: define trustworthy revocation/dissolution confirmation, handle state transitions safely, validate on both devices, and finish 2.3.2 acceptance.

## 2026-11-03 progress

- `1bd87b2`: once the client receives `MEMBERSHIP_REVOKED`, the foreground key-provisioning retry loop stops for that family and displays `Access revoked - verification required`. This is deliberately **non-destructive**; it does not clear keys or membership.
- `66ea427`: new Relay regression test checks that a revoked member receives the distinct error while an unknown device does not.
- `3e391f3`: CI's `test:relay` command includes both Relay test files.
- No new CI run or physical-device acceptance has been confirmed for these commits. The revocation marker remains an in-memory, unverified development signal. Next: validate tests, design authenticated membership status and safe local cleanup, then repeat two-device acceptance.

## 2026-11-04 progress

- `4c39ec2` extends the Relay regression test to distinguish an unknown device from a revoked member and to check revoked access to the key-read endpoint.
- A plain HTTP `MEMBERSHIP_REVOKED` marker is **not** a trustworthy authorization to erase local keys. Do not implement automatic destructive cleanup until the client can verify an Owner-authorized, family-bound revocation statement and distinguish missing server state after restart.
- Recommended protocol: on Owner removal, produce an Owner-signed statement binding family ID, removed device ID, key epoch and action. Relay stores and returns the statement; Member verifies it against a previously pinned Owner identity key. Persist status or define explicit recovery semantics before relying on it across Relay restarts. A signed statement must be replay-resistant and tied to a monotonically increasing epoch.
- The current local family store contains member IDs but does not pin the Owner public signing key; this is a prerequisite for verifying Owner-signed removal. Key rotation and local cleanup must be tested as separate steps.
- Next: pin the Owner identity key during authenticated pairing, implement and test signed revocation evidence, then safely stop family sharing and clear family-specific state. Do not delete the device identity key.
- New CI and device results are not yet confirmed for this update. Phase 2.3.2 remains open.

## 2026-11-05 progress

- `7ee5002`: local family membership now persists `ownerDeviceId` and `ownerPublicKey`, clears both on leaving/reset, and refuses to replace a previously pinned owner identity with a different value.
- `d187e72`: after verifying the registered exchange-key binding, provisioning records the Owner signing identity and persists it before proceeding with family key exchange. Missing Owner identity or a changed pinned key causes provisioning to fail.
- **Trust boundary:** first-use pinning currently relies on the development Relay's exchange response. Signature verification proves possession of the presented key, not that the presented key belongs to the intended human Owner. A secure QR/in-person fingerprint check or authenticated invitation binding is needed before treating this as a fully trusted anchor.
- **Migration:** existing memberships lack the new fields; they will be pinned on the next successful provisioning. This is not an independently authenticated migration.
- No Owner-signed revocation statement, automatic local key cleanup, or two-device acceptance has been completed yet. The latest TypeScript/CI result must be checked.
- Next: design and test Owner-signed, family/recipient/epoch-bound revocation evidence with replay protection; only after verification implement safe local cleanup and removal UX.

## 2026-11-06 progress

- `d262b45`: added `src/core/family/ownerRevocation.ts` with a canonical, versioned Owner revocation statement and verification helper. The verifier checks family, Owner and target member IDs, increasing key epoch, Owner public-key fingerprint, and the Owner's signature.
- This is a **foundation only**: no Relay transport/storage for the signed statement, no Owner UI signing integration, no Member automatic cleanup, and no device acceptance yet. Do not present it as a complete revocation protocol.
- The pinned Owner key still uses first-use trust via the development Relay. A QR/fingerprint confirmation or authenticated invitation binding remains necessary for stronger identity assurance.
- Next: define durable statement delivery, add positive/negative signature tests, integrate Owner signing and Member verification, and handle recovery after Relay restart. Only then allow verified cleanup. Run CI before device acceptance.

## 2026-11-07 progress

- `cb06208`: Relay client now sends an Owner-signed revocation statement with the revoke request.
- `96fccc1`: Owner removal UI signs a versioned statement binding family ID, Owner ID, removed member ID, and the next key epoch.
- `a84f975`: Relay checks the statement fields, expected epoch, and Owner signature **before** removing the member; it retains the signed statement in its in-memory revoked-membership record.
- `4b2411f`, `3d73942`: existing Relay tests updated to submit signed revocations.
- **Not yet complete:** Relay does not return the signed statement to the removed Member; Member-side signature verification and automatic cleanup are not wired. In-memory state is still lost on Relay restart. The Owner public key is pinned on first use, without out-of-band identity confirmation. New CI results and device acceptance are pending.
- Next: add tampered signature/epoch/target tests, deliver signed evidence to Member, verify against pinned Owner key and local epoch, and only then implement safe family-specific cleanup. Keep 2.3.2 open.

## 2026-11-08 progress

- `3e4e374`: the development Relay now includes the stored Owner-signed revocation statement and signature in a revoked member's challenge error, when available.
- `e56a4e2`: `RelayHttpError` exposes the optional signed evidence to the client without treating it as trusted automatically.
- `84782c5`: the active-screen retry handler checks the statement against the locally pinned Owner identity, family, recipient, and local key epoch. It displays `Owner removal verified - cleanup pending` only after signature verification; otherwise it keeps the unverified status. **No key or membership deletion occurs.**
- `0524e08`, `99baeb6`: Relay regression test checks evidence delivery and verifies the signature.
- **Remaining:** handle initial/restored/manual-sync errors consistently, protect against stale asynchronous UI updates, implement verified cleanup and user notification, and define durable Relay state/restart behavior. First-use Owner key pinning is still only as trustworthy as initial pairing. Latest CI and device acceptance are not yet confirmed.
- Do not use the development LAN Relay for sensitive real-world location sharing. Phase 2.3.2 remains unaccepted.

## 2026-11-09 progress

- `bad115e`: verified Owner revocation now triggers client-side cleanup in foreground retry, initial restore, and manual key sync. After checking the pinned Owner signature, family/recipient binding and key epoch, the client stops the location service, deletes that family's content key, clears persisted membership, and returns to the create/join screen with a removal notice. Device identity keys are retained.
- `3412781`: verification exceptions are treated as unverified evidence rather than triggering cleanup.
- **Not yet accepted:** latest CI and physical Android/emulator behavior must be checked. Test removal while active, after app restart, with invalid signatures, during network loss, and after Relay restart. Inspect cleanup partial-failure recovery and asynchronous race behavior.
- The current service is a general location foreground service, not yet the Phase 2.3.3 family-specific encrypted uploader. Stopping it on removal also stops standalone location tracking; revisit this separation before final UX.
- The Relay is in-memory, and initial Owner identity pinning relies on the first pairing response. Neither is production-grade trust/persistence. Phase 2.3.2 remains pending until end-to-end acceptance.

## 2026-11-10 regression hardening

- `4027075`: extended the Node Relay test to reject forged Owner signatures, wrong key epochs, mismatched target members, and replayed removal requests. Each rejected request checks that the legitimate member remains authorized; a valid signed removal still succeeds.
- `f83459b`: guarded foreground key-sync UI updates against late responses after verified removal begins, and prevented manual synchronization from restarting during removal cleanup.
- **Validation pending:** check latest CI for both commits; neither automated React lifecycle tests nor physical Android/emulator acceptance have been completed for these changes.
- **Known recovery gap:** if cleanup fails partway through (for example, the native key deletion or membership preference write fails), the current session can remain in a blocked removal state. Implement an idempotent, persistent cleanup checkpoint and restart recovery before final acceptance. A verification result returned over the LAN cannot by itself replace a trusted initial Owner key binding.
- Next: add deterministic cleanup state-machine tests (including repeated signals, partial failures, app restart and late requests), then perform two-device removal and dissolution acceptance. Do not mark 2.3.2 PASS yet.

## 2026-11-11 progress — resumable verified removal

- `d1e43ba`: verified removal now has a persisted checkpoint in the existing native membership storage. Startup detects a matching `pendingVerifiedRemoval` and attempts to complete cleanup before returning normal family state. Completion stops the service, deletes the family key, clears membership, and preserves the device identity.
- `17abb3c`: the verified Owner removal path uses checkpoint + completion rather than an untracked sequence of destructive operations.
- `49a0ddb`: ordinary membership persistence rejects a pending-removal checkpoint rather than overwriting it with stale state.
- **Limitations:** this is not a transaction across Android preference writes and key storage. Concurrent async writes, failed checkpoint writes, process termination between native calls, and corrupted membership JSON need further device/fault-injection tests. A failed recovery currently surfaces as an initialization error; it does not silently rejoin the family.
- **Acceptance pending:** latest CI, Android build, OPPO/emulator removal while active and after restart, failure injection, network outage, and Owner dissolution. Automated Node Relay tests do not exercise native storage or React lifecycle.
- The development Relay remains volatile and initial Owner pinning lacks out-of-band verification. Do not use it for real sensitive location sharing; Phase 2.3.2 is not yet accepted.

## 2026-11-13 recovery hardening

- `8aff0ac`: startup now parses membership separately from executing pending verified removal. A malformed checkpoint fails closed rather than restoring family access. Cleanup exceptions propagate instead of being mistaken for JSON parse errors.
- `d8a3aa8`: initial family recovery is awaited before processing the native resume-sharing intent. This prevents a pending removal from racing with location service restart.
- `ef9a321`: clarified the restored membership TypeScript cast.
- **Not yet tested on devices:** partial cleanup failures, corrupt preference data, restart recovery, and resumed location behavior. CI still needs confirmation for these commits. No new automated native recovery test was added.
- Next: test checkpoint recovery on Android with deliberate interruption, verify idempotent deletion, and run the full OPPO/emulator acceptance including Owner removal and dissolution. Do not mark 2.3.2 PASS based on CI alone.

## 2026-11-16 revocation acceptance diagnostic

- Physical Owner removal succeeded, but the emulator remained in `Access revoked - verification required`, with cached membership still shown. Phase 2.3.2 second-round acceptance **failed**.
- `0a3aba7`: added on-screen, non-secret diagnostic details for revocation evidence presence, pinned Owner key presence, local and signed key epochs, binding checks, fingerprint and signature verification result. The app does not print keys, signatures, family IDs or device IDs in this diagnostic.
- Next: rebuild the Release APK, reproduce the revoke test with a newly created family, and capture the diagnostic reason. Do not delete local data before investigating the current failed state. This is diagnostic code only; it does not relax verification or change cleanup authorization.
- Existing Relay restart / lost-family recovery remains a separate unresolved acceptance issue.

## 2026-11-18 missing Relay family recovery

- Device logs showed HTTP 403 `Not a family member` for both Owner and Member after restarting the development Relay; no signed revocation evidence was delivered. This is not evidence of an Owner revocation.
- `9ef0a6b`: challenge endpoint returns `FAMILY_NOT_FOUND` (404) when the family is absent, distinct from unknown members (403) and signed member revocation (403).
- `e19de32`: the client displays `Family unavailable on relay` and offers an explicit, confirmed **local-only** reset. The reset stops the native location service, deletes this family's key, clears membership, and retains device identity. It never claims to dissolve the family remotely.
- `c056d83`: regression test checks the missing-family error code.
- **Still pending:** latest CI, Android device acceptance, reliable partial-failure recovery for manual local reset, Relay persistence across restart, and proper handling of deliberate Owner dissolution for remote members. Do not treat an unauthenticated missing-family response as proof of revocation or automatically delete local keys.
- README unchanged; Phase 2.3.2 remains unaccepted.

## 2026-11-19 verified removal checkpoint failure

- Two-device test reached `Evidence: present | Owner key: present | Epoch: 1 -> 2 | Check: signature valid`, but cleanup failed. Android log showed `FamilyLocation.saveFamilyMembership` rejected with `IllegalArgumentException: Failed requirement`.
- Root cause: native `FamilyIdentity.saveMembership` requires both `familyId` and `role`, but the pending-removal checkpoint omitted `role`.
- `4512d62`: checkpoint now includes the existing local role.
- `2c65b14`: native membership validation checks that a pending-removal checkpoint is bound to the same family ID.
- **CI and device re-test pending.** This change touches Kotlin; a new APK build is required. Do not clear the emulator's app data before re-test. Phase 2.3.2 removal acceptance remains open.
- Follow-up: add automated native storage tests for valid checkpoint, malformed checkpoint, interrupted cleanup and restart recovery. The existing Node Relay tests do not cover Android SharedPreferences.

## 2026-11-20 invitation regeneration

- Device acceptance: the removed emulator displayed an Owner-removal alert and returned to the unpaired screen. The signed-removal UX passed this run; independent native key-deletion and restart checks remain pending.
- `0fbbed4`: added Owner-only authenticated `invite-create` endpoint. Generating a code invalidates earlier invitations for the same family; new codes expire after 10 minutes and allow one successful join. The family ID and existing membership remain unchanged.
- `7dfba15`, `16fd0b3`: added typed Relay client method and initial invite expiration response.
- `d2ef379`, `6680cf8`: store invitation expiration, display the Owner's regeneration button and expiry information, and clear the joining device's old invite input. Member screens no longer display an old invite as a usable code.
- `91777bf`: test Owner-only code rotation, invalidated old code and successful new-code join.
- **Pending:** confirm latest CI and test with two Android devices. Relay state and invitations are still in memory and disappear on restart. The UI cannot currently know immediately when a code is consumed, so it may display a code that has already been used until expiration; a server-backed invitation-status endpoint would improve this.
- README unchanged. Phase 2.3.2 remains pending full acceptance.

## 2026-11-23 same-family rejoin regression

- Device test: after Owner removal and a successful new invite join, the emulator showed `Role: MEMBER`, `Members: 2`, but `Family key: Not checked` while the Owner appeared Ready.
- Root cause: `revokedFamilyRef` is a session-local guard keyed by family ID. It remained set after verified removal and blocked `syncFamilyKey` when the same device joined the same family again.
- `0bd0e84`: clear the revocation guard, stale diagnostic and missing-family indicator **only after** the Relay accepts a new join. The key synchronization then proceeds normally. An unsuccessful join cannot clear the revocation guard.
- **Pending:** latest CI and OPPO/emulator acceptance for remove -> new invite -> same-device rejoin -> both Ready. No new native build is required for this TypeScript-only change, but a fresh Release APK is needed to deliver it. README unchanged.

## 2026-11-23 signed family dissolution (pending acceptance)

- `b2897fd`: Relay now requires a signed Owner dissolution statement bound to family ID, Owner identity, and current key epoch. It retains signed dissolution evidence after deleting the active family.
- `e0b0d74`, `5c3b7a0`: Relay client sends signed dissolution and exposes evidence from the error response.
- `bd2b8d9`: Member verifies the statement against the locally pinned Owner public key and key epoch, then uses the existing durable verified-removal cleanup path. On success it shows `Family dissolved` and returns to the unpaired screen.
- `8bf991c`: Relay test rejects forged dissolution and checks delivery of signed evidence after dissolution.
- **Not yet accepted:** CI and OPPO/emulator tests are pending. Verify active and restart behavior, malformed evidence, and cleanup recovery. Relay retains dissolution evidence only in memory; restarting it loses this proof and falls back to the existing missing-family local reset path. A future durable relay store is required for reliable delivery across restarts.
- The development LAN Relay is not suitable for real family location data. README unchanged.

## Phase 2.2 acceptance (user reported PASS)

OPPO physical Android phone created a family, emulator joined via the LAN relay, and both displayed two members. Six-character invitation generation and development HTTP cleartext access were fixed. This acceptance predates the new Phase 2.3 authentication protocol; it does **not** validate the current main branch.

## Phase 2.3 implementation status

| Workstream | Current state |
| --- | --- |
| 2.3.1 Keystore device identity and family membership persistence | Code committed; Android validation pending |
| Signed challenge authentication, public key identity checks, signed request method/path/body | Code committed; protocol tests pending |
| AES-GCM family content key and Keystore wrapping | Code committed; Android validation pending |
| ECDH exchange public key binding and encrypted key packages | Code committed; end-to-end tests pending |
| Family key epochs, revocation, owner rotation, leave/dissolve | Interactive family-management flows passed within the 2026-11-24 OPPO/emulator scope; native key erasure and restart/failure recovery still need independent acceptance |
| Auto provisioning after create/join/restore | Create/join and visual reopen/restore observed working on two devices |
| Active-screen retry every 15 seconds | Code committed; not background execution |
| Owner Remove, Member Leave, Owner Dissolve UI | Code committed; Android validation pending |
| Both-sides Ready handshake / confirmation | Observed Ready on physical Android + emulator after automatic pairing; negative/security coverage incomplete |
| Native background receipt of rotated keys | Member-side code implemented on 2026-12-07; Android and two-device acceptance pending |
| Native background encrypted location upload and peer display | Code implemented on 2026-12-02 and 2026-12-04; screen-locked two-device acceptance pending |
| TypeScript / Kotlin build and security test suite | TypeScript, Relay tests, and Kotlin Debug compilation passed locally on 2026-12-07; native integration/security tests remain incomplete |

## Outstanding engineering concerns

1. Relay uses volatile in-memory maps: restarting it loses family and key state. Production persistence and recovery are not implemented.
2. Ensure owner authorization, device identity binding, invite redemption, and membership mutations cannot be spoofed or raced. New membership and invitation flows need adversarial tests.
3. Key epoch writes and key replacement must be crash-safe; old epochs must not be re-imported. Ensure revocation cannot be bypassed with stale packages.
4. Pairing should remain pending until both endpoints prove possession of the same family key. Owner should automatically notice newly joined members while in foreground.
5. Temporary manual key-sync and location diagnostic controls have been removed; continue validating the automatic flow on real devices.
6. Compile and test native P-256 ECDH with Android Keystore on the OPPO and emulator; check API support and device differences.
7. Use transport authentication and content encryption together; verify relay does not log plaintext positions.
8. Keep release acceptance separate from code-complete claims.

## Next steps and acceptance gate

1. Confirm the Android instrumentation-test compilation job passes in Validation; instrumentation runtime and device acceptance remain manual.
2. Verify with OPPO + emulator that a running Member service receives an already-distributed rotated key while the React UI is absent, confirms the new epoch, and resumes encrypted location sync only after rotation completes.
3. Verify revoke/leave/dissolve, restart and network-loss behavior; confirm revoked devices cannot publish or read snapshots and no stale peer coordinates remain visible.
4. Tune retry/backoff and address Relay durability/recovery before any production use.
5. Do not mark Phase 2.3 PASS until background location sharing and all safety checks pass.
