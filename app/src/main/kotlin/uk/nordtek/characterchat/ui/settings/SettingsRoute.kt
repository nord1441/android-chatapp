package uk.nordtek.characterchat.ui.settings

import androidx.annotation.StringRes
import uk.nordtek.characterchat.R

/** Sub-destinations of the settings area. Saved by name (rememberSaveable) so rotation keeps the position. */
enum class SettingsRoute(@StringRes val titleRes: Int?) {
    Home(null),
    Llm(R.string.settings_item_llm),
    Notion(R.string.settings_item_notion),

    Backup(R.string.settings_item_backup),

    /** Reached from the backup settings only (not listed on the settings home). */
    BackupRestore(R.string.restore_title),

    Mcp(R.string.settings_item_mcp),

    Characters(R.string.settings_item_characters),

    Voice(R.string.settings_item_voice),

    Background(R.string.settings_item_background),

    Licenses(R.string.settings_item_licenses),
    ;

    /** Where Back goes from here (one level up). */
    val parent: SettingsRoute get() = if (this == BackupRestore) Backup else Home
}
