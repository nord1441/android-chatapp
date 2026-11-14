package uk.nordtek.characterchat.card

import uk.nordtek.characterchat.character.Character
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Writes a [Character] and the files it owns as a card. Only files inside `filesDir/models/` (the character's whole
 * model folder) and `filesDir/motions/` are included; a missing file or a path outside those folders is left out and
 * its reference cleared. The limits are checked BEFORE the first byte is written.
 */
class CardExporter(private val filesDir: File, private val limits: CardImporter.Limits = CardImporter.Limits()) {

    /** Throws only [CardException]; nothing is written to [out] when it is [CardError.TOO_LARGE]. */
    fun export(character: Character, png: ByteArray, out: OutputStream) {
        try {
            doExport(character, png, out)
        } catch (e: CardException) {
            throw e
        } catch (e: IOException) {
            throw CardException(e.toCardError(), e)
        }
    }

    private fun doExport(character: Character, png: ByteArray, out: OutputStream) {
        val entries = ArrayList<CardEntry>()
        var total = 0L

        // Model: the whole folder models/<token>/ the .pmx lives in (textures may sit beside or above the .pmx's folder).
        var modelRef: String? = null
        val modelsRoot = File(filesDir, "models").canonicalFile
        val pmx = character.modelPmx?.let { File(it).canonicalFile }?.takeIf { it.isFile && it.path.startsWith(modelsRoot.path + File.separator) }
        if (pmx != null) {
            val token = pmx.relativeTo(modelsRoot).path.substringBefore(File.separatorChar)
            val modelRoot = File(modelsRoot, token)
            var files = 0
            var bytes = 0L
            for (f in modelRoot.walkTopDown().filter { it.isFile }.sortedBy { it.path }) {
                val canon = f.canonicalFile
                if (!canon.path.startsWith(modelRoot.path + File.separator)) continue // a link out of the folder
                if (++files > limits.modelFiles) throw CardException(CardError.TOO_LARGE)
                bytes += canon.length()
                if (bytes > limits.modelBytes) throw CardException(CardError.TOO_LARGE)
                entries += CardEntry(CardFormat.MODEL_DIR + f.relativeTo(modelRoot).invariantSeparatorsPath) { canon.inputStream() }
            }
            modelRef = "model/" + pmx.relativeTo(modelRoot).invariantSeparatorsPath
            total += bytes
        }

        // Motions: idle + emotion actions, each stored once.
        val motionsRoot = File(filesDir, "motions").canonicalFile
        val motionRef = LinkedHashMap<String, String>() // canonical path -> "motions/<name>"
        fun ref(path: String): String? {
            val f = File(path).canonicalFile
            if (!f.isFile || !f.path.startsWith(motionsRoot.path + File.separator)) return null
            return motionRef.getOrPut(f.path) {
                if (motionRef.size + 1 > limits.motionFiles) throw CardException(CardError.TOO_LARGE)
                val size = f.length()
                if (size > limits.motionBytes) throw CardException(CardError.TOO_LARGE)
                total += size
                val name = "${motionRef.size}-${motionBase(f.name)}.vmd"
                entries += CardEntry(CardFormat.MOTION_DIR + name) { f.inputStream() }
                "motions/$name"
            }
        }
        val idle = character.idleVmds.mapNotNull(::ref).distinct()
        val emotions = character.emotionMap.mapNotNull { (e, a) ->
            val action = a.actionVmd?.let(::ref)
            if (a.morphs.isEmpty() && action == null) null else e.tag to CardEmotion(a.morphs, action)
        }.toMap()
        if (total > limits.cardBytes) throw CardException(CardError.TOO_LARGE)

        val t = character.transform
        val manifest = CardManifest(
            CardFormat.VERSION, character.displayName, character.persona, t.x, t.y, t.scale, t.rotYDeg, modelRef, idle, emotions,
        )
        CardWriter.write(png, manifest, entries, out)
    }

    /** `<16 hex token>-<name>.vmd` as stored by the app -> a clean name without the token. */
    private fun motionBase(fileName: String): String =
        fileName.substringBeforeLast('.').replace(Regex("^[0-9a-f]{16}-"), "")
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(40).ifEmpty { "motion" }
}
