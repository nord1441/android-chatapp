# Proactive Chat Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** When a conversation has been idle, the character speaks first from the app's background, using the conversation history (and Notion search), and does not speak again until the user replies.

**Architecture:** A 15-minute periodic WorkManager job calls a runner installed by `AppContainer`. The runner is `ProactiveTalker.run()`, which checks `ProactivePolicy` (pure rules), generates a message with the existing `ChatEngine`, appends it to the latest session as an assistant message and posts a `ReplyNotifier` notification. "Awaiting reply" = the stored `proactiveMessageId` is still the last message of the session.

**Tech Stack:** Kotlin, Room, DataStore, WorkManager 2.9.1, JUnit4 + Robolectric + kotlinx-coroutines-test.

**Spec:** `docs/superpowers/specs/2026-12-06-proactive-chat-design.md`

## Global Constraints

- Setting is off by default; idle time default is 180 minutes; quiet hours are 22:00 to 8:00 (local time zone), no message inside them.
- Never speak while the app is in the foreground, without notification permission, or while the session is awaiting a reply.
- A proactive turn saves one assistant message only. The instruction text sent to the LLM is never stored. No Notion summary is recorded for it.
- No Room schema change. No new permissions. Work period is 15 minutes (the WorkManager minimum).
- Follow the existing patterns: `BackupPullWorker` / `WorkManagerPullScheduler` (worker + scheduler), `BackupFlushHolder` (runner holder), `SettingsStore` keys with `ClassCastException` guards.
- UI strings are Japanese in `app/src/main/res/values/strings.xml`.

## Review Focus

- No session, or the latest session is soft-deleted: nothing happens, no crash.
- No character (deleted) or no LLM selection / key: nothing happens, and `proactiveMessageId` is not set.
- LLM failure or empty reply: nothing saved, nothing notified, retried at the next period.
- The user replies, then idles again: the character may speak again (the flag must clear by itself).
- The user opens the app after a proactive message and sends nothing: still awaiting, no second message.
- Quiet hours that wrap midnight (22:00 to 8:00): 23:30 and 03:00 are quiet, 08:00 and 21:59 are not.

---

### Task 1: ProactivePolicy

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/ProactivePolicy.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ProactivePolicyTest.kt`

**Interfaces:**
- Produces: `object ProactivePolicy { fun shouldSpeak(now: ZonedDateTime, lastActivityAt: Instant, idle: Duration, awaitingReply: Boolean, appInForeground: Boolean): Boolean; fun isQuietHour(now: ZonedDateTime): Boolean }`, constants `QUIET_START = LocalTime.of(22, 0)`, `QUIET_END = LocalTime.of(8, 0)`.

- [ ] **Step 1: Write the failing tests** in `ProactivePolicyTest` (plain JUnit, fixed `ZonedDateTime` in `Asia/Tokyo`):
  - `speaksWhenIdleLongEnough`: now 14:00, last activity 10:00, idle 3 h, not awaiting, background -> true.
  - `silentBeforeIdleTime`: last activity 12:00, idle 3 h -> false. Exactly 3 h later -> true.
  - `silentWhileAwaitingReply` and `silentInForeground`: -> false.
  - `quietHoursWrapMidnight`: `isQuietHour` true at 23:30, 03:00, 22:00, 07:59; false at 08:00, 21:59.
  - `silentInQuietHours`: now 23:30, long idle -> false.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ProactivePolicyTest'`. Expected: FAIL (unresolved reference).
- [ ] **Step 3: Implement `ProactivePolicy`** per the interface above. `shouldSpeak` is the conjunction of the four rules (idle >= `idle`, not quiet, not awaiting, not foreground).
- [ ] **Step 4: Run the same command.** Expected: PASS.
- [ ] **Step 5: Commit** `feat: add proactive chat policy`.

### Task 2: Settings for proactive chat

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/SettingsStore.kt` (after `setDelayedReplyEnabled`; keys in the private companion)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/data/SettingsStoreTest.kt` (follow its existing setup)

**Interfaces:**
- Produces on `SettingsStore`:
  - `val proactiveEnabled: Flow<Boolean>` (default false), `suspend fun setProactiveEnabled(on: Boolean)`
  - `val proactiveIdleMinutes: Flow<Int>` (default 180, clamped to `ProactiveIdle.MIN..ProactiveIdle.MAX`), `suspend fun setProactiveIdleMinutes(v: Int)`
  - `val proactiveMessageId: Flow<Long?>` (default null), `suspend fun setProactiveMessageId(id: Long?)` (null removes the key)
  - `object ProactiveIdle { const val MIN = 30; const val MAX = 1440; const val DEFAULT = 180; fun clamp(v: Int): Int }` in the same file, like `VoiceRange`.
- Keys: `proactive.enabled`, `proactive.idleMinutes`, `proactive.messageId`.

- [ ] **Step 1: Write failing tests**: `proactiveDefaults` (false, 180, null), `proactiveRoundTrip` (set each, read back), `proactiveIdleIsClamped` (10 -> 30, 5000 -> 1440), `proactiveMessageIdCanBeCleared`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*SettingsStoreTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the members above, with `try { ... } catch (_: ClassCastException)` fallbacks to the defaults like the neighbouring flows.
- [ ] **Step 4: Run the same command.** Expected: PASS.
- [ ] **Step 5: Commit** `feat: add proactive chat settings`.

### Task 3: ProactiveTalker

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/ProactiveTalker.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ProactiveTalkerTest.kt` (Robolectric, in-memory `AppDatabase` like `ChatRepositoryTest`)

**Interfaces:**
- Consumes: `SettingsStore` (Task 2), `ProactivePolicy` (Task 1), `ChatRepository` (`observeSessions`, `messagesOf`, `toHistory`, `append`), `CharacterRepository.get(id)`, `TurnRegistry.isBusy`, `ChatTurnSource` (in `ui/ChatViewModel.kt`, `send(character, history, userText, model, userImages): Flow<ChatEvent>`).
- Produces:
  ```kotlin
  class ProactiveTalker(
      private val settings: SettingsStore,
      private val chats: ChatRepository,
      private val characters: CharacterRepository,
      private val turns: TurnRegistry,
      private val engine: (LlmSelection) -> ChatTurnSource?, // null = no usable client (no key)
      private val appInForeground: suspend () -> Boolean,
      private val notify: (String) -> Unit,
      private val clock: Clock,
      private val zone: () -> ZoneId = { ZoneId.systemDefault() },
  ) { suspend fun run(): Boolean /* true = a message was sent */ }
  companion object { const val INSTRUCTION: String }
  ```

`run()` order (return false at the first failed check): `proactiveEnabled`; `llmSelection` and `engine(sel)` non-null; `appInForeground()` false; latest session = first of `chats.observeSessions().first()` (already excludes deleted ones); `!turns.isBusy(id)`; awaiting = `settings.proactiveMessageId.first() == chats.messagesOf(id).lastOrNull()?.id`; `ProactivePolicy.shouldSpeak(...)` with `proactiveIdleMinutes`; `characters.get(session.characterId)` non-null. Then collect `engine.send(character, chats.toHistory(id, imagesAllowed = false), INSTRUCTION, sel.model, emptyList())`; the stored `llmLabel` is `"${sel.provider.name}:${sel.model}"`; on `ChatEvent.TurnComplete` with non-blank text: `chats.append(id, "assistant", text, emotion, clock.instant(), label)`, `settings.setProactiveMessageId(chats.messagesOf(id).last().id)`, `notify(text)`, return true. `Failed` or blank text: return false with nothing saved. Rethrow `CancellationException`; wrap the engine collection so other exceptions return false. `INSTRUCTION` (Japanese, fixed copy): `しばらく会話がありません。これまでの会話の内容を踏まえて、キャラクターとして自然に、短く話しかけてください。前の話題の続きでも、気になったことを聞くのでも構いません。`

- [ ] **Step 1: Write failing tests** with a fake `ChatTurnSource` that records its arguments and emits `EmotionDetected` + `Text` + `TurnComplete`, a fixed `Clock`, and a session whose last activity is 4 h before `clock` (daytime in the test zone):
  - `speaksAfterIdle`: returns true; the session's last message is an assistant message with the text and `llmLabel`; `proactiveMessageId` equals its id; `notify` called once with the text; the fake received `INSTRUCTION` as `userText` and the stored history; the instruction is not among stored messages.
  - `doesNotSpeakTwiceUntilUserReplies`: second `run()` returns false; after `chats.append(id, "user", ...)` and advancing the clock another 4 h, `run()` returns true again.
  - `doesNotSpeakWhenDisabled`, `whenForeground`, `whenIdleTooShort`, `inQuietHours`, `whenSessionBusy` (`turns.begin(id)`), `whenNoSession`, `whenCharacterMissing`, `whenNoEngine`: false, nothing saved, `notify` not called, `proactiveMessageId` unchanged.
  - `failureSavesNothing`: fake emits `Failed`; returns false; no new message; no notification; flag unchanged.
  - `blankReplySavesNothing`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ProactiveTalkerTest'`. Expected: FAIL.
- [ ] **Step 3: Implement `ProactiveTalker`** as specified.
- [ ] **Step 4: Run the same command.** Expected: PASS.
- [ ] **Step 5: Commit** `feat: add proactive talker`.

### Task 4: Worker, scheduler and container wiring

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/ProactiveWorker.kt` (holds `object ProactiveHolder { @Volatile var runner: (suspend () -> Unit)? }`, `class ProactiveWorker`, `interface ProactiveScheduler { fun enable(); fun disable() }`, `class WorkManagerProactiveScheduler(context)`)
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/AppContainer.kt` (constructor param `proactiveSchedulerFactory: (Context) -> ProactiveScheduler = { WorkManagerProactiveScheduler(it) }` next to `pullSchedulerFactory`; a lazy `ProactiveTalker`; wiring in `start()`)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ProactiveSchedulerTest.kt` and an addition to `AppContainerTest.kt`

**Interfaces:**
- Consumes: `ProactiveTalker` (Task 3), `SettingsStore.proactiveEnabled` (Task 2).
- Produces: `ProactiveWorker` (always `Result.success()`, like `BackupPullWorker`, so a failure waits for the next period); `WorkManagerProactiveScheduler.UNIQUE_NAME = "proactive-chat"`, `PERIOD_MINUTES = 15L`, `ExistingPeriodicWorkPolicy.KEEP`, network constraint `CONNECTED`.

Wiring in `AppContainer`:
- Talker `engine = { sel -> registry.client(sel)?.let { c -> ChatTurnSource(ChatEngine({ c }, llmToolHost, ChatDeps.HISTORY_TURNS, ::memoryDatabaseId)::send) } }`; `appInForeground = { foreground.first() }`; `notify = ReplyNotifier(appContext)::replyArrived`; `turns = turnRegistry`.
- In `start()`: `ProactiveHolder.runner = { awaitLoaded(); proactiveTalker.run() }` next to the other holders, and `appScope.launch { quietly { settings.proactiveEnabled.collect { on -> if (on) proactiveScheduler.enable() else proactiveScheduler.disable() } } }`.

- [ ] **Step 1: Write failing tests**: `ProactiveWorker` returns success when `ProactiveHolder.runner` is null, when it throws, and when it completes (use `TestListenableWorkerBuilder`, as the existing worker tests do). In `AppContainerTest`, with a fake `ProactiveScheduler` injected through the factory: after `start()`, setting `proactiveEnabled` true calls `enable()`, false calls `disable()`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*ProactiveSchedulerTest' --tests '*AppContainerTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the worker, holder and scheduler (copy the shape of `BackupPullWorker` / `WorkManagerPullScheduler`), then the container wiring above.
- [ ] **Step 4: Run the same command.** Expected: PASS.
- [ ] **Step 5: Commit** `feat: schedule proactive chat in the background`.

### Task 5: Settings UI

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/SettingsHomeContent.kt` (new params `proactiveEnabled: Boolean = false`, `onProactiveChange: (Boolean) -> Unit = {}`, `proactiveIdleMinutes: Int = ProactiveIdle.DEFAULT`, `onProactiveIdleChange: (Int) -> Unit = {}`; a switch row after the delayed-reply row, same style; when on, a slider row with `valueRange = ProactiveIdle.MIN..ProactiveIdle.MAX` in 30-minute steps)
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/SettingsHomeScreen.kt` (collect the two flows, write through `container.appScope.launch { container.settings.setProactive... }`)
- Modify: `app/src/main/res/values/strings.xml`: `settings_proactive` = `しばらく会話がないとき、キャラクターから話しかける`, `settings_proactive_idle` = `無操作の時間: %1$s`, and `settings_proactive_note` = `会話の履歴をLLMに送って話題を作ります。22時から8時は送りません。`
- Test: the existing Compose/Robolectric test for `SettingsHomeContent` if one exists (search `SettingsHomeContent` in `app/src/test`); otherwise a new `SettingsHomeContentProactiveTest` in `ui/settings`.

**Interfaces:**
- Consumes: `SettingsStore` members and `ProactiveIdle` (Task 2).

- [ ] **Step 1: Write the failing UI test**: with `proactiveEnabled = false` the slider is not shown; clicking the switch calls `onProactiveChange(true)`; with `proactiveEnabled = true` the slider and the note are shown.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*SettingsHomeContent*'`. Expected: FAIL.
- [ ] **Step 3: Implement** the rows, the screen wiring and the strings. Show the idle time as hours and minutes (`3時間`, `1時間30分`).
- [ ] **Step 4: Run the same command, then the full suite** `./gradlew :app:testDebugUnitTest`. Expected: PASS.
- [ ] **Step 5: Update `README.md`** (feature list line and the privacy section: with the setting on, the history is sent to the LLM provider in the background) and add a device check to `docs/superpowers/manual-checks.md`: set idle time to 30 minutes, close the app, wait, confirm one notification; confirm no second one; reply, wait, confirm a new one. **Commit** `feat: settings for proactive chat`.
