# 写真の送信と「編集して分岐」 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** チャットに写真（カメラ／ギャラリー、複数枚、一言付き）を送ってキャラクターに見てもらえるようにし、送ったメッセージを編集して別の会話として分岐できるようにする。

**Architecture:** LLM 層に画像付きユーザーメッセージと `images` 能力フラグを足し、3 クライアントがそれぞれの形式で送る。写真は取り込み時に縮小した JPEG を `filesDir/attachments/` に置き、Room の `attachments` テーブルでメッセージに結び付ける。分岐は `ChatRepository.branch` が元会話の前半を新セッションへ 1 トランザクションでコピーし、ViewModel はその新セッションに切り替えてから通常の送信を行う。

**Tech Stack:** Kotlin, Jetpack Compose (Material3), Room 2.6.1, OkHttp, kotlinx.serialization, Robolectric 4.13 + MockWebServer, androidx.exifinterface（新規）

**Spec:** `docs/superpowers/specs/2026-11-03-photos-and-branching-design.md`

## Global Constraints

- テスト実行: `cd /var/home/nord14541/Downloads/android-chatapp && JAVA_HOME=~/.jdks/jbr-21.0.11 ./gradlew :app:testDebugUnitTest --tests '<FQCN>'`（java は PATH に無い）。
- DB は未リリース方針で **version 1 のまま**エンティティを変更し、`app/schemas/uk.nordtek.characterchat.data.AppDatabase/1.json` を再生成してコミットする（マイグレーションは書かない）。
- 1 メッセージの写真は最大 **4** 枚。縮小は長辺 **1568px** 以内、JPEG 品質 **85**、EXIF の向きを反映、EXIF は書き出さない。
- 実画像を送るのは直近 **3** ユーザーターン（今回のターンを含む）の写真だけ。それ以外は本文の先頭に `[写真N枚]` を付けて置き換える（本文が空なら `[写真N枚]` のみ）。
- 能力はプロバイダー単位: OPENAI / SAKANA / ANTHROPIC / GEMINI すべて `images = true`（ユーザー確認済み: Sakana は画像対応の前提）。
- CAMERA 権限はマニフェストに**宣言しない**。写真を Notion に送らない。音声モードからの写真送信は扱わない。
- 文言（strings.xml、そのまま使う）:
  - `chat_attach` = 写真を添付 / `chat_attach_camera` = カメラで撮る / `chat_attach_gallery` = ギャラリーから選ぶ
  - `chat_photos_unsupported` = いまのモデル（%1$s）は画像に対応していません
  - `chat_photos_maybe_unsupported` = いまのモデルは画像に対応していないかもしれません
  - `chat_retry_without_photos` = 写真なしで送り直す
  - `chat_photo_unreadable` = この写真は読み込めませんでした
  - `chat_photos_limit` = 写真は1回に4枚までです（最初の4枚を使います）
  - `chat_branch_edit` = 編集して分岐 / `chat_branch_banner` = ✎ 分岐して送信（元の会話は残ります）
  - `sessions_branch_mark` = （分岐）
- プロバイダー表示名（%1$s）: OPENAI=OpenAI, SAKANA=Sakana, ANTHROPIC=Anthropic, GEMINI=Gemini。

## Review Focus

1. **写真付きメッセージを含む会話の削除** — 会話を消したらその写真ファイルも消え、分岐先の写真（別ファイル）は残る。→ Task 2 / Task 6 のテスト。
2. **送信失敗後の再試行** — 通常の「再試行」は同じ写真で再送し、写真が二重に保存されない。→ Task 4 のテスト。
3. **写真だけ（本文空）のメッセージの分岐編集** — 入力欄は空、写真だけがサムネイルに入り、そのまま送れる。→ Task 7 のテスト。
4. **応答待ち中の分岐・写真追加** — busy 中は「編集して分岐」が無効、送信もされない。→ Task 7 のテスト。
5. **画像非対応モデルに切り替えたとき、すでに選んである写真** — 📎 は無効化、送信は止めて `chat_photos_unsupported` を出し、写真は入力欄に残す。→ Task 4 のテスト。

---

### Task 1: LLM 層の画像対応

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/llm/LlmClient.kt`
- Modify: `llm/AnthropicClient.kt`（`mergedMessages`）, `llm/GeminiClient.kt`（`mergedContents`）, `llm/OpenAiCompatClient.kt`（`messageJson`）, `llm/ProviderRegistry.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/llm/{AnthropicClientTest,GeminiClientTest,OpenAiCompatClientTest,ProviderRegistryTest}.kt`

**Interfaces:**
- Produces:
  - `data class LlmImage(val mimeType: String, val base64: String)`
  - `LlmMessage.User(val text: String, val images: List<LlmImage> = emptyList())`
  - `LlmCapabilities(streaming: Boolean, tools: Boolean, images: Boolean = false)`
  - `LlmException(kind, message, cause = null, val httpCode: Int? = null)` — `LlmErrors.fromResponse` が `httpCode = response.code` を入れる。

- [ ] **Step 1: 失敗するテストを書く**（各クライアントテストに追加、MockWebServer で受けたリクエスト JSON を検査）
  - `AnthropicClientTest.userImagesBecomeImageBlocksBeforeText`: `User("見て", listOf(LlmImage("image/jpeg","QUJD")))` → 最後の user の `content` が `[{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"QUJD"}}, {"type":"text","text":"見て"}]`。
  - `AnthropicClientTest.imageOnlyUserOmitsTextBlock`: text `""` → content は image ブロック 1 個のみ。
  - `GeminiClientTest.userImagesBecomeInlineDataParts`: parts = `[{"inline_data":{"mime_type":"image/jpeg","data":"QUJD"}}, {"text":"見て"}]`。空テキストなら text part なし。
  - `OpenAiCompatClientTest.userImagesBecomeContentArray`: content = `[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,QUJD"}}, {"type":"text","text":"見て"}]`。空テキストなら text 要素なし。
  - `OpenAiCompatClientTest.textOnlyUserKeepsStringContent`: 画像なしは `content` が文字列 `"見て"` のまま。
  - `*ClientTest.errorCarriesHttpCode`: 400 応答 → `LlmException.httpCode == 400`。
  - `ProviderRegistryTest.imageCapabilities`: 4 プロバイダーすべて `capabilities.images == true`（既存の Sakana ピン留めテストも `images=true` に更新）。

- [ ] **Step 2: 失敗を確認** — `--tests 'uk.nordtek.characterchat.llm.*'` → 新規テストがコンパイルエラー/FAIL。

- [ ] **Step 3: 実装** — 型を追加し、3 シリアライザで「画像を先、テキスト（空でなければ）を後」の順に組む。`SAKANA_CAPABILITIES` を `images = true` にする（OpenAI 互換クライアントの Sakana と OpenAI の両方）。

- [ ] **Step 4: 通過を確認** — 同コマンドで PASS（既存テストも全て PASS）。

- [ ] **Step 5: Commit** — `feat(llm): image parts in user messages and an images capability`

---

### Task 2: 添付の保存（DB・ファイル・履歴）

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/AttachmentFiles.kt`
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/PhotoText.kt`
- Modify: `data/Entities.kt`, `data/Daos.kt`, `data/AppDatabase.kt`, `chat/ChatRepository.kt`, `AppContainer.kt`（`chats` に `DirAttachmentFiles(File(filesDir,"attachments"))` を渡し、起動時に `sweepOrphanAttachments(olderThan = 起動時刻)` を appScope で 1 回実行）, `app/schemas/.../1.json`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ChatRepositoryTest.kt`, `chat/PhotoTextTest.kt`

**Interfaces:**
- Consumes: Task 1 の `LlmImage`, `LlmMessage.User(text, images)`
- Produces:
  - `@Entity("attachments") AttachmentEntity(id: Long = 0, messageId: Long /*FK messages CASCADE, index*/, ordinal: Int, path: String /*attachments 直下のファイル名*/, mimeType: String, width: Int, height: Int)`
  - `data class AttachmentRow(val id: Long, val path: String, val mimeType: String, val width: Int, val height: Int)`、`MessageRow.attachments: List<AttachmentRow> = emptyList()`
  - `data class NewAttachment(val path: String, val mimeType: String, val width: Int, val height: Int)`
  - `interface AttachmentFiles { val root: File; fun read(path: String): ByteArray; fun copy(path: String): String /*新ファイル名*/; fun delete(path: String); fun list(): List<String> }`、`class DirAttachmentFiles(override val root: File) : AttachmentFiles`
  - `class ChatRepository(dao: ChatDao, files: AttachmentFiles)`
  - `suspend fun append(sessionId, role, text, emotion, now, llmLabel = null, attachments: List<NewAttachment> = emptyList())` — メッセージと添付を 1 トランザクションで挿入（セッションが無効なら何も入れない）。
  - `observeMessages` は添付を `ordinal` 順で含める。
  - `suspend fun toHistory(sessionId: Long, imagesAllowed: Boolean, recentImageTurns: Int = 3): List<LlmMessage>`
  - `suspend fun deleteLocal(sessionId)` — 削除前に添付パスを集め、DB 削除後にファイルを消す。
  - `suspend fun sweepOrphanAttachments(olderThan: Instant)` — `files.list()` のうち DB に無く、更新日時が `olderThan` より前のものを削除（起動直後に追加された下書き写真を消さないため）。
  - `object PhotoText { fun placeholder(count: Int, text: String): String }` — `count==0` → text、本文空 → `"[写真N枚]"`、それ以外 → `"[写真N枚] $text"`。
  - `fun LlmMessage.User.withoutImages(): LlmMessage.User` — 画像を `PhotoText.placeholder` に置換（PhotoText.kt に置く）。

- [ ] **Step 1: 失敗するテストを書く**（`ChatRepositoryTest` は `TemporaryFolder` で `DirAttachmentFiles` を作る）
  - `appendStoresAttachmentsInOrder`: 2 枚付きで append → `observeMessages().first()[0].attachments.map{it.path} == listOf("a.jpg","b.jpg")`。
  - `historySendsImagesOnlyForLastThreeUserTurns`: 写真 1 枚ずつのユーザーターンを 4 つ → `toHistory(id, true)` の 1 番目の User は `images` 空かつ text が `"[写真1枚] q1"`、2〜4 番目は `images.size == 1` で base64 がファイル内容と一致。
  - `historyReplacesAllImagesWhenNotAllowed`: `imagesAllowed=false` → 全 User の images 空、text に `[写真1枚]`。
  - `historyMissingFileFallsBackToPlaceholder`: ファイルを消してから toHistory → 例外なし、その写真は `[写真1枚]` 扱い。
  - `deleteLocalRemovesAttachmentFiles`: deleteLocal 後、そのファイルが存在しない。
  - `sweepRemovesOnlyOldUnreferencedFiles`: 参照あり 1・古い孤立 1・新しい孤立 1（olderThan より後）→ 古い孤立のみ削除。
  - `PhotoTextTest`: `placeholder(0,"x")=="x"`, `placeholder(2,"")=="[写真2枚]"`, `placeholder(1,"見て")=="[写真1枚] 見て"`。

- [ ] **Step 2: 失敗を確認** — `--tests 'uk.nordtek.characterchat.chat.*'`

- [ ] **Step 3: 実装** — エンティティ追加、`ChatDao` に添付の挿入・取得（`messageId IN (...)`）・セッション単位のパス取得・全パス取得を追加し、`@Transaction appendWithAttachments`。`observeMessages` は Room の `@Relation`（`MessageWithAttachments`）で取る。既存の `ChatRepository(db.chatDao())` 呼び出し（テスト含む）は全て `files` を渡すよう直す。スキーマ JSON を再生成。

- [ ] **Step 4: 通過を確認** — `./gradlew :app:testDebugUnitTest` 全体 PASS。

- [ ] **Step 5: Commit** — `feat(chat): store photo attachments with messages`

---

### Task 3: 写真の取り込み（縮小・向き補正・EXIF 除去）

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/chat/PhotoImporter.kt`
- Modify: `app/build.gradle.kts`（`androidx.exifinterface:exifinterface:1.3.7`）, `THIRD_PARTY_LICENSES.md` / `app/src/main/assets/THIRD_PARTY_LICENSES.txt`（Apache-2.0 の AndroidX 行が既にあれば対象に含まれることを確認、無ければ追記）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/PhotoImporterTest.kt`

**Interfaces:**
- Consumes: Task 2 の `AttachmentFiles`, `NewAttachment`
- Produces:
  - `object PhotoSizing { fun target(width: Int, height: Int, maxLong: Int = 1568): Pair<Int, Int> }` — 長辺が maxLong 以下ならそのまま、超えるなら縦横比を保って縮小（丸め: `roundToInt`、最小 1）。
  - `class PhotoImporter(private val resolver: ContentResolver, private val files: AttachmentFiles)`
    - `suspend fun import(uri: Uri): NewAttachment?` — 読めなければ null。出力は `<UUID>.jpg`、`image/jpeg`、width/height は回転後の値。
    - `fun discard(a: NewAttachment)` — 未送信の下書き写真を消す（`files.delete`）。
  - `interface PhotoSource { suspend fun import(uri: Uri): NewAttachment?; fun discard(a: NewAttachment) }` — `PhotoImporter` が実装。ViewModel はこれだけに依存し、テストはフェイクを使う。

- [ ] **Step 1: 失敗するテストを書く**（`@GraphicsMode(GraphicsMode.Mode.NATIVE)` + Robolectric、テスト内で Bitmap を作り `file://` に保存して Uri にする）
  - `PhotoSizing`: `target(4000,3000)==(1568,1176)`, `target(1000,800)==(1000,800)`, `target(3000,4000)==(1176,1568)`。
  - `importDownscalesToMaxLongSide`: 3000×2000 PNG → 戻り値 1568×1045、ファイルが JPEG（先頭 `FF D8`）。
  - `importAppliesExifRotationAndDropsExif`: 400×200 JPEG に `Orientation=ROTATE_90` と GPS タグ → 結果 200×400、出力ファイルの `ExifInterface` に GPS 緯度が無く Orientation が UNDEFINED/NORMAL。
  - `importReturnsNullForNonImage`: テキストファイル → null、attachments に何も増えない。

- [ ] **Step 2: 失敗を確認** — `--tests 'uk.nordtek.characterchat.chat.PhotoImporterTest'`

- [ ] **Step 3: 実装** — `inSampleSize` で粗く縮小してから `Bitmap.createScaledBitmap`、`ExifInterface(stream)` の向きで `Matrix` 回転、`compress(JPEG, 85)` で新規ファイルへ（EXIF をコピーしないので位置情報は残らない）。IO は `Dispatchers.IO`。

- [ ] **Step 4: 通過を確認**

- [ ] **Step 5: Commit** — `feat(chat): import photos as downscaled, exif-free JPEGs`

---

### Task 4: 写真付き送信の流れ（Engine・ViewModel）

**Files:**
- Modify: `chat/ChatEngine.kt`, `ui/ChatViewModel.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ChatEngineTest.kt`, `ui/ChatViewModelTest.kt`（`ScriptedTurns.Request` に `images` を追加）

**Interfaces:**
- Consumes: Task 1〜3 全部
- Produces:
  - `ChatTurnSource.send(character, history, userText, model, userImages: List<LlmImage>)`（fun interface。`ChatEngine.send` は `userImages: List<LlmImage> = emptyList()` を受け、最後の `LlmMessage.User(userText, userImages)` に入れる）
  - `ChatDeps.photos: PhotoSource`（Task 3）。AppContainer は `PhotoImporter(contentResolver, files)` を渡す。
  - `ChatUiState` 追加: `draftText: String = ""`, `draftPhotos: List<NewAttachment> = emptyList()`, `photosSupported: Boolean = false`, `notice: ChatNotice? = null`
  - `enum class ChatNotice { PHOTOS_UNSUPPORTED, PHOTO_UNREADABLE, PHOTOS_LIMIT }`（文言は UI が strings.xml から引く。PHOTOS_UNSUPPORTED は `llm.provider` の表示名を差し込む）
  - `ChatError(kind, message, canRetry, canRetryWithoutPhotos: Boolean = false)`
  - VM: `fun setDraftText(t: String)`, `fun addPhotos(uris: List<Uri>)`, `fun removePhoto(index: Int)`, `fun onAttachPressed(): Boolean`（非対応なら notice を出して false）, `fun dismissNotice()`, `fun send()`（引数なし。draft を使う。従来の `send(text)` は `setDraftText(text); send()` の薄いラッパーとして残す: 音声モードとテストが使う）, `fun retryWithoutPhotos()`
  - `Turn` に `images: List<LlmImage>` と `photoCount: Int` を追加。

- [ ] **Step 1: 失敗するテストを書く**
  - `ChatEngineTest.userImagesGoToLastUserMessage`: `send(..., userImages = listOf(img))` → クライアントが受けた最後の User の images == `[img]`。
  - `ChatViewModelTest.sendWithPhotosStoresAttachmentsAndSendsImages`: フェイク PhotoSource で 2 枚 add → `send()` → DB の user メッセージに添付 2、`turns.requests[0].images.size == 2`、送信後 `draftPhotos` 空・`draftText` 空。
  - `photoOnlySendIsAllowed`: 本文空・写真 1 → 送信される、`requests[0].text == ""`。
  - `emptyDraftDoesNothing`: 本文空・写真 0 → requests 空。
  - `addPhotosOverLimitKeepsFirstFourAndNotices`: 6 URI → draftPhotos 4、notice == PHOTOS_LIMIT、5・6 枚目は import されない。
  - `unreadablePhotoIsSkippedWithNotice`: import が null → draftPhotos 増えず、notice == PHOTO_UNREADABLE。
  - `unsupportedModelBlocksPhotoSend`（Review Focus 5）: `photosSupported=false` の状態で写真 1 枚 → `send()` で requests 空、notice == PHOTOS_UNSUPPORTED、draftPhotos は 1 のまま。`onAttachPressed()` は false。
  - `historyUsesImagesAllowedFromCapability`: `images=false` のフェイククライアントで過去の写真付き会話を送る → history の User に images 無し・`[写真1枚]`。
  - `retryResendsSamePhotosWithoutDuplicating`（Review Focus 2）: 1 回目 Failed(canRetry) → `retry()` → requests[1].images.size == 1、DB の添付行は 1 のまま。
  - `badRequestWithPhotosOffersRetryWithoutPhotos`: Failed(`LlmException(OTHER, "x", httpCode=400)`) かつ写真あり → `error.canRetryWithoutPhotos == true`、message は `chat_photos_maybe_unsupported` の文言。写真なしターンの 400 は false。401/403/429 は false。
  - `retryWithoutPhotosStripsAllImages`: → requests[1].images 空、`text == "[写真1枚] 見て"`、history 内の User にも images 無し。DB の添付は残る。
  - `memoryGetsPlaceholderText`: 写真 2 枚＋"見て" → `recorded[0].userText == "[写真2枚] 見て"`。

- [ ] **Step 2: 失敗を確認** — `--tests 'uk.nordtek.characterchat.chat.ChatEngineTest' --tests 'uk.nordtek.characterchat.ui.ChatViewModelTest'`

- [ ] **Step 3: 実装** — `photosSupported` は `llm` 変化時に `deps.clientFor(sel)?.capabilities?.images == true`。`send()` で history は `chats.toHistory(id, photosSupported)`、今回分の画像は draft ファイルを base64 化。`removePhoto` と会話リセット時の未送信写真は `photos.discard`。

- [ ] **Step 4: 通過を確認** — 全テスト PASS。

- [ ] **Step 5: Commit** — `feat(chat): send photos with a turn, with unsupported-model handling`

---

### Task 5: 写真の UI（添付・サムネイル・吹き出し・拡大）

**Files:**
- Modify: `ui/ChatScreenContent.kt`（`InputBar` を VM の `draftText` で制御する形に変更、`Bubble` に写真グリッド）, `ui/ChatScreen.kt`（ランチャー登録）, `ui/chat/ChatTags.kt`, `res/values/strings.xml`, `AndroidManifest.xml`（`androidx.core.content.FileProvider`、authority `${applicationId}.photos`）, `res/xml/photo_paths.xml`（`<cache-path name="camera" path="camera/"/>`）
- Create: `ui/chat/PhotoViewer.kt`（全画面表示の Dialog）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/ChatScreenContentTest.kt`

**Interfaces:**
- Consumes: Task 4 の state と VM 関数
- Produces: `ChatCallbacks` 追加 `onDraftChange: (String) -> Unit`, `onAttachCamera: () -> Unit`, `onAttachGallery: () -> Unit`, `onAttachPressed: () -> Boolean`, `onRemovePhoto: (Int) -> Unit`, `onRetryWithoutPhotos: () -> Unit`, `onDismissNotice: () -> Unit`；`onSend: () -> Unit` に変更。`ChatTags.ATTACH`, `ATTACH_CAMERA`, `ATTACH_GALLERY`, `DRAFT_PHOTO`（index 付き `"draft_photo_$i"`）, `BUBBLE_PHOTO`, `RETRY_WITHOUT_PHOTOS`。
- 画像表示は `BitmapFactory.decodeFile` + `inSampleSize` を `produceState` で IO 読み込み（依存追加なし。判断: 計画）。

- [ ] **Step 1: 失敗するテストを書く**（Compose UI テスト）
  - `attachOpensCameraAndGalleryChoices`: ATTACH クリック → `カメラで撮る` と `ギャラリーから選ぶ` が表示。
  - `attachDisabledLooksDimmedAndShowsNotice`: `photosSupported=false` かつ `onAttachPressed` が false → 選択肢は出ない。notice=PHOTOS_UNSUPPORTED、llm.provider=GEMINI のとき `いまのモデル（Gemini）は画像に対応していません` が表示（テストでは能力 false のフェイクを使う）。
  - `draftPhotoRemoveCallsBack`: draftPhotos 2 → `draft_photo_1` の ✕ で `onRemovePhoto(1)`。
  - `sendEnabledWithPhotoOnly`: draftText 空・draftPhotos 1 → 送信ボタン有効。
  - `userBubbleShowsPhotos`: 添付 3 のメッセージ → BUBBLE_PHOTO が 3 つ。クリックでビューアが開く。
  - `retryWithoutPhotosButtonShownWhenOffered`: `error.canRetryWithoutPhotos` → `写真なしで送り直す` が表示、クリックでコールバック。

- [ ] **Step 2: 失敗を確認** — `--tests 'uk.nordtek.characterchat.ui.ChatScreenContentTest'`

- [ ] **Step 3: 実装** — ChatScreen で `PickMultipleVisualMedia(4)` と `TakePicture`（cache/camera/ の一時ファイル、成功時に `viewModel.addPhotos(listOf(uri))`、その後一時ファイル削除）を登録。

- [ ] **Step 4: 通過を確認** — 全テスト PASS、`./gradlew :app:assembleDebug` 成功。

- [ ] **Step 5: Commit** — `feat(ui): attach photos from camera or gallery and show them in bubbles`

---

### Task 6: 分岐のデータ処理

**Files:**
- Modify: `data/Entities.kt`（`SessionEntity` に `branchedFromSessionId: Long? = null`, `branchedFromMessageId: Long? = null`）, `data/Daos.kt`, `chat/ChatRepository.kt`, `ui/sessions/SessionListViewModel.kt`, `ui/sessions/SessionListContent.kt`, スキーマ JSON
- Test: `chat/ChatRepositoryTest.kt`, `ui/sessions/SessionListViewModelTest.kt`, `ui/sessions/SessionListContentTest.kt`

**Interfaces:**
- Consumes: Task 2 の添付・`AttachmentFiles.copy`
- Produces:
  - `SessionRow.branchedFromSessionId: Long?`
  - `suspend fun ChatRepository.branch(sourceSessionId: Long, atMessageId: Long, now: Instant): SessionRow` — `atMessageId` より前（createdAt, id 順）のメッセージを `createdAt/emotion/llmLabel` を保ったまま新セッションへ。添付は `files.copy` で別ファイル化。新セッション: 同 characterId、`startedAt=lastActivityAt=now`、`title` は元タイトル、`notionPageId=null`、`branchedFrom*` 設定。元セッションが削除済み・`atMessageId` が元セッションの user メッセージでなければ `IllegalArgumentException`。DB 失敗時はコピー済みファイルを消す。
  - `SessionItem.isBranch: Boolean`
  - `suspend fun ChatRepository.copyAttachmentsForDraft(messageId: Long): List<NewAttachment>` — そのメッセージの添付を `files.copy` で複製して返す（分岐編集の下書き用）。

- [ ] **Step 1: 失敗するテストを書く**
  - `branchCopiesMessagesBeforeEditPoint`: u1,a1,u2,a2 で u2 を指定 → 新セッションのメッセージは `[u1,a1]`、text/emotion/llmLabel/createdAt 一致。
  - `branchLeavesSourceUntouched`: 元セッションのメッセージ・添付・lastActivityAt・title が不変。
  - `branchCopiesAttachmentsToNewFiles`（Review Focus 1）: u1 に写真 → 新セッション側の path ≠ 元 path、内容同一。元セッションを `deleteLocal` しても分岐側ファイルは残る。
  - `branchOfBranchWorks`: 分岐からさらに分岐 → `branchedFromSessionId` が 1 段目の分岐の id。
  - `branchRejectsAssistantMessageOrDeletedSource`: → `IllegalArgumentException`。
  - `SessionListViewModelTest.branchItemIsMarked` と `SessionListContentTest.branchShowsMark`: `isBranch` → タイトル横に `（分岐）`。

- [ ] **Step 2: 失敗を確認**

- [ ] **Step 3: 実装** — `ChatDao` に `@Transaction` の分岐挿入（セッション＋メッセージ＋添付）。ファイルコピーはトランザクション前に行い、失敗時に掃除。

- [ ] **Step 4: 通過を確認** — 全テスト PASS。

- [ ] **Step 5: Commit** — `feat(chat): branch a conversation at a user message`

---

### Task 7: 編集して分岐（ViewModel・UI）

**Files:**
- Modify: `ui/ChatViewModel.kt`, `ui/ChatScreenContent.kt`（`Bubble` の長押しメニュー、入力欄上のバナー）, `ui/ChatScreen.kt`, `ui/chat/ChatTags.kt`, `res/values/strings.xml`
- Test: `ui/ChatViewModelTest.kt`, `ui/ChatScreenContentTest.kt`

**Interfaces:**
- Consumes: Task 4 の draft、Task 6 の `branch`
- Produces:
  - `ChatUiState.branchFromMessageId: Long? = null`
  - VM: `fun startBranchEdit(messageId: Long)`（busy 中・user 以外は無視。draftText に元文、draftPhotos に `chats.copyAttachmentsForDraft(messageId)` の結果を入れる。既存の未送信写真は discard）、`fun cancelBranchEdit()`（draft を空にし、コピー写真を discard）
  - `send()` は `branchFromMessageId != null` のとき: `chats.branch(session, id, now)` → `session.value` と `sessionId` を新セッションに、`skipGapOnce = true`、モード解除 → 以降は通常送信。
  - `ChatCallbacks.onBranchEdit: (Long) -> Unit`, `onCancelBranch: () -> Unit`；`ChatTags.BRANCH_EDIT`, `BRANCH_BANNER`, `BRANCH_CANCEL`

- [ ] **Step 1: 失敗するテストを書く**
  - `branchEditPrefillsDraft`: u1("パスタにした", 写真1) を指定 → draftText == "パスタにした"、draftPhotos.size == 1（path は元と別）、branchFromMessageId == u1.id。
  - `branchEditOfPhotoOnlyMessage`（Review Focus 3）: 本文空・写真 1 → draftText == ""、draftPhotos 1、そのまま `send()` で送信される。
  - `branchSendCreatesNewSessionAndKeepsOriginal`: u1,a1,u2,a2 で u2 を編集 → "オムライスにした" で送信 → `uiState.sessionId` が新 id、新セッションは `[u1,a1,"オムライスにした",返事]`、元セッションは 4 件のまま、`requests.last().history` は u1,a1 のみ。
  - `branchEditIgnoredWhileBusy`（Review Focus 4）: busy 中の `startBranchEdit` → branchFromMessageId null のまま。
  - `cancelBranchEditClearsDraftAndDiscardsCopies`: キャンセル後 draft 空、コピー写真ファイルが消えている。
  - UI: `userBubbleMenuHasBranchEdit`（user の長押しで `編集して分岐`、assistant には出ない、busy 中は無効）、`branchBannerShownAndCancellable`（branchFromMessageId 非 null で `✎ 分岐して送信（元の会話は残ります）` と ✕、✕ で `onCancelBranch`）。

- [ ] **Step 2: 失敗を確認**

- [ ] **Step 3: 実装**

- [ ] **Step 4: 通過を確認** — 全テスト PASS、`assembleDebug` 成功。

- [ ] **Step 5: Commit** — `feat(chat): edit a sent message and continue it as a branch`

---

### Task 8: 実機確認

**Files:**
- Modify: `docs/superpowers/manual-checks.md`

- [ ] **Step 1: 手順を追記** — (a) カメラで撮って送る (b) ギャラリーで 5 枚選び 4 枚になる (c) OpenAI / Anthropic / Gemini それぞれで料理写真に反応する (d) Sakana でも料理写真に反応すること（反応しない・エラーになる場合は `SAKANA_CAPABILITIES.images` を false に戻しピン留めテストを更新する別コミットにする） (e) 画像を読めないモデルを手入力して写真を送り、「画像に対応していないかもしれません」と「写真なしで送り直す」が出ること (f) 写真付き会話を分岐 → 元会話が残る、一覧に（分岐） (g) 会話削除で写真が消える。
- [ ] **Step 2: `JAVA_HOME=~/.jdks/jbr-21.0.11 ./gradlew installDebug` で実機（SH-M31）に入れて (a)〜(g) を実施し、結果を記録。**
- [ ] **Step 3: Commit** — `docs: manual checks for photos and branching`
