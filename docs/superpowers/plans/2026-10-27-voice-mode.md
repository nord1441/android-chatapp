# 音声会話モード Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 設定でオンにすると、アプリを新しく開いた直後から、声だけでキャラクターと連続会話できる(「どうぞ」で送信、「以上」で終了、返事は読み上げ)。

**Architecture:** 純粋な状態機械 `VoiceConversation`(音声入力・読み上げ・合図・チャットを interface で受ける)をテスト主体で作り、Android 標準の SpeechRecognizer / TextToSpeech / ToneGenerator を薄いアダプタで包む。`ChatViewModel` は既存の `send` を使い、ターン完了を通知する流れだけを足す。`MainActivity` から `VoiceViewModel` 経由で起動する。

**Tech Stack:** Kotlin, Jetpack Compose, DataStore, coroutines (`kotlinx-coroutines-test` の仮想時間), JUnit4 + Robolectric。minSdk 29。

**Spec:** `docs/superpowers/specs/2026-10-27-voice-mode-design.md`

## Global Constraints

- 合言葉は「どうぞ」(送信)と「以上」(終了)。認識結果の末尾(前後の空白・句読点を除く)で成立。単独でも文末でも可。合言葉は送信文面に含めない。文中は通常の言葉。
- 無音では送信しない。聞き取り中に発話が1分(60_000 ms)なければ自動終了。
- 返事の読み上げ中はマイクを止め、読み上げ完了後に聞き取りを再開する。読み上げるのは最終的な返事だけ。割り込みなし。
- 電子音の合図は3か所: 聞き取り開始、「どうぞ」で送信、会話終了(「以上」または自動終了)。
- 設定スイッチの既定はオフ。モードはアプリを新しく起動したときだけ開始(回転・再生成では再開しない。開いているアプリを再度起動した場合は最初から始め直す)。
- 音声認識は日本語 `ja-JP`、読み上げは端末標準 TextToSpeech(日本語)。RECORD_AUDIO 権限、拒否時は通常モードで案内。
- 既存のパッケージ `uk.nordtek.characterchat`、Compose、minSdk 29 に合わせる。バックグラウンド実行の仕組みは作らない(画面が点いている前提)。
- ターンのエラー・時間切れは、短く音声で知らせて終了。

## Review Focus

- 認識結果が空文字・空白のみで繰り返し返る(無音)。ビジーループにならず、60秒で自動終了する。
- 「どうぞ」を、貯めた文が空の状態で言う。何も送らず、聞き取りを続ける。
- 「お願いします以上」のように文末が「以上」で、前に未送信の文がある。未送信の文は捨てて終了する。
- 返事が空文字のターン。読み上げず、聞き取りに戻る。
- 送信しようとした時点で `ChatViewModel` が busy(手入力の送信中など)。貯めた文を保持して聞き取りを続ける。
- ホームボタンや電話着信で画面が離れる。マイクを解放し、モードを終了する(回転では終了しない)。
- 音声認識が使えない・日本語音声合成がない・権限拒否。通常モードで起動し、短い案内を出す。

---

## File Structure

- Create `app/src/main/kotlin/uk/nordtek/characterchat/voice/VoiceKeywords.kt` — 合言葉の判定(純粋関数)。
- Create `.../voice/VoiceConversation.kt` — 状態機械と interface(`SpeechInput`, `SpeechOutput`, `Cues`, `VoiceChatPort`)。
- Create `.../voice/AndroidSpeechInput.kt`, `AndroidSpeechOutput.kt`, `ToneCues.kt` — Android アダプタ。
- Create `.../voice/VoiceViewModel.kt` — Activity 回転をまたいで会話を保持。
- Modify `.../data/SettingsStore.kt` — `voiceModeEnabled`。
- Modify `.../ui/settings/SettingsHomeContent.kt` と呼び出し側 — スイッチ行。
- Modify `.../ui/ChatViewModel.kt` — 返事の通知 `voiceReplies`。
- Modify `.../MainActivity.kt`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/values/strings.xml`(文字列ファイルの実際の場所は実装時に確認)。
- Tests: `app/src/test/kotlin/uk/nordtek/characterchat/voice/VoiceKeywordsTest.kt`, `VoiceConversationTest.kt`、`data/SettingsStoreTest.kt` と `ui/ChatViewModelTest.kt` と `ui/settings/SettingsHomeContentTest.kt` に追記。

テスト実行は、リポジトリ直下の Gradle ラッパーで `./gradlew :app:testDebugUnitTest --tests '<クラス名>'` を使う(ラッパーの有無とコマンドは実装開始時に確認する)。

---

### Task 1: 合言葉の判定

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/voice/VoiceKeywords.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/voice/VoiceKeywordsTest.kt`

**Interfaces:**
- Produces: `enum class VoiceKeyword { SEND, END }`、`data class ParsedUtterance(val text: String, val keyword: VoiceKeyword?)`、`fun parseUtterance(raw: String): ParsedUtterance`(`text` は合言葉を除き前後の空白・句読点を除いたもの)。

- [ ] **Step 1: 失敗するテストを書く** — `VoiceKeywordsTest` に次のケースを assert する。
  - `"どうぞ"` → `ParsedUtterance("", SEND)`、`"どうぞ。"`、`" どうぞ "`、`"ドウゾ"` も SEND。
  - `"お願いします、どうぞ"` → `ParsedUtterance("お願いします", SEND)`。
  - `"以上"` → `ParsedUtterance("", END)`、`"お願いします以上"` → `ParsedUtterance("お願いします", END)`。
  - `"どうぞよろしく"` → `ParsedUtterance("どうぞよろしく", null)`(文中・文頭は通常の言葉)。
  - `"以上です"` → keyword なし。`""` と `"   "` → `ParsedUtterance("", null)`。
- [ ] **Step 2: 実行して失敗を確認する** — `--tests 'uk.nordtek.characterchat.voice.VoiceKeywordsTest'`、Expected: コンパイルエラー(未定義)。
- [ ] **Step 3: `parseUtterance` を実装する** — 末尾の空白と `。、．，！？!?.,` を落としてから末尾が「どうぞ」「ドウゾ」「以上」かを見て、あれば取り除き、残りも前後の空白・句読点を落とす。
- [ ] **Step 4: テストが通ることを確認する** — Expected: PASS。
- [ ] **Step 5: Commit** — `feat(voice): parse trailing どうぞ / 以上 keywords`

---

### Task 2: 設定フラグとスイッチ

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/SettingsStore.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/SettingsHomeContent.kt` と、その呼び出し側(`SettingsHomeScreen.kt` ほか、`SettingsHomeContent(` を grep して全て)
- Modify: 文字列リソース(`settings_item_background` が定義されている `strings.xml`)
- Test: `data/SettingsStoreTest.kt`, `ui/settings/SettingsHomeContentTest.kt`

**Interfaces:**
- Produces: `SettingsStore.voiceModeEnabled: Flow<Boolean>`(未設定・型違いは false)、`suspend fun SettingsStore.setVoiceModeEnabled(enabled: Boolean)`、`SettingsHomeContent` に引数 `voiceModeEnabled: Boolean = false` と `onVoiceModeChange: (Boolean) -> Unit = {}` を追加(既存の呼び出しとテストを壊さない既定値)。

- [ ] **Step 1: 失敗するテストを書く** — `SettingsStoreTest` に、既定が false、`setVoiceModeEnabled(true)` 後に true になるテストを追加(既存の `onboardingDone` のテストと同じ書き方)。`SettingsHomeContentTest` に、スイッチ行(文言「起動時に音声会話モードで始める」)をタップすると `onVoiceModeChange(true)` が呼ばれるテストを追加。
- [ ] **Step 2: 実行して失敗を確認する** — Expected: コンパイルエラーまたは FAIL。
- [ ] **Step 3: 実装する** — `SettingsStore` に `booleanPreferencesKey("voice.enabled")` を足し、`onboardingDone` と同じ ClassCastException 対策で読む。`SettingsHomeContent` の先頭付近に `Switch` 付きの行(56dp 以上の高さ、既存の行と同じ見た目、行全体をタップ可能に)を追加。呼び出し側は `container.settings` の値を `collectAsStateWithLifecycle` で読み、変更時に `container.appScope.launch { settings.setVoiceModeEnabled(it) }` で書く。
- [ ] **Step 4: テストが通ることを確認する** — Expected: PASS(既存の設定画面テストも通ること)。
- [ ] **Step 5: Commit** — `feat(settings): voice mode switch`

---

### Task 3: ChatViewModel のターン完了通知

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/ChatViewModel.kt`(`complete` 334 行付近、`fail` 378 行付近)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/ChatViewModelTest.kt`

**Interfaces:**
- Produces: `sealed interface VoiceReply { data class Reply(val text: String) : VoiceReply; data object Failed : VoiceReply }`、`ChatViewModel.voiceReplies: SharedFlow<VoiceReply>`(`extraBufferCapacity = 1`)。画面が追っている(`activeTurn === turn`)ターンが終わったときだけ流す。空の返事も `Reply("")` として流す。

- [ ] **Step 1: 失敗するテストを書く** — `ChatViewModelTest` の既存の作り方(fake の `ChatTurnSource` など)に従い、次のテストを追加する。
  - 正常終了のターンで `voiceReplies` が `Reply(<assistantText>)` を1回流す。
  - `ChatEvent.Failed` で終わるターンで `Failed` を流す。
  - 時間切れ(terminal なし)で終わるターンで `Failed` を流す。
  - セッション切替で画面から切り離されたターンは何も流さない。
- [ ] **Step 2: 実行して失敗を確認する** — Expected: コンパイルエラー。
- [ ] **Step 3: 実装する** — `complete` では「`activeTurn !== turn` の早期 return の後」で `Reply(reply)` を emit、`fail` では `Failed` を emit。`runTurn` の `terminal` が null で `activeTurn === turn` の経路も `fail` を通るので追加の処理は不要か、実装時に確認する。
- [ ] **Step 4: テストが通ることを確認する** — Expected: PASS(既存の `ChatViewModelTest` 全体も通ること)。
- [ ] **Step 5: Commit** — `feat(chat): expose turn replies for voice mode`

---

### Task 4: VoiceConversation 状態機械

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/voice/VoiceConversation.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/voice/VoiceConversationTest.kt`

**Interfaces:**
- Consumes: Task 1 の `parseUtterance`、`ParsedUtterance`、`VoiceKeyword`。Task 3 の `VoiceReply`。
- Produces（すべて同じファイル）:
  - `sealed interface SpeechEvent { data class Result(val text: String); data object NoSpeech; data object Failed }`
  - `interface SpeechInput { fun start(onEvent: (SpeechEvent) -> Unit); fun stop() }`(`start` は聞き取りを開始し、イベントを1回返すごとに自動で次の聞き取りを始める。`stop` で止める)
  - `interface SpeechOutput { fun speak(text: String, onDone: () -> Unit); fun stop() }`(失敗時も `onDone` を呼ぶ)
  - `enum class Cue { START, SENT, END }`、`fun interface Cues { fun play(cue: Cue) }`
  - `interface VoiceChatPort { fun trySend(text: String): Boolean; val replies: Flow<VoiceReply> }`
  - `enum class VoiceEnd { KEYWORD, IDLE, ERROR }`
  - `class VoiceConversation(scope: CoroutineScope, input: SpeechInput, output: SpeechOutput, cues: Cues, chat: VoiceChatPort, onEnded: (VoiceEnd) -> Unit, idleTimeoutMs: Long = 60_000)`、メソッド `fun start()`、`fun stop()`(外部からの終了。`onEnded` は呼ばない)。

- [ ] **Step 1: 失敗するテストを書く** — fake の `SpeechInput`/`SpeechOutput`/`Cues`/`VoiceChatPort` と `runTest`(仮想時間)で次を assert する。名前は `<動作>` を日本語でも英語でもよいが、1テスト1挙動にする。
  - `start()` で `Cue.START` が鳴り、入力が開始される。
  - `Result("今日は寒いね")` の後に `Result("どうぞ")` → `trySend("今日は寒いね")` が呼ばれ、`Cue.SENT` が鳴り、入力が止まる。
  - 複数の `Result` は改行ではなく連結して1通で送る(例 `"今日は"` + `"寒いね、どうぞ"` → `"今日は寒いね"`)。
  - 貯めた文が空の状態の `Result("どうぞ")` → `trySend` は呼ばれず、聞き取りは続く。
  - `trySend` が false を返したら、貯めた文は保持され、聞き取りは続く(次の「どうぞ」で再試行される)。
  - 返信 `Reply("こんにちは")` → `output.speak("こんにちは", …)` が呼ばれ、`onDone` の後に入力が再開し `Cue.START` は鳴らさない(再開時は鳴らさない)。
  - `Reply("")` → 読み上げず、入力が再開する。
  - `VoiceReply.Failed` → `Cue.END` が鳴り、`onEnded(ERROR)`。
  - `Result("以上")` → `Cue.END`、`onEnded(KEYWORD)`。`Result("お願いします以上")` も同じで、貯めた文は送られない。
  - 聞き取り中に発話なしで 60_000 ms 進むと `Cue.END`、`onEnded(IDLE)`。`NoSpeech` や空の `Result` ではタイマーはリセットされない。空でない `Result` でリセットされる。
  - 返信待ち・読み上げ中は idle タイマーが動かない(300秒進めても終了しない)。
  - `stop()` は入力と出力を止め、`onEnded` を呼ばない。終了後に来たイベントは無視される。
  - `SpeechEvent.Failed` → `Cue.END`、`onEnded(ERROR)`。
- [ ] **Step 2: 実行して失敗を確認する** — Expected: コンパイルエラー。
- [ ] **Step 3: 実装する** — 状態は `LISTENING / WAITING_REPLY / SPEAKING / ENDED`。`LISTENING` に入るたび idle タイマー(`scope.launch { delay(idleTimeoutMs); end(IDLE) }`)を張り、空でない `Result` で張り直し、`LISTENING` を出るときに取り消す。`replies` は `start()` で collect し、`WAITING_REPLY` のときだけ処理する。終了処理は一箇所(`end`)にまとめ、冪等にする。
- [ ] **Step 4: テストが通ることを確認する** — Expected: PASS。
- [ ] **Step 5: Commit** — `feat(voice): conversation state machine`

---

### Task 5: Android アダプタとマニフェスト

**Files:**
- Create: `.../voice/AndroidSpeechInput.kt`, `.../voice/AndroidSpeechOutput.kt`, `.../voice/ToneCues.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/voice/VoiceAdaptersTest.kt`(Robolectric で作れる範囲のみ)

**Interfaces:**
- Consumes: Task 4 の `SpeechInput`/`SpeechOutput`/`Cues`/`Cue`/`SpeechEvent`。
- Produces:
  - `class AndroidSpeechInput(context: Context) : SpeechInput`、`companion fun isAvailable(context: Context): Boolean`(`SpeechRecognizer.isRecognitionAvailable`)。
  - `class AndroidSpeechOutput(context: Context) : SpeechOutput`、`suspend fun awaitReady(): Boolean`(TextToSpeech 初期化と `Locale.JAPANESE` 対応を確認)、`fun shutdown()`。
  - `class ToneCues : Cues`、`fun release()`。

- [ ] **Step 1: 失敗するテストを書く** — Manifest に `RECORD_AUDIO` があること(`PackageManager.getPackageInfo(..., GET_PERMISSIONS)` のリスト)と、`ToneCues` が3種の `Cue` を例外なく再生できることをテストする。SpeechRecognizer / TextToSpeech の中身は実機でしか確かめられないため、ここではテストしない(手動確認を Task 6 に置く)。
- [ ] **Step 2: 実行して失敗を確認する** — Expected: FAIL / コンパイルエラー。
- [ ] **Step 3: 実装する**
  - Manifest: `<uses-permission android:name="android.permission.RECORD_AUDIO"/>`、`<queries>` に `android.speech.RecognitionService` と `android.intent.action.TTS_SERVICE` の intent(Android 11 以降のパッケージ可視性のため)。
  - `AndroidSpeechInput`: メインスレッドで `SpeechRecognizer` を作り、`ACTION_RECOGNIZE_SPEECH`・`LANGUAGE_MODEL_FREE_FORM`・`ja-JP`・部分結果なし。結果は `Result(最良の候補)`、`ERROR_NO_MATCH`/`ERROR_SPEECH_TIMEOUT` は `NoSpeech`、他のエラーは `Failed`。イベントを返したら短い遅延(300ms 程度)の後に自動で再開(ビジーループ防止)。開始時に通知音のストリームをミュートし、停止時に戻す(最善努力。失敗しても動作は続ける)。
  - `AndroidSpeechOutput`: `UtteranceProgressListener` の `onDone`/`onError` で `onDone` コールバックを呼ぶ。長い返事は `TextToSpeech.getMaxSpeechInputLength` で分割して順に読む。
  - `ToneCues`: `ToneGenerator`(`STREAM_MUSIC`)で START=短い1音、SENT=短い2音、END=長めの下降2音。
- [ ] **Step 4: テストが通ることを確認する** — Expected: PASS。実機での音の確認は Task 6。
- [ ] **Step 5: Commit** — `feat(voice): Android recognizer, TTS and tone adapters`

---

### Task 6: 起動と Activity への配線

**Files:**
- Create: `.../voice/VoiceViewModel.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/MainActivity.kt`
- Modify: 文字列リソース(権限拒否・非対応の案内文)
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/voice/VoiceViewModelTest.kt`

**Interfaces:**
- Consumes: Task 2 `SettingsStore.voiceModeEnabled`、Task 3 `ChatViewModel.voiceReplies` と `uiState.busy` と `send`、Task 4 `VoiceConversation`、Task 5 のアダプタ。
- Produces: `class VoiceViewModel(...) : ViewModel()` — `fun begin()`(会話を最初から始め直す。すでに動いていれば一度止めてから)、`fun end()`、`val active: StateFlow<Boolean>`、`val notice: SharedFlow<Int>`(`@StringRes`。非対応・初期化失敗の案内)。`begin()` は認識・TTS が使えない場合に `notice` を流して開始しない。

- [ ] **Step 1: 失敗するテストを書く** — `VoiceViewModel` に fake の可用性チェックとファクトリを注入できる形にし、次を assert する。
  - スイッチがオフなら `begin()` を呼んでも開始しない。
  - 認識が使えない / 読み上げが準備できないとき、`notice` が流れ、開始しない。
  - 開始中に `begin()` をもう一度呼ぶと、止めてから最初からやり直す。
  - `ViewModel.onCleared` で会話を止める。
  - `trySend` は `chat.uiState.value.busy` が true なら false を返し、`send` を呼ばない。
- [ ] **Step 2: 実行して失敗を確認する** — Expected: コンパイルエラー。
- [ ] **Step 3: 実装する**
  - `VoiceViewModel` が `VoiceConversation` を保持し、`onEnded` で `active=false` にしてアダプタを解放する。
  - `MainActivity`: `savedInstanceState == null` の `onCreate`(新しい起動)と、`onNewIntent` の `ACTION_MAIN` 起動の両方で、`RECORD_AUDIO` が許可済みなら `begin()`、未許可なら `ActivityResultContracts.RequestPermission` を出して、許可されたら `begin()`、拒否されたら案内を Toast で出して通常モード。OAuth のリダイレクト(`ACTION_VIEW`)では始めない。`onStop` で `!isChangingConfigurations` なら `end()`(回転では終了しない)。
  - 案内文: 権限なし「マイクの許可がないため、音声会話を始められません」、非対応「この端末では音声会話を使えません」。
- [ ] **Step 4: テストが通ることを確認する** — `./gradlew :app:testDebugUnitTest` 全体を実行。Expected: すべて PASS(既存の `AppRootTest` を含む)。
- [ ] **Step 5: 実機で手動確認する** — スイッチをオンにして、アプリを終了し、「OK Google、○○を開いて」で起動。開始音 → 「こんにちは、どうぞ」→ 送信音 → 返事の読み上げ → 再び聞き取り → 「以上」→ 終了音、を確認する。何も話さず1分で終了音が鳴ること、ホームボタンでマイクが解放されることも確認する。結果をコミットメッセージではなくユーザーへの報告に書く。
- [ ] **Step 6: Commit** — `feat(voice): start voice mode on fresh launch`

---

## Self-Review

- **Spec coverage:** スイッチ(Task 2)、末尾合言葉(1)、無音で送信しない・どうぞ送信・以上終了・連続会話・1分終了・合図・読み上げ中のマイク停止(4)、最終返事のみ読み上げ・エラーで終了(3, 4)、アダプタと権限(5)、新規起動のみ開始・回転で再開しない・非対応時の案内・既存セッションルール(6、`send` を使うため)。漏れなし。
- **型の一貫性:** `VoiceReply`(Task 3)を Task 4 の `VoiceChatPort.replies` と Task 6 が使う。`SpeechEvent`/`Cue`/`VoiceEnd` は Task 4 で定義し Task 5, 6 が使う。
- **未確認の前提:** Gradle ラッパーの場所と実行コマンド、文字列リソースの実際のパス、`SettingsHomeContent` の呼び出し側のファイル名、`ChatViewModelTest` の fake の作り方は、環境の都合で未確認。実装開始時に最初に確認する。
