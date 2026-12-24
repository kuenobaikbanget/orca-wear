# Orca Wear — Motion & Performance/Battery/Reliability Audit Report

Branch: `feat/wear-animations-perf-audit` · Target: Wear OS 5 (targetSdk 35), Xiaomi Watch 2 Pro 466×466 AMOLED
Scope: every file in `app/src/main/`, `app/build.gradle.kts`, `app/proguard-rules.pro`, plus a review pass over `bridge/` and `scripts/`.

---

## 1. Pillar 1 — Micro-animations added (all GPU-composited, AMOLED-friendly)

All motion runs through `graphicsLayer` (alpha / scale / translation are compositor
properties), so animation frames **never trigger recomposition or layout** — critical
for 60 fps on a watch GPU and for zero pixel waste on pure-black AMOLED.

| # | Animation | Where | Implementation |
|---|-----------|-------|----------------|
| 1 | Press-scale spring feedback | `Bicara` pill, keyboard circular button, quick-reply chips, `BotSwitcherPill`, `BotPickerRow`, `CycleSettingChip`, clear-chat row, close buttons, voice confirm/cancel buttons, failed-bubble retry | New reusable `Modifier.wearPressScale(...)` (`ui/Motion.kt`): `MutableInteractionSource` + `collectIsPressedAsState()` + `animateFloatAsState(spring(stiffness = Spring.StiffnessMediumLow))` applied via `graphicsLayer { scaleX; scaleY }` (0.94f pressed). Convenience `Modifier.wearPressClickable(...)` shares one interaction source between scale + `clickable`. The animated state is read **inside** the `graphicsLayer` lambda (draw phase) → zero recomposition per frame. |
| 2 | Chat bubble entrance | `ScalingLazyColumn` message items | Wear Compose Foundation 1.4.1's `ScalingLazyListItemScope` has **no** `Modifier.animateItem()` (verified against the AAR: only `fillParentMax*`), so the allowed fallback is used: `rememberEntranceModifier(...)` — GPU-only fade + 14 dp slide-up (220 ms) via `graphicsLayer`. A `knownMessageIds` set (initialized synchronously per bot with the existing history, updated post-composition via `LaunchedEffect`) decides per item on its **very first frame** via `remember(message.id) { id !in knownMessageIds }`: genuinely new messages — including message #1 in an empty thread — start at `Animatable(0f)` and animate in with zero flash, while existing history, bot switches and rotary-scroll recycling never replay entrances and never cause layout thrash. |
| 3 | Thinking indicator entrance/exit + dot pulse | `ThinkingIndicatorBubble` | Single `Animatable` drives entrance (0→1, 180 ms) and a lagged exit (1→0, 140 ms) so the bubble fades/slides out before removal. The infinite dot pulse now reads `State<Float>.value` **inside** `graphicsLayer { alpha = ... }` — previously `Modifier.alpha(dot)` read the state during composition, recomposing the whole bubble layout on **every frame**. |
| 4 | Bot switcher crossfade | `BotSwitcherPill` | `AnimatedContent` with a 160 ms `fadeIn togetherWith fadeOut` on the avatar + name when the active bot changes. |
| 5 | Live connection status dot | `BotSwitcherPill` | `CONNECTED` → crisp steady emerald (`LiveGreen`); `CONNECTING`/`RECONNECTING` → subtle amber (`LiveAmber`, new) pulse via `graphicsLayer` alpha (900 ms reverse tween) **only while the app is in the foreground**; `DISABLED` → hidden smoothly via `AnimatedVisibility` fade. |
| 6 | Unread dot/badge scale-in | `BotSwitcherPill` dot + `BotPickerRow` count badge | `AnimatedVisibility` with `fadeIn + scaleIn` (160 ms) / `fadeOut + scaleOut` (120 ms). |
| 7 | Voice confirm overlay entrance | `VoiceConfirmOverlay` | Fast scale `0.94f → 1f` + fade (180 ms) on the content column via `graphicsLayer`; the dim background stays outside the layer so no screen edges are revealed and `SwipeToDismissBox` smoothness is untouched. |

### Motion-performance safeguards

- **Reduced motion**: new `rememberAnimationsEnabled()` (`ui/Motion.kt`) reads
  `Settings.Global.ANIMATOR_DURATION_SCALE`; when `0f`, all decorative motion
  (entrances, pulses, crossfades, badge scale-in) is skipped gracefully — content
  appears in its final state immediately, and press-scale snaps instead of springing.
- **No background/infinite waste**: infinite transitions (`ThinkingDots`,
  `NtfyStatusDot` pulse) are only created when `animationsEnabled && isAppInForeground`
  (new `isAppInForeground` in `ChatUiState`). When the app is backgrounded the
  infinite transition leaves composition and is cancelled — no frame callbacks, no
  battery drain. `BotSwitcherSheet`'s swipe background preview runs no infinite
  animations and its rows are non-interactive.
- **Hoisted allocations**: `RoundedCornerShape`s and the top/bottom `Brush.verticalGradient`
  fades are now file-level `private val`s instead of being re-allocated on every
  recomposition (`ChatScreen.kt`, `BotSwitcherSheet.kt`, `KeyboardInputSheet.kt`).

---

## 2. Pillar 2 — Audit findings & fixes

### F1 — FGS + ntfy socket churn on voice/keyboard launch (HIGH, battery + reliability)

- **Root cause**: tapping `Bicara`/`Keyboard` opens a system activity →
  `MainActivity.onStop()` immediately stopped the foreground ntfy stream and started
  the `NtfyListenerService` FGS; 2–3 s later `onStart()` stopped the FGS, cleared the
  avatar cache and restarted the stream. Every voice/keyboard interaction cost an
  FGS start+stop, a socket tear-down+reconnect, a config re-read and avatar re-decodes.
- **Fix** (`MainActivity.kt`, `ChatViewModel.kt`, `ChatRepository.kt`):
  1. **Transient external-input tracking** — `notifyExternalInputLaunched()` is called
     before launching the system input; while set, `setAppInForeground(false)` treats
     the stop as a short transition: the foreground-owned stream **keeps running**, no
     FGS is started. The flag clears on activity-result delivery or `onStart()`; a 30 s
     safety net (`EXTERNAL_INPUT_SAFETY_MS`) performs the genuine background transition
     if the user never returns (e.g. screen turned off mid-input), so genuine leaves
     still start `NtfyListenerService` reliably.
  2. **Stream ownership adoption** — `startForegroundStream()`/`startServiceStream()`
     now *adopt* an already-running stream (relabel owner under `streamLock`) instead
     of cancelling + reconnecting. The single ntfy socket now survives **all**
     foreground↔background↔FGS transitions; the FGS only changes process priority.
  3. **Bot locking** — `voiceTargetBotId`/`keyboardTargetBotId` are captured at launch
     time in `MainActivity`, persisted across Activity recreation via
     `onSaveInstanceState`/`onCreate`, and threaded through `ChatViewModel` →
     `ChatRepository.sendMessage(text, via, targetBotId)`, so recognized text is always
     dispatched to the exact bot that was active when the button was tapped (also
     stored for the pending-voice-confirm flow).
- **Impact**: voice/keyboard launch → **0 FGS starts, 0 socket reconnects, 0 config
  reloads** (previously 1 FGS start + 1 stop + 1 socket reconnect + config/avatar
  reload per interaction). Genuine background/foreground transitions → **0 socket
  reconnects** (previously 1 per transition).

### F2 — Up to 3 full JSON disk rewrites per incoming ntfy message (HIGH, battery/IO)

- **Root cause**: `ChatRepository.handleIncomingEvent` called
  `store.appendIncomingIfNew()` + `store.updateLastNtfyEventTimeSec()` +
  `store.incrementUnread()` — each performing a full `orca_wear_store.json`
  write-to-tmp + rename.
- **Fix**: new atomic `ChatStore.recordIncomingEvent(message, eventTimeSec, incrementUnread)`
  updates messages, `seenExternalIds`, `lastNtfyEventTimeSec` and `unreadCountsByBot`
  under one lock with **one** `saveToDisk` (and zero writes when a duplicate event
  changes nothing). Semantics preserved: the stream cursor still advances for
  duplicate events; unread only increments for newly inserted, not-visible messages.
- **Impact**: disk writes per incoming message **3 → 1** (0 for no-op duplicates).
  Verified by unit tests asserting the exact write count via the new internal
  `ChatStore.diskWriteCount`.

### F3 — Main-thread disk I/O + bitmap decoding in `BotAvatar`, redundant cache clears (HIGH, UI jank)

- **Root cause**: `BotAvatar` called `AvatarRepository.loadRuntimeOverride()`
  synchronously during composition (`File.isFile` + `BitmapFactory.decodeFile` on the
  main thread), and `reloadConfigAndAvatars()` called `AvatarRepository.clearCache()`
  on **every** `onStart()` even though the cache already validated `lastModified`.
- **Fix** (`AvatarLoader.kt`, `ChatViewModel.kt`):
  - Decoding moved to `Dispatchers.IO` behind a `suspend fun loadRuntimeOverride()`;
    `BotAvatar` uses `produceState(initialValue = AvatarRepository.peekCached(bot.id))`
    — the initial value is a **pure in-memory** peek (no disk I/O during composition),
    and the async load revalidates via `lastModified` + `length`.
  - `clearCache()` removed entirely (call + method); re-pushed avatars are picked up
    automatically by the mtime/length validation.
  - `ChatRepository.reloadConfig()` now skips the disk read + state update entirely
    when the external config file fingerprint (path + mtime + length, new
    `ConfigLoader.configFingerprint()`) is unchanged — `onStart()` no longer re-reads
    and re-emits config when nothing was pushed.
- **Impact**: **zero main-thread disk I/O / bitmap decode** during composition;
  **zero redundant avatar re-decodes** on `onStart()`; config reload becomes a cheap
  `stat()` when unchanged.

### F4 — `NotificationReplyReceiver` process-lifetime bug (HIGH, reliability)

- **Root cause**: `onReceive` kicked off an async coroutine and returned immediately
  without `goAsync()` — Wear OS could freeze/kill the process before the webhook
  HTTP POST completed, silently dropping direct replies.
- **Fix**: `val pendingResult = goAsync()`; the send runs via the new suspend
  `ChatRepository.sendDirectReplyAndAwait()`; `pendingResult.finish()` is called in a
  `finally` block, bounded by a 15 s `withTimeoutOrNull` around a cancellation-aware
  `join()` so the broadcast can never ANR even if the blocking HTTP call outlives the
  timeout. The notification is still dismissed immediately so the Direct Reply UI
  stops spinning.
- **Impact**: direct replies survive process-pressure scenarios; bounded at 15 s.

### F5 — Compose stability / recomposition audit (MEDIUM)

- **Fix**: `@Immutable` added to `BotConfig`, `AppConfig`, `ChatMessage`,
  `AppSettings` (`Models.kt`) and `ChatUiState` (`ChatViewModel.kt`) so
  `ScalingLazyColumn` items and the app shell skip recomposition when inputs are
  unchanged. `UserBubble` now takes the stable `onRetryMessage: (String) -> Unit`
  instead of a fresh `{ onRetryMessage(message.id) }` lambda per recomposition.
  Shapes/brushes hoisted (see Pillar 1). `parseHexColor` was already `remember`ed at
  all call sites — verified.
- **Swipe-back sensitivity check**: `SwipeToDismissBox` only reacts to edge swipes
  from the left edge; the bottom action dock is centered with 20 dp padding and no
  control sits in the edge zone — no accidental swipe-back conflict found.

### F6 — Release build had no shrinking (MEDIUM, APK size)

- **Root cause**: `isMinifyEnabled = false` — the release APK shipped every class of
  every dependency.
- **Fix**: `isMinifyEnabled = true` + `isShrinkResources = true` in
  `app/build.gradle.kts`, and `app/proguard-rules.pro` completed with keep rules for
  kotlinx.serialization serializers (`$$serializer` + `Companion.serializer()`),
  `dev.kueno.orcawear.model.**`, all manifest components (activity/service/receiver/
  tile service), `* extends TileService`, plus defensive `-dontwarn` for
  OkHttp/Okio/Conscrypt/Guava/Wear protolayout (OkHttp/Okio ship consumer rules that
  apply automatically).
- **Impact**: release APK shrinks from 24,308,802 B (23.18 MiB, unminified) to
  **2,662,180 B (2.54 MiB) — 89.0% smaller** — with `assembleRelease` (R8) passing
  cleanly and all serialization/manifest/tile classes verified present in the shrunk dex.

### F7 — Dead code removed (LOW)

- `ChatStore.getAllMessagesByBot()`, `ChatStore.hasSeenExternalId()` (unused),
  `appendIncomingIfNew()` / `incrementUnread()` / `updateLastNtfyEventTimeSec()`
  (superseded by `recordIncomingEvent`), and `AvatarRepository.clearCache()` removed;
  affected unit tests migrated to the new atomic API.

### Additional observations (accepted, documented)

- **Cold-start repository init** performs one-time config + store reads on first
  access (main thread). One-time per process start, small on watch storage; making it
  fully async would require a loading-state bootstrap across UI/service/receiver —
  accepted trade-off, flagged for future work.
- **`bridge/`**: reviewed — timeouts on all subprocess/HTTP calls, error replies
  published back to ntfy, `hmac.compare_digest` token check, body-size cap, localhost
  default bind. One low-severity observation: each webhook spawns an unbounded daemon
  thread (no concurrency cap) — acceptable for a single-user localhost bridge; noted
  for future hardening. No changes made.
- **`avatar_cola.png`**: checked — 128×128 RGBA, 25,811 bytes. Largest avatar slot is
  40 dp (≈110 px at watch density), so 128 px is right-sized; a lossless re-encode
  (PIL `optimize=True`) produced a byte-identical size, i.e. the PNG is already
  optimally compressed. **No change needed.**

---

## 3. Unit tests

| Suite | Tests | Notes |
|---|---|---|
| `ChatStoreTest` | 10 | incl. new: single-write atomic `recordIncomingEvent` (asserts exact `diskWriteCount` delta = 1), duplicate cursor-advance with 1 write / no-op with 0 writes, unread skip when visible, dedupe across restart+clear, monotonic cursor |
| `ChatRepositoryTest` | 4 (new) | `backgroundServiceRequired` pure decision helper: blank topic / OFF / ALWAYS_ON / SMART_WINDOW boundaries |
| `ConfigLoaderTest` | 8 | incl. new: config fingerprint stable-until-rewritten, `"none"` for missing files |
| `NtfyStreamTest` | 7 | unchanged |
| `WebhookClientTest` | 6 | unchanged |
| **Total** | **35** | baseline was 26; all passing |

Bridge: `python3 -m unittest discover -s bridge -v` → **45 tests, OK** (unchanged).
`bash -n scripts/push-config.sh` → OK.

---

## 4. Verification & measurable impact

Command: `JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest assembleDebug assembleRelease --rerun-tasks`
→ **BUILD SUCCESSFUL** (88 tasks executed, exit 0, **zero R8/lint warnings** — the only
notice is the pre-existing `Unable to strip libandroidx.graphics.path.so` NDK message
that also appears on the unmodified baseline). R8 keep rules verified against
`app/build/outputs/mapping/release/seeds.txt` and the release `classes.dex`:
all `dev.kueno.orcawear.model.**` classes + `$$serializer`s + Companions,
`MainActivity`, `NtfyListenerService`, `NotificationReplyReceiver`,
`OrcaWearApplication` and `tile/OrcaWearTileService` survive shrinking.

| Metric | Before | After |
|---|---|---|
| Unit tests (debug) | 26 passed | **35 passed, 0 failures** |
| Disk writes per incoming ntfy msg | up to 3 | **1** (0 for no-op duplicates) |
| Main-thread bitmap decode / disk I/O in composition | yes (`BotAvatar`) | **none** |
| FGS start/stop per voice/keyboard launch | 1 start + 1 stop | **0** |
| ntfy socket reconnects per voice/keyboard launch | 1 | **0** |
| ntfy socket reconnects per genuine fg/bg transition | 1 | **0** (stream adoption) |
| Config disk re-read per `onStart()` | always | **only when file changed** (fingerprint) |
| Avatar cache clears per `onStart()` | 1 (forced re-decode) | **0** (mtime-validated cache) |
| Direct-reply process lifetime | unprotected (no `goAsync`) | **`goAsync` + 15 s bounded finish** |
| Release minification | off | **R8 + resource shrinking on, verified clean** |
| Debug APK size | 32,139,346 B (30.65 MiB) | 32,188,498 B (30.70 MiB, +49 KB for all new motion code) |
| Release APK size (unsigned) | 24,308,802 B (23.18 MiB, unminified) | **2,662,180 B (2.54 MiB) — 89.0% smaller** |
| Infinite transitions while backgrounded | possible | **none** (gated on `isAppInForeground` + reduced motion) |

Bridge: `python3 -m unittest discover -s bridge -v` → **45 tests, OK**.
`bash -n scripts/push-config.sh` → **OK**.

---

## 5. Addendum — Tile bot avatars (circular profile photos)

The Wear OS Tile (`OrcaWearTileService.kt`) now shows a **22dp circular bot avatar**
in each pill instead of the old 9dp accent dot:

- **Uniform pre-rendered inline images** (`tile/TileAvatarRenderer.kt`): every avatar —
  runtime override PNG (`<externalFilesDir>/avatars/<botId>.png`, same path as
  `AvatarRepository`), bundled drawable (`AvatarRepository.bundledDrawableFor`), or
  the initial-badge fallback (accent-tinted circle + bold first letter, matching the
  main app's `BotAvatar`) — is rendered to a crisp anti-aliased **64×64 circular
  bitmap** with a ~1dp accent ring at 60% alpha baked in, composited onto the pill
  surface color (`0xFF141417`, shared constant so they cannot drift). Passed via
  `ResourceBuilders.InlineImageResource` with `IMAGE_FORMAT_RGB_565`
  (64×64×2 = **8 KB per bot**, Binder-safe, Wear OS 3–5 compatible; API verified
  against the Protolayout 1.2.1 AAR: `addIdToImageMapping`,
  `InlineImageResource.Builder.setData/WidthPx/HeightPx/Format`,
  `Image.Builder.setResourceId/setWidth/setHeight/setContentScaleMode` with
  `DpProp implements ImageDimension`). Baking the circle into pixels makes rendering
  identical across Wear OS versions, independent of renderer-side clipping.
- **Dynamic `resourcesVersion`** (`tile/TileResourcesVersion.kt`, pure JVM): a
  deterministic fingerprint of the top-3 bot ids + each bot's runtime avatar file
  (`exists`/`lastModified`/`length`) + bundled drawable presence, used in both
  `Tile.Builder().setResourcesVersion()` and `Resources.Builder().setVersion()` —
  Wear OS re-fetches resources whenever it changes.
- **Auto-refresh on avatar push**: `ChatRepository.reloadConfig()` now also checks a
  lightweight avatar-directory fingerprint (file name + mtime + length per file), so
  running `./scripts/push-config.sh` with new avatars triggers
  `TileService.getUpdater(...).requestUpdate(...)` when the app opens — even when
  `bots.local.json` did not change. Per-bot render failures are isolated with
  `runCatching` so one bad PNG cannot break the whole resources response.
- **Layout balance**: pill height 36→38dp (corner radius 19dp), horizontal padding
  12→10dp, avatar-to-name spacer 8dp, inter-pill spacer 7→6dp — total column height
  grows only ~4dp, staying clear of the 466×466 round-screen edges.
- **Tests**: 9 new unit tests in `TileResourcesVersionTest` (version stable when
  unchanged; changes on avatar add/modify/delete, bundled-presence change and bot-id
  change; `AvatarFileFingerprint.of` state capture; avatar-dir fingerprint
  stable/add/modify/revert + subdirectory filtering). Total **44/44 passing**;
  `testDebugUnitTest assembleDebug assembleRelease --rerun-tasks` BUILD SUCCESSFUL
  with zero warnings; release APK 2,678,564 B (2.55 MiB).
