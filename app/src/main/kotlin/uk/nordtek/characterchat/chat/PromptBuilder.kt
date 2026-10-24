package uk.nordtek.characterchat.chat

import uk.nordtek.characterchat.character.PersonaText
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character

/** Builds the system prompt: persona, emotion-tag instruction, memory instruction. */
object PromptBuilder {
    fun system(character: Character, notionDatabaseId: String?, toolsAvailable: Boolean): String = buildString {
        appendLine("あなたは「${character.displayName}」として会話します。以下があなたの性格と口調です。")
        appendLine(PersonaText.sanitize(character.persona).trim())
        appendLine()
        val tags = Emotion.entries.joinToString(", ") { it.tag }
        appendLine("返事の一番先頭に、そのときの感情を表すタグを `[emotion:xxx]` の形でちょうど1つだけ付けてください。")
        appendLine("タグより前には何も書かないでください。xxx は次のいずれかです: $tags")
        appendLine("例: [emotion:joy]こんにちは！")
        appendLine()
        when {
            !toolsAvailable ->
                append("このモデルでは過去の会話を調べられないので、覚えていないことは正直にそう伝えてください。")
            notionDatabaseId != null -> {
                appendLine("過去の会話は Notion のデータベース（ID: $notionDatabaseId）に記録されています。")
                appendLine("以前の話題について聞かれたら、ツールを使ってこのデータベースを検索してから答えてください。")
                append("「確認しますね」「少し待ってください」のような予告だけで返事を終えず、必ず先にツールを呼び、その結果を踏まえた答えまで書いてください。")
            }
        }
    }.trimEnd()
}
