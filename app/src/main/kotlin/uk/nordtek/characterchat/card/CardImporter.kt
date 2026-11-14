package uk.nordtek.characterchat.card

import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.EmotionAction
import uk.nordtek.characterchat.character.MorphSpec
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.character.assetPaths
import uk.nordtek.characterchat.ui.settings.CharacterInput
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Turns a card into a NEW, unsaved [Character]: model folder -> `models/m<token>/`, motions -> `motions/<token>-…`.
 * Every file it creates is removed again when anything fails or the import is cancelled. Settings are cleaned with the
 * editor's own rules ([CharacterInput]), so a card cannot create a character the editor would refuse.
 */
class CardImporter(
    private val filesDir: File,
    private val newToken: () -> String = { UUID.randomUUID().toString().replace("-", "").take(16) },
    private val limits: Limits = Limits(),
) {
    data class Limits(
        val modelFiles: Int = CardLimits.MODEL_MAX_FILES,
        val modelBytes: Long = CardLimits.MODEL_MAX_BYTES,
        val motionBytes: Long = CardLimits.MOTION_MAX_BYTES,
        val motionFiles: Int = CardLimits.MOTION_MAX_FILES,
        val cardBytes: Long = CardLimits.CARD_MAX_BYTES,
    )

    /** Throws [CardException] (or [CancellationException] when [checkpoint] throws it); nothing is left on disk then. */
    fun import(source: RandomAccessSource, checkpoint: () -> Unit = {}): Character {
        val created = ArrayList<File>()
        try {
            return doImport(source, checkpoint, created)
        } catch (t: Throwable) {
            created.asReversed().forEach { runCatching { it.deleteRecursively() } }
            throw when (t) {
                is CardException, is CancellationException -> t
                is IOException -> CardException(t.toCardError(), t)
                is Exception -> CardException(CardError.IO, t)
                else -> t
            }
        }
    }

    private fun doImport(source: RandomAccessSource, checkpoint: () -> Unit, created: MutableList<File>): Character {
        val reader = CardReader.open(source)
        val m = reader.manifest
        val token = newToken()
        val modelDir = File(filesDir, "models/m$token")
        val motionsDir = File(filesDir, "motions")
        val modelFiles = HashMap<String, File>() // "model/a.pmx" -> extracted file
        val motionFiles = HashMap<String, File>() // "motions/0-idle.vmd" -> extracted file
        val seen = HashSet<String>()
        var cardBytes = 0L
        var modelBytes = 0L
        var motionIndex = 0

        reader.forEachEntry { path, data ->
            checkpoint()
            if (!validEntryPath(path) || !seen.add(path)) throw CardException(CardError.NOT_A_CARD)
            if (path.startsWith(CardFormat.MODEL_DIR)) {
                val rel = path.removePrefix(CardFormat.MODEL_DIR)
                if (modelFiles.size + 1 > limits.modelFiles) throw CardException(CardError.TOO_LARGE)
                val target = File(modelDir, rel)
                requireInside(target, modelDir)
                if (!modelDir.exists()) { modelDir.mkdirs(); created += modelDir }
                target.parentFile?.mkdirs()
                val n = copyLimited(data, target, minOf(limits.modelBytes - modelBytes, limits.cardBytes - cardBytes), checkpoint)
                modelBytes += n; cardBytes += n
                modelFiles["model/$rel"] = target
            } else {
                if (motionFiles.size + 1 > limits.motionFiles) throw CardException(CardError.TOO_LARGE) // empty files escape the byte limits
                val name = path.removePrefix(CardFormat.MOTION_DIR)
                val base = name.substringBeforeLast('.', name).filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(40).ifEmpty { "motion" }
                val target = File(motionsDir, "$token-${motionIndex++}-$base.vmd")
                requireInside(target, motionsDir)
                motionsDir.mkdirs()
                created += target
                val n = copyLimited(data, target, minOf(limits.motionBytes, limits.cardBytes - cardBytes), checkpoint)
                cardBytes += n
                motionFiles["motions/$name"] = target
            }
        }

        val character = buildCharacter(m, modelFiles, motionFiles)
        // Tidy: files nothing refers to (a model whose .pmx entry is missing, motions beyond the limits) are not kept.
        val keep = character.assetPaths().map { File(it).canonicalPath }.toSet()
        if (character.modelPmx == null) { runCatching { modelDir.deleteRecursively() }; created.remove(modelDir) }
        motionFiles.values.filter { it.canonicalPath !in keep }.forEach { runCatching { it.delete() } }
        return character
    }

    private fun buildCharacter(m: CardManifest, modelFiles: Map<String, File>, motionFiles: Map<String, File>): Character {
        val name = CharacterInput.sanitizeLine(m.name, CharacterInput.NAME_MAX).trim().ifEmpty { DEFAULT_NAME }
        val emotions = LinkedHashMap<Emotion, EmotionAction>()
        for ((tag, e) in m.emotions) {
            val emotion = Emotion.fromTag(tag) ?: continue
            val rows = LinkedHashMap<String, Float>()
            e.morphs.forEach { r ->
                val n = CharacterInput.sanitizeLine(r.name, CharacterInput.MORPH_NAME_MAX).trim()
                if (n.isNotEmpty() && rows.size < CharacterInput.MAX_MORPH_ROWS) rows[n] = CharacterInput.clampWeight(r.weight)
            }
            val action = e.actionVmd?.let { motionFiles[it]?.path }
            if (rows.isNotEmpty() || action != null) emotions[emotion] = EmotionAction(rows.map { (n, w) -> MorphSpec(n, w) }, action)
        }
        return Character(
            id = 0,
            displayName = name,
            modelPmx = m.modelPmx?.takeIf { it.endsWith(".pmx", ignoreCase = true) }?.let { modelFiles[it]?.path },
            persona = CharacterInput.sanitizePersona(m.persona),
            idleVmds = m.idleVmds.mapNotNull { motionFiles[it]?.path }.distinct().take(CharacterInput.MAX_IDLE_MOTIONS),
            emotionMap = emotions,
            transform = Transform(
                m.x.coerceIn(CharacterInput.X_MIN, CharacterInput.X_MAX),
                m.y.coerceIn(CharacterInput.Y_MIN, CharacterInput.Y_MAX),
                m.scale.coerceIn(CharacterInput.SCALE_MIN, CharacterInput.SCALE_MAX),
                m.rotYDeg.coerceIn(CharacterInput.ROT_MIN, CharacterInput.ROT_MAX),
            ),
        )
    }

    /** Copies at most [limit] bytes (more -> TOO_LARGE), calling [checkpoint] per chunk. Returns the bytes copied. */
    private fun copyLimited(input: InputStream, target: File, limit: Long, checkpoint: () -> Unit): Long {
        var total = 0L
        val buf = ByteArray(64 * 1024)
        target.outputStream().use { out ->
            while (true) {
                checkpoint()
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) throw CardException(CardError.TOO_LARGE)
                out.write(buf, 0, n)
            }
        }
        return total
    }

    private fun requireInside(target: File, dir: File) {
        val root = dir.canonicalFile
        val t = target.canonicalFile
        if (!t.path.startsWith(root.path + File.separator)) throw CardException(CardError.NOT_A_CARD)
    }

    companion object {
        const val DEFAULT_NAME = "キャラクター"

        /**
         * A payload entry must be `files/model/<path>` or `files/motions/<name>` (a single segment): no empty, `.` or
         * `..` segment, no backslash, no leading slash, no control character, no trailing slash.
         */
        fun validEntryPath(path: String): Boolean {
            val rest = when {
                path.startsWith(CardFormat.MODEL_DIR) -> path.removePrefix(CardFormat.MODEL_DIR)
                path.startsWith(CardFormat.MOTION_DIR) -> path.removePrefix(CardFormat.MOTION_DIR)
                else -> return false
            }
            if (rest.isEmpty() || rest.any { it == '\\' || it.isISOControl() }) return false
            val segments = rest.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
            return !(path.startsWith(CardFormat.MOTION_DIR) && segments.size != 1)
        }
    }
}
