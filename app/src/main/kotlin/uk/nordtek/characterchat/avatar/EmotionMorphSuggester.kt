package uk.nordtek.characterchat.avatar

import uk.nordtek.characterchat.character.MorphSpec

/**
 * Proposes a morph set per [Emotion] from the morph names of a PMX model, by keyword (MMD models name their
 * expressions in Japanese, mostly "笑い", "困る", "驚き", "照れ" …). Pure and offline: the result is only a starting
 * point for the character editor. Lip-sync / blink / wink / accessory morphs are never proposed.
 */
object EmotionMorphSuggester {
    private const val PER_EMOTION = 2
    private const val FIRST_WEIGHT = 0.8f
    private const val SECOND_WEIGHT = 0.5f

    /** Earlier keyword = stronger match. Emotions are tried in this order when a name matches several. */
    private val KEYWORDS: List<Pair<Emotion, List<String>>> = listOf(
        Emotion.JOY to listOf("笑顔", "にっこり", "にこり", "ニコ", "笑い", "笑", "喜", "嬉", "smile", "happy", "joy"),
        Emotion.SAD to listOf("悲", "泣", "涙", "しょんぼり", "落ち込", "sad", "cry", "tear"),
        Emotion.ANGRY to listOf("怒", "ぷん", "むっ", "ムッ", "睨", "angry", "mad"),
        Emotion.SURPRISED to listOf("驚", "びっくり", "ビックリ", "見開", "目を丸", "surprise", "shock"),
        Emotion.TROUBLED to listOf("困", "悩", "不安", "trouble", "worr"),
        Emotion.SHY to listOf("照", "赤面", "頬染", "はにかみ", "恥", "blush", "shy"),
    )

    private val EXCLUDED = Regex(
        "まばたき|瞬き|blink|wink|ウィンク|ウインク|lip|リップ|口パク|ハイライト|眼鏡|メガネ|耳|尻尾|髪|服|非表示|消",
        RegexOption.IGNORE_CASE,
    )
    private val VOWEL = Regex("^[あいうえおんアイウエオンａ-ｚA-Za-z]$")

    fun suggest(morphNames: List<String>): Map<Emotion, List<MorphSpec>> {
        val scored = HashMap<Emotion, MutableList<Pair<Int, String>>>()
        for (name in morphNames.distinct()) {
            if (name.isBlank() || EXCLUDED.containsMatchIn(name) || VOWEL.matches(name)) continue
            val lower = name.lowercase()
            for ((emotion, words) in KEYWORDS) {
                val rank = words.indexOfFirst { lower.contains(it.lowercase()) }
                if (rank >= 0) {
                    scored.getOrPut(emotion) { ArrayList() } += rank to name
                    break // a name belongs to the first matching emotion only
                }
            }
        }
        val out = LinkedHashMap<Emotion, List<MorphSpec>>()
        for ((emotion, _) in KEYWORDS) {
            val best = scored[emotion]?.sortedBy { it.first }?.take(PER_EMOTION) ?: continue
            out[emotion] = best.mapIndexed { i, (_, name) -> MorphSpec(name, if (i == 0) FIRST_WEIGHT else SECOND_WEIGHT) }
        }
        return out
    }
}
