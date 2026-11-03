package uk.nordtek.characterchat.chat

import uk.nordtek.characterchat.llm.LlmMessage

object PhotoText {
    /** Text stand-in for [count] photos that are not sent as images. */
    fun placeholder(count: Int, text: String): String = when {
        count == 0 -> text
        text.isEmpty() -> "[写真${count}枚]"
        else -> "[写真${count}枚] $text"
    }
}

/** Replaces the images by a text placeholder (for models without image input and for old turns). */
fun LlmMessage.User.withoutImages(): LlmMessage.User =
    LlmMessage.User(PhotoText.placeholder(images.size, text), emptyList())
