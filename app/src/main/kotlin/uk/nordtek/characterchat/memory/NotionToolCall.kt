package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import uk.nordtek.characterchat.mcp.ToolHost
import kotlin.time.Duration

/**
 * One app-initiated Notion tool call with the error mapping shared by [McpNotionWriter] and
 * [NotionDatabaseInfoProvider]. Returns the result text or throws [NotionWriteException]:
 *
 * | outcome                                                               | kind      |
 * |-----------------------------------------------------------------------|-----------|
 * | policy Deny ("この操作は許可されていません…") whose reason has "確認できません" | TRANSIENT |
 * | any other policy Deny                                                 | PERMANENT |
 * | isError with "認証が必要です" or "unauthorized"                         | TRANSIENT |
 * | hub/client transport or timeout text ("MCPサーバーとの通信に失敗しました…", "ツールがタイムアウトしました…", "ツールの実行に失敗しました…") | TRANSIENT |
 * | isError matching validation / invalid / object_not_found / could not find / does not exist | PERMANENT |
 * | any other isError                                                     | TRANSIENT |
 * | our own timeout                                                       | TRANSIENT ("タイムアウト") |
 * | a thrown exception, or a foreign CancellationException while we are active | TRANSIENT |
 * | cancellation of the caller                                            | propagates |
 *
 * Messages are short and secret-free: exception messages are never copied, tool text at most 80 neutralized chars.
 */
internal object NotionToolCall {
    const val DENIED_PREFIX = "この操作は許可されていません"
    private const val MAX_ECHO = 80
    private val PERMANENT_PATTERNS = listOf("validation", "invalid", "object_not_found", "could not find", "does not exist")
    /** Error texts produced by McpHub / McpClient themselves (transport, timeout): always TRANSIENT, never pattern-matched. */
    private val TRANSPORT_PREFIXES = listOf("MCPサーバーとの通信に失敗しました", "ツールがタイムアウトしました", "ツールの実行に失敗しました")

    suspend fun call(host: ToolHost, name: String, argsJson: String, timeout: Duration): String {
        val result = try {
            withTimeoutOrNull(timeout) { host.call(name, argsJson) }
                ?: throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "タイムアウト")
        } catch (e: NotionWriteException) {
            throw e
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "中断されました（${e::class.simpleName}）")
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: Throwable) {
            throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "通信に失敗しました（${e::class.simpleName}）")
        }
        if (result.isError) throw failureOf(result.content)
        return result.content
    }

    fun failureOf(content: String): NotionWriteException {
        val c = content.trim()
        if (c.startsWith(DENIED_PREFIX)) {
            val reason = c.removePrefix(DENIED_PREFIX).trimStart(':', ' ', '：')
            val kind = when {
                reason == NotionScopePolicy.GENERIC_REASON -> NotionWriteException.Kind.TRANSIENT // internal error / offline
                "確認できません" in reason -> NotionWriteException.Kind.TRANSIENT // scope could not be verified (yet)
                else -> NotionWriteException.Kind.PERMANENT
            }
            return NotionWriteException(kind, "許可されませんでした: ${echo(reason)}")
        }
        val lower = c.lowercase()
        val kind = when {
            "認証が必要です" in c || "unauthorized" in lower -> NotionWriteException.Kind.TRANSIENT
            TRANSPORT_PREFIXES.any { c.startsWith(it) } -> NotionWriteException.Kind.TRANSIENT
            PERMANENT_PATTERNS.any { it in lower } -> NotionWriteException.Kind.PERMANENT
            else -> NotionWriteException.Kind.TRANSIENT
        }
        return NotionWriteException(kind, "Notionエラー: ${echo(c)}")
    }

    /** At most [MAX_ECHO] code points of neutralized, single-line text. */
    fun echo(s: String): String {
        val t = NotionText.title(s)
        return if (t.codePointCount(0, t.length) <= MAX_ECHO) t else t.substring(0, t.offsetByCodePoints(0, MAX_ECHO)) + "…"
    }
}
