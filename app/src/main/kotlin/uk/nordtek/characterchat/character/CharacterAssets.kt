package uk.nordtek.characterchat.character

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.importer.AssetImporter
import uk.nordtek.characterchat.importer.FileNode
import uk.nordtek.characterchat.importer.ImportTooLargeException
import uk.nordtek.characterchat.importer.NoPmxFoundException
import java.io.File
import java.util.UUID

/** Fixed failure categories of an import. The UI maps them to fixed strings; exception texts never leave this layer. */
enum class AssetError { NO_PMX, INVALID_PATH, TOO_LARGE, UNSUPPORTED, IO }

class AssetImportException(val error: AssetError, cause: Throwable? = null) : Exception(error.name, cause)

/** All files a character owns: the imported model, idle motions and emotion action motions. */
fun Character.assetPaths(): List<String> =
    (listOfNotNull(modelPmx) + idleVmds + emotionMap.values.mapNotNull { it.actionVmd }).distinct()

/** Maps an importer failure to an [AssetImportException]; cancellation passes through untouched. */
internal fun Throwable.toAssetError(): Throwable = when (this) {
    is CancellationException -> this
    is AssetImportException -> this
    is NoPmxFoundException -> AssetImportException(AssetError.NO_PMX, this)
    is IllegalArgumentException -> AssetImportException(AssetError.INVALID_PATH, this)
    is ImportTooLargeException -> AssetImportException(AssetError.TOO_LARGE, this)
    else -> AssetImportException(AssetError.IO, this)
}

/**
 * Imports and removes the files a character owns (`filesDir/models/<token>/…`, `filesDir/motions/<token>-<name>.vmd`).
 * Imports run on [io]; a cancelled import removes what it already copied. Deletion only ever touches paths inside those
 * two directories and never a path some stored character still references.
 */
class CharacterAssets(
    context: Context,
    private val importer: AssetImporter,
    private val io: CoroutineDispatcher,
    private val characters: CharacterRepository,
    private val settings: SettingsStore,
    private val newToken: () -> String = { UUID.randomUUID().toString().replace("-", "").take(16) },
) {
    private val filesDir: File = context.applicationContext.filesDir
    private val modelsRoot get() = File(filesDir, "models")
    private val motionsRoot get() = File(filesDir, "motions")

    /** Copies the picked PMX folder; returns the absolute path of its first .pmx. The destination name is a generated token. */
    suspend fun importModel(tree: FileNode): String = withContext(io) {
        val job = currentCoroutineContext()[Job]
        try {
            importer.importModelTree(tree, "m${newToken()}", checkpoint = { if (job?.isActive == false) throw CancellationException("import cancelled") })
        } catch (t: Throwable) {
            throw t.toAssetError()
        }
    }

    /** Copies a picked VMD into `motions/`; [displayName] only contributes a sanitized suffix to the generated file name. */
    suspend fun importMotion(uri: Uri, displayName: String): String = withContext(io) {
        val job = currentCoroutineContext()[Job]
        try {
            importer.importFile(
                uri, "motions", motionFileName(displayName),
                maxBytes = MAX_MOTION_BYTES,
                checkpoint = { if (job?.isActive == false) throw CancellationException("import cancelled") },
            )
        } catch (t: Throwable) {
            throw t.toAssetError()
        }
    }

    internal fun motionFileName(displayName: String): String {
        val base = displayName.substringBeforeLast('.', displayName)
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .take(40)
            .ifEmpty { "motion" }
        return "${newToken()}-$base.vmd"
    }

    /** Deletes the character row, then its files (a failed file delete is retried by [sweepOrphans] at the next start). */
    suspend fun deleteCharacter(id: Long) {
        val c = characters.get(id) ?: return
        characters.delete(id)
        if (settings.selectedCharacterId.first() == id) settings.setSelectedCharacterId(null)
        releaseAssets(c.assetPaths())
    }

    /** Deletes [paths] that no stored character references any more. Safe to call with arbitrary paths. */
    suspend fun releaseAssets(paths: Collection<String>) = withContext(io) {
        if (paths.isEmpty()) return@withContext
        val keep = referencedTargets()
        paths.mapNotNull(::targetOf).toSet().filter { it !in keep }.forEach(::deleteTarget)
    }

    /** At start-up (no editor open): removes model dirs and motion files no character references. */
    suspend fun sweepOrphans() = withContext(io) {
        val keep = referencedTargets()
        val found = (modelsRoot.listFiles().orEmpty().toList() + motionsRoot.listFiles().orEmpty().toList()).mapNotNull { targetOf(it.path) }
        found.toSet().filter { it !in keep }.forEach(::deleteTarget)
    }

    private suspend fun referencedTargets(): Set<File> =
        characters.observeAll().first().flatMap { it.assetPaths() }.mapNotNull(::targetOf).toSet()

    /** The unit that is deleted for [path]: a model's directory `models/<dest>` or a `motions/<file>`; null = not ours. */
    private fun targetOf(path: String): File? {
        return try {
            val f = File(path).canonicalFile
            val models = modelsRoot.canonicalFile
            val motions = motionsRoot.canonicalFile
            when {
                f.path.startsWith(models.path + File.separator) -> {
                    var t: File = f
                    while (t.parentFile != models) t = t.parentFile ?: return null
                    t
                }
                f.path.startsWith(motions.path + File.separator) -> f
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun deleteTarget(f: File) {
        try {
            if (!f.deleteRecursively()) Log.w(TAG, "could not delete an imported asset")
        } catch (e: Exception) {
            Log.w(TAG, "could not delete an imported asset: ${e.javaClass.simpleName}")
        }
    }

    /** Exposed for the editor's morph name lookup: only files inside our models directory are read. */
    fun isInsideModels(path: String): Boolean = targetOf(path)?.parentFile == runCatching { modelsRoot.canonicalFile }.getOrNull()

    companion object {
        private const val TAG = "CharacterAssets"
        const val MAX_MOTION_BYTES = 64L * 1024 * 1024
    }
}
