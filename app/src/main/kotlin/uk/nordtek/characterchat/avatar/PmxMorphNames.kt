package uk.nordtek.characterchat.avatar

import java.io.File
import java.io.RandomAccessFile

/**
 * Fail-soft reader of the morph (expression) display names of a PMX 2.0 / 2.1 file, used by the emotion-mapping editor
 * to offer morph names. Pure Kotlin, no allocation driven by unchecked counts, bounded in file size and time.
 *
 * Supported: PMX 2.0 and 2.1 (including the 2.1 QDEF vertex weights and flip / impulse morphs), UTF-16LE and UTF-8 text,
 * 0..4 additional UVs, 1/2/4-byte indices; every vertex weight type (BDEF1/2/4, SDEF, QDEF), every material and bone
 * record shape (tail bone or offset, inherit, fixed / local axis, external parent, IK with / without angle limits), and
 * every morph type (group, vertex, bone, UV 1-4, material, flip, impulse). Anything else (other magic / version, a
 * truncated or inconsistent file, an unknown morph type, flip / impulse inside a 2.0 file, absurd counts, a file over
 * [MAX_FILE_BYTES], more than [TIME_LIMIT_MS] of work) yields an EMPTY list; no exception ever escapes.
 */
object PmxMorphNames {
    const val MAX_FILE_BYTES = 200L * 1024 * 1024
    const val TIME_LIMIT_MS = 5_000L
    private const val MAX_COUNT = 2_000_000
    private const val MAX_FACE_INDICES = 12_000_000
    private const val MAX_MORPHS = 50_000
    private const val MAX_NAME_CHARS = 100
    private const val MAX_TEXT_BYTES = 1 shl 20
    private const val CACHE_ENTRIES = 8

    private class Bail(val timeout: Boolean = false) : RuntimeException(null, null, false, false)

    fun read(file: File): List<String> = readResult(file, TIME_LIMIT_MS).names

    /** [definitive] = false when the outcome may differ next time (deadline hit, I/O error): such results are not cached. */
    private class Result(val names: List<String>, val definitive: Boolean)

    private fun readResult(file: File, timeLimitMs: Long): Result = try {
        if (!file.isFile || file.length() !in 1..MAX_FILE_BYTES) Result(emptyList(), true)
        else RandomAccessFile(file, "r").use { Result(Parser(Cursor(it, it.length(), System.nanoTime() + timeLimitMs * 1_000_000)).parse(), true) }
    } catch (b: Bail) {
        Result(emptyList(), !b.timeout)
    } catch (_: Exception) {
        Result(emptyList(), false)
    }

    // ---- cache (path + lastModified + length) -----------------------------------------------------------------------

    private data class Key(val path: String, val modified: Long, val length: Long)

    private val cache = object : LinkedHashMap<Key, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<String>>?) = size > CACHE_ENTRIES
    }

    /** Like [read], remembering the result per file path + lastModified + size. Call on a background dispatcher. */
    fun readCached(file: File): List<String> = readCached(file, TIME_LIMIT_MS)

    internal fun readCached(file: File, timeLimitMs: Long): List<String> {
        val key = Key(file.absolutePath, file.lastModified(), file.length())
        synchronized(cache) { cache[key]?.let { return it } }
        val result = readResult(file, timeLimitMs)
        if (result.definitive) synchronized(cache) { cache[key] = result.names }
        return result.names
    }

    fun cacheSize(): Int = synchronized(cache) { cache.size }

    // ---- reading ------------------------------------------------------------------------------------------------------

    /** Buffered little-endian reader with a hard end ([length]) and a deadline. Every failure is a [Bail]. */
    private class Cursor(private val raf: RandomAccessFile, val length: Long, private val deadlineNanos: Long) {
        private val buf = ByteArray(64 * 1024)
        private var bufStart = 0L
        private var bufLen = 0
        var pos = 0L
            private set
        private var ticks = 0

        fun remaining(): Long = length - pos

        fun checkTime() {
            if (System.nanoTime() > deadlineNanos) throw Bail(timeout = true)
        }

        fun u8(): Int {
            if (pos >= length) throw Bail()
            if (pos < bufStart || pos >= bufStart + bufLen) fill()
            val v = buf[(pos - bufStart).toInt()].toInt() and 0xFF
            pos++
            return v
        }

        private fun fill() {
            raf.seek(pos)
            val n = raf.read(buf, 0, buf.size)
            if (n <= 0) throw Bail()
            bufStart = pos
            bufLen = n
            if (++ticks and 0x3FF == 0) checkTime()
        }

        fun i16(): Int = u8() or (u8() shl 8)
        fun i32(): Int = u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)

        fun skip(n: Long) {
            if (n < 0 || n > remaining()) throw Bail()
            pos += n
        }

        fun bytes(n: Int): ByteArray {
            if (n < 0 || n > MAX_TEXT_BYTES || n > remaining()) throw Bail()
            val out = ByteArray(n)
            for (i in 0 until n) out[i] = u8().toByte()
            return out
        }
    }

    private class Parser(private val c: Cursor) {
        private var utf8 = false
        private var addUv = 0
        private var vertexIdx = 0
        private var textureIdx = 0
        private var materialIdx = 0
        private var boneIdx = 0
        private var morphIdx = 0
        private var rigidIdx = 0
        private var version21 = false

        fun parse(): List<String> {
            readHeader()
            skipVertices()
            skipFaces()
            skipTextures()
            skipMaterials()
            skipBones()
            return readMorphs()
        }

        private fun count(limit: Int): Int {
            val n = c.i32()
            if (n < 0 || n > limit) throw Bail()
            return n
        }

        private fun idxSize(): Int = c.u8().also { if (it != 1 && it != 2 && it != 4) throw Bail() }

        private fun readHeader() {
            if (c.u8() != 'P'.code || c.u8() != 'M'.code || c.u8() != 'X'.code || c.u8() != ' '.code) throw Bail()
            val v = Float.fromBits(c.i32())
            version21 = when {
                kotlin.math.abs(v - 2.0f) < 1e-3f -> false
                kotlin.math.abs(v - 2.1f) < 1e-3f -> true
                else -> throw Bail()
            }
            val globals = c.u8()
            if (globals < 8) throw Bail()
            val enc = c.u8()
            if (enc != 0 && enc != 1) throw Bail()
            utf8 = enc == 1
            addUv = c.u8().also { if (it > 4) throw Bail() }
            vertexIdx = idxSize(); textureIdx = idxSize(); materialIdx = idxSize()
            boneIdx = idxSize(); morphIdx = idxSize(); rigidIdx = idxSize()
            c.skip((globals - 8).toLong())
            repeat(4) { skipText() } // model name / English name / comment / English comment
        }

        private fun skipText() {
            val n = c.i32()
            if (n < 0) throw Bail()
            c.skip(n.toLong())
        }

        private fun readText(): String {
            val n = c.i32()
            if (n < 0 || n > MAX_TEXT_BYTES) throw Bail()
            val b = c.bytes(n)
            if (!utf8 && n % 2 != 0) throw Bail()
            return String(b, if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE)
        }

        private fun skipVertices() {
            val n = count(MAX_COUNT)
            val fixed = (12 + 12 + 8 + 16L * addUv)
            for (i in 0 until n) {
                if (i and 0xFFF == 0) c.checkTime()
                c.skip(fixed)
                val extra = when (c.u8()) {
                    0 -> boneIdx.toLong()
                    1 -> 2L * boneIdx + 4
                    2 -> 4L * boneIdx + 16 // BDEF4
                    4 -> if (version21) 4L * boneIdx + 16 else throw Bail() // QDEF (2.1)
                    3 -> 2L * boneIdx + 4 + 36 // SDEF
                    else -> throw Bail()
                }
                c.skip(extra + 4) // + edge scale
            }
        }

        private fun skipFaces() {
            val n = count(MAX_FACE_INDICES)
            c.skip(n.toLong() * vertexIdx)
        }

        private fun skipTextures() {
            val n = count(MAX_COUNT)
            for (i in 0 until n) { if (i and 0xFFF == 0) c.checkTime(); skipText() }
        }

        private fun skipMaterials() {
            val n = count(MAX_COUNT)
            for (i in 0 until n) {
                if (i and 0xFFF == 0) c.checkTime()
                skipText(); skipText()
                c.skip(16 + 12 + 4 + 12L) // diffuse, specular, specularity, ambient
                c.skip(1) // draw flags
                c.skip(16 + 4L) // edge colour, edge size
                c.skip(2L * textureIdx) // texture, sphere texture
                c.skip(1) // sphere mode
                when (c.u8()) { // toon flag
                    0 -> c.skip(textureIdx.toLong())
                    1 -> c.skip(1)
                    else -> throw Bail()
                }
                skipText() // memo
                c.skip(4) // surface count
            }
        }

        private fun skipBones() {
            val n = count(MAX_COUNT)
            for (i in 0 until n) {
                if (i and 0xFFF == 0) c.checkTime()
                skipText(); skipText()
                c.skip(12) // position
                c.skip(boneIdx.toLong()) // parent
                c.skip(4) // layer
                val flags = c.i16()
                c.skip(if (flags and 0x0001 != 0) boneIdx.toLong() else 12L) // tail bone or offset
                if (flags and 0x0300 != 0) c.skip(boneIdx + 4L) // inherit rotation / translation: parent + rate
                if (flags and 0x0400 != 0) c.skip(12) // fixed axis
                if (flags and 0x0800 != 0) c.skip(24) // local axes
                if (flags and 0x2000 != 0) c.skip(4) // external parent key
                if (flags and 0x0020 != 0) { // IK
                    c.skip(boneIdx.toLong() + 4 + 4) // target, loop count, limit angle
                    val links = count(MAX_COUNT)
                    for (l in 0 until links) {
                        c.skip(boneIdx.toLong())
                        when (c.u8()) {
                            0 -> Unit
                            1 -> c.skip(24)
                            else -> throw Bail()
                        }
                    }
                }
            }
        }

        private fun readMorphs(): List<String> {
            val n = count(MAX_MORPHS)
            val names = LinkedHashSet<String>()
            for (i in 0 until n) {
                if (i and 0xFF == 0) c.checkTime()
                val name = readText()
                skipText()
                c.skip(1) // panel
                val type = c.u8()
                val offsets = count(MAX_COUNT)
                val size: Long = when (type) {
                    0 -> morphIdx + 4L
                    1 -> vertexIdx + 12L
                    2 -> boneIdx + 28L
                    3, 4, 5, 6, 7 -> vertexIdx + 16L
                    8 -> materialIdx + 1L + 112L
                    9 -> if (version21) morphIdx + 4L else throw Bail()
                    10 -> if (version21) rigidIdx + 1L + 24L else throw Bail()
                    else -> throw Bail()
                }
                c.skip(size * offsets)
                val clean = name.trim()
                if (clean.isNotEmpty() && clean.length <= MAX_NAME_CHARS && clean.none { it.isISOControl() }) names += clean
            }
            return names.toList()
        }
    }
}
