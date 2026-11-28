# 読み上げの声の選択 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 端末の音声合成エンジンと日本語の声をアプリ内で選び、試し聞きと音声会話に反映する。

**Architecture:** 選択は `VoiceChoice`(エンジンのパッケージ名と声の名前、null=端末の既定)として `SettingsStore` に保存する。一覧の絞り込みと「既定に戻る」判断は純粋な関数に置き、`AndroidSpeechOutput` がそれを使って接続する。設定画面は状態を持たない Compose に選択欄を足し、`VoiceSettingsScreen` が配線する。

**Tech Stack:** Kotlin, Jetpack Compose (Material3), DataStore Preferences, Android TextToSpeech, JUnit4 + Robolectric 4.13

**Spec:** `docs/superpowers/specs/2026-11-28-voice-selection-design.md`

パスの省略: `S` = `app/src/main/kotlin/uk/nordtek/characterchat`、`T` = `app/src/test/kotlin/uk/nordtek/characterchat`

## Global Constraints

- minSdk 29。依存ライブラリは追加しない。
- 初期状態は端末の既定のエンジンと声(今と同じ動き)。
- 一覧は、日本語で、ネットワーク接続が不要で、データがインストール済みの声だけ。名前順。声の名前はそのまま表示する。
- 性別の表示や判定、Type-A/B などの独自の名前は付けない。
- 保存した選択が使えなくても保存値は消さず、読み上げは既定で続ける。
- 画面の文言: 項目名「声」、選択欄「エンジン」「声」、先頭の選択肢「端末の既定」。
- コミットは `main` ではなく `feat/voice-selection` ブランチに行う。

## Review Focus

1. 保存したエンジンがインストールされているのに初期化に失敗する → 既定で読み上げる(Task 2)。
2. エンジンが声の一覧に null を返す → 落ちずに「端末の既定」だけになる(Task 2)。
3. 保存した声が後からネットワーク必須や未インストールになる → その声は使わず、エンジンの既定の声にする(Task 2)。
4. 保存したエンジンが使えない状態で声を選ぶ → 画面に出ているエンジン(既定)との組で保存する(Task 3)。
5. エンジンを素早く切り替える → 前のエンジンの声の一覧が残らない(Task 3、実機確認)。

---

### Task 1: 選択の保存

**Files:**
- Modify: `S/data/SettingsStore.kt`
- Test: `T/data/SettingsStoreTest.kt`

**Interfaces:**
- Produces: `data class VoiceChoice(val engine: String? = null, val voice: String? = null)`、`SettingsStore.voiceChoice: Flow<VoiceChoice>`、`suspend fun setVoiceChoice(choice: VoiceChoice)`

- [ ] **Step 1: ブランチを作る** — `git switch -c feat/voice-selection`(未コミットの spec と plan も一緒に移る)

- [ ] **Step 2: 失敗するテストを書く**

```kotlin
@Test fun voiceChoiceDefaultsToDeviceDefaultAndPersists() = runBlocking {
    assertEquals(VoiceChoice(), store.voiceChoice.first())
    store.setVoiceChoice(VoiceChoice("com.example.tts", "ja-voice-1"))
    assertEquals(VoiceChoice("com.example.tts", "ja-voice-1"), store.voiceChoice.first())
    store.setVoiceChoice(VoiceChoice("com.example.other"))
    assertEquals(VoiceChoice("com.example.other", null), store.voiceChoice.first())
    store.setVoiceChoice(VoiceChoice())
    assertEquals(VoiceChoice(), store.voiceChoice.first())
}

@Test fun wronglyTypedVoiceChoiceReadsAsDefault() = runBlocking {
    ds.edit { it[intPreferencesKey("voice.engine")] = 1; it[intPreferencesKey("voice.name")] = 2 }
    assertEquals(VoiceChoice(), store.voiceChoice.first())
}
```

- [ ] **Step 3: 失敗を確認** — `./gradlew :app:testDebugUnitTest --tests '*SettingsStoreTest'` → コンパイルエラー(`VoiceChoice` がない)

- [ ] **Step 4: 実装** — キーは `voice.engine` と `voice.name`。null の項目はキーを削除し、2つのキーは1回の `ds.edit` で書く。型違いは項目ごとに null にする。

- [ ] **Step 5: 成功を確認** — Step 3 のコマンド → BUILD SUCCESSFUL

- [ ] **Step 6: コミット** — spec と plan も含めて `feat(settings): store the chosen speech engine and voice`

### Task 2: 読み上げへの反映

**Files:**
- Create: `S/voice/VoiceCatalog.kt`
- Modify: `S/voice/AndroidSpeechOutput.kt`、`S/voice/VoiceViewModel.kt`(`AndroidVoicePartsFactory.create`)
- Test: `T/voice/VoiceCatalogTest.kt`(新規、`@RunWith(RobolectricTestRunner::class)`)

**Interfaces:**
- Consumes: `VoiceChoice`、`SettingsStore.voiceChoice`
- Produces(`VoiceCatalog.kt`):
  - `data class TtsEngine(val packageName: String, val label: String)`
  - `fun installedTtsEngines(context: Context): List<TtsEngine>` — `PackageManager.queryIntentServices` で `TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE` を調べる(manifest の `<queries>` は宣言済み)。label 順。
  - `internal fun usableJapaneseVoices(voices: Collection<Voice>?): List<Voice>`
  - `internal fun connectionAttempts(saved: VoiceChoice, installed: Set<String>): List<VoiceChoice>`
- Produces(`AndroidSpeechOutput`):
  - コンストラクタ `(context, pitch: Float = 1f, rate: Float = 1f, choice: VoiceChoice = VoiceChoice(), installed: Set<String> = installedTtsEngines(context).map { it.packageName }.toSet())`
  - `val connectedEngine: String?` — 接続に使ったエンジン指定(null=既定)。`awaitReady()` が true の後に有効。
  - `fun voiceNames(): List<String>` — 接続中のエンジンの `usableJapaneseVoices` の名前

- [ ] **Step 1: 失敗するテストを書く**

```kotlin
private fun voice(name: String, locale: Locale = Locale.JAPAN, network: Boolean = false, features: Set<String> = emptySet()) =
    Voice(name, locale, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, network, features)

@Test fun onlyInstalledOfflineJapaneseVoicesAreListedByName() {
    val voices = listOf(
        voice("b"), voice("a"), voice("en", Locale.US), voice("net", network = true),
        voice("missing", features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)),
    )
    assertEquals(listOf("a", "b"), usableJapaneseVoices(voices).map { it.name })
}

@Test fun noVoiceListMeansNoVoices() {
    assertEquals(emptyList<Voice>(), usableJapaneseVoices(null))
}

@Test fun connectionFallsBackToTheDeviceDefault() {
    val saved = VoiceChoice("x.tts", "v")
    assertEquals(listOf(saved, VoiceChoice()), connectionAttempts(saved, setOf("x.tts")))
    assertEquals(listOf(VoiceChoice()), connectionAttempts(saved, emptySet()))
    assertEquals(listOf(VoiceChoice(null, "v")), connectionAttempts(VoiceChoice(null, "v"), emptySet()))
}

@Test fun anEngineThatFailsToStartIsReplacedByTheDefault() = runBlocking {
    ShadowTextToSpeech.addLanguageAvailability(Locale.JAPANESE)
    val output = AndroidSpeechOutput(
        ApplicationProvider.getApplicationContext(), choice = VoiceChoice("x.tts", "v"), installed = setOf("x.tts"),
    )
    fun answer(status: Int) {
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(status)
        shadowOf(Looper.getMainLooper()).idle()
    }
    answer(TextToSpeech.ERROR)
    answer(TextToSpeech.SUCCESS)
    assertTrue(output.awaitReady())
    assertNull(output.connectedEngine)
    output.shutdown()
}
```

最後のテストが Robolectric 側の API の違いで書けない場合は、テストを弱めずに、同じ振る舞いを確かめられる形に直して理由を残す。

- [ ] **Step 2: 失敗を確認** — `./gradlew :app:testDebugUnitTest --tests '*VoiceCatalogTest'` → コンパイルエラー

- [ ] **Step 3: `VoiceCatalog.kt` を実装**
  - 日本語の判定は `locale.language` が `ja` か `jpn`。`features` が null でも落ちないようにする。
  - `connectionAttempts`: `saved.engine == null` なら `[saved]`、`installed` にないなら `[VoiceChoice()]`、あるなら `[saved, VoiceChoice()]`。

- [ ] **Step 4: `AndroidSpeechOutput` の接続を書き換える**
  - 試行を順に `TextToSpeech(appContext, listener, attempt.engine)` で接続する。初期化の失敗や日本語非対応なら `shutdown` して次へ。全部失敗したら ready=false。
  - `onInit` の処理は `main.post` で行う(コンストラクタ内から同期で呼ばれると `tts` が未代入のため)。`shutdown()` の後に届いた通知は無視し、再接続しない。
  - 日本語を設定した後、`attempt.voice` が `usableJapaneseVoices` にあればその声を設定する。なければエンジンの既定のまま。`setVoice` が失敗した場合は `setLanguage` をやり直す。
  - `engine.voices` は例外を投げるエンジンがあるので、失敗は null 扱いにする。

- [ ] **Step 5: 音声会話に渡す** — `AndroidVoicePartsFactory.create` で `choice = settings.voiceChoice.first()` を渡す。

- [ ] **Step 6: 成功を確認** — `./gradlew :app:testDebugUnitTest --tests 'uk.nordtek.characterchat.voice.*'` → BUILD SUCCESSFUL

- [ ] **Step 7: コミット** — `feat(voice): speak with the chosen engine and voice`

### Task 3: 設定画面

**Files:**
- Modify: `S/ui/settings/VoiceSettingsContent.kt`、`S/ui/settings/VoiceSettingsScreen.kt`、`app/src/main/res/values/strings.xml`、`docs/superpowers/manual-checks.md`
- Test: `T/ui/settings/VoiceSettingsContentTest.kt`、`T/ui/settings/SettingsHomeContentTest.kt`

**Interfaces:**
- Consumes: Task 1 と Task 2 の型と関数
- Produces:
  - `VoiceSettingsContent` に追加する引数(すべて既定値あり): `engines: List<TtsEngine> = emptyList()`、`engine: String? = null`、`voices: List<String> = emptyList()`、`voice: String? = null`、`onEngine: (String?) -> Unit = {}`、`onVoice: (String?) -> Unit = {}`
  - `internal fun shownChoice(saved: VoiceChoice, engines: Set<String>, voices: List<String>): VoiceChoice`(`VoiceSettingsScreen.kt`)。`engines` は使えるエンジンの集合。

- [ ] **Step 1: 失敗するテストを書く** — `SettingsHomeContentTest` の期待値 `"声（高さ・速さ）"` を `"声"` に変える。`VoiceSettingsContentTest` に次を追加する。

```kotlin
@Test fun pickingAnEngineReportsItsPackage() {
    val got = mutableListOf<String?>()
    rule.setContent { VoiceSettingsContent(1f, 1f, {}, {}, {}, {}, engines = listOf(TtsEngine("x.tts", "X エンジン")), onEngine = { got += it }) }
    rule.onNodeWithText("エンジン: 端末の既定").performClick()
    rule.onNodeWithText("X エンジン").performClick()
    assertEquals(listOf<String?>("x.tts"), got)
}

@Test fun pickingAVoiceShowsRawNamesAndCanReturnToDefault() {
    val got = mutableListOf<String?>()
    rule.setContent { VoiceSettingsContent(1f, 1f, {}, {}, {}, {}, voices = listOf("ja-a", "ja-b"), voice = "ja-a", onVoice = { got += it }) }
    rule.onNodeWithText("声: ja-a").performClick()
    rule.onNodeWithText("ja-b").performClick()
    rule.onNodeWithText("声: ja-a").performClick()
    rule.onNodeWithText("端末の既定").performClick()
    assertEquals(listOf("ja-b", null), got)
}

@Test fun unavailableChoicesAreShownAsDefault() {
    val saved = VoiceChoice("x.tts", "v")
    assertEquals(saved, shownChoice(saved, setOf("x.tts"), listOf("v")))
    assertEquals(VoiceChoice("x.tts"), shownChoice(saved, setOf("x.tts"), listOf("w")))
    assertEquals(VoiceChoice(), shownChoice(saved, emptySet(), listOf("v")))
    assertEquals(VoiceChoice(null, "v"), shownChoice(VoiceChoice(null, "v"), emptySet(), listOf("v")))
}
```

- [ ] **Step 2: 失敗を確認** — `./gradlew :app:testDebugUnitTest --tests 'uk.nordtek.characterchat.ui.settings.*'` → コンパイルエラー

- [ ] **Step 3: 画面を実装**
  - `strings.xml`: `settings_item_voice` を「声」にする。「エンジン: %1$s」「声: %1$s」「端末の既定」を追加する。`voice_sample` は変えない。
  - `VoiceSettingsContent`: スライダーの上に、`OutlinedButton` + `DropdownMenu` の選択欄を2つ置く(高さ 48dp 以上、先頭は「端末の既定」)。声の一覧はメニュー内でスクロールできること。
  - `VoiceSettingsScreen`:
    - 保存値を読んだら、`AndroidSpeechOutput(context, choice = VoiceChoice(engine))` で一覧を取得し、`finally` で `shutdown` する。`LaunchedEffect` のキーはエンジンにし、切り替え時は一覧を先に空にする。
    - 保存したエンジンが未インストール、または `connectedEngine` が指定と違う場合は、使えるエンジンから外す(表示は「端末の既定」、一覧は既定エンジンのもの)。
    - 表示は `shownChoice` を通す。表示のためだけに保存値を書き換えない。
    - エンジンを選ぶと `VoiceChoice(選んだ値, null)`、声を選ぶと `VoiceChoice(表示中のエンジン, 選んだ値)` を `appScope` で保存する。
    - 試し聞きは、画面で保持している現在の選択を `choice` に渡す。

- [ ] **Step 4: 実機確認の項目を追加** — `manual-checks.md` の書式に合わせる: エンジンと声の切り替えが試し聞きと音声会話に反映される / エンジンを素早く切り替えても前の声の一覧が残らない / 選んだエンジンをアンインストールまたは無効化しても読み上げが続き、画面は「端末の既定」になる。

- [ ] **Step 5: 全体の確認** — `./gradlew :app:testDebugUnitTest :app:assembleDebug` → BUILD SUCCESSFUL

- [ ] **Step 6: コミット** — `feat(settings): choose the speech engine and voice`
