package uk.nordtek.characterchat.ui.chat

import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.Provider

enum class BubbleSide { START, END }

/** User bubbles on the right, everything else (assistant) on the left. */
fun bubbleAlignment(role: String): BubbleSide = if (role == "user") BubbleSide.END else BubbleSide.START

/** The tool label to show in the status chip, or null when there is nothing to show. */
fun statusText(toolStatus: String?): String? = toolStatus?.trim()?.takeIf { it.isNotEmpty() }

/** Short, untranslated provider names (brand names). */
fun providerLabel(p: Provider): String = when (p) {
    Provider.OPENAI -> "OpenAI"
    Provider.SAKANA -> "Sakana"
    Provider.ANTHROPIC -> "Anthropic"
    Provider.GEMINI -> "Gemini"
    Provider.FASTMETAL -> "FastMetal"
}

fun llmChoiceLabel(s: LlmSelection): String = "${providerLabel(s.provider)}: ${s.model}"
