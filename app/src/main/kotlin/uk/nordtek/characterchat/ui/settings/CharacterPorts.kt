package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.data.BackgroundSetting
import uk.nordtek.characterchat.importer.FileNode

/**
 * What the character screens need from the app (implemented by AppContainer, faked in tests). Import / delete failures
 * of the asset operations are `AssetImportException`s with a fixed category; nothing else is exposed.
 */
interface CharacterListPort {
    val characters: Flow<List<Character>>
    val selectedId: Flow<Long?>

    /** Makes [id] the character shown in the chat. */
    suspend fun select(id: Long)

    /** Deletes the character and every file it imported. */
    suspend fun delete(id: Long)

    /** Imports the picked card as a NEW character and returns its id. Throws `CardException`. */
    suspend fun importCard(source: Uri): Long
}

interface CharacterEditorPort {
    /** null = no such character. */
    suspend fun load(id: Long): Character?

    /** Upsert; returns the row id. */
    suspend fun save(character: Character): Long

    /** Copies the picked PMX folder; returns the absolute path of its .pmx. Throws `AssetImportException`. */
    suspend fun importModel(tree: FileNode): String

    /** Copies a picked VMD; returns its absolute path. Throws `AssetImportException`. */
    suspend fun importMotion(uri: Uri, displayName: String): String

    /** Morph names read from the imported model (empty when unavailable). */
    suspend fun morphNames(pmxPath: String): List<String>

    /** Deletes imported files that no stored character references any more. */
    suspend fun releaseAssets(paths: Collection<String>)

    /** Writes [character] (with its model and motions) as a card to the picked document [dest]. Throws `CardException`. */
    suspend fun exportCard(character: Character, dest: Uri)
}

interface BackgroundSettingsPort {
    val background: Flow<BackgroundSetting?>

    /** Throws `AssetImportException`. */
    suspend fun setFromUri(uri: Uri)

    suspend fun reset()
}

interface LicensesPort {
    suspend fun appVersion(): String?

    /** null = the bundled license file is missing or unreadable. */
    suspend fun licenseText(): String?
}
