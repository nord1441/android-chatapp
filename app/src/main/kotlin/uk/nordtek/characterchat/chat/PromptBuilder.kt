package uk.nordtek.characterchat.chat

import uk.nordtek.characterchat.character.PersonaText
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds the system prompt (persona, emotion-tag instruction, date rules, memory instruction) and the time note.
 *
 * The model cannot know today's date: left to itself it guesses from its training data, which differs from model to
 * model. So every turn states the date, weekday, time and zone from the device clock in [timeNote] and tells the
 * model to compute "today" / "yesterday" from it.
 *
 * The system prompt must not change between turns: providers cache the unchanged start of a request, so the time
 * travels with the last user message instead.
 */
object PromptBuilder {
    private val JAPANESE_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日（EEEE）H時mm分", Locale.JAPAN)
    private val ISO_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm", Locale.ROOT)

    /** e.g. `2026年11月14日（土曜日）14時05分（Asia/Tokyo、UTC+09:00）。ISO形式: 2026-11-14T14:05+09:00`. */
    internal fun currentTime(now: ZonedDateTime): String {
        val offset = if (now.offset.totalSeconds == 0) "+00:00" else now.offset.id
        return "${JAPANESE_DATE_TIME.format(now)}（${now.zone.id}、UTC$offset）。ISO形式: ${ISO_MINUTE.format(now)}$offset"
    }

    /** Goes in front of this turn's user message (not stored, not shown). */
    fun timeNote(now: ZonedDateTime): String = "[現在の日時: ${currentTime(now)}]"

    fun system(character: Character, notionDatabaseId: String?, toolsAvailable: Boolean): String = buildString {
        appendLine("あなたは「${character.displayName}」として会話します。以下があなたの性格と口調です。")
        appendLine(PersonaText.sanitize(character.persona).trim())
        appendLine()
        val tags = Emotion.entries.joinToString(", ") { it.tag }
        appendLine("返事の一番先頭に、そのときの感情を表すタグを `[emotion:xxx]` の形でちょうど1つだけ付けてください。")
        appendLine("タグより前には何も書かないでください。xxx は次のいずれかです: $tags")
        appendLine("例: [emotion:joy]こんにちは！")
        appendLine()
        appendLine("最後の発言の先頭にある [現在の日時: …] は、アプリが付けたものです。ユーザーの発言ではないので、返事に書き写さないでください。")
        appendLine("今日の日付・曜日・時刻はこの現在日時が正しいものです。日付や曜日を答えるときも、「今日」「昨日」「先週」のような言い方を日付にするときも、必ずこの現在日時から計算してください。自分の記憶から今日の日付を推測しないでください。")
        appendLine()
        when {
            !toolsAvailable ->
                append("このモデルでは過去の会話を調べられないので、覚えていないことは正直にそう伝えてください。")
            notionDatabaseId != null -> {
                appendLine("過去の会話は Notion のデータベース（ID: $notionDatabaseId）に記録されています。")
                appendLine("以前の話題について聞かれたら、ツールを使ってこのデータベースを検索してから答えてください。")
                appendLine("日付で検索するときは、この現在日時を基準にし、日付は YYYY-MM-DD の形式で書いてください。")
                append("「確認しますね」「少し待ってください」のような予告だけで返事を終えず、必ず先にツールを呼び、その結果を踏まえた答えまで書いてください。")
            }
        }
    }.trimEnd()
}
