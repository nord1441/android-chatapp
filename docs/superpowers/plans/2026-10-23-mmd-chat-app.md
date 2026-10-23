# MMDキャラ チャットアプリ Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** MMDキャラを全画面表示し、4系統のクラウドLLMと文字チャットでき、会話をNotion専用DBに自動記録し、キャラがMCP経由で過去の記録を読み返せるAndroidアプリを作る。

**Architecture:** 描画は `android-mmd-wallpaper` のネイティブ層（Saba/Bullet/GLES3）を移植し、`SurfaceView` に描く。Kotlin側は `ChatEngine`（会話・ツール実行ループ）が `LlmClient`（3方式）と `ToolHost`（MCP）を使い、`MemoryRecorder` がターンごとにNotionへ要約を追記する。Notionへの操作範囲は `NotionScopePolicy` がアプリ側で強制する。

**Tech Stack:** Kotlin, Jetpack Compose, Room, DataStore, WorkManager, OkHttp, kotlinx.serialization, Android Keystore, C++17/NDK 27 (Saba, Bullet, glm, stb, spdlog), JUnit4, Robolectric, MockWebServer.

**Spec:** `docs/superpowers/specs/2026-10-23-mmd-chat-app-design.md`
**Reference code:** `git@github.com:nord1441/android-mmd-wallpaper.git`（SSHでクローン。以下「参考実装」）

## Global Constraints

- パッケージ名 `uk.nordtek.characterchat`（仕様は実装者に委任。本計画で決定）。
- minSdk 29 / compileSdk 34 / targetSdk 34 / ABI `arm64-v8a` / NDK `27.0.12077973` / OpenGL ES 3.0 / Java 17。
- 感情は7種固定: `neutral, joy, sad, angry, surprised, troubled, shy`。返事の先頭に `[emotion:xxx]`。
- セッション区切り: 新しい会話ボタン / キャラ切替 / 最後の発言から30分超。明示再開の直後は30分ルールを適用しない。
- ツール実行ループの上限: 8回。MCPツール名は `<serverId>__<toolName>`。
- Notion MCP: `https://mcp.notion.com/mcp`（Streamable HTTP）。OAuth 2.0 + PKCE(S256)、動的クライアント登録、リフレッシュは接続ごとに直列化、`invalid_grant` は再ログイン。
- Notionの許可範囲は専用DBの中の「検索・閲覧・ページ作成・ページ更新」のみ。移動・削除・DB構造変更・コメントは禁止。
- APIキー、OAuthトークンはKeystoreで暗号化して保存し、ログに出さない。
- 音声、Ollama、stdio型MCP、モデル/モーションの同梱は対象外。
- 参考実装から持ち込むテストは変更後も通ること。サードパーティのライセンス表記を同梱すること。

## Review Focus

仕様が暗黙に求めているが、どのタスクの本文テストにも現れにくい入力（各行のテストは担当タスクに追加済み）:

1. 感情タグがストリームのチャンク境界で分割される／タグが無い／未知の値／`[note]` のような別の角括弧で始まる返事 → タグを取り除くのは先頭の有効なタグだけ。他の文字は欠けずに出る（Task 6）。
2. Notion IDの表記揺れ（ハイフン有無、URL形式、大文字）と、専用DBの外のページを指す更新 → 同一IDとして比較し、範囲外は必ず拒否（Task 15）。
3. 期限切れ直前のトークンで同時に2つのツール呼び出しが走る → リフレッシュは1回だけ。古いリフレッシュトークンを再利用しない（Task 14）。
4. 要約の追記が通信断・アプリ終了で途中失敗し、後で再送される → ページ作成より前に追記が走らない／同一セッションの順序が入れ替わらない／成功済みを再送しない（Task 16）。
5. LLMが壊れたJSONのツール引数や存在しないツール名を返す／ツールを呼び続ける → アプリは落ちず、エラーをツール結果として返し、8回で打ち切る（Task 11）。

## File Structure

```
app/src/main/cpp/                     参考実装から移植 + Avatar拡張（Blend.h, MmdRenderer拡張）
app/src/main/kotlin/uk/nordtek/characterchat/
  avatar/    AvatarView.kt  AvatarRenderThread.kt  AvatarController.kt  EmotionMapping.kt  NativeRenderer.kt
  importer/  参考実装から移植（AssetImporter, FileNode, DocumentFileNode, FileNameDisambiguator, TexturePathNormalizer）
  background/ BackgroundType.kt  VideoBackground.kt
  character/ Character.kt  CharacterRepository.kt
  llm/       LlmClient.kt  OpenAiCompatClient.kt  AnthropicClient.kt  GeminiClient.kt  SseReader.kt  ProviderRegistry.kt
  chat/      EmotionTagStream.kt  ChatEngine.kt  PromptBuilder.kt  SessionPolicy.kt
  data/      AppDatabase.kt  Entities.kt  Daos.kt  SecretStore.kt  SettingsStore.kt
  mcp/       McpClient.kt  McpHub.kt  McpOAuth.kt  TokenStore.kt  ToolHost.kt
  memory/    NotionScopePolicy.kt  NotionIds.kt  PolicyToolHost.kt  MemoryRecorder.kt  PendingOpWorker.kt  Summarizer.kt
  ui/        ChatScreen.kt  HistoryOverlay.kt  settings/…  onboarding/…  SessionListScreen.kt
app/src/test/kotlin/uk/nordtek/characterchat/…   各クラスに対応
docs/superpowers/spikes/                    Task 2 の結果
```

---

## Phase A — 基盤と描画

### Task 1: プロジェクト雛形とネイティブ層の移植

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `app/build.gradle.kts`, `.gitignore`（`.superpowers/`, `build/`, `local.properties` を含める）, `app/src/main/AndroidManifest.xml`
- Copy+rename from 参考実装: `app/src/main/cpp/**`（`.gitmodules` と4つのsubmodule含む）, `THIRD_PARTY_LICENSES.md`, `assets/THIRD_PARTY_LICENSES.txt`, `gradle/wrapper/*`, `gradlew*`
- Create: `avatar/NativeRenderer.kt`（参考実装の `render/NativeRenderer.kt` をパッケージ `uk.nordtek.characterchat.avatar` へ）

**Interfaces:**
- Produces: `object NativeRenderer` — 参考実装と同じ `nativeInit/Resize/SetBackground/CreateVideoTexture/SetVideoSize/SetVideoMatrix/LoadModel/LoadMotions/SetTransform/SetSphereEnabled/RenderFrame/ResetFrameClock/Destroy`。ライブラリ名は `mmdchat`。JNI関数名は `Java_uk_nordtek_characterchat_avatar_NativeRenderer_*` に改名する。

- [ ] **Step 1:** `git init` し、`.gitignore` を作って初回コミットする。
- [ ] **Step 2:** 参考実装を一時ディレクトリにSSHでクローンし（`--recurse-submodules`）、上記ファイルをコピーする。`CMakeLists.txt` のライブラリ名を `mmdchat` に、`NativeBridge.cpp` のJNI関数名を新パッケージに合わせる。
- [ ] **Step 3:** `app/build.gradle.kts` を作る。参考実装の設定（`ndkVersion`, `abiFilters`, `externalNativeBuild`）に加え、Compose, Room(ksp), WorkManager, OkHttp, kotlinx-serialization, `mockwebserver`, Robolectric を依存に入れる。
- [ ] **Step 4:** 空の `MainActivity`（Composeで "hello" を出す）を作る。
- [ ] **Step 5:** Run: `./gradlew :app:assembleDebug` Expected: BUILD SUCCESSFUL（`libmmdchat.so` が arm64-v8a で生成される）
- [ ] **Step 6:** Commit `chore: scaffold app and port native MMD layer`

### Task 2: 技術スパイク（Sakanaのtools/stream、Notion OAuthの戻り先URL）

**Files:**
- Create: `docs/superpowers/spikes/2026-10-23-sakana-notion.md`

**Interfaces:**
- Produces: 結果の記録。Task 7（Sakanaの `LlmCapabilities`）、Task 14/17（Notionの戻り先URL方式）が参照する。

- [ ] **Step 1:** Sakana: `curl https://api.sakana.ai/v1/chat/completions` を `fugu` と `sakana-namazu` に対して、`stream:true` 単体、`tools`（ダミーの関数1つ）付き、の2通りで呼ぶ。APIキーはユーザーに環境変数で渡してもらう。ステータスとレスポンスの形（`tool_calls` が返るか）を記録する。
- [ ] **Step 2:** Notion: `https://mcp.notion.com/.well-known/oauth-protected-resource` → authorization server metadata を取得し、`registration_endpoint` に `redirect_uris: ["uk.nordtek.characterchat://oauth"]` と、続いて `https://<ユーザーのドメイン>/oauth`（App Links用）でそれぞれ動的登録のPOSTを試す。どちらが受理されるかを記録する。
- [ ] **Step 3:** 結果から決定を1行ずつ書く: 「Sakana: streaming=?, tools=?」「Notion戻り先: custom scheme / App Links / どちらも不可→REST代替(Task 17)」。
- [ ] **Step 4:** Commit `docs: record sakana and notion oauth spike results`

### Task 3: ネイティブ拡張 — 表情モーフ上書きとアクションVMDのワンショット

**Files:**
- Create: `app/src/main/cpp/Blend.h`, `app/src/main/cpp/test/BlendTest.cpp`（ホストでビルドするテスト。`CMakeLists.txt` にオプション `BUILD_HOST_TESTS` を追加）
- Modify: `app/src/main/cpp/MmdRenderer.{h,cpp}`, `app/src/main/cpp/NativeBridge.cpp`, `avatar/NativeRenderer.kt`

**Interfaces:**
- Produces（C++）: `Blend.h` に純粋関数 `float blendWeight(double elapsed, double duration)`（0..1にクランプした線形）と `struct MorphOverrides { void set(const std::string& name, float target, double now, double fadeSec); void clear(double now, double fadeSec); float valueAt(const std::string& name, double now) const; }`。
- Produces（JNI/Kotlin）: `nativeSetMorphOverride(handle: Long, name: String, weight: Float, fadeSeconds: Float)`, `nativeClearMorphOverrides(handle: Long, fadeSeconds: Float)`, `nativePlayAction(handle: Long, vmdPath: String, fadeSeconds: Float): Int`（0=成功、負=失敗。再生が終わると自動で待機に戻る）, `nativeSetIdleMotions` は既存の `nativeLoadMotions` をそのまま使う。

- [ ] **Step 1:** `BlendTest.cpp` に失敗するテストを書く: `blendWeight(0,0.3)==0`, `blendWeight(0.15,0.3)==0.5`, `blendWeight(1,0.3)==1`, `duration<=0` なら1。`MorphOverrides` は `set("笑い",1.0,0,0.3)` 後に `valueAt("笑い",0.15)==0.5`、`clear(1.0,0.3)` 後 `valueAt("笑い",1.3)==0`。
- [ ] **Step 2:** Run: `cmake -S app/src/main/cpp -B build/host -DBUILD_HOST_TESTS=ON && cmake --build build/host && build/host/BlendTest` Expected: FAIL（`Blend.h` 未実装）
- [ ] **Step 3:** `Blend.h` を実装する（ヘッダのみ、Android依存なし）。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** `MmdRenderer::renderFrame` で、待機アニメの評価後にモーフ上書きを適用する。ワンショットは2つ目の `VMDAnimation` を持ち、待機の姿勢とアクションの姿勢を `blendWeight` でクロスフェードし、アクションの最終フレームを過ぎたら待機に戻す。ボーン姿勢のブレンド方法は実装者に任せる。モデル未ロード・VMD読込失敗では何もせず負のコードを返す（クラッシュしない）。
- [ ] **Step 6:** JNI関数と `NativeRenderer.kt` の `external fun` を追加する。
- [ ] **Step 7:** Run: `./gradlew :app:assembleDebug` Expected: BUILD SUCCESSFUL
- [ ] **Step 8:** Commit `feat(native): morph overrides and one-shot action blending`

### Task 4: 取り込み・背景の移植と `AvatarView`

**Files:**
- Copy+rename from 参考実装: `importer/*`, `config/BackgroundType.kt`, `wallpaper/VideoBackground.kt`, `wallpaper/MotionPathResolver.kt`, `render/LoadErrorCode.kt` と対応するテスト一式（`app/src/test/.../importer`, `.../config/BackgroundTypeTest.kt`, `.../render/LoadErrorCodeTest.kt`, `.../wallpaper/MotionPathResolverTest.kt`）
- Create: `avatar/AvatarView.kt`, `avatar/AvatarRenderThread.kt`

**Interfaces:**
- Consumes: `NativeRenderer`（Task 1, 3）。
- Produces: `class AvatarView(context) : SurfaceView` — `fun setCharacterAssets(modelPmx: String?, idleVmds: List<String>)`, `fun setBackground(path: String?, type: BackgroundType)`, `fun setTransform(x: Float, y: Float, scale: Float, rotYDeg: Float)`, `fun setMorph(name: String, weight: Float, fade: Float)`, `fun clearMorphs(fade: Float)`, `fun playAction(vmdPath: String, fade: Float)`, `var onLoadResult: ((model: Int, motion: Int) -> Unit)?`。`AvatarRenderThread` は参考実装の `RenderThread` から壁紙固有部分（Engine, visibility）を外して移植する。

- [ ] **Step 1:** 参考実装のテストを新パッケージに合わせて移植し、Run: `./gradlew :app:testDebugUnitTest` Expected: 移植分がすべてPASS
- [ ] **Step 2:** `AvatarRenderThread` を移植する。`surfaceCreated/Destroyed`、`onStart/onStop`（非表示中は描画と物理を停止）、回転時のリサイズに対応する。モデル/モーション読込失敗は背景のみ表示で継続し `onLoadResult` に通知する。
- [ ] **Step 3:** `AvatarView` を実装する。コマンドは描画スレッドのキュー経由でGLスレッドに渡す。
- [ ] **Step 4:** 手動確認用の一時画面でPMX/VMD/動画背景を表示し、実機で: 画面回転、ホームへ移動して戻る、存在しないPMXを指定、の3つでクラッシュしないことを確認する。結果をコミットメッセージに書く。
- [ ] **Step 5:** Commit `feat(avatar): port importer, background and AvatarView`

### Task 5: キャラクター定義と感情マッピング

**Files:**
- Create: `character/Character.kt`, `character/CharacterRepository.kt`, `avatar/EmotionMapping.kt`, `avatar/AvatarController.kt`, `data/Entities.kt`（`CharacterEntity`）, `data/Daos.kt`（`CharacterDao`）, `data/AppDatabase.kt`
- Test: `app/src/test/.../avatar/AvatarControllerTest.kt`

**Interfaces:**
- Produces:
  - `enum class Emotion { NEUTRAL, JOY, SAD, ANGRY, SURPRISED, TROUBLED, SHY; companion object { fun fromTag(s: String): Emotion? } }`（`fromTag` は小文字化して一致、未知は null）
  - `data class MorphSpec(val name: String, val weight: Float)`、`data class EmotionAction(val morphs: List<MorphSpec>, val actionVmd: String?)`
  - `data class Transform(val x: Float, val y: Float, val scale: Float, val rotYDeg: Float)`（参考実装の `RenderThread.Transform` と同じ意味）
  - `data class Character(val id: Long, val displayName: String, val modelPmx: String?, val persona: String, val idleVmds: List<String>, val emotionMap: Map<Emotion, EmotionAction>, val transform: Transform)`
  - `interface AvatarPort { fun setMorph(name: String, weight: Float, fade: Float); fun clearMorphs(fade: Float); fun playAction(vmd: String, fade: Float) }`（`AvatarView` が実装）
  - `class AvatarController(port: AvatarPort) { fun apply(character: Character, emotion: Emotion) }`、`CharacterRepository { fun observeAll(): Flow<List<Character>>; suspend fun save(c: Character): Long; suspend fun delete(id: Long); suspend fun get(id: Long): Character? }`

- [ ] **Step 1:** 失敗するテストを書く（`FakeAvatarPort` で呼び出しを記録）: `apply(c, JOY)` で、JOYのmorphごとに `setMorph(name, weight, 0.3f)` が呼ばれ、`actionVmd` があれば `playAction(vmd, 0.3f)` が呼ばれる。`emotionMap` に無い感情は `clearMorphs(0.3f)` のみ。`apply(c, NEUTRAL)` は `clearMorphs`。`fromTag("JOY")==JOY`, `fromTag("foo")==null`。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*AvatarControllerTest'` Expected: FAIL
- [ ] **Step 3:** `AvatarController`, `Emotion` を実装する。`emotionMap` はRoomにJSON文字列（kotlinx.serialization）で保存する。
- [ ] **Step 4:** `CharacterRepository` を実装し、Robolectric+in-memory Roomで `save→get→delete` のテストを追加してPASSさせる。
- [ ] **Step 5:** Run: `./gradlew :app:testDebugUnitTest` Expected: PASS
- [ ] **Step 6:** Commit `feat(character): character model, emotion mapping and controller`

---

## Phase B — チャットとLLM

### Task 6: 感情タグのストリーム解析

**Files:**
- Create: `chat/EmotionTagStream.kt`
- Test: `app/src/test/.../chat/EmotionTagStreamTest.kt`

**Interfaces:**
- Produces: `class EmotionTagStream { fun push(chunk: String): Output; fun finish(): Output }`、`data class Output(val text: String, val emotion: Emotion?)`。`emotion` はタグが確定した最初の `push`/`finish` でだけ非null（タグ無しなら `finish()` ではなく最初のテキスト確定時に `NEUTRAL`）。

- [ ] **Step 1:** 失敗するテストを書く:
  - 分割: `push("[emo")`, `push("tion:j")`, `push("oy]こん")`, `push("にちは")` → 連結したtextが `こんにちは`、emotionは `JOY` が1回だけ。
  - タグ無し: `push("こんにちは")` → text=`こんにちは`, emotion=`NEUTRAL`。
  - 未知: `[emotion:foo]やあ` → text=`やあ`, emotion=`NEUTRAL`。
  - 別の角括弧: `push("[note]やあ")` → text=`[note]やあ`, emotion=`NEUTRAL`。
  - 先頭の空白/改行の後のタグ: `"\n[emotion:sad]ごめん"` → `SAD`, text=`ごめん`。
  - タグの途中でストリームが終わる: `push("[emotion:jo")` → `finish()` が `[emotion:jo` をtextとして吐く。
  - タグは先頭のみ有効: `"やあ[emotion:joy]"` のタグは取り除かない。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*EmotionTagStreamTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。先頭が `[emotion:` の接頭辞と矛盾しない間はバッファし、確定したらバッファを流す。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(chat): streaming emotion tag parser`

### Task 7: `LlmClient` とOpenAI互換クライアント（OpenAI / Sakana）

**Files:**
- Create: `llm/LlmClient.kt`, `llm/SseReader.kt`, `llm/OpenAiCompatClient.kt`
- Test: `app/src/test/.../llm/OpenAiCompatClientTest.kt`（MockWebServer）

**Interfaces:**
- Produces:
  ```kotlin
  data class ToolDef(val name: String, val description: String, val inputSchemaJson: String)
  data class LlmCapabilities(val streaming: Boolean, val tools: Boolean)
  sealed interface LlmMessage {
    data class User(val text: String) : LlmMessage
    data class Assistant(val text: String, val toolCalls: List<LlmEvent.ToolCall>) : LlmMessage
    data class ToolResult(val callId: String, val name: String, val content: String, val isError: Boolean) : LlmMessage
  }
  data class LlmRequest(val model: String, val system: String, val messages: List<LlmMessage>, val tools: List<ToolDef>)
  sealed interface LlmEvent {
    data class TextDelta(val text: String) : LlmEvent
    data class ToolCall(val id: String, val name: String, val argsJson: String) : LlmEvent
    data class Done(val stopReason: String?) : LlmEvent
  }
  enum class LlmErrorKind { INVALID_KEY, RATE_LIMIT, NETWORK, OTHER }
  class LlmException(val kind: LlmErrorKind, message: String, cause: Throwable? = null) : Exception(message, cause)
  interface LlmClient { val capabilities: LlmCapabilities; fun stream(request: LlmRequest): Flow<LlmEvent>; suspend fun listModels(): List<String> }
  class OpenAiCompatClient(baseUrl: String, apiKey: String, http: OkHttpClient, override val capabilities: LlmCapabilities) : LlmClient
  ```

- [ ] **Step 1:** MockWebServerで失敗するテストを書く: (a) SSEで `delta.content` が2チャンク → `TextDelta` 2つ後に `Done`。(b) `delta.tool_calls` が引数JSONを複数チャンクに分けて返す → 連結された `ToolCall(id,name,argsJson)` が1つ。(c) 401 → `LlmException(INVALID_KEY)`、429 → `RATE_LIMIT`、接続断 → `NETWORK`。(d) リクエストの `Authorization: Bearer <key>` と、`tools` が空のときJSONに `tools` キーを含めないこと。(e) `capabilities.streaming=false` のとき `stream:false` で送り、1回の応答を `TextDelta`+`Done` に変換する。(f) `listModels()` が `/v1/models` の `data[].id` を返し、失敗時は空リスト。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*OpenAiCompatClientTest'` Expected: FAIL
- [ ] **Step 3:** `SseReader`（行単位で `data:` を取り出す）と `OpenAiCompatClient` を実装する。コルーチンのキャンセルでHTTP呼び出しも止める。Task 2の結果に応じ、Sakana用のインスタンスは `LlmCapabilities` を結果どおりに作る（`ProviderRegistry`, Task 10）。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(llm): LlmClient interface and OpenAI-compatible client`

### Task 8: Anthropicクライアント

**Files:**
- Create: `llm/AnthropicClient.kt`
- Test: `app/src/test/.../llm/AnthropicClientTest.kt`

**Interfaces:**
- Consumes: Task 7 の型。
- Produces: `class AnthropicClient(apiKey: String, http: OkHttpClient, baseUrl: String = "https://api.anthropic.com") : LlmClient`（`capabilities = LlmCapabilities(true, true)`）。

- [ ] **Step 1:** 失敗するテストを書く: ヘッダ `x-api-key` と `anthropic-version`、`system` がトップレベルのフィールド、`content_block_delta` の `text_delta` → `TextDelta`、`tool_use` ブロックの `input_json_delta` 連結 → `ToolCall`、`tool_result` ブロックへの `LlmMessage.ToolResult` 変換（`is_error` を含む）、401/429/接続断のエラー変換。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*AnthropicClientTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。`listModels()` は `/v1/models`。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(llm): Anthropic client`

### Task 9: Geminiクライアント

**Files:**
- Create: `llm/GeminiClient.kt`
- Test: `app/src/test/.../llm/GeminiClientTest.kt`

**Interfaces:**
- Produces: `class GeminiClient(apiKey: String, http: OkHttpClient, baseUrl: String = "https://generativelanguage.googleapis.com") : LlmClient`（`capabilities = LlmCapabilities(true, true)`）。

- [ ] **Step 1:** 失敗するテストを書く: `streamGenerateContent?alt=sse` へのPOST、`x-goog-api-key` ヘッダ、`systemInstruction`、`candidates[0].content.parts[].text` → `TextDelta`、`functionCall` → `ToolCall`（IDは`name`+連番で生成）、`ToolResult` → `functionResponse` パート、`tools[].functionDeclarations` の変換、401/403→`INVALID_KEY`、429→`RATE_LIMIT`。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*GeminiClientTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。JSONスキーマのうちGeminiが受けない項目（`additionalProperties`, `$schema` など）は取り除いて送る。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(llm): Gemini client`

### Task 10: 秘密情報・設定・プロバイダー登録

**Files:**
- Create: `data/SecretStore.kt`, `data/SettingsStore.kt`, `llm/ProviderRegistry.kt`
- Test: `app/src/test/.../data/SecretStoreTest.kt`, `.../llm/ProviderRegistryTest.kt`

**Interfaces:**
- Produces:
  - `enum class Provider { OPENAI, SAKANA, ANTHROPIC, GEMINI }`
  - `interface SecretStore { fun get(key: String): String?; fun put(key: String, value: String); fun remove(key: String) }`（実装は Keystore の AES-GCM 鍵で暗号化して `SharedPreferences` に保存。テスト用に `InMemorySecretStore`）
  - `data class LlmSelection(val provider: Provider, val model: String)`
  - `class SettingsStore { val llmSelection: Flow<LlmSelection?>; suspend fun setLlmSelection(s: LlmSelection); val notionDatabaseId: Flow<String?>; suspend fun setNotionDatabaseId(id: String?); val background: Flow<BackgroundSetting?>; suspend fun setBackground(...) }`
  - `class ProviderRegistry(secrets: SecretStore, http: OkHttpClient) { fun client(selection: LlmSelection): LlmClient? }`（キー未設定なら null。キー名は `llm.key.<PROVIDER>`）

- [ ] **Step 1:** 失敗するテストを書く: `ProviderRegistry.client` が、キー未設定で null、`SAKANA` は `OpenAiCompatClient`（baseUrl=`https://api.sakana.ai`）、`OPENAI` は同クラス（baseUrl=`https://api.openai.com`）、`ANTHROPIC`/`GEMINI` はそれぞれの実装を返す。Sakanaの `capabilities` は Task 2 の記録と一致する。`SecretStore` は `put→get` で復元でき、保存ファイルに平文のキーが含まれない（Robolectricで`SharedPreferences`の中身を検査）。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*SecretStoreTest' --tests '*ProviderRegistryTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。ログ出力にキー・トークンを含めないよう、HTTPロギングを入れる場合は `Authorization`/`x-api-key`/`x-goog-api-key` を伏せ字にする。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat: secret store, settings and provider registry`

### Task 11: `ChatEngine`（会話・ツール実行ループ）

**Files:**
- Create: `chat/PromptBuilder.kt`, `chat/ChatEngine.kt`, `mcp/ToolHost.kt`
- Test: `app/src/test/.../chat/ChatEngineTest.kt`, `.../chat/PromptBuilderTest.kt`

**Interfaces:**
- Consumes: `LlmClient`（Task 7）, `EmotionTagStream`（Task 6）, `Character`（Task 5）。
- Produces:
  ```kotlin
  data class ToolResult(val content: String, val isError: Boolean)
  interface ToolHost { suspend fun listTools(): List<ToolDef>; suspend fun call(name: String, argsJson: String): ToolResult }
  sealed interface ChatEvent {
    data class EmotionDetected(val emotion: Emotion) : ChatEvent
    data class Text(val delta: String) : ChatEvent
    data class ToolRunning(val name: String) : ChatEvent
    data class ToolFinished(val name: String, val isError: Boolean) : ChatEvent
    data class TurnComplete(val assistantText: String, val emotion: Emotion) : ChatEvent
    data class Failed(val error: LlmException) : ChatEvent
  }
  object PromptBuilder { fun system(character: Character, notionDatabaseId: String?, toolsAvailable: Boolean): String }
  class ChatEngine(client: () -> LlmClient?, tools: ToolHost, historyTurns: Int = 20) {
    fun send(character: Character, history: List<LlmMessage>, userText: String, model: String): Flow<ChatEvent>
  }
  ```

- [ ] **Step 1:** `PromptBuilder` の失敗するテスト: 出力に、キャラの `persona`、`[emotion:` で始める指示と7種の名前、`notionDatabaseId` があればそのIDと「過去の会話はNotionにある」旨が含まれる。`toolsAvailable=false` ならNotion検索の指示が含まれない。
- [ ] **Step 2:** `ChatEngine` の失敗するテスト（`FakeLlmClient`, `FakeToolHost`）:
  - 通常: チャンク分割された `[emotion:joy]やあ` → `EmotionDetected(JOY)`、`Text("やあ")`、`TurnComplete("やあ", JOY)` の順。
  - ツール: 1回目に `ToolCall` → `ToolRunning`→`ToolFinished`→2回目のLLM呼び出しにToolResultが入る→最終テキスト。
  - 上限: LLMが毎回 `ToolCall` を返す場合、8回目で打ち切り、`TurnComplete` で終わる（ループしない）。
  - 壊れた引数JSON／存在しないツール名: `FakeToolHost` を呼ぶ前後でも例外にならず、`ToolResult(isError=true)` がLLMに返る。
  - `capabilities.tools=false` のとき、`LlmRequest.tools` は空。
  - 送信履歴は直近 `historyTurns` ターンに切り詰められる。
  - `LlmException` は `Failed` になり、Flowは例外で終わらない。
- [ ] **Step 3:** Run: `./gradlew :app:testDebugUnitTest --tests '*ChatEngineTest' --tests '*PromptBuilderTest'` Expected: FAIL
- [ ] **Step 4:** 実装する。ツール定義は毎ターン `tools.listTools()` から取り、引数JSONの検証に失敗したらツールを呼ばずエラー結果を返す。
- [ ] **Step 5:** Run: 同上 Expected: PASS
- [ ] **Step 6:** Commit `feat(chat): chat engine with tool loop`

### Task 12: 会話の永続化とセッション規則

**Files:**
- Create: `chat/SessionPolicy.kt`, `chat/ChatRepository.kt`; Modify: `data/Entities.kt`, `data/Daos.kt`, `data/AppDatabase.kt`
- Test: `app/src/test/.../chat/SessionPolicyTest.kt`, `.../chat/ChatRepositoryTest.kt`

**Interfaces:**
- Produces:
  - `data class SessionRow(val id: Long, val characterId: Long, val startedAt: Instant, val lastActivityAt: Instant, val notionPageId: String?, val title: String)`、`data class MessageRow(val id: Long, val sessionId: Long, val role: String /*user|assistant*/, val text: String, val emotion: String?, val createdAt: Instant)`
  - `class SessionPolicy(val gap: Duration = Duration.ofMinutes(30)) { fun needsNewSession(lastActivityAt: Instant?, now: Instant): Boolean }`
  - `class ChatRepository { suspend fun startSession(characterId: Long, now: Instant): SessionRow; suspend fun append(sessionId: Long, role: String, text: String, emotion: Emotion?, now: Instant); suspend fun setNotionPage(sessionId: Long, pageId: String); suspend fun setTitle(sessionId: Long, title: String); fun observeSessions(): Flow<List<SessionRow>>; fun observeMessages(sessionId: Long): Flow<List<MessageRow>>; suspend fun resume(sessionId: Long, now: Instant): SessionRow; suspend fun deleteLocal(sessionId: Long); suspend fun toHistory(sessionId: Long): List<LlmMessage> }`

- [ ] **Step 1:** 失敗するテストを書く: `needsNewSession(null, now)==true`、ちょうど30分は false、30分+1秒は true。`resume` は `lastActivityAt` を `now` に更新するので、直後の `needsNewSession` が false。キャラ切替は呼び出し側が `startSession` を呼ぶ（このタスクではテストしない）。`deleteLocal` はメッセージも消すが、`PendingOp`（Task 16）は消さない。`toHistory` は時系列順で `User/Assistant` に変換する。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*SessionPolicyTest' --tests '*ChatRepositoryTest'` Expected: FAIL
- [ ] **Step 3:** 実装する（in-memory Room + Robolectric）。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(chat): session persistence and session policy`

---

## Phase C — MCPとNotion記録

### Task 13: MCPクライアント（Streamable HTTP）と `McpHub`

**Files:**
- Create: `mcp/McpClient.kt`, `mcp/McpHub.kt`; Modify: `data/Entities.kt`（`McpServerEntity`）, `data/Daos.kt`
- Test: `app/src/test/.../mcp/McpClientTest.kt`, `.../mcp/McpHubTest.kt`

**Interfaces:**
- Consumes: `ToolHost`, `ToolDef`, `ToolResult`（Task 7, 11）。
- Produces:
  ```kotlin
  enum class McpAuth { NONE, BEARER, OAUTH }
  data class McpServer(val id: String, val name: String, val url: String, val auth: McpAuth, val bearerToken: String?, val enabled: Boolean, val disabledTools: Set<String>)
  interface McpAuthProvider { suspend fun authorizationHeader(server: McpServer): String? ; suspend fun onUnauthorized(server: McpServer) }
  class McpClient(server: McpServer, http: OkHttpClient, auth: McpAuthProvider) { suspend fun initialize(); suspend fun listTools(): List<ToolDef>; suspend fun callTool(name: String, argsJson: String): ToolResult }
  class McpHub(servers: Flow<List<McpServer>>, clientFactory: (McpServer) -> McpClient) : ToolHost
  ```
  `McpHub` は有効なサーバーのツールを `<serverId>__<toolName>` で公開し、`call` で接頭辞からサーバーを引く。

- [ ] **Step 1:** 失敗するテスト（MockWebServer）: `initialize` が `Mcp-Session-Id` ヘッダを保存して以降のリクエストに付ける。応答が `application/json` の場合も `text/event-stream` の場合も `listTools`/`callTool` が読める。`isError:true` の結果を `ToolResult(isError=true)` にする。401で `auth.onUnauthorized` が1回呼ばれて1回だけ再試行する。サーバーが落ちたら `ToolResult(isError=true)` ではなく `listTools` は空リスト（他のサーバーのツールは使える）。`McpHub`: 接頭辞付けと振り分け、`disabledTools` の除外、無効サーバーの除外、未知の名前は `ToolResult(isError=true)`。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*McpClientTest' --tests '*McpHubTest'` Expected: FAIL
- [ ] **Step 3:** 実装する（JSON-RPC 2.0、`initialize` → `notifications/initialized`、プロトコルバージョンはサーバー提示を尊重）。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(mcp): streamable HTTP client and hub`

### Task 14: MCP OAuth（探索・動的登録・PKCE・更新の直列化）

**Files:**
- Create: `mcp/McpOAuth.kt`, `mcp/TokenStore.kt`
- Test: `app/src/test/.../mcp/McpOAuthTest.kt`

**Interfaces:**
- Consumes: `McpAuthProvider`（Task 13）, `SecretStore`（Task 10）。戻り先URLは Task 2 の結果に従う（既定は `uk.nordtek.characterchat://oauth`）。
- Produces:
  ```kotlin
  data class OAuthTokens(val accessToken: String, val refreshToken: String?, val expiresAt: Instant)
  class TokenStore(secrets: SecretStore) { fun load(serverId: String): OAuthTokens?; fun save(serverId: String, t: OAuthTokens); fun clear(serverId: String); fun loadClient(serverId: String): OAuthClientInfo?; fun saveClient(serverId: String, c: OAuthClientInfo) }
  class McpOAuth(http: OkHttpClient, tokens: TokenStore, clock: Clock) : McpAuthProvider {
    suspend fun beginAuthorization(server: McpServer): Uri   // Custom Tabsで開くURL
    suspend fun completeAuthorization(server: McpServer, redirect: Uri)
  }
  ```
  `authorizationHeader` は期限の60秒前から更新する。

- [ ] **Step 1:** 失敗するテスト（MockWebServer）: (a) `beginAuthorization` が protected-resource → authorization-server の順にメタデータを取り、`registration_endpoint` へ登録して `client_id` を `TokenStore` に保存し、`code_challenge_method=S256` と `state` を含むURLを返す。2回目の呼び出しでは**再登録しない**。(b) `completeAuthorization` が `state` 不一致で失敗し、一致すれば `code_verifier` 付きでトークン交換する。(c) 期限切れトークンで `authorizationHeader` を並行に5回呼んでも、トークンエンドポイントへのリフレッシュは**1回だけ**で、保存されるのは新しいリフレッシュトークン。(d) リフレッシュが `invalid_grant` なら `TokenStore.clear` され、`authorizationHeader` は null。(e) 古いリフレッシュトークンを再送しない。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*McpOAuthTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。サーバーごとに `Mutex` を持ち、ロック内で保存済みトークンを読み直してから更新の要否を決める。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** `AndroidManifest.xml` に戻り先の intent-filter を追加し、`MainActivity` が `completeAuthorization` を呼ぶ。実機でNotionにログインして `listTools` が返ることを手動確認し、コミットメッセージに書く（Task 2 で不可と判定された場合はこのステップを Task 17 に置き換える）。
- [ ] **Step 6:** Commit `feat(mcp): OAuth with dynamic registration, PKCE and serialized refresh`

### Task 15: Notion範囲ポリシー

**Files:**
- Create: `memory/NotionIds.kt`, `memory/NotionScopePolicy.kt`, `memory/PolicyToolHost.kt`
- Test: `app/src/test/.../memory/NotionIdsTest.kt`, `.../memory/NotionScopePolicyTest.kt`, `.../memory/PolicyToolHostTest.kt`

**Interfaces:**
- Consumes: `ToolHost`（Task 11）。
- Produces:
  ```kotlin
  object NotionIds { fun normalize(raw: String): String? }   // 32桁小文字hexに正規化。UUID(ハイフン有無)、notion.so のURL末尾のIDを受け付ける
  sealed interface Verdict { data class Allow(val argsJson: String) : Verdict; data class Deny(val reason: String) : Verdict }
  class NotionScopePolicy(databaseId: String, parentOf: suspend (pageId: String) -> String?) {
    fun isExposed(toolName: String): Boolean                 // 検索・閲覧・ページ作成・ページ更新のみ true
    suspend fun audit(toolName: String, argsJson: String): Verdict
  }
  class PolicyToolHost(inner: ToolHost, policy: NotionScopePolicy, notionServerId: String) : ToolHost
  ```
  Notionサーバー以外のツールは素通し。想定ツール名は `notion-search`, `notion-fetch`, `notion-create-pages`, `notion-update-page`（`tools/list` で実際の名前と引数形を確認し、`isExposed` の表と引数の取り出し方に反映する）。`notion-move-pages` など上記以外は `isExposed=false`。

- [ ] **Step 1:** 失敗するテストを書く:
  - `NotionIds.normalize`: `"1429989f-e8ac-4eff-bc8f-57f56486db54"`, ハイフン無し, 大文字, `https://www.notion.so/Title-1429989fe8ac4effbc8f57f56486db54?pvs=4` がすべて同じ値になる。`"abc"` は null。
  - 検索: 範囲指定の引数が強制的に専用DBへ書き換えられる（LLMが別のDBや範囲指定なしを渡しても上書き）。
  - 作成: 親が専用DB（表記揺れ含む）なら Allow、親が別DB／ページ／未指定なら Deny。
  - 更新・閲覧: `parentOf(pageId)` が専用DBなら Allow、別なら Deny、`parentOf` が null（解決できない）なら Deny。更新で親の変更を含む引数は Deny。
  - `PolicyToolHost.listTools()` は `isExposed` のものだけを返し、`notion-move-pages`・削除系は含まない。`call` で Deny のときは inner を呼ばず `ToolResult("この操作は許可されていません: …", isError=true)`。非Notionサーバーのツールは素通し。
  - `parentOf` の結果は同じIDに対してキャッシュされる（呼び出しが1回）。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*NotionIdsTest' --tests '*NotionScopePolicyTest' --tests '*PolicyToolHostTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。`parentOf` は `McpHub` 経由で `notion-fetch` を呼んで親IDを読む実装を、アプリ配線時（Task 18）に渡す。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(memory): notion scope policy`

### Task 16: 要約と記録（`MemoryRecorder`）と再送キュー

**Files:**
- Create: `memory/Summarizer.kt`, `memory/MemoryRecorder.kt`, `memory/NotionWriter.kt`, `memory/PendingOpWorker.kt`; Modify: `data/Entities.kt`（`PendingOpEntity`）, `data/Daos.kt`
- Test: `app/src/test/.../memory/MemoryRecorderTest.kt`, `.../memory/PendingOpWorkerTest.kt`

**Interfaces:**
- Consumes: `LlmClient`（Task 7）, `ChatRepository`（Task 12）, `ToolHost`（Task 11）。
- Produces:
  ```kotlin
  interface NotionWriter {
    suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant): String  // pageId
    suspend fun appendSummary(pageId: String, text: String, at: Instant)
    suspend fun ensureDatabaseProperties(databaseId: String)   // タイトル/日時/キャラ/LLM が無ければ追加
  }
  class Summarizer(client: () -> LlmClient?, model: () -> String) { suspend fun summarize(userText: String, assistantText: String): String? }
  enum class PendingKind { CREATE_PAGE, APPEND }
  class MemoryRecorder(writer: NotionWriter, summarizer: Summarizer, chats: ChatRepository, pending: PendingOpDao, databaseId: () -> String?) {
    suspend fun onTurnComplete(session: SessionRow, characterName: String, llmLabel: String, userText: String, assistantText: String, now: Instant)
    suspend fun flush()     // 先頭から順に実行。失敗したら止める
  }
  ```
  `NotionWriter` の実装は `McpNotionWriter`（アプリが `McpHub` の Notion ツールを直接呼ぶ。Task 15 の範囲内の操作だけ）。

- [ ] **Step 1:** 失敗するテスト（`FakeNotionWriter`, `FakeSummarizer`, in-memory Room）:
  - 最初のターンで `createSessionPage` → `appendSummary` の順に呼ばれ、`SessionRow.notionPageId` が保存される。2ターン目以降は `appendSummary` のみ。
  - `databaseId` が null（Notion未設定）なら何もしない（例外にならない）。
  - `createSessionPage` が失敗 → キューに `CREATE_PAGE` と `APPEND` が順に積まれ、`onTurnComplete` は例外を投げない。
  - `flush`: 同一セッションで `CREATE_PAGE` が成功するまで `APPEND` は実行されない。失敗した操作で止まり、以降を飛ばさない。成功した操作は再送されない。作成が成功したら以降の `APPEND` は新しい `pageId` を使う。
  - 要約の生成に失敗したら、`"ユーザー: …\nキャラ: …"` の原文の短縮を要約の代わりに使う。
  - 再開したセッション（`notionPageId` あり）は、同じページに追記する。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*MemoryRecorderTest' --tests '*PendingOpWorkerTest'` Expected: FAIL
- [ ] **Step 3:** 実装する。`PendingOpWorker` は WorkManager の `CoroutineWorker` で、`flush()` を呼び、失敗時は `Result.retry()`（バックオフ付き）。ネットワーク接続を制約にする。
- [ ] **Step 4:** Run: 同上 Expected: PASS
- [ ] **Step 5:** Commit `feat(memory): summarizer, recorder and pending-op queue`

### Task 17: （条件付き）Notion REST代替

Task 2 で「Notion MCPが戻り先URLを受理しない」と判定された場合のみ実施する。受理された場合は、このタスクを飛ばして `docs/superpowers/spikes/…` に「不要」と書く。

**Files:**
- Create: `memory/NotionRestToolHost.kt`
- Test: `app/src/test/.../memory/NotionRestToolHostTest.kt`

**Interfaces:**
- Produces: `class NotionRestToolHost(token: () -> String?, http: OkHttpClient) : ToolHost, NotionWriter`。ツールは `notion-search`, `notion-fetch`, `notion-create-pages`, `notion-update-page` と同名・同引数形式で公開し、内部ではNotion REST APIの `Authorization: Bearer <内部連携トークン>` を使う。専用DBにだけ連携を共有してもらうよう、設定画面の説明文に書く（Task 19）。

- [ ] **Step 1:** MockWebServerで失敗するテストを書く: 各ツールが正しいREST呼び出し（`/v1/search`, `/v1/pages/{id}`, `/v1/pages`, `PATCH /v1/pages/{id}`, `PATCH /v1/blocks/{id}/children`）に変換される。`NotionScopePolicy`（Task 15）と同じ `PolicyToolHost` で包めること。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*NotionRestToolHostTest'` Expected: FAIL
- [ ] **Step 3:** 実装し、Run: 同上 Expected: PASS
- [ ] **Step 4:** Commit `feat(memory): notion REST fallback`

---

## Phase D — 画面とまとめ

### Task 18: 配線とチャット画面

**Files:**
- Create: `AppContainer.kt`（依存の組み立て）, `ui/ChatViewModel.kt`, `ui/ChatScreen.kt`, `ui/HistoryOverlay.kt`; Modify: `MainActivity.kt`
- Test: `app/src/test/.../ui/ChatViewModelTest.kt`

**Interfaces:**
- Consumes: Task 5, 6, 10〜16 の各クラス。
- Produces: `class ChatViewModel(...) { val uiState: StateFlow<ChatUiState>; fun send(text: String); fun newConversation(); fun switchCharacter(id: Long); fun switchLlm(selection: LlmSelection); fun resume(sessionId: Long); fun report(messageId: Long) }`。`ChatUiState(messages: List<MessageRow>, streamingText: String, toolStatus: String?, error: LlmException?, currentCharacter: Character?, llm: LlmSelection?, scrimVisible: Boolean)`。

- [ ] **Step 1:** 失敗するテストを書く（Fakeで）: `send` が30分超で新セッションを作り、`MemoryRecorder.onTurnComplete` を呼ぶ。`EmotionDetected` で `AvatarController.apply` が呼ばれ、返事の表示後（`TurnComplete` から約5秒、テストでは仮想時間）に `NEUTRAL` へ戻る。`switchCharacter` は必ず新セッション。`switchLlm` は同じセッションを続ける。`resume` は30分ルールをその直後は適用しない。LLM失敗でエラー状態になり、再送で同じ入力を再度送る。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*ChatViewModelTest'` Expected: FAIL
- [ ] **Step 3:** `ChatViewModel` を実装し、`AppContainer` で `PolicyToolHost(McpHub, NotionScopePolicy(...))` を `ChatEngine` に渡す（`parentOf` は Notion の `notion-fetch` 結果から親IDを読む）。
- [ ] **Step 4:** `ChatScreen` を実装する: 全画面の `AvatarView`（`AndroidView`）、上部バー（☰ / `プロバイダー: モデル ▾` / ⚙）、下部の入力欄。`HistoryOverlay` は仕様§4どおり、上ほど透明になるグラデーションマスク（上端は完全に透明）で直近の履歴を重ね、上スワイプで背景全体にスクリムをかけて全履歴を読めるモードにし、最下部に戻ったら通常に戻る。返事の長押しでコピー/報告（メール作成インテント）。ツール実行中は小さな表示を出す。
- [ ] **Step 5:** Run: `./gradlew :app:testDebugUnitTest` Expected: PASS。実機で、1往復・感情による表情変化・履歴の透過・スワイプ・画面回転を手動確認する。
- [ ] **Step 6:** Commit `feat(ui): chat screen and wiring`

### Task 19: 設定・オンボーディング・過去の会話一覧

**Files:**
- Create: `ui/settings/CharacterEditScreen.kt`, `ui/settings/LlmSettingsScreen.kt`, `ui/settings/BackgroundSettingsScreen.kt`, `ui/settings/McpSettingsScreen.kt`, `ui/settings/NotionSettingsScreen.kt`, `ui/onboarding/OnboardingScreen.kt`, `ui/SessionListScreen.kt`
- Test: `app/src/test/.../ui/settings/NotionSettingsViewModelTest.kt`, `.../ui/SessionListViewModelTest.kt`

**Interfaces:**
- Consumes: `CharacterRepository`, `SettingsStore`, `SecretStore`, `McpHub`, `McpOAuth`, `ChatRepository`, `AssetImporter`。
- Produces: `NotionSettingsViewModel { fun setDatabase(urlOrId: String): Result<Unit>; fun pendingCount(): Flow<Int> }`（`NotionIds.normalize` で検証し、`ensureDatabaseProperties` を呼ぶ）。`SessionListViewModel { val sessions: Flow<List<SessionRow>>; fun resume(id: Long); fun delete(id: Long) }`。

- [ ] **Step 1:** 失敗するテストを書く: `setDatabase("不正な文字列")` は失敗を返し保存しない。正しいURLはIDに正規化して保存し `ensureDatabaseProperties` を1回呼ぶ。`pendingCount` が未送信件数を流す。`SessionListViewModel.delete` は端末内のみ削除しNotionの書き込みを呼ばない。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest --tests '*NotionSettingsViewModelTest' --tests '*SessionListViewModelTest'` Expected: FAIL
- [ ] **Step 3:** 各画面を実装する。キャラ編集: PMXフォルダ取り込み（`ACTION_OPEN_DOCUMENT_TREE`）、性格の自由記述、待機VMD複数選択、感情ごとのモーフ名（読み込んだモデルのモーフ一覧から選ぶ）・強さ・アクションVMD、位置/拡大/回転。LLM: プロバイダーごとのキー入力、モデル一覧から選択（取れなければ直接入力）。背景: 画像/動画の選択（MIMEで判別）。MCP: サーバーの追加、認証方式、OAuthログイン開始、ツールごとのオン/オフ。Notion: DBのURL貼り付け、未送信件数。オンボーディング: キャラ取り込み → LLMキー → Notion接続（スキップ可）。☰メニューから `SessionListScreen` を開く。
- [ ] **Step 4:** Run: `./gradlew :app:testDebugUnitTest` Expected: PASS
- [ ] **Step 5:** Commit `feat(ui): settings, onboarding and session list`

### Task 20: 配布準備と結合確認

**Files:**
- Modify: `app/build.gradle.kts`（release設定、R8）, `app/src/main/assets/THIRD_PARTY_LICENSES.txt`（Compose/Room/OkHttp等の追記）, `AndroidManifest.xml`

- [ ] **Step 1:** 設定画面に、ライセンス表示画面と、キーはこの端末にだけ保存される旨の説明を入れる。
- [ ] **Step 2:** Run: `./gradlew :app:testDebugUnitTest :app:assembleRelease` Expected: BUILD SUCCESSFUL、全テストPASS
- [ ] **Step 3:** 実機で結合確認する（結果をコミットメッセージに書く）: 4プロバイダーでそれぞれ1往復／Notionに専用DBのページが1枚でき、2ターン目が同じページに追記される／「前に話した〇〇は？」でキャラがNotionを検索して答える／機内モードで1往復してから復帰すると、未送信分が順番に送られる／専用DBの外のページを読ませようとしても拒否される／過去の会話を再開して追記が同じページに入る。
- [ ] **Step 4:** Commit `chore: release configuration and licenses`
