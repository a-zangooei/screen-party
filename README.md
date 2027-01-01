# Mescla Local

**Mescla Local** (`screen.party.game.local`) is an offline, host-authoritative local Wi-Fi multiplayer party game for Android built with Kotlin, Jetpack Compose, and Material 3. Multiple nearby phones connect over the same Wi-Fi network (or a phone's portable hotspot) to turn their screens into a shared tabletop game board — with **no internet access, no user accounts, no Firebase, no cloud servers, and no API keys required**.

> This is an independent implementation inspired by local multi-phone tabletop party game concepts. It does not include proprietary source code or third-party game assets.

## Playable Game Modes

Four modes are fully playable inside an extensible 13-slot `GameModeId` registry:

- **Rush** — Fast target-tapping across connected phones. Each connected device shows at most one active target at a time (assigned via `hostDevicePlayerId`), preventing dead targets and scaling cleanly from 1 to 16 devices. Supports team size 1–5, `OWN_COLOR` / `OTHER_PLAYERS`, speed (`SLOW`/`NORMAL`/`FAST`), and round duration (`SHORT`/`NORMAL`/`LONG`).
- **Hold** (Cooperative) — Press and hold your color tile until the ring completes to add points to the shared team score. Validates `tileId` on both `HoldDown` and `HoldUp`, cancels active holds on early release or disconnect, and guards stale tick calls after reset.
- **Echo** — Memory sequence game with 4 logical quadrants (`0..3`) rendered on each device. Supports starting steps (2–4), `NORMAL`/`REVERSE` order, speed (`SLOW`/`NORMAL`/`FAST`), and retry-on-mistake.
  - **Documented intentional behavior (provisional):** Echo currently uses a fixed **75-second** round duration, a shared per-level deterministic seed (`seed + level * 7919`) so every player faces the same sequence at each level, and all 4 quadrants on every device. These behaviors are intentional until official rulebook preferences change.
- **Duel** — Reaction-time battles with round-robin participant rotation (2–4 players per battle), random pre-signal wait, strict signal response deadlines (Slow 4s, Normal 3s, Fast 2s), false-start elimination, deterministic no-winner resolution, and safe cancel/reset cleanup.

The remaining 9 slots in `GameModeId` are reserved so new modes can be added without rewriting the networking layer or core engine.

## Architecture Overview

- **UI Layer**: Jetpack Compose + Material 3, MVVM (`MesclaViewModel` + `StateFlow`), full RTL Persian (`fa`) and LTR English (`en`) support, CameraX + ZXing offline QR scanning and generation.
- **Host-Authoritative Networking**:
  - **Server**: Embedded Ktor CIO WebSocket server (`HostGameServer`) running on the host device.
  - **Client**: OkHttp WebSocket client (`GameWebSocketClient`) with bounded pre-token retries and `joinRequestId` idempotency.
  - **Ordered Delivery & Sync**: Per-client FIFO outbound `Channel` (capacity 256), monotonic `stateVersion` validation rejecting stale/duplicate snapshots, atomic `socketEpoch` guards, and NTP/SNTP-style `ClockSyncTracker` (`SyncProbe` / `SyncProbeReply`) that validates client event timestamps against host receive time.
  - **Discovery**: Android NSD/mDNS (`LocalDiscoveryManager`) with `MulticastLock` released cleanly on shutdown, plus offline QR code and manual IP/port fallback.
  - **Sessions**: In-memory reconnect tokens with explicit expiry (`120s` default) and `JoinRejected("session_expired")` cleanup so reconnecting players keep their identity without creating duplicates.
- **Persistence**:
  - **DataStore Preferences** for player name, language, theme, sound, vibration, brightness, and high-contrast symbols.
  - **Room (`mescla_local.db`)** for local match history, deduplicated by `matchId` (`OnConflictStrategy.IGNORE`), recorded on both host and clients upon receiving `RESULTS`.
- **Lifecycle**: Process-scoped `AppContainer` with explicit idempotent `shutdown()` / `shutdownAndAwait()` closing discovery, feedback haptics/audio, WebSocket client, embedded Ktor server, and coroutine scope.

## Supported Android Versions & Requirements

- **Package ID / Namespace**: `screen.party.game.local`
- **`minSdk`**: 24 (Android 7.0 Nougat)
- **`targetSdk` / `compileSdk`**: 37
- **Java / Kotlin Toolchain**: Java 11 bytecode target, Kotlin `2.4.21`, AGP `9.1.1`
- **Local Testing**: Robolectric `4.16.1` (pinned to SDK 36 in `app/src/test/resources/robolectric.properties` until API 37 support lands)

## Build & Test Instructions

No API keys, `.env` secrets, or `google-services.json` files are needed.

```bash
# Run all unit, loopback WebSocket integration, and Robolectric tests
./gradlew :app:testDebugUnitTest

# Assemble debug APK
./gradlew :app:assembleDebug
```

### Memory Tuning (8 GB RAM Machines)

`gradle.properties` is tuned for 8 GB RAM laptops/desktops so the OS, IDE, and test JVM retain comfortable headroom:

- `org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8`
- `org.gradle.workers.max=2`
- `org.gradle.parallel=false` (single `:app` module avoids extra memory overhead)
- `kotlin.compiler.execution.strategy=in-process`
- Build caching and configuration caching remain enabled.

## Local Multiplayer Setup

1. Install the app on two or more Android phones (API 24+).
2. Connect all phones to the **same Wi-Fi network** without router AP/Client isolation.
   - *No router available?* Enable one phone's **Portable Hotspot** (no mobile data or internet needed) and connect the other phones to it.
3. On one phone, tap **Create Room** to start the local Ktor WebSocket server and display the room code, IP/port, and QR code.
4. On the other phones, tap **Join Room** and either:
   - Select the room from **Local Rooms** (NSD/mDNS auto-discovery),
   - Tap **Scan QR Code** (CameraX + ZXing, offline), or
   - Enter the host **IP Address**, **Port**, and optional **Room Code** manually.
5. Choose a mode in the lobby, optionally adjust settings/teams, and tap **Start Match**.

## Asset Provenance & Licensing Notes

- **Source Code**: Licensed under the [MIT License](LICENSE).
- **Font (`app/src/main/res/font/vazirmatn.ttf`)**: Bundled Vazirmatn font file. **No license file is currently committed inside the repository for this asset** — verify its exact upstream source and include the corresponding license/attribution notice (e.g., SIL Open Font License 1.1, if sourced from the official Vazirmatn release) before store distribution.
- **Generated Images (`app/src/main/res/drawable/ic_mescla_fg_1798811922442.jpg`, `img_home_hero_1798811923679.jpg`, and derived `mipmap-*/ic_launcher*.png`)**: Static UI artwork bundled during project generation. **No external license provenance is recorded** — confirm distribution rights or replace with owner-supplied artwork prior to commercial release.

## Known Limitations & Release Considerations

- **Automated tests are JVM/loopback only**: `LocalMultiplayerIntegrationTest` runs real Ktor CIO and OkHttp WebSockets over `127.0.0.1`. It does **not** prove physical-device Wi-Fi connectivity, router multicast behavior, or NSD/mDNS discovery across separate Android phones.
- **No Foreground Service**: Because this is a foreground tabletop game, Android may throttle or kill a backgrounded or screen-locked host process.
- **In-memory session state**: Active rooms and reconnect tokens do not survive host process death.
- **Wi-Fi latency in Duel**: NTP-style RTT estimation and timestamp validation reduce spoofed/stale timing issues, but asymmetric Wi-Fi uplink/downlink latency, RF contention, and device touch/display latency cannot be fully eliminated on consumer Wi-Fi.
- **Cleartext LAN WebSockets**: `app/src/main/res/xml/network_security_config.xml` enables cleartext traffic so phones can connect to `ws://<host-ip>:<port>` on a local network without TLS certificates.
- **Provisional rules**: Game scoring and timing defaults should be confirmed against your intended final rulebook (e.g., whether Rush `OWN_COLOR` should include distractor tiles or cross-device taps, and whether Echo should expose a configurable duration).
- **Release build hardening**: `isMinifyEnabled = false` in `release`, and release signing relies on external environment variables (`KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_PASSWORD`) not committed to source control.
- **Platform metadata**: `metadata.json` is an AI Studio platform descriptor ignored by Android and Gradle; it retains platform capability entries required by the hosting environment even though the Android app makes zero Gemini/cloud API calls.

## Manual Physical-Device Test Checklist

Before publishing a release build, execute these checks on real Android hardware:

1. **Two Android devices on the same Wi-Fi**:
   - Host creates room; client discovers it via NSD/mDNS, joins via QR scan, and joins via manual IP/port.
   - Verify invalid room code is rejected cleanly.
   - Verify lobby syncs names, colors/symbols, ready states, and mode selection.
2. **Three or more Android devices**:
   - Test with 3+ phones (and ideally a mix of screen sizes / Android versions, plus portable hotspot if available).
   - Verify Rush renders **only** each phone's assigned target (`hostDevicePlayerId`) and team grouping assigns players accurately.
   - Verify Duel rotates participants fairly across battles.
3. **Host disconnect and reconnect / shutdown**:
   - Host leaves or kills the app during an active match -> confirm clients show the **Host Disconnected** dialog and can return home cleanly without hanging.
   - Start a fresh room afterward -> confirm port/NSD restarts cleanly.
4. **Client disconnect and reconnect**:
   - Toggle Wi-Fi off on a client phone for ~5–15s during lobby and during a match, then reconnect.
   - Confirm same player identity/score is preserved, no duplicate player row appears, and missed state updates sync immediately.
   - Wait past session expiry (120s) and verify client receives explicit `session_expired` rejection.
5. **Network interruption during a match**:
   - Briefly interrupt Wi-Fi during Rush, Hold (while holding), Echo (while watching), and Duel (during wait/signal).
   - Confirm Hold cancels the active hold, Rush cleans up/refills targets safely, Echo replays watching phase on reconnect, and Duel never gets stuck in `SIGNAL`.
6. **Each of the four game modes**:
   - **Rush**: Tap valid/invalid targets, test `OWN_COLOR` and `OTHER_PLAYERS`, speeds, durations, and team mode.
   - **Hold**: Hold simultaneously across devices, release early (cancels), complete full hold (+100 shared score).
   - **Echo**: Test `NORMAL` and `REVERSE` order, mistake retry, 75s timer, and confirm all devices share the same sequence per level.
   - **Duel**: Test false-start elimination, fast simultaneous taps, no-winner timeout when nobody taps, and match end after timeout.
7. **Match completion and result recording**:
   - Complete a match naturally in each mode and confirm both Host and Client navigate to Results and record the match **once** in **Game History**.
   - Re-open the app and confirm Room history persists with newest matches first and **Clear History** works.

## License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.
