# 会話履歴の Notion バックアップと復元 実装計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 会話の全文を Notion のバックアップ専用DBに書き、別端末でセッションを選んで復元し、続きを送れるようにする。

**Architecture:** セッションごとに「どこまで書いたか」(`writtenSeq`) を端末に持ち、確定したメッセージを `seq` の順に Notion ページへ追記する**状態ベースの同期**（イベントごとのキューではない）。記憶（要約）の `pending_ops` とは別の表 `backup_state` と別ワーカーで動かし、互いに止めない。書き込み・読み出しは生の MCP ホスト経由で、アプリ側が「設定されたバックアップDB内のページだけ・固定ツールだけ」を強制する。復元は、ページ本文を可逆な書式から解析し、新しいセッションとして一括で追加する。

**Tech Stack:** Kotlin, Room 2.6.1 (KSP, スキーマ書き出し), WorkManager, kotlinx.serialization, Jetpack Compose, JUnit/Robolectric（既存テストと同じ流儀）。

**Spec:** `docs/superpowers/specs/2026-11-21-notion-chat-backup-design.md`

## Global Constraints

- バックアップDBは記憶DB（`memoryDatabaseId()`）と**別のID**でなければならない。設定時に同一IDを拒否する（記憶DB側を同じIDに変えることも拒否）。
- 書き込み・読み出しに使う MCP ツールは固定の許可リスト: `notion-create-pages`, `notion-update-page`, `notion-fetch`, `notion-query-data-sources`（一覧。`view` モード）, `notion-update-data-source`（列追加のみ）。`notion-search` は使わない（Task 1 の発見: 続きの取得もプロパティも無い）。引数は定数とアプリが作った値だけで組み、LLM の出力を混ぜない。AI のツール定義にはバックアップDBを出さない。
- バックアップする文章は `NotionText` を**通さない**（可逆性優先）。往復で一字一句同じであること。
- 復元で作るのは「user / assistant の文章メッセージ」だけ。Notion 側の文字列を、パス・ID・設定・ツール実行として解釈しない。
- 画面に出す文言は日本語の固定文。例外メッセージや Notion の返答をそのまま出さない。
- 写真は同期しない（`PhotoText.placeholder` の印のみ）。性格設定はバックアップに入れない（キャラ名だけ）。
- 初期値はオフ。README の「履歴は端末内のみ」の記述を更新する。
- Room は version 2 に上げ、`Migration(1, 2)` と `app/schemas/.../2.json` をコミットする。minSdk 29。
- テストは `./gradlew :app:testDebugUnitTest`。コミットメッセージには、このセッションの規則どおりの帰属行を付ける。

## Review Focus

仕様が暗黙に求めるが、どのタスクの本体テストにも出ない入力。各行の対応テストは、持ち主のタスクに追加してある。

1. 本文に ` ``` `、`</`、`"`、`\`、絵文字、2000文字超、改行だけの行を含む発言 → 往復で一致（Task 3）。
2. 再送で同じ `seq` の行が2回書かれたページ → 復元で二重にならない。同じ `seq` で内容が違う場合は最初の行を採る（Task 3, 7）。
3. 他人が書き換えたかもしれないページ（role が user/assistant 以外、`seq` が負・巨大、行数超過、未知の版）→ そのセッションを丸ごと取り込まず固定文言を出す。端末に何も残らない（Task 3, 7）。
4. バックアップ中にそのセッションがローカル削除される / Notion が未接続 / ページが消された → チャットと他セッションのバックアップを止めない（Task 5）。
5. 記憶DBとバックアップDBに同じIDを設定する（どちらの画面からでも）→ 拒否（Task 6）。

---

### Task 1: Notion の実際の応答を検証して記録する（ゲート）

READMEのとおり、`notion-fetch` / `notion-create-pages` / `notion-search` の応答形式は未検証。以降のタスクの解析はここで採った見本を土台にする。

**Files:**
- Create: `docs/superpowers/spikes/2026-11-21-backup-notion-spike.md`
- Create: `app/src/test/resources/notion-backup/` 配下に、採取した応答の見本（`create-page.json`, `fetch-page.txt`, `search-datasource.json`, `search-datasource-page2.json` など実際の名前は採取した内容に合わせる）

**Interfaces:**
- Produces: 見本ファイルと、次の事実の記録（Task 4 が使う）: (a) ページ作成の引数と返るID、(b) 本文末尾への追記の引数（長い行・複数行・コードブロック）、(c) データソース内のページ一覧の取得方法（使うツールと引数、続きの取得方法、1回の件数上限）、(d) ページ取得で本文がどう返るか（コードブロックの扱い、1要素あたりの文字数上限、改行・バッククォート・絵文字の扱い）、(e) 各呼び出しの所要時間とレート制限の兆候。

- [ ] **Step 1: 利用者に確認を取り、検証用のスクラッチ用データベースの指定を受ける**（記憶DBやバックアップ本番用は使わない。共有・書き込みはその1つだけ）。このセッションに接続された Notion の MCP ツール（`mcp__claude_ai_Notion__notion-*`、アプリが使う `mcp.notion.com` と同じツール群）を使う。利用できない場合は、この計画の実行を止めて利用者に知らせる。
- [ ] **Step 2: 次を実際に実行し、引数と応答の全文を記録する**: ページ作成（日時・キャラ・LLM・セッションID・メッセージ数の列つき）→ 本文への追記を3回（1行、2000文字超の1行、バッククォート3つ・`<`・絵文字・`\` を含む行）→ ページ取得 → データソース内のページ一覧の取得（25件以上のページで続き取得も確認）。
- [ ] **Step 3: 本文を取得して、書いた文字列と一致するか比べる。** 一致しない文字（変換・消失・分割）があれば、その規則を記録する。
- [ ] **Step 4: 設計書の前提が成り立たない場合は、ここで止めて利用者に報告する**（一覧が取れない、本文が往復で一致しない、など）。成り立つ場合は、記録と見本をコミットする。

```bash
git add docs/superpowers/spikes/2026-11-21-backup-notion-spike.md app/src/test/resources/notion-backup
git commit -m "docs: record Notion MCP behaviour for the chat backup"
```

---

### Task 2: データ層（syncId・seq・バックアップ状態）

**Files:**
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/Entities.kt`（`SessionEntity`, `MessageEntity`, 新 `BackupStateEntity`）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/Daos.kt`（`ChatDao` の挿入系、新 `BackupStateDao`）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/AppDatabase.kt`（version 2、`Migration(1, 2)`、`backupStateDao()`）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/chat/ChatRepository.kt`（`SessionRow`, `MessageRow` に新項目、`startSession` / `append` / `branch` が `syncId` と `seq` を付ける）
- Create: `app/schemas/uk.nordtek.characterchat.data.AppDatabase/2.json`（ビルドで生成されるものをコミット）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/data/BackupSchemaTest.kt`, `app/src/test/kotlin/uk/nordtek/characterchat/chat/ChatRepositorySeqTest.kt`

**Interfaces:**
- Produces:
  - `SessionEntity.syncId: String`（UUID、マイグレーションで既存行に設定）、`SessionEntity.restoredFromSyncId: String? = null`
  - `MessageEntity.seq: Int`（セッション内で 0 から連番。`appendAndTouch` / `appendWithAttachments` / `insertBranch` が採番する）
  - `SessionRow.syncId: String`, `SessionRow.restoredFromSyncId: String?`; `MessageRow.seq: Int`
  - `@Entity("backup_state") BackupStateEntity(sessionId: Long /*PK*/, pageId: String?, databaseId: String?, writtenSeq: Int = -1, attempts: Int = 0, status: BackupStatus = PENDING, lastError: String? = null)` と `enum class BackupStatus { PENDING, FAILED }`
  - `BackupStateDao`: `suspend fun get(sessionId: Long): BackupStateEntity?`, `suspend fun upsert(e: BackupStateEntity)`, `suspend fun dirtySessionIds(notBefore: Long): List<Long>`（`deletedLocally = 0`、`startedAt >= notBefore`、最大 `seq` > `writtenSeq`（行が無ければ -1）、状態が FAILED でないもの。`id` 昇順）, `fun observeFailedCount(): Flow<Int>`, `fun observePendingCount(notBefore: Long): Flow<Int>`, `suspend fun retryFailed(): Int`（FAILED → PENDING、attempts 0）, `suspend fun hasSyncId(syncId: String): Boolean`（`sessions` の `syncId` または `restoredFromSyncId` に一致）
  - `ChatRepository.messagesOf(sessionId: Long): List<MessageRow>`（seq 順）, `ChatRepository.hasSyncId(syncId: String): Boolean`

- [ ] **Step 1: Write the failing tests**
  - `BackupSchemaTest.migration1to2_keepsRowsAndFillsSyncIdAndSeq`: version 1 の DB（`1.json` から作る。`androidx.room:room-testing:2.6.1` を `testImplementation` に足して `MigrationTestHelper` を使う）に、2セッション（片方に createdAt 昇順で3メッセージ）を入れ、`Migration(1,2)` 後に `syncId` が全行で非空かつ一意、`seq` が (createdAt, id) 順に 0,1,2 になる。
  - `ChatRepositorySeqTest.append_assignsConsecutiveSeqPerSession`: 2セッションに交互に append しても、各セッション内で 0,1,2… になる。
  - `ChatRepositorySeqTest.branch_copiesMessagesWithFreshSeqAndNewSyncId`: 分岐先は新しい `syncId`、メッセージの `seq` は 0 から連番。
  - `ChatRepositorySeqTest.startSession_generatesUniqueSyncId`。
  - `BackupSchemaTest.dirtySessionIds_excludesDeletedFailedAndWritten`: 削除済み・FAILED・`writtenSeq` が最大 `seq` 以上のセッションは含まれず、`notBefore` より前に始まったセッションも含まれない。
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*BackupSchemaTest' --tests '*ChatRepositorySeqTest'` → コンパイルエラーか FAIL。
- [ ] **Step 3: Implement** 上記のエンティティ・DAO・マイグレーション。マイグレーションは SQL で `ALTER TABLE` し、`seq` は `ROW_NUMBER() OVER (PARTITION BY sessionId ORDER BY createdAt, id) - 1`、`syncId` は `lower(hex(randomblob(16)))` から作る UUID 形式の文字列（SQLite は `randomblob` を使い、整形は SQL で行う）。`AppDatabase` の「Unreleased: stays at version 1」のコメントを現状に合わせて直す。
- [ ] **Step 4: Run** 同じコマンド → PASS。続けて既存の `./gradlew :app:testDebugUnitTest` 全体が通ること。
- [ ] **Step 5: Commit**

```bash
git add app/src app/schemas app/build.gradle.kts
git commit -m "feat(data): session syncId, message seq and backup state table"
```

---

### Task 3: 書き起こしの書式（可逆な符号化と復号）

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupTranscript.kt`
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupTranscriptTest.kt`

**Interfaces:**
- Consumes: Task 1 の見本（本文がどう返るか）、Task 2 の `MessageRow`
- Produces:
```kotlin
object BackupTranscript {
    const val VERSION = 1
    data class Line(val seq: Int, val role: String, val text: String, val emotion: String?, val createdAt: Long, val llmLabel: String?)
    data class Limits(val maxMessages: Int = 5000, val maxMessageChars: Int = 20_000, val maxTotalChars: Int = 2_000_000)
    enum class Reject { UNKNOWN_VERSION, CORRUPT, TOO_LARGE }
    sealed interface Decoded {
        data class Ok(val syncId: String, val lines: List<Line>) : Decoded   // seq 昇順、seq の重複は除去済み
        data class Rejected(val reason: Reject) : Decoded
    }
    fun header(syncId: String): String                  // ページ本文の最初に書く部分（版と syncId）
    fun encode(lines: List<Line>): String               // 追記する本文（Notion の1要素あたりの文字数上限以内に分割済み）
    fun decode(pageContent: String, limits: Limits = Limits()): Decoded
}
```

- [ ] **Step 1: Write the failing tests**
  - `roundTrip_isExactForAwkwardText`: テキスト `"```"`, `"</toggle>"`, `"\"quoted\" \\ back"`, `"😀👨‍👩‍👧"`, `"\n\n"`, `"a".repeat(5000)`、日本語、`"https://example.com/a?b=c&d=e"`、`"<script>"`、`"&amp; &#x41;"` の各 Line を `encode` → `decode` して、`text`・`emotion`・`createdAt`・`llmLabel`・`seq` が完全一致。
  - `longMessage_isSplitAndRejoined`: 5000文字の本文を `encode` した出力は、どの1要素も Task 1 で記録した文字数上限を超えず、`decode` で結合されて元に戻る。
  - `duplicateSeq_keepsFirst`: 同じ `seq` の行が2回あり内容が違う → 最初の行を採る。同じ内容の重複は1つになる。
  - `decode_rejectsUnknownVersion`, `decode_rejectsRoleOutsideUserAssistant`, `decode_rejectsNegativeOrHugeSeq`, `decode_rejectsOverLimit`（件数・1件の文字数・合計）, `decode_rejectsGarbageLine`（JSON でない行を含む）→ いずれも `Rejected` で、部分的な `Ok` を返さない。
  - `encode_neverEmitsRawBackticksFromText`: テキストに含まれるバッククォートは、出力のコードブロックの区切りと混ざらない（本文中の ``` が出力に生のまま現れない）。
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*BackupTranscriptTest'` → FAIL。
- [ ] **Step 3: Implement** `BackupTranscript`。1行1JSON（`seq`, `p`/`n` = 分割の番号と総数, `role`, `text`, `emotion`, `at`, `llm`）をコードブロックに入れる。JSON 文字列中のバッククォート・`<`・`>`・`&` は `\uXXXX` でエスケープして、Notion のマークアップに解釈されないようにする。`NotionText` は使わない。結合は `seq` ごとに `p` の順。Task 1 の発見に従う: 本文は**必ず言語名つきのフェンス付きコードブロックに入れる**（平文は Markdown として解釈され往復しない。言語名は固定で付け、戻りの言語名は読み捨てる）。追記のたびに別のコードブロックになるので、`decode` は本文中の**全コードブロック**を順に読む。1行の長さは安全側に 1500 文字以内に分割する。日時は UTC で戻るので `createdAt` は epoch millis のままJSON内に持つ（プロパティ側の日時には頼らない）。
- [ ] **Step 4: Run** → PASS。
- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/uk/nordtek/characterchat/memory/backup app/src/test/kotlin/uk/nordtek/characterchat/memory/backup
git commit -m "feat(backup): lossless transcript format with limits"
```

---

### Task 4: バックアップ用の Notion 書き込み・読み出し（`BackupWriter`）

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupWriter.kt`（インターフェースとデータ型）
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/McpBackupWriter.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/memory/NotionAccess.kt`（`val backupWriter: BackupWriter` を追加。生のホストを使い、AI 用ホストは経由しない）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/McpBackupWriterTest.kt`（`FakeRawHost`/`FakeNotion` を使い、Task 1 の見本で応答を返す）

**Interfaces:**
- Consumes: `NotionToolCall.call`, `NotionIds`, `NotionDatabaseInfoProvider`, `FetchParentResolver`, `NotionWriteException`
- Produces:
```kotlin
data class BackupSessionSummary(val pageId: String, val syncId: String, val title: String, val characterName: String, val lastUpdated: Instant, val messageCount: Int)
data class BackupListPage(val items: List<BackupSessionSummary>, val nextCursor: String?)

interface BackupWriter {
    /** 空のページを作り、IDを返す。`header` を本文の最初に書く。 */
    suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant, header: String): String
    /** 本文の末尾に追記し、ページの「メッセージ数」「最終更新」列を更新する。 */
    suspend fun appendTranscript(databaseId: String, pageId: String, markdown: String, messageCount: Int, at: Instant)
    suspend fun listSessions(databaseId: String, cursor: String?): BackupListPage
    suspend fun readPage(databaseId: String, pageId: String): String
    /** 列（日時・キャラ・LLM・セッションID・メッセージ数・最終更新）が無ければ足す。定数だけの文を検査してから送る。 */
    suspend fun ensureDatabaseProperties(databaseId: String)
}
```

- [ ] **Step 1: Write the failing tests**
  - `createSessionPage_sendsPropertiesAndHeader_andReturnsPageId`
  - `appendTranscript_usesInsertContentAtEnd_andUpdatesCountColumn`
  - `append_toPageOutsideBackupDatabase_isRejectedWithoutCalling`: 親がバックアップDBでないページ（`FakeNotion.parents` で別DBにする）への `appendTranscript` / `readPage` は `NotionWriteException(PERMANENT)` で、書き込みツールが呼ばれない。親が解決できないときも拒否（TRANSIENT）。
  - `onlyAllowlistedToolsAreCalled`: 全メソッドを通して、`FakeRawHost.calls` のツール名が許可リストだけ。
  - `listSessions_parsesPagesAndCursor`（Task 1 の `query-view-page1.json` / `query-view-last-page.json` を使う。`next_cursor` を `start_cursor` に渡して続きを取る。順序が不定なので、一覧は `最終更新` の新しい順にアプリ側で並べ替える。タイトルの `\[` `\]` は元に戻す）
  - `readPage_returnsRecordedContentVerbatim`（Task 1 の `fetch-page.txt`）
  - `ensureDatabaseProperties_addsOnlyConstantColumns`（`isSafeStatement` 相当の検査が通らない文は送らない）
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*McpBackupWriterTest'` → FAIL。
- [ ] **Step 3: Implement** `McpBackupWriter`（`McpNotionWriter` の構成を踏襲）。`databaseId` は呼び出しごとに現在の設定値と一致を確認し、不一致は `PERMANENT`。親の確認は `FetchParentResolver` で行う。呼び出しの失敗の分類は `NotionToolCall` に任せる。
- [ ] **Step 4: Run** → PASS。続けて `NotionAccessTest` が通ること。
- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/uk/nordtek/characterchat/memory app/src/test/kotlin/uk/nordtek/characterchat/memory
git commit -m "feat(backup): Notion writer/reader for the backup database"
```

---

### Task 5: 同期処理・ワーカー・設定値・チャットへの接続

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupSync.kt`
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupSyncWorker.kt`（`PendingOpWorker` と同じ構成。`BackupFlushHolder.runner`）
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupScheduler.kt`（`WorkManagerFlushScheduler` と同じ。ユニーク名 `notion-backup-sync`）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/SettingsStore.kt`（キー追加）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/AppContainer.kt`（組み立て、`chatDeps()` の `TurnRecorder` から同期を起こす、アプリ起動時に有効なら同期を起こす）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupSyncTest.kt`, `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupSyncWorkerTest.kt`, `AppContainerTest.kt` に配線の確認を追加

**Interfaces:**
- Consumes: Task 2 の `BackupStateDao`・`ChatRepository.messagesOf`、Task 3 の `BackupTranscript`、Task 4 の `BackupWriter`、`FlushResult`
- Produces:
  - `SettingsStore`: `val backupEnabled: Flow<Boolean>`（初期 false）、`suspend fun setBackupEnabled(on: Boolean)`、`val backupDatabaseId: Flow<String?>`、`suspend fun setBackupDatabaseId(id: String?)`、`val backupNotBefore: Flow<Long>`（この時刻以降に始まったセッションだけを対象にする。過去分も書くときは 0）、`suspend fun setBackupNotBefore(epochMillis: Long)`
  - `class BackupSync(chats: ChatRepository, state: BackupStateDao, writer: BackupWriter, characterName: suspend (Long) -> String?, config: BackupConfig, scheduler: FlushScheduler, clock: Clock)` と `suspend fun syncAll(): FlushResult`、`fun requestSync()`（スケジューラを起こすだけ）
  - `interface BackupConfig { fun enabled(): Boolean; fun databaseId(): String?; fun notBefore(): Long }`

同期の決まり（テストで固定する）:
  - 対象は `dirtySessionIds(notBefore)`。無効・未設定なら何もせず `DONE`。
  - セッションごとに: ページが無ければ `createSessionPage`（`header(syncId)`、キャラ名は `NotionText.title` ではなくそのまま短く切る）→ ページIDを `backup_state` に保存。続いて `writtenSeq` より後のメッセージを `encode` して `appendTranscript`。成功後に `writtenSeq` を進める（落ちたときは再送されうる。重複は復号で除く）。
  - 一時的な失敗は `attempts` を増やして次回に回す（そのセッションだけ止める）。恒久的な失敗、または `MAX_ATTEMPTS = 8` 到達は `FAILED`（`lastError` は固定文言）。他セッションは続行する。
  - 1回の `appendTranscript` は、Task 1 で分かった上限を超えない件数ずつに分ける。

- [ ] **Step 1: Write the failing tests** (`FakeBackupWriter` を作り、呼び出しを記録して失敗を差し込めるようにする)
  - `sync_createsPageThenAppendsAllMessages_andAdvancesWrittenSeq`
  - `sync_secondRun_appendsOnlyNewMessages`
  - `sync_whenDisabledOrNoDatabase_doesNothing`
  - `sync_transientFailure_keepsOtherSessionsGoing`（セッションAが TRANSIENT、Bは成功 → `RETRY`、Bは書かれる）
  - `sync_permanentFailure_marksFailedAndSkipsUntilRetry`（`retryFailed()` 後に再び対象になる）
  - `sync_crashAfterAppendBeforeStateUpdate_resendsAndDecoderDedups`（`writtenSeq` を戻して再実行 → ページに同じ `seq` の行が2回あるが、`BackupTranscript.decode` が1つにする）
  - `sync_sessionDeletedLocallyMidway_isSkippedWithoutError`
  - `sync_notionNotConnected_isTransientAndDoesNotThrow`
  - `sync_respectsNotBefore`（`notBefore` より前に始まったセッションは書かない）
  - `backupSyncWorker_retriesWhenRunnerReturnsRetry`（`PendingOpWorkerTest` と同じ流儀）
  - `appContainer_turnCompletionTriggersBackupSyncIndependentlyOfMemoryRecorder`（記憶側の要約が失敗・遅延しても、バックアップ同期が起きる）
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*BackupSync*' --tests '*AppContainerTest'` → FAIL。
- [ ] **Step 3: Implement.** `AppContainer` では、`chatDeps()` の `TurnRecorder` が、記憶の `onTurnComplete` とは別の `appScope.launch` で `backup.syncAll()` を呼ぶ（記憶の待ちに巻き込まない）。起動時と、設定でオンにした直後も `requestSync()` を呼ぶ。Notion 未接続のときのバックアップ側の writer は、`notionWriter` と同様に TRANSIENT の `NotionWriteException` を投げる薄いラッパー。
- [ ] **Step 4: Run** 同じコマンド → PASS。
- [ ] **Step 5: Commit**

```bash
git add app/src
git commit -m "feat(backup): state-based transcript sync, worker and wiring"
```

---

### Task 6: バックアップの設定画面

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/BackupSettingsPort.kt`, `BackupSettingsViewModel.kt`, `BackupSettingsContent.kt`, `BackupSettingsScreen.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/NotionSettingsViewModel.kt`（`submitDatabase` がバックアップDBと同じIDを拒否する）
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/SettingsRoute.kt`, `SettingsHomeContent.kt`（入口）、`AppContainer.kt`（`backupSettingsPort()`）、文字列リソース（日本語）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/ui/settings/BackupSettingsViewModelTest.kt`, `NotionSettingsViewModelTest.kt` に追加

**Interfaces:**
- Consumes: Task 5 の `SettingsStore` キーと `BackupSync`、`NotionSettingsPort.databaseId`（記憶DB）、`BackupWriter.ensureDatabaseProperties`
- Produces:
```kotlin
interface BackupSettingsPort {
    val enabled: Flow<Boolean>
    val databaseId: Flow<String?>
    val memoryDatabaseId: Flow<String?>
    val pendingCount: Flow<Int>
    val failedCount: Flow<Int>
    suspend fun setDatabaseId(id: String?)
    suspend fun ensureDatabaseProperties(databaseId: String)   // throws NotionWriteException
    suspend fun setEnabled(on: Boolean, includePast: Boolean)  // オンにするとき notBefore を 0 か現在時刻にし、同期を起こす
    suspend fun retryFailed(): Int
}
enum class BackupDbStatus { NONE, CHECKING, READY, TRANSIENT, PERMANENT }
data class BackupSettingsState(val enabled: Boolean, val databaseId: String?, val dbInputError: Boolean, val sameAsMemoryDb: Boolean, val status: BackupDbStatus, val pending: Int, val failed: Int, val confirmEnable: Boolean, val retriedCount: Int?)
```

- [ ] **Step 1: Write the failing tests**
  - `submitDatabase_rejectsNonNotionId`（`dbInputError`）
  - `submitDatabase_rejectsSameIdAsMemoryDatabase`（`sameAsMemoryDb = true`、保存されない）
  - `notionSettings_submitDatabase_rejectsSameIdAsBackupDatabase`（記憶DB側からの拒否）
  - `enable_requiresReadyDatabase_andShowsWhatIsSentFirst`（オンにする操作でまず `confirmEnable`、過去分を書くかの選択つき。確認前は `setEnabled` が呼ばれない）
  - `enable_withPastTrue_setsNotBeforeZero` / `enable_withPastFalse_setsNotBeforeNow`
  - `disable_stopsWithoutTouchingNotion`
  - `retryFailed_reportsCount`、`status_neverShowsExceptionText`（`NotionWriteException` のメッセージが状態に入らない）
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*BackupSettingsViewModelTest' --tests '*NotionSettingsViewModelTest'` → FAIL。
- [ ] **Step 3: Implement.** 見た目は既存の Notion 設定画面（`NotionSettingsContent`）の部品と文言の流儀に合わせる。確認ダイアログの文言: 「会話の全文が、あなたの Notion のバックアップ用データベースに保存されます。AIはこのデータベースを読めません。」
- [ ] **Step 4: Run** 同じコマンド → PASS。
- [ ] **Step 5: Commit**

```bash
git add app/src
git commit -m "feat(backup): backup settings screen"
```

---

### Task 7: 復元（取り込みと画面）

**Files:**
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/memory/backup/BackupRestorer.kt`
- Modify: `app/src/main/kotlin/uk/nordtek/characterchat/data/Daos.kt`（`ChatDao.insertRestored(session, messages): Long` を1トランザクションで）, `ChatRepository.kt`（`importRestored(...)`）
- Create: `app/src/main/kotlin/uk/nordtek/characterchat/ui/settings/BackupRestoreViewModel.kt`, `BackupRestoreContent.kt`, `BackupRestoreScreen.kt`（入口は `BackupSettingsContent` の「バックアップから復元」）
- Test: `app/src/test/kotlin/uk/nordtek/characterchat/memory/backup/BackupRestorerTest.kt`, `app/src/test/kotlin/uk/nordtek/characterchat/ui/settings/BackupRestoreViewModelTest.kt`

**Interfaces:**
- Consumes: Task 3 `BackupTranscript.decode`, Task 4 `BackupWriter.listSessions/readPage`, Task 2 `ChatRepository.hasSyncId`、`CharacterRepository`
- Produces:
```kotlin
data class RestoreCandidate(val summary: BackupSessionSummary, val alreadyImported: Boolean, val matchingCharacterIds: List<Long>)
sealed interface RestoreResult {
    data class Imported(val sessionId: Long) : RestoreResult
    data object AlreadyImported : RestoreResult
    data class Rejected(val reason: BackupTranscript.Reject) : RestoreResult
    data object CharacterRequired : RestoreResult
}
class BackupRestorer(writer: BackupWriter, chats: ChatRepository, characters: CharacterRepository, databaseId: () -> String?) {
    suspend fun list(cursor: String?): Pair<List<RestoreCandidate>, String?>
    suspend fun restore(candidate: RestoreCandidate, characterId: Long?): RestoreResult
}
```
決まり（テストで固定）: 同名キャラがちょうど1体なら `characterId = null` でも自動で紐づく。0体または複数で `characterId = null` なら `CharacterRequired`。取り込みは新しい `syncId`・`restoredFromSyncId = 元の syncId`・`seq` 0 から。`backup_state` の行は作らない（これで次の同期が新ページに全文を書く）。`Rejected` のときは端末に何も残さない。

- [ ] **Step 1: Write the failing tests**
  - `restore_createsNewSessionWithAllMessagesInOrder_andNewSyncId`
  - `restore_setsRestoredFromSyncId_andSecondRestoreIsAlreadyImported`
  - `restore_sameSyncIdOnThisDevice_isAlreadyImported`（元の端末で自分のページを見たとき）
  - `restore_autoLinksUniqueSameNameCharacter` / `restore_requiresCharacterWhenNoneOrManyMatch`
  - `restore_rejectedPage_leavesNoSessionAndNoMessages`（未知の版・壊れた行・上限超過・role 不正。Review Focus 3）
  - `restore_imageMessagesBecomePlaceholderTextOnly`（添付は作らない）
  - `restore_thenSync_writesFullHistoryToNewPage`（Task 5 の `BackupSync` と合わせ、取り込み直後の同期で新ページに全文が書かれ、元ページは触られない）
  - `restoredSession_canBeResumedAndContinued`（`ChatRepository.resume` と `toHistory` に復元したメッセージが入る）
  - `list_marksAlreadyImportedAndKeepsCursor`
  - `viewModel_showsFixedMessageForEachRejectReason`（例外文を出さない）
- [ ] **Step 2: Run:** `./gradlew :app:testDebugUnitTest --tests '*BackupRestorerTest' --tests '*BackupRestoreViewModelTest'` → FAIL。
- [ ] **Step 3: Implement.** 画面は、一覧（タイトル・キャラ・最終更新・件数・「取り込み済み」）→ 選択 → 必要ならキャラ選択のダイアログ → 取り込み完了後に会話履歴へ戻る。キャラクターが1体も無いときは、選択ダイアログに「先にキャラクターを追加してください」を出す。
- [ ] **Step 4: Run** 同じコマンド → PASS。
- [ ] **Step 5: Commit**

```bash
git add app/src
git commit -m "feat(backup): restore backed up conversations"
```

---

### Task 8: README・手動確認項目・全体検証

**Files:**
- Modify: `README.md`（主な機能、プライバシーの概要、Notion の安全モデル、既知の制限）
- Modify: `docs/superpowers/manual-checks.md`（実機の確認項目を追加）
- Modify: `docs/superpowers/specs/2026-11-21-notion-chat-backup-design.md`（Task 7 でキャラ未選択のとき復元しない、という簡略化を反映）

- [ ] **Step 1: README を更新する。** 「会話履歴・キャラクター・背景は端末内（アプリ専用領域）にのみ保存されます」を、「会話の全文を Notion のバックアップ用データベースに保存できます（任意・初期オフ）」に改める。「Notion には平文で置かれる」「AI はこのデータベースを読めない」「写真・キャラクターの素材は含まれない」「記憶DBと同じIDは使えない」を追記する。
- [ ] **Step 2: manual-checks に追加する**: 実際の Notion で、書き込み（長い会話、オフライン→復帰の再送）、別端末での復元（一覧・件数・全文の一致・続きの送信）、バックアップDBを AI が検索しても出てこないこと、Notion からページを消したときの表示。
- [ ] **Step 3: 全体検証:** `./gradlew :app:testDebugUnitTest` と `./gradlew :app:lintRelease` が通る。結果をそのまま報告する。
- [ ] **Step 4: Commit**

```bash
git add README.md docs
git commit -m "docs: chat backup in README and manual checks"
```
