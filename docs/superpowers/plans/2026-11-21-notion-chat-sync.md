# 他の端末の会話を自動で取り込む（追いつき同期） 実装計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** バックアップがオンの端末が、Notion のバックアップDBを自動で確認し、他の端末で進んだ会話の不足分（と、この端末に無い会話）を、同じ syncId・同じページを共有する形で取り込む。食い違いは先着優先で、後から書いた側は分岐の会話に残す。

**Architecture:** 既存の `BackupSync.syncAll()`（Mutex で直列化）の中で、会話ごとに「追いつき（pull）→ 書き込み」の順に動かす。pull は新しい `BackupCatchUp` が担当する（一覧 → 会話ごとの判定 → 取り込み/分岐/自動インポート）。判定は純粋関数 `CatchUpPlanner` に切り出す。確認と書き込みの隙間の食い違いは、各行に直前メッセージのハッシュを持たせる「鎖」を `BackupTranscript.decode` で検査して弾く。確認の間隔は `BackupPoller`（前面 ~20 秒、バックオフ付き）と、背面用の `PeriodicWorkRequest`（15 分）で与える。

**Tech Stack:** Kotlin, Room 2.6.1（version 3 へ）, WorkManager 2.9.1, `androidx.lifecycle:lifecycle-process:2.8.7`（新規）, kotlinx.coroutines（テストは仮想時間）, Compose, JUnit/Robolectric。

**Spec:** `docs/superpowers/specs/2026-11-21-notion-chat-sync-design.md`（前提: `2026-11-21-notion-chat-backup-design.md`、実装済み）

## Global Constraints

- バックアップDBは AI から読めない（既存の制約を守る）。使う Notion ツールは既存の固定リストのみ。新しいツールを足さない。
- 取り込みの安全基準は復元と同じ: `BackupTranscript.Limits()` の既定、役割は `user` / `assistant` のみ、感情タグは `Emotion.fromTag`、写真は付けない、1会話は1トランザクション、失敗は全部または何も取り込まない。
- 取り込みは `writtenSeq` を進めるだけで、Notion に書き戻さない（エコー禁止）。
- 画面に出す文言は日本語の固定文。例外メッセージや Notion の返答は出さない。logcat に Notion の内容を出さない。
- 定数（Task 7 で `BackupPullConfig` に集約）: 前面の間隔 20 秒、バックオフは倍々で最長 5 分、背面は 15 分、1サイクルの pull 呼び出し上限 20 回（一覧 1 ページ = 1 回、`readPage` = 2 回）、一覧の最大 5 ページ、1サイクルに読むページ上限 5、自動インポートは最終更新が直近 30 日以内。
- 定期実行は 15 分の `PeriodicWorkRequest` 1本だけ（一意名 `notion-backup-pull`、ネットワーク必須）。通知は出さない。
- Room は version 3、`Migration(2, 3)` と `app/schemas/uk.nordtek.characterchat.data.AppDatabase/3.json` をコミットする。minSdk 29（SQLite 3.22: ウィンドウ関数なし）。
- 「履歴は追記だけ」の例外は `ChatRepository.divergeToBranch` の1か所だけ。
- テストは `./gradlew :app:testDebugUnitTest`（`JAVA_HOME` が必要。無ければ JDK 17 を設定してから）。コミットメッセージには、このセッションの規則どおりの帰属行を付ける。

## Review Focus

仕様の沈黙のうち、使う人に最も当たりそうなもの。各行のテストは持ち主のタスクに入れてある。

1. 端末で消した会話が、一覧に行がある限り確認のたびに復活しない（削除済みの syncId を含む）。→ Task 6
2. Notion で書き換えられたページ（巨大、不正な役割、seq の欠け、壊れた JSON）→ 何も取り込まず、同じ版は読み直さず、その会話は書き込まない。ページが再び書き換わったら再び読む。→ Task 4, 6
3. レート制限（`TRANSIENT`）で一覧が失敗 → そのサイクルは何も書かず `RETRY`、間隔が倍になり、最長 5 分、成功で 20 秒に戻る。→ Task 6, 7
4. 20万文字を超える長文を持つ会話が、`fitText` の差で毎回「食い違い」にならない。→ Task 4
5. 同名キャラが 0 体・2 体ある、30 日より古い、行の syncId が空/重複 → 自動では取り込まず、件数に数える。重複 syncId 行は何も壊さない。→ Task 6

---

## File Structure

| ファイル | 役割 |
|---|---|
| `memory/backup/BackupTranscript.kt`（変更） | 行に `prevHash` と `chainHash`、`decode` の鎖検査 |
| `memory/backup/CatchUpPlanner.kt`（新規） | 端末の履歴とページの行を比べる純粋関数 |
| `memory/backup/BackupCatchUp.kt`（新規） | 1サイクルの pull（一覧・会話ごとの処理・自動インポート・状態） |
| `memory/backup/BackupPoller.kt`（新規） | 前面の間隔制御とバックオフ |
| `memory/backup/BackupPullWorker.kt`（新規） | 背面の定期実行 |
| `memory/backup/BackupSync.kt`（変更） | pull → 書き込みの順序、鎖、`knownUpdated` の記録 |
| `memory/backup/BackupRestorer.kt`（変更） | 復元を同じ syncId への合流にする |
| `chat/ChatRepository.kt` / `data/Daos.kt` / `data/Entities.kt` / `data/AppDatabase.kt`（変更） | 取り込み・追記・分岐の操作、列の追加、移行 |
| `chat/TurnRegistry.kt`（新規）, `ui/ChatViewModel.kt`（変更） | 返事の生成中の会話を知らせる |
| `data/SettingsStore.kt`, `ui/settings/BackupSettings*`（変更） | スイッチと状態表示 |
| `AppContainer.kt`（変更） | 配線 |
| `README.md`, `docs/superpowers/manual-checks.md`, バックアップ設計書（変更） | ドキュメント |

テストは既存と同じ場所・流儀（Robolectric + インメモリ Room、`FakeBackupWriter`）。

---

### Task 1: 行の鎖（`BackupTranscript`）

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupTranscript.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupTranscriptTest.kt`

**Interfaces:**
- Produces:
  - `BackupTranscript.Line` に末尾の引数 `val prevHash: String? = null` を足す（`null` = 鎖なしの古い行、`""` = 先頭の行、それ以外 = 直前の行の `chainHash`）。既存の位置引数の呼び出しは変えない。
  - `fun BackupTranscript.chainHash(line: Line): String` — `"${seq}\n${role}\n${createdAt}\n${text}"`（`text` は `Line` に入っている形、つまり書き込みなら `fitText` 済み）の SHA-256 の先頭 6 バイトを小文字 hex（12 文字）にしたもの。
  - JSON 行に `"h":"<prevHash>"` を `prevHash != null` のときだけ出す（`llm` の後ろ）。

- [ ] **Step 1: 失敗するテストを書く**（`BackupTranscriptTest`）
  - `chainHash` が決定的で、`seq` / `role` / `at` / `text` のどれが違っても別の値になる。長さが 12。
  - `encode` → `decode` の往復で、`prevHash = ""`（seq 0）と `prevHash = chainHash(前の行)` の行が最初の1つも欠けず戻る。`Line.prevHash` は `decode` の結果にも入る。
  - `h` の無い古い行（手書きの JSON）は、鎖の検査なしで受け入れる。古い行のあとに `h` 付きの行が続いても、`h` が前の行の `chainHash` と一致すれば受け入れる。
  - 鎖の失敗: A が seq 0〜11 を書いたページに、B の `seq 10'`（内容が違う、`h` は seq 9 のハッシュ）と `seq 11'`（`h` = `chainHash(10')`）と `seq 12`（`h` = `chainHash(11')`）が追記されている → 結果は seq 0〜11 の A の行だけ（`seq 10'` は同じ seq の2つ目として捨てられ、11'・12 は鎖が合わず捨てられる）。`Rejected` にならない。
  - 鎖の失敗した行が複数パーツで、最後のパーツが欠けていても `CORRUPT` にならない（採らない行の未完成は無視する）。採る行の未完成は今までどおり `CORRUPT`。
  - seq 0 の行に空でない `h` がある → 採らない。`h` のある行の `seq-1` が採った行に無い（欠け）→ 採らない。
  - `fitLabels` と `encode` の行幅の検査が `h`（12 文字）を含めても通る（`MAX_LINE_CHARS` を超えない）。既存の幅のテストが全部通る。

- [ ] **Step 2: テストを実行して失敗を確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*BackupTranscriptTest'` / Expected: FAIL（`prevHash` 未定義）。

- [ ] **Step 3: 実装**
  `Line` に `prevHash`、`chainHash` を足す。`lineJson` に `prevHash: String?` を足し、幅の見積り（`fitLabels` の `fixed`、`encode` の `budget`）が最悪ケースの `h`（12 文字）を含むようにする。`decode` は、完成した行（複数パーツは最初のパーツを見た時点の `h` を `Group` に持つ。パーツ間で `h` が違えば CORRUPT）に対し、`prevHash != null` なら「`seq == 0` なら `""`、そうでなければ採った `seq-1` の行の `chainHash` と一致」を要求し、満たさなければ採らない。採らないグループは未完成でも `pending` の検査（`CORRUPT`）から除く。同じ seq に「採らなかったグループ」があっても、あとから来る正しい行を邪魔しないよう、`pending` のキーを `(seq, prevHash)` にする。

- [ ] **Step 4: テストを実行して成功を確認**
  Run: `./gradlew :app:testDebugUnitTest --tests '*BackupTranscriptTest'` / Expected: PASS。

- [ ] **Step 5: コミット** `feat(backup): hash chain on transcript lines`

---

### Task 2: スキーマ v3（`backup_state` の列）と DAO

**Files:**
- Modify: `data/Entities.kt`（`BackupStateEntity`）, `data/AppDatabase.kt`（version 3, `MIGRATION_2_3`）, `data/Daos.kt`（`BackupStateDao`）
- Create: `app/schemas/uk.nordtek.characterchat.data.AppDatabase/3.json`（ビルドで書き出される）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/data/BackupSchemaTest.kt`

**Interfaces:**
- Produces:
  - `BackupStateEntity` に `val knownUpdated: Long = 0`（最後に確認または自分で書いたときの Notion の「最終更新」、epoch 秒）と `val rejectedUpdated: Long = -1`（取り込みを拒否したときの「最終更新」、epoch 秒。`-1` = 拒否なし）を末尾に足す。
  - `BackupStateDao.pageOwners(): List<PageOwner>` — `data class PageOwner(val sessionId: Long, val pageId: String, val databaseId: String?, val deleted: Boolean)`（`backup_state` で `pageId IS NOT NULL` のものと `sessions.deletedLocally` の結合）。
  - `BackupStateDao.liveSyncIds(): List<String>` は作らない（`ChatRepository.hasSyncId` を使う）。

- [ ] **Step 1: 失敗するテストを書く**（`BackupSchemaTest` に）
  - v2 のデータベース（既存の移行テストの作り方を踏襲）に `backup_state` の行がある状態から `MIGRATION_2_3` を通すと、行が残り `knownUpdated = 0`、`rejectedUpdated = -1` になる。
  - `pageOwners()` が、削除済みの会話の行を `deleted = true` で返し、`pageId` が `null` の行を返さない。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*BackupSchemaTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** `ALTER TABLE backup_state ADD COLUMN knownUpdated INTEGER NOT NULL DEFAULT 0` と `... rejectedUpdated INTEGER NOT NULL DEFAULT -1`。エンティティの既定値に合わせて `@ColumnInfo(defaultValue = ...)` を付け、スキーマ検証が通ること。`addMigrations(MIGRATION_1_2, MIGRATION_2_3)`。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS（`3.json` が生成されている）。
- [ ] **Step 5: コミット** `feat(backup): schema v3 with pull bookkeeping columns`

---

### Task 3: 取り込み・追記・分岐の操作（`ChatRepository` / `ChatDao`）

**Files:**
- Modify: `chat/ChatRepository.kt`, `data/Daos.kt`（`ChatDao`）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/ChatRepositorySyncTest.kt`（新規、`ChatRepositoryTest` と同じ土台）

**Interfaces:**
- Consumes: Task 2 の `BackupStateEntity`。`ChatDao.insertSession` / `insertMessage` / `nextSeq` / `insertAttachments`（既存）。
- Produces（`ChatRepository`。`RestoredMessage` は既存）:
  - `suspend fun importSynced(characterId: Long, title: String, syncId: String, startedAt: Instant, messages: List<RestoredMessage>, pageId: String, databaseId: String, knownUpdated: Long): SessionRow` — **元の syncId のまま**（`restoredFromSyncId = null`）で、会話と `backup_state(pageId, databaseId, writtenSeq = messages.size - 1, knownUpdated)` を1トランザクションで作る。`lastActivityAt` は最後の発言の時刻。`messages` は seq 0.. の連番。
  - `suspend fun appendPulled(sessionId: Long, expectedCount: Int, messages: List<RestoredMessage>, knownUpdated: Long): Boolean` — 会話の現在のメッセージ数が `expectedCount` のときだけ、続きの seq で追加し、`writtenSeq` を最後の seq に、`knownUpdated` を更新し、`lastActivityAt` を `max(現在, 最後の発言の時刻)` にする。数が違う、または会話が消えている/削除済みなら何もせず `false`。
  - `suspend fun divergeToBranch(sessionId: Long, divergeAt: Int, expectedCount: Int, pageTail: List<RestoredMessage>, knownUpdated: Long, now: Instant): SessionRow?` — 1トランザクションで、(1) 新しい syncId の分岐会話（`branchedFromSessionId = sessionId`、同じキャラとタイトル、`backup_state` なし）を作り、seq `< divergeAt` の履歴と、この端末の seq `>= divergeAt` の履歴を（写真はファイルを複製して）入れる。(2) 元の会話から seq `>= divergeAt` を消し、`pageTail`（seq `divergeAt` 以降のページの行）を入れ、`writtenSeq` を最後の seq、`knownUpdated` を更新する。(3) コミット後に、元の会話で消したメッセージの写真ファイルを消す（コミット失敗なら複製したファイルを消す。`branch` と同じ流儀）。現在の数が `expectedCount` と違う、または会話が無ければ `null`。
  - `suspend fun liveSessionBySyncId(syncId: String): SessionRow?`（削除済みを除く）。

- [ ] **Step 1: 失敗するテストを書く**（`ChatRepositorySyncTest`）
  - `importSynced`: 返った会話の `syncId` が渡した値、`restoredFromSyncId == null`。`messagesOf` が seq 0..n-1 で順序・時刻・感情タグ・llmLabel どおり。`backup_state` が `writtenSeq == n-1`、`pageId`、`knownUpdated`。`hasSyncId(syncId)` が true。途中で例外を起こす入力（役割が `system`）では会話も `backup_state` も残らない。
  - `appendPulled`: seq 0〜2 の会話に 2 件足すと seq 3, 4、`writtenSeq == 4`、`dirtySessionIds` に出ない（書き戻されない）。`expectedCount` が違うと `false` で何も変わらない。削除済みの会話には `false`。
  - `divergeToBranch`: 端末 seq 0〜4（seq 3 以降が端末だけの内容）、ページ seq 0〜3（seq 3 が違う）、`divergeAt = 3` → 元の会話は seq 0〜3 がページの内容になり `writtenSeq == 3`。返った分岐の会話は seq 0〜4 が端末の元の内容、新しい `syncId`、`branchedFromSessionId` が元。分岐の会話に `backup_state` が無い（次の同期で新しいページに全文が書かれる）。写真付きのメッセージ（seq 3 以降）が分岐の会話に**複製されたファイル**で付き、元の会話の写真ファイルは消える。`expectedCount` が違うと `null` で何も変わらない。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*ChatRepositorySyncTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** `ChatDao` に `@Transaction` の `insertSynced` / `appendPulled` / `diverge`（`BackupStateEntity` の `@Upsert` と、`seq >= :k` のメッセージの削除、`MAX(lastActivityAt, :at)` の更新を足す。添付は外部キーの CASCADE で消える）を作り、`ChatRepository` から `withContext(NonCancellable)` で呼ぶ。分岐のファイル複製とクリーンアップは `branch()` の流儀に合わせる。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(chat): synced import, pulled append and divergence branch operations`

---

### Task 4: 判定（`CatchUpPlanner`）

**Files:**
- Create: `memory/backup/CatchUpPlanner.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/CatchUpPlannerTest.kt`

**Interfaces:**
- Consumes: `MessageRow`（`chat/ChatRepository.kt`）、`BackupTranscript.Line`、`BackupTranscript.fitText`。
- Produces:
  ```kotlin
  sealed interface CatchUpPlan {
      data object InSync : CatchUpPlan                              // ページの行が端末の履歴と一致し、端末の方が同じか先
      data class Append(val lines: List<BackupTranscript.Line>) : CatchUpPlan   // ページの方が先（端末の最大 seq より後の行）
      data class Diverge(val at: Int, val pageTail: List<BackupTranscript.Line>) : CatchUpPlan // seq >= at が食い違い
      data object Gap : CatchUpPlan                                 // ページの seq が 0.. の連番でない
  }
  object CatchUpPlanner {
      fun plan(local: List<MessageRow>, page: List<BackupTranscript.Line>): CatchUpPlan
  }
  ```
  `local` は seq 0..n-1 の連番（`ChatRepository.messagesOf`）。

- [ ] **Step 1: 失敗するテストを書く**
  - 一致（ページが短い/同じ）→ `InSync`。ページが長く前方一致 → `Append` が `local.size` 以降の行だけ。
  - 役割・文章・時刻（ミリ秒）のどれか1つが違うと、最初に違う seq を `at` とする `Diverge`、`pageTail` は `at` 以降のページの行。ページが端末より短くても、共通部分で違えば `Diverge`。
  - 感情タグと `llmLabel` だけが違う → `InSync`（比べない）。
  - 端末の文章が `fitText` で切られる長さ（`maxMessageChars` 超）で、ページには切られた形が入っている → `InSync`（毎回分岐しない）。
  - ページの seq が `0,1,3`（欠け）または先頭が 1 → `Gap`。ページが空 → `InSync`（端末が空でも）。端末が空でページが 3 行 → `Append` 3 行。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*CatchUpPlannerTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** 比較は端末側に `fitText(text)` をかけた `(role, text, createdAt.toEpochMilli())`。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(backup): catch-up planner`

---

### Task 5: 書き込み側の変更（`BackupSync`）

**Files:**
- Modify: `memory/backup/BackupSync.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupSyncTest.kt`

**Interfaces:**
- Consumes: Task 1 の `Line.prevHash` / `chainHash`、Task 2 の `knownUpdated`。
- Produces:
  - `BackupConfig` に `fun pullEnabled(): Boolean` を足す（`BackupSyncTest` などのフェイクも更新）。
  - `interface CatchUp { suspend fun run(db: String): CatchUpOutcome }`、`data class CatchUpOutcome(val confirmed: Set<Long>, val transientFailure: Boolean)`（`confirmed` = このサイクルで書き込んでよい、ページのある会話の sessionId。ページの無い会話は常に書いてよいので入れない）。
  - `BackupSync` のコンストラクタに `catchUp: CatchUp? = null` を足す。
  - `syncAll()` の動き: `config.pullEnabled() && catchUp != null` のとき、`catchUp.run(db)` を先に呼び（同じ Mutex の中）、ページのある会話（`backup_state.pageId != null` かつ現在のDB）は `confirmed` に入っているものだけ書く。`catchUp` が例外（キャンセル以外）を投げたら、ページのある会話は書かず `RETRY`。`transientFailure` なら結果は `RETRY`。pull がオフのときは今までどおり。

- [ ] **Step 1: 失敗するテストを書く**
  - 書いた行に `prevHash` が入る: seq 0 は `""`、以降は前のメッセージの `chainHash`（`fitText` 後の形）。2チャンク（`CHUNK` 超）でも、チャンクの先頭の行の `prevHash` が前のチャンクの最後の行の `chainHash`。続きの同期（`writtenSeq` が途中）でも先頭の行の `prevHash` が正しい。
  - 書いたあと `knownUpdated` が、最後の `appendTranscript` に渡した `at` の epoch 秒。
  - `pullEnabled = true` で `CatchUp` が会話 A（ページあり）を `confirmed` に入れない → A は書かれず、ページの無い会話 B は書かれる。`confirmed` に入れれば書かれる。`CatchUp` が例外 → A は書かれず結果は `RETRY`。`pullEnabled = false` では `CatchUp` を呼ばない。
  - 既存のテストが全部通る。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*BackupSyncTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** `line(m: MessageRow)` に前のメッセージを渡して `prevHash` を付ける。`syncSession` の `todo` の先頭の前のメッセージは `messages` から seq で引く。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(backup): chain hashes, knownUpdated and catch-up before write`

---

### Task 6: 1サイクルの pull（`BackupCatchUp`）

**Files:**
- Create: `memory/backup/BackupCatchUp.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupCatchUpTest.kt`

**Interfaces:**
- Consumes: `BackupWriter.listSessions` / `readPage`、`BackupTranscript.decode`、`CatchUpPlanner`、`ChatRepository`（Task 3）、`BackupStateDao`（`get`、`upsert`、`pageOwners`）、`CharacterRepository.observeAll()`。
- Produces:
  ```kotlin
  class BackupPullConfig(  // 定数の集約（Global Constraints の値が既定）
      val maxCalls: Int = 20, val maxListPages: Int = 5, val maxReads: Int = 5,
      val autoImportWindow: Duration = Duration.ofDays(30),
  )
  data class PullStatus(val lastCheckedAt: Instant?, val importableCount: Int)
  class BackupCatchUp(
      writer: BackupWriter, chats: ChatRepository, state: BackupStateDao, characters: CharacterRepository,
      isBusy: (sessionId: Long) -> Boolean, config: BackupPullConfig = BackupPullConfig(),
      clock: Clock = Clock.systemUTC(), dispatcher: CoroutineDispatcher = Dispatchers.Default,
  ) : CatchUp {
      val status: StateFlow<PullStatus>
      override suspend fun run(db: String): CatchUpOutcome
  }
  ```
  `run` は呼び出し側（`BackupSync`）の Mutex の中で呼ばれる。

動き（`run`）:
1. 呼び出し数は `writer` の呼び出しごとに数える（一覧 1、`readPage` 2）。上限に達したら残りは「未確認」。一覧を `nextCursor` が無くなるか `maxListPages` まで取る。一覧が失敗（`NotionWriteException`）なら、ページのある会話を1つも `confirmed` にせず `transientFailure = (kind == TRANSIENT)`。
2. `pageOwners()` の `databaseId` が現在のDBでないものは対象外（DB 切替後）。それ以外で `deleted = false` の会話ごとに、**ページID**で一覧の行を引く。行が無い: 一覧が最後まで取れていれば `confirmed`（ページが消えた会話。書き込み側が従来どおり失敗にする）、途中で切れていれば未確認。行がある: `row.messageCount > ローカルのメッセージ数` または `row.lastUpdated.epochSecond != knownUpdated`（かつ `rejectedUpdated` と違う）なら読む。そうでなければ `confirmed`。拒否済み（`row.lastUpdated.epochSecond == rejectedUpdated`）は読まず未確認。`isBusy(sessionId)` の会話は読まず未確認。
3. 読む: `decode` が `Rejected` → `rejectedUpdated` を記録、未確認。`Gap` → 同様に拒否。`Append` → `appendPulled`（`false` なら未確認、次のサイクルで再判定）。`Diverge` → `divergeToBranch`。`InSync` → `knownUpdated` を `row.lastUpdated` に更新。成功したものは `confirmed`。読み取りの失敗は未確認（`TRANSIENT` なら `transientFailure`）。`Decoded.Ok.syncId` が会話の `syncId` と違うページは拒否扱い。
4. 一覧の行のうち、どの `pageOwners` のページIDにも当たらず、`hasSyncId(row.syncId)` が false で、`row.syncId` が空でなく、一覧内で最初の（`syncId` が重複する場合は `messageCount` が多い方、同数なら `lastUpdated` が新しい方の）行、かつ最終更新が窓内、かつ同名キャラがちょうど1体、かつ読むページ数が残っているものを `importSynced` で取り込む。拒否・失敗なら何も取り込まない。自動で取り込まなかった行（`hasSyncId` が false のもの）の数を `importableCount` にする。`status` を更新する（`lastCheckedAt = clock.instant()`）。

- [ ] **Step 1: 失敗するテストを書く**（`FakeBackupWriter` を使い、`listing` と `pages` にページを仕込む。`BackupRestorerTest` の土台を踏襲）
  - 追いつき: 端末 seq 0〜2、ページ seq 0〜4（一覧の件数 5）→ 端末が 5 件になり、`writer.done` に `Append` が無い（エコーなし）、`dirtySessionIds` が空、`confirmed` に会話が入る。
  - 変化なし: 件数と `knownUpdated` が一致する行は `readPage` を呼ばない（`FakeBackupWriter` の読み回数が 0）。
  - 同数の食い違い: 端末とページが同じ件数で seq 3 の内容だけ違い、一覧の `lastUpdated` が `knownUpdated` と違う → `Diverge` で分岐の会話ができ、元の会話はページの内容に揃う。
  - 拒否: 巨大なページ（`TOO_LARGE`）、欠け（`Gap`）、不正な役割 → 何も取り込まれない、その会話は `confirmed` に入らない、同じ `lastUpdated` では2回目の `run` で `readPage` が呼ばれない、`lastUpdated` が変わると再び読む。
  - **Review Focus 1**: 削除済みの会話（`deletedLocally`）と同じ `syncId` の行が一覧にあっても、`run` を何回呼んでも会話が復活しない。
  - 自動インポート: この端末に無い会話（同名キャラ1体、30 日以内）が、元の `syncId` で取り込まれ、`backup_state` が元のページ・`writtenSeq` を持ち、書き戻されない。同名キャラ 0 体と 2 体、31 日前の行は取り込まれず `importableCount` に数えられる。同じ `syncId` の行が2つあるときは件数の多い方が使われる。`syncId` が空の行は無視。6 件の候補があるサイクルは 5 件だけ取り込み、次のサイクルで残りを取り込む。
  - `isBusy(sessionId) == true` の会話は読まれず、次のサイクルで isBusy が false なら取り込まれる。
  - **レート制限**: 一覧が `TRANSIENT` で失敗 → `transientFailure = true`、`confirmed` は空。`permanent` なら `transientFailure = false`。呼び出し数: 一覧 2 ページ + 6 つの変化したページがあるとき、`writer` の呼び出し回数（一覧 + 2×読み）が 20 を超えない。
  - 取り込んだ会話の `Decoded` の内容は `Limits()` の既定で復号され、`emotion` は `Emotion.fromTag` を通る（未知のタグは `null`）。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*BackupCatchUpTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** 上の動きどおり。`readPage` と `decode` は `dispatcher` で動かす（`BackupRestorer` と同じ）。キャンセル以外の例外は握って、その会話を未確認にする。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(backup): catch-up cycle with divergence branching and auto import`

---

### Task 7: 確認の間隔（前面のポーリング・バックオフ・背面の定期実行）

**Files:**
- Create: `memory/backup/BackupPoller.kt`, `memory/backup/BackupPullWorker.kt`
- Modify: `memory/backup/BackupScheduler.kt`, `app/build.gradle.kts`（`androidx.lifecycle:lifecycle-process:2.8.7`）
- Test: `.../memory/backup/BackupPollerTest.kt`, `.../memory/backup/BackupPullWorkerTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  class BackupPoller(
      scope: CoroutineScope, foreground: Flow<Boolean>, active: Flow<Boolean>,  // active = バックアップがオン かつ pull がオン
      cycle: suspend () -> FlushResult,
      interval: Duration = 20.seconds, maxInterval: Duration = 5.minutes,
  )
  interface PullScheduler { fun enable(); fun disable() }   // 背面の定期実行
  class WorkManagerPullScheduler(context: Context) : PullScheduler  // 一意名 "notion-backup-pull", 15 分, CONNECTED, KEEP
  class BackupPullWorker(context: Context, params: WorkerParameters) : CoroutineWorker  // BackupFlushHolder.runner を1回呼び、常に Result.success()
  ```
- `foreground && active` が true になった瞬間に1回すぐ `cycle` を呼び、そのあと `interval` ごと。`RETRY` が返るたびに間隔を倍（`maxInterval` まで）、`DONE` で `interval` に戻す。例外（キャンセル以外）は `RETRY` と同じ。false になったら止める（実行中のサイクルは `collectLatest` で打ち切る）。

- [ ] **Step 1: 失敗するテストを書く**（`runTest` の仮想時間）
  - `foreground` と `active` が true → 時刻 0 に1回、以後 20 秒ごと。`foreground` が false になると呼ばれなくなり、true に戻ると即1回。`active` が false の間は呼ばれない。
  - `RETRY` が続くと間隔が 40, 80, 160, 300, 300 秒…（5 分で頭打ち）、`DONE` で 20 秒に戻る。例外でも同じ。
  - **Review Focus 3**: 連続 `RETRY` のあいだ、10 分に `cycle` を呼ぶ回数が、20 秒固定のときより少ない（`<= 6`）。
  - `BackupPullWorker`: `runner` が `null` でも `RETRY` 例外でも `Result.success()`（`work-testing`）。`runner` が呼ばれる。`WorkManagerPullScheduler.enable()` を2回呼んでも定期実行が1本、`disable()` で0本、周期が 15 分、ネットワーク制約あり。

- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*BackupPollerTest' --tests '*BackupPullWorkerTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** `collectLatest` + `delay`。`BackupPullConfig` の定数と同じ値を既定にする（重複を避けるため、`Duration` の既定は `BackupPoller` の companion に置き、`BackupPullConfig` は呼び出し回数と窓だけ持つ）。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(backup): foreground poller with backoff and 15-minute background pull`

---

### Task 8: 返事の生成中の会話を知らせる

**Files:**
- Create: `chat/TurnRegistry.kt`
- Modify: `ui/ChatViewModel.kt`（`tracked` の呼び出し元）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/chat/TurnRegistryTest.kt`, `ChatViewModelTest.kt`

**Interfaces:**
- Produces: `class TurnRegistry { fun begin(sessionId: Long); fun end(sessionId: Long); fun isBusy(sessionId: Long): Boolean }`（スレッドセーフ、同じ会話の入れ子は数える）。`ChatViewModel` の依存に `val turns: TurnRegistry = TurnRegistry()` を足し、待ち（`waitThenRun`）とターン（`runTurn`）を `tracked` するところで、その会話の `sessionId` を `begin` / `end`（`finally`）する。

- [ ] **Step 1: 失敗するテストを書く** `TurnRegistry` の入れ子（begin 2・end 1 でまだ busy）、`end` の過剰呼び出しで負にならない。`ChatViewModelTest`: 返事の生成中（ストリームを止めたフェイク）は `turns.isBusy(sessionId)` が true、完了・失敗・キャンセルで false。会話を切り替えて取り残されたターンも、終わるまで true。
- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*TurnRegistryTest' --tests '*ChatViewModelTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** `tracked` に `sessionId` を渡すようにして、呼び出し箇所を直す。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(chat): expose sessions with a reply in flight`

---

### Task 9: 手動の復元を同じ会話への合流にする

**Files:**
- Modify: `memory/backup/BackupRestorer.kt`
- Test: `.../memory/backup/BackupRestorerTest.kt`

**Interfaces:**
- Consumes: Task 3 の `importSynced`。
- `restore` は、`importRestored`（別のコピー）の代わりに `importSynced(character.id, title, decoded.syncId, clock.instant(), messages, summary.pageId, databaseId = db, knownUpdated = summary.lastUpdated.epochSecond)` を呼ぶ。`RestoreResult` と `alreadyImported`（`hasSyncId`、削除済みを含む）は変えない。`onImported` は呼ぶ。`ChatRepository.importRestored` は、古い復元のコピーのテストと互換のため残す（呼び出し元は無くなる）。

- [ ] **Step 1: 失敗するテストを書く** 既存の復元テストを更新: 復元した会話の `syncId` が元のページの `syncId`、`restoredFromSyncId == null`、`backup_state` が元のページを指し `writtenSeq == n-1`、`dirtySessionIds` が空（元のページは変更されず、新しいページも作られない）。復元のあとにメッセージを足して `syncAll` すると、**同じページ**に続きが追記される。復元の拒否・失敗（`TOO_LARGE`、`CORRUPT`、読み取り失敗）で会話が残らない。削除済みの同じ `syncId` の会話があると `AlreadyImported`。`restoredFromSyncId` を持つ古い別コピーがあっても `AlreadyImported`（`hasSyncId` が数える）。
- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*BackupRestorerTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** 上のとおり。KDoc の「NEW local session」の説明を直す。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(backup): manual restore joins the same conversation`

---

### Task 10: 設定（スイッチと状態表示）

**Files:**
- Modify: `data/SettingsStore.kt`, `ui/settings/BackupSettingsPort.kt`, `BackupSettingsViewModel.kt`, `BackupSettingsContent.kt`
- Test: `data/SettingsStoreTest.kt`, `ui/settings/BackupSettingsViewModelTest.kt`, `BackupSettingsContentTest.kt`

**Interfaces:**
- `SettingsStore.backupPullEnabled: Flow<Boolean>`（欠落・壊れた値・型違い = **true**）、`suspend fun setBackupPullEnabled(on: Boolean)`、キー `backup.pullEnabled`。
- `BackupSettingsPort` に `val pullEnabled: Flow<Boolean>`、`suspend fun setPullEnabled(on: Boolean)`、`val pullStatus: Flow<PullStatus>` を足す。
- 画面: スイッチ「他の端末の会話を自動で取り込む」（バックアップがオフの間は無効表示）、「最後に確認: HH:mm」（未確認なら「まだ確認していません」）、`importableCount > 0` なら「取り込める会話: N件（「バックアップから復元」から取り込めます）」。確認の失敗は固定の文言（Notion の返答は出さない）。

- [ ] **Step 1: 失敗するテストを書く** 設定の既定が true、壊れた値でも true、保存後に読める。ViewModel: スイッチの操作が `setPullEnabled` を呼ぶ。バックアップがオフのときスイッチは操作できない。内容の描画: 状態の文言（未確認・時刻・件数 0 で非表示・件数あり）。
- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*SettingsStoreTest' --tests '*BackupSettings*'` / Expected: FAIL。
- [ ] **Step 3: 実装** 既存のポートの形に合わせる（フェイクのポートも更新）。
- [ ] **Step 4: 成功を確認** 同じコマンド / Expected: PASS。
- [ ] **Step 5: コミット** `feat(settings): auto-import switch and status`

---

### Task 11: 配線（`AppContainer`）

**Files:**
- Modify: `AppContainer.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/AppContainerTest.kt`

**Interfaces:**
- Consumes: Task 5〜8、10 の全部。
- やること:
  - `_backupPullEnabled`（`backupEnabled` と同じ fail-closed の鏡。読み込み前・失敗時は **false**）。`backupConfig.pullEnabled() = _backupPullEnabled.value`。
  - `BackupCatchUp`（`isBusy = turns::isBusy`、`TurnRegistry` は `ChatViewModel` と共有する1つ）を作り、`BackupSync(catchUp = ...)` に渡す。`backupSettingsPort().pullStatus = catchUp.status`。
  - `BackupPoller(appScope, foreground = ProcessLifecycleOwner の STARTED 以上の Flow, active = backupEnabled && pullEnabled, cycle = backup::syncAll)` を `start()` で作る。`BackupFlushHolder.runner` は既存のまま（`BackupPullWorker` もこれを呼ぶ）。
  - `PullScheduler` をファクトリで注入（既定 `WorkManagerPullScheduler`、テストはフェイク）。`active` が true になったら `enable()`、false で `disable()`。
  - `backupSettingsPort().setPullEnabled` が設定を保存し、true にしたときは `backup.requestSync()` ではなく、ポーラーの `active` の変化に任せる（すぐ1回走る）。

- [ ] **Step 1: 失敗するテストを書く**（`AppContainerTest`、既存のファクトリ注入の流儀）: 起動直後は `active` が false で `enable()` が呼ばれない（fail-closed）。バックアップ・pull ともオンが読み込まれると `enable()` が1回。どちらかがオフで `disable()`。前面でなければ `cycle` が呼ばれない。`pullEnabled = false` のとき、書き込み（`syncAll`）は従来どおり確認なしで動く。
- [ ] **Step 2: 失敗を確認** Run: `./gradlew :app:testDebugUnitTest --tests '*AppContainerTest'` / Expected: FAIL。
- [ ] **Step 3: 実装** 上のとおり。
- [ ] **Step 4: 全体を確認** Run: `./gradlew :app:testDebugUnitTest` / Expected: 全部 PASS。`./gradlew :app:assembleDebug` が通る。
- [ ] **Step 5: コミット** `feat(backup): wire catch-up sync into the app`

---

### Task 12: ドキュメント

**Files:**
- Modify: `README.md`, `docs/superpowers/manual-checks.md`, `docs/superpowers/specs/2026-11-21-notion-chat-backup-design.md`, `docs/superpowers/specs/2026-11-21-notion-chat-sync-design.md`（実装後の用語に合わせる必要があれば）

- [ ] **Step 1: README** 概要（英語）と機能一覧、「会話をバックアップ・復元する」の手順（別の端末では、同じ Notion・同じバックアップ用DBを設定すれば、会話が自動で追いつく／手動の復元は同じ会話に合流する）、プライバシー節（確認のために一覧と本文を読む）、既知の制限を書き換える: 「復元は一方向で新しい会話」の記述を、食い違い時は先着優先で後から書いた側は分岐の会話に残る、確認の間隔（前面約20秒・背面約15分・失敗時は最長5分まで間引く）、レート制限への配慮、削除は同期しない、拒否されたページの会話は書き込まれない、一覧が5ページ（約500件）を超えると確認できない会話がある、2台が別々に新しいDBへ切り替えた場合は対象外、古い復元のコピーはそのまま別の会話、を書く。
- [ ] **Step 2: manual-checks.md** 「Notion バックアップと復元（実機確認）」に項目を足す: (a) 2台で順に使い、片方の続きがもう片方に約20秒で出る（前面）。(b) 画面を閉じて15分待つと追いつく。(c) 2台が食い違って続きを送る → 先着が残り、後の端末に分岐の会話が出て、Notion に新しいページができる。(d) 端末で消した会話が復活しない。(e) 返事の生成中に他端末の発言が割り込まない。(f) 機内モード→復帰で通信が暴走しない。(g) 手動の復元が同じ会話になる。
- [ ] **Step 3: バックアップ設計書** 復元の節に「2026-11-21 追いつき同期の設計により、復元は新しい syncId の別のコピーではなく、同じ syncId への合流になった」を書き足す。
- [ ] **Step 4: コミット** `docs: catch-up sync in README, manual checks and backup design`

---

## Self-review（仕様との対応）

- 目的・ゴール: 追いつき（Task 5, 6）、既存会話の新メッセージ（6）、この端末に無い会話（6）、間隔（7）、同じ syncId・ページ共有と復元の合流（3, 6, 9）、先着優先と分岐（3, 6）、レート制限への配慮（6, 7）。
- アンチゴール: エコー（3, 6: `writtenSeq` を進めるだけ、書き戻しのテスト）、未送信・食い違いの消失（3: 分岐に端末の分を全部入れる）、削除した会話の復活（6）、通信の嵐（6: 呼び出し上限、7: バックオフ）、バッテリー（7: 15 分1本）、生成中の割り込み（8, 6）、Notion の内容の誤解釈（6: `Limits`・役割・`Emotion.fromTag`）、AI から読めない（既存のツール固定、新ツールなし）。
- 書き込みとの順序と鎖: Task 1, 5。食い違いの分岐の中身: Task 3。判定の基準: Task 4。同じ会話のページが複数: Task 6（`pageOwners` はページIDで引く、新規取り込みは件数の多い方）。古い復元のコピー: Task 9（`hasSyncId` は変えない）。設定・状態表示: Task 10。ドキュメント: Task 12。
- ビルダーに任せるとされた点の決め: 「自分の書き込みでは対象にならない」は `knownUpdated`（Task 5 で書いた `at` の epoch 秒、Task 6 で `!=` 比較）。同数の食い違いは、他端末が書けば `lastUpdated` が変わるので次に読んだときに必ず検出される（Task 6 のテスト）。
- 型の一貫性: `Line.prevHash` / `chainHash`（1 → 5）、`knownUpdated` / `rejectedUpdated`（2 → 3, 5, 6）、`importSynced` / `appendPulled` / `divergeToBranch`（3 → 6, 9）、`CatchUp` / `CatchUpOutcome`（5 → 6）、`TurnRegistry.isBusy`（8 → 6, 11）、`PullStatus`（6 → 10, 11）、`PullScheduler`（7 → 11）。
