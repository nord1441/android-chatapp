package uk.nordtek.characterchat.ui.settings

import androidx.annotation.StringRes
import uk.nordtek.characterchat.R

/** Sub-destinations of the settings area. Saved by name (rememberSaveable) so rotation keeps the position. */
enum class SettingsRoute(@StringRes val titleRes: Int?) {
    Home(null),
    Llm(R.string.settings_item_llm),
    Notion(R.string.settings_item_notion),

    /** Task 19B. */
    Mcp(R.string.settings_item_mcp),

    /** Task 19C. */
    Characters(R.string.settings_item_characters),

    /** Task 19C. */
    Background(R.string.settings_item_background),

    /** Task 19C. */
    Licenses(R.string.settings_item_licenses),
}
