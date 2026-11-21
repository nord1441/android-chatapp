package uk.nordtek.characterchat.memory.backup

import java.time.Instant

/** One backed-up session as listed from the backup database. [pageId] is dashless 32-hex. */
data class BackupSessionSummary(
    val pageId: String,
    val syncId: String,
    val title: String,
    val characterName: String,
    val lastUpdated: Instant,
    val messageCount: Int,
)

data class BackupListPage(val items: List<BackupSessionSummary>, val nextCursor: String?)

/** The app's only path to the backup database in Notion. Failures are [uk.nordtek.characterchat.memory.NotionWriteException]. */
interface BackupWriter {
    /** 空のページを作り、IDを返す。`header` を本文の最初に書く。 */
    suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant, header: String): String

    /** 本文の末尾に追記し、ページの「メッセージ数」「最終更新」列を更新する。 */
    suspend fun appendTranscript(databaseId: String, pageId: String, markdown: String, messageCount: Int, at: Instant)

    /**
     * One page of the listing. Items are in the order Notion returns them (not stable): the CALLER sorts by
     * [BackupSessionSummary.lastUpdated] (newest first) once it has every page. [BackupListPage.nextCursor] is null at the end.
     */
    suspend fun listSessions(databaseId: String, cursor: String?): BackupListPage

    /** The page body exactly as Notion returns it (feed it to [BackupTranscript.decode]). */
    suspend fun readPage(databaseId: String, pageId: String): String

    /** 列（日時・キャラ・LLM・セッションID・メッセージ数・最終更新）が無ければ足す。定数だけの文を検査してから送る。 */
    suspend fun ensureDatabaseProperties(databaseId: String)
}
