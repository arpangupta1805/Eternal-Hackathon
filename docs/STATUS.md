# Status

Update this file at the end of every work session. Anyone (human or AI tool) resuming work reads this first.

**Last updated:** 2026-11-16 (branch `arpan`, based on `deep` at `6a83c4e` plus the forged-ACK fix below). M3, M5 and M6 passed on Android emulators; M4 passes its JVM tests. **Nothing has run on a real phone yet.**

**Current focus:** finish the emulator round (substitution offline, relay off then self-relay), then the 4 real-phone test (see `docs/07-phone-test.md`).

## Milestones

- [x] M0. Scaffold
- [x] M1. Backend core
- [x] M2. Dashboard (checked in headless Chromium at 1280 px)
- [x] M3. App without mesh (self-relay path): passed on an emulator
- [x] M4. Mesh routing logic (JVM tests)
- [x] M5. Real transport (Nearby): passed on two emulators over virtual Bluetooth
- [x] M6. Stock through the mesh: passed on two emulators
- [ ] M7. Demo tooling: built (Relay and Debug screens, allowed peers, tamper, event log, metrics, phone diagnostics). 4-phone acceptance needs real phones.
- [ ] M8. Rehearse and measure: needs real phones

## What M3 to M6 verified (2026-11-15)

Test setup: Android emulator (API 35, Google Play image) in WSL2, backend on the laptop reached at `http://10.0.2.2:8080`.

- **M3:** enroll (libsodium and Keystore work on the device), online order confirms, an order placed in airplane mode confirms 4 to 5 s after airplane mode is turned off, backend stopped and restarted recovers in about 13 s through the retry poll, the app killed while an order is queued confirms after relaunch.
- **M4:** 30 JVM tests pass (29 on `deep`, plus the forged-first test added on `arpan`, 2026-11-16). `MeshRouterTest` (11, each checked by breaking the rule it tests) and `MeshBackendSimulationTest` (4 routers on a fake network against the real backend: a 3-hop order with the trace roles on the server, stock flood, substitution giving `CONFIRMED_MODIFIED`, a tampered copy rejected exactly once while the honest copy still confirms, two gateways uploading the same order).
- **M5:** two emulators found and connected to each other over Nearby. Phone A on force-offline, phone B as Rider with internet: A's order confirmed in 7 s with a notification, server trace `CUSTOMER -> RIDER`, 1 hop. The first connection attempts can fail with status 8012 or 8007; the retry loop recovers.
- **M6:** a stock toggle on the dashboard reached offline phone A's menu in 6 s.
- Backend: 40 tests pass (adds the diagnostics endpoint).

Not yet verified: substitution through the mesh with A offline, relay switched off then self-relay (demo step 6), a 3- or 4-hop chain (needs more devices than the laptop can emulate), real Bluetooth and Wi-Fi radios, battery use.

## What M0 verified

- `backend`: `npm test` passes (1 test), `GET /health` returns `{"ok":true,...}` from a running server.
- `android`: `./gradlew assembleDebug` produces `app/build/outputs/apk/debug/app-debug.apk` (about 10.9 MB).
- Not verified: installing that APK on a phone. No device was attached.

## What M1 verified

- `npm test`: 31 tests pass (every case listed in `04-backend.md` "Tests", plus forged ACK, wrong signer, id mismatch, clock-skew boundary, order refs).
- Against a real running server, `scripts/fake-device.js`: `enroll` works; `order` prints a verified, decrypted ACK (3-hop trace stored as `hops = 3`); `--tamper` gets no ACK and a `TAMPERED` log row; `--twice` gets the identical ACK and a `DUPLICATE` log row; `--expired` gets `REJECTED / EXPIRED`.
- `npm run reset` on that server: device kept, `stock_seq` and `catalog_version` went up, the same device ordered again and got `EL-000003` (counter not restarted).

## What M2 verified

- `npm test`: 38 tests pass (31 from M1 plus 7 for the admin API and WebSocket).
- Tests cover both acceptance criteria: an uploaded order is pushed over `WS /admin/ws` with its role-labelled trace, and an admin stock toggle changes `GET /v1/mesh/stock` (seq up, item listed) and turns the next order into `CONFIRMED_MODIFIED` with a substitution.
- The same was run by hand against a live server with `fake-device.js`: 4 enrolled devices (Customer, Rider, Store, gateway), a 3-hop order, a stock toggle, a substituted order, a tampered packet and a rejected order. `/admin/api/state` reported the expected metrics.
- Checked in headless Chromium on 2026-11-15: detail expand, stock switches, live order animation over WebSocket, substitution. Fixed: status badge wrapping, missing favicon, the hop chain being cut off.

## How to run the backend

```
cd backend
npm install
npm run dev                                   # http://localhost:8080
npm test
node scripts/fake-device.js enroll
node scripts/fake-device.js order --item itm_milk_500:2 --item itm_bread_brown:1:SUBSTITUTE:itm_bread_white
```

Dashboard: open `http://localhost:8080/`. To see a labelled multi-hop path without phones, enroll extra fake devices with their own state files and pass their node ids to `--trace`:

```
node scripts/fake-device.js enroll --role RIDER --state data/rider.json
node scripts/fake-device.js enroll --role STORE --state data/store.json
node scripts/fake-device.js order --item itm_milk_500:2 --trace <rider node_id>,<store node_id>
```

## In progress / half-done

- Emulator round 2: demo steps 3 and 4 (substitution) through the mesh, and step 6 (relay off, then self-relay).
- A public address for the backend so a gateway phone on mobile data can reach it (planned: a temporary Cloudflare tunnel, only with the team's approval).

## Doc changes after review (approved by the user, 2026-11-12)

1. **Roles on the dashboard.** Enrollment now sends `node_id` and `role`; `devices` has both columns; the dashboard labels `trace` entries from them. (`03`, `04`, `05`)
2. **STOCK re-issue.** The server re-signs an unchanged snapshot when it is older than `STOCK_REISSUE_MS` (10 min). To make that flood, the STOCK envelope `id` is now `<store_id>:<seq>:<issued_at>` and "newer" is decided by `(seq, issued_at)`. (`02`, `03`, `04`, `05`)
3. **Reset never lowers counters.** `stock_seq` and `catalog_version` continue from old value + 1. (`03`, `04`)
4. **Reset keeps devices.** `npm run reset` no longer deletes the database; it does the same as `POST /admin/api/reset`. (`04`)
5. **Retry probe.** The stock poll keeps running after a backend network error (`ONLINE_RETRY_MS`, 10 s) so a node can become online again. (`03`, `05`)
6. **Tamper and upload-rejected.** Tamper corrupts only the forwarded copy. A gateway marks an ORDER that got HTTP 200 but no ACK as `upload_rejected` and never re-uploads it. (`03`, `05`, `06`)
7. **Demo step 6** uses the Relay switch, not Bluetooth, to isolate phone A. The relay switch now only stops Nearby; the uploader keeps running. The step 5 order also confirms in step 6, and the script says so. (`01`, `05`, `06`)

## Decisions made during build

Record any choice not covered by the docs, with one line of reasoning.

- Health route is `GET /health`. The docs did not name a path.
- A signed order whose body is invalid (missing fields, `qty` not positive) is logged `MALFORMED` with no ACK. No reject reason exists for it. Written into `04-backend.md`.
- Packets from a gateway response are added to the seen set. Otherwise the same ACK would be processed again when a peer sends it back. Written into `03-protocol.md`.
- A stored ACK returned for a re-upload more than 60 minutes later has an expired envelope. The originator still processes it (response handling skips the expiry check) but does not forward it.
- A delivery fee change gives `CONFIRMED_MODIFIED` with empty `changes`. No admin endpoint changes the fee, so no new change type was added.
- Full catalog refresh happens when a node becomes online, not on a timer.
- Milestones are built strictly in order (M1 and M3 are not parallelised).
- Android build stack: AGP 8.13.2, Gradle 8.14.3 (wrapper), Kotlin 2.2.21, Compose BOM 2025.12.01, compileSdk and targetSdk 36, minSdk 26, Java target 17. Chosen as the latest AGP 8.x line because it works with the SDK platform (36) and Gradle already on the dev machine. AGP 9.x exists but needs a newer Gradle and changes Kotlin setup; not worth the risk for a demo.
- No Java toolchain pin in Gradle: the build uses whatever JDK runs Gradle (JDK 21 here) and targets Java 17 bytecode. A pinned toolchain failed because JDK 17 is not installed.
- Backend: Express 5.3.0. Other dependencies (`better-sqlite3`, `libsodium-wrappers`, `ws`) are added in M1 and M2 when first used.
- App icon is the Android default for now.
- **Node 22 or newer is required**, not 20: the current `better-sqlite3` (13.1.1) needs it. Docs updated. Dev machine has Node 23.7.
- Backend versions: `better-sqlite3` 13.1.1, `libsodium-wrappers` 0.8.4, Express 5.3.0.
- Two files beyond the layout in `02-architecture.md`: `src/constants.js` (protocol constants) and `scripts/device-lib.js` (device-side protocol code shared by `fake-device.js` and the tests). Added to the layout doc.
- STOCK packets are built lazily on `GET /v1/mesh/stock` (when `stock_seq` changed or the packet is older than 10 minutes) and once at startup. Same result as "created whenever `stock_seq` changes", with no invalidation to get wrong, and it also picks up `npm run reset` done from another process.
- A `REJECTED` AckResult has `server_order_ref` and `eta_minutes` null, `changes` empty, `delivery_fee` 0. Rejected orders do not consume an order ref. Written into `03-protocol.md`.
- Packet log outcome `ACCEPTED` means "processed and answered", so rejected orders are logged `ACCEPTED` too. The dashboard metric "orders accepted" must count by order status, not by this log.
- The server does not check that `total_seen` matches the body's own arithmetic or that `expires_at - created_at` is 20 minutes. It computes its own total and trusts the signed `expires_at`, as the docs say.
- Each line of `items` is evaluated on its own; the same `item_id` appearing twice is not merged.
- `GET /v1/catalog` lists stores in `store_id` order and items in seed order.
- One more file beyond the layout: `src/admin.js` (admin routes, dashboard state, metrics). Added to the layout doc. `ws` version 8.22.2.
- Admin endpoints answer with the full dashboard state and push the same as a `catalog` event, so the page never has to merge partial updates. Shapes are written into `04-backend.md`.
- "Orders confirmed" on the dashboard counts orders by status. "Success rate" is orders that reached the server (any answer, including rejected) divided by the attempted count the operator types in; that count is stored in the browser's localStorage.
- "Tampered packets accepted" is a constant 0, true by construction (an order is stored only after its signature verifies). It is not a measured counter.
- Hop path marks are letters by position (A, B, C, D, then S for the server), with the role label and node id under each. A node id the server never enrolled shows as "Unknown phone".
- The dashboard uses system fonts only, so it does not depend on a font CDN during the demo.
- App libraries: Room 2.8.4 with KSP 2.3.4, kotlinx-serialization-json 1.9.0, coroutines 1.10.2, OkHttp 4.12.0, navigation-compose 2.9.6, Lazysodium-android 5.2.0 with JNA 5.17.0. Versions chosen to match Kotlin 2.2.21; newer serialization and coroutines releases target newer Kotlin.
- The server address is asked for on the onboarding form, because enrollment cannot happen without it. Default text is a placeholder LAN address.
- The address form has no coordinates, so `address.lat` and `address.lng` are sent as `null`. Written into `03-protocol.md`.
- No view models. Screens read Room flows straight from the repositories. Less code, and all state already lives in the database.
- A cart holds items from one store. Adding from another store asks first, then empties the cart.
- Placing an order is allowed with out-of-stock items in the cart (they are flagged in red). The demo needs this: the server applies the fallback rule.
- "Replace with" and nothing picked is sent as `DROP`.
- The uploader, expiry timer and retry probe run in an application-wide coroutine scope for now, not a foreground service. `MeshService` arrives in M5 with Nearby. Until then they stop if Android kills the app in the background; with the app open they work.
- The retry probe is a bare `GET /v1/mesh/stock` that ignores the packets. M6 turns it into the real `StockPoller`.
- Besides upload triggers on "became online" and "order placed", the 30-second expiry timer also kicks an upload round as a safety net.
- If the server answers an upload of the user's own order with no ACK, the order is flagged and the status screen says the phone may need to be set up again (this happens if the backend database was deleted).
- Room uses destructive migration: a schema change in a later milestone wipes local app data, and the phone must be set up again.
- API errors use `error` codes `invalid_request` (400), `not_found` (404), `too_large` (413), `internal` (500).

### Mesh and Android, 2026-11-15

- `play-services-nearby` 19.4.0, not 19.5.x: 19.5 is built with Kotlin 2.4 metadata and the project uses Kotlin 2.2.21.
- Core library desugaring (`desugar_jdk_libs` 2.1.5) is on, which Nearby 19.x needs on minSdk 26. `fragment-ktx` 1.8.9 added because lint flags the old fragment version pulled in by the permission launcher.
- JDK 21 runs Gradle: `lazysodium-java` 5.2.0 (desktop libsodium for JVM tests) needs it. `-Djava.net.preferIPv4Stack=true` because the Gradle download timed out over IPv6 in WSL.
- `ACCESS_WIFI_STATE` and `CHANGE_WIFI_STATE` are declared without a `maxSdkVersion`: Nearby fails with 8032 on Android 15 without them, despite the official page. Written into `05-android-app.md`.
- Nearby uses `ConnectionType.NON_DISRUPTIVE` so it never drops the phone's Wi-Fi network, and the larger `node_id` also dials if the smaller one has not connected within 30 s (one-sided discovery happens). Written into `03-protocol.md`.
- Phone diagnostics: phones with internet send their event log to `POST /v1/debug/report` every 15 s; `npm run phone-logs` prints them. Written into `04-backend.md`.
- Room schema is version 2 (adds `seen_keys`). Destructive migration, so phones on the old build must be set up again.
- `.gitattributes` forces LF line endings; the Windows checkout had turned every file into a CRLF diff.
- The dashboard's order row puts the hop chain on its own line so `A -> B -> C -> D -> Server` fits at 1280 px.

### Branch `arpan`, 2026-11-16

- `arpan` is `deep` plus one fix. A separate M4 router written on `main` (commit `dd51151`, never pushed) was dropped in favour of `deep`'s, which is wired into the app and emulator-tested.
- **Protocol fix:** the router added an ACK or STOCK key to the seen set before checking the server signature, so a forged packet sent first made a node drop the genuine one from a peer as a duplicate. Now ACK and STOCK keys are recorded as seen (and the sender recorded as having them) only after the signature verifies. `MeshRouterTest.forgedAckOrStockSentFirstDoesNotBlockTheGenuineOne` failed before the fix and passes after. Written into `03-protocol.md` (rule 2, known keys, gateway rule, threat table).
- A node sends no PACKET frames to a peer until that peer's HELLO has arrived (already how the router behaves). Written into `03-protocol.md`.

## Deviations from the docs

Record anything built differently from the docs, and update the doc itself too.

(none: the review changes above were written into the docs)

## Known issues

- Not run on a real phone yet. Likely trouble: phone brands that kill background apps (keep the app open on every phone), Bluetooth or location switched off, and Wi-Fi that is not "validated".
- The laptop can run one emulator comfortably. Two cause heavy lag (about 3.9 GB each and Windows has about 2 GB free), so mesh tests with more than two nodes need real phones.
- Debug "Clear all data" wipes the app completely and closes it.
- Android Studio is not installed. Builds use `./gradlew` from WSL with `source ~/.eternal-env.sh`.
