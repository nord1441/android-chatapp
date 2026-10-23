package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class PmxMorphNamesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(bytes: ByteArray, name: String = "m.pmx"): File = tmp.newFile(name).also { it.writeBytes(bytes) }

    private fun simple(vararg names: String, configure: PmxBuilder.() -> Unit = {}): ByteArray =
        PmxBuilder().apply { morphs = names.map { PmxBuilder.Morph(it, 1) }; configure() }.build()

    @Test fun readsJapaneseNamesUtf16() {
        assertEquals(listOf("まばたき", "笑い", "あ"), PmxMorphNames.read(file(simple("まばたき", "笑い", "あ"))))
    }

    @Test fun readsUtf8() {
        val b = PmxBuilder(utf8 = true).apply { morphs = listOf(PmxBuilder.Morph("まばたき", 1), PmxBuilder.Morph("smile", 0)) }.build()
        assertEquals(listOf("まばたき", "smile"), PmxMorphNames.read(file(b)))
    }

    @Test fun zeroMorphsIsEmpty() {
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(simple())))
    }

    @Test fun allVertexWeightTypesAreSkipped() {
        for (addUv in 0..4) {
            val b = PmxBuilder(version = 2.1f, addUv = addUv).apply {
                vertices = listOf(0, 1, 2, 3, 4, 0, 4, 3, 1)
                faceIndices = 27
                morphs = listOf(PmxBuilder.Morph("A", 1))
            }.build()
            assertEquals("addUv=$addUv", listOf("A"), PmxMorphNames.read(file(b, "u$addUv.pmx")))
        }
    }

    @Test fun qdefWeightsAreInvalidIn20() {
        val b = PmxBuilder(version = 2.0f).apply { vertices = listOf(4); morphs = listOf(PmxBuilder.Morph("a", 1)) }.build()
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(b)))
    }

    @Test fun allIndexSizeCombinations() {
        val sizes = listOf(1, 2, 4)
        var n = 0
        for (v in sizes) for (t in sizes) for (m in sizes) for (bo in sizes) for (mo in sizes) {
            val b = PmxBuilder(version = 2.1f, vertexIdx = v, textureIdx = t, materialIdx = m, boneIdx = bo, morphIdx = mo, rigidIdx = sizes[n % 3]).apply {
                vertices = listOf(0, 1, 2, 3, 4)
                faceIndices = 6
                textures = listOf("a.png", "b.png")
                materials = listOf(PmxBuilder.Material("m1", false), PmxBuilder.Material("m2", true))
                bones = listOf(PmxBuilder.Bone("b", 0x0021, listOf(true, false)))
                morphs = (0..10).map { PmxBuilder.Morph("x$it", it) }
            }.build()
            assertEquals("v$v t$t m$m b$bo mo$mo", (0..10).map { "x$it" }, PmxMorphNames.read(file(b, "i${n++}.pmx")))
        }
    }

    @Test fun everyBoneFlagCombination() {
        val bits = intArrayOf(0x0001, 0x0020, 0x0100, 0x0200, 0x0400, 0x0800, 0x2000)
        val bones = (0 until (1 shl bits.size)).map { mask ->
            var flags = 0x001E // rotatable/translatable/visible/enabled, no tail bit
            bits.forEachIndexed { i, bit -> if (mask shr i and 1 == 1) flags = flags or bit }
            PmxBuilder.Bone("bone$mask", flags, if (flags and 0x20 != 0) listOf(mask % 2 == 0, true, false).take(mask % 4) else emptyList())
        }
        val b = PmxBuilder().apply {
            this.bones = bones
            morphs = listOf(PmxBuilder.Morph("通過", 1), PmxBuilder.Morph("end", 8))
        }.build()
        assertEquals(listOf("通過", "end"), PmxMorphNames.read(file(b)))
    }

    @Test fun everyMorphTypeInVersion21() {
        val b = PmxBuilder(version = 2.1f, morphIdx = 4, rigidIdx = 2).apply {
            morphs = (0..10).flatMap { listOf(PmxBuilder.Morph("t$it", it, offsets = 3), PmxBuilder.Morph("e$it", it, offsets = 0)) }
        }.build()
        assertEquals((0..10).flatMap { listOf("t$it", "e$it") }, PmxMorphNames.read(file(b)))
    }

    @Test fun flipAndImpulseMorphsAreInvalidIn20() {
        val b = PmxBuilder(version = 2.0f).apply { morphs = listOf(PmxBuilder.Morph("a", 9)) }.build()
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(b)))
    }

    @Test fun unknownMorphTypeIsEmpty() {
        val b = PmxBuilder(version = 2.1f).apply { morphs = listOf(PmxBuilder.Morph("a", 1), PmxBuilder.Morph("b", 42)) }.build()
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(b)))
    }

    @Test fun extraGlobalsAreSkipped() {
        val b = PmxBuilder().apply { globalsCount = 10; morphs = listOf(PmxBuilder.Morph("a", 1)) }.build()
        assertEquals(listOf("a"), PmxMorphNames.read(file(b)))
    }

    @Test fun wrongMagicVersionAndGlobals() {
        val good = simple("a")
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(good.copyOf().also { it[0] = 'X'.code.toByte() }, "w1.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(PmxBuilder(version = 1.0f).apply { morphs = listOf(PmxBuilder.Morph("a", 1)) }.build(), "w2.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(PmxBuilder(version = 3.0f).apply { morphs = listOf(PmxBuilder.Morph("a", 1)) }.build(), "w3.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(good.copyOf().also { it[8] = 7 }, "w4.pmx"))) // globals count 7
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(good.copyOf().also { it[9] = 2 }, "w5.pmx"))) // bad encoding
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(good.copyOf().also { it[11] = 3 }, "w6.pmx"))) // vertex idx size 3
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(ByteArray(0), "w7.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(File(tmp.root, "missing.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(tmp.newFolder("dir")))
    }

    @Test fun everyTruncationIsEmptyAndNeverThrows() {
        val full = PmxBuilder(version = 2.1f).apply {
            vertices = listOf(0, 1, 2, 3, 4)
            faceIndices = 3
            textures = listOf("t")
            materials = listOf(PmxBuilder.Material("m", false))
            bones = listOf(PmxBuilder.Bone("b", 0x2C25, listOf(true)))
            morphs = listOf(PmxBuilder.Morph("a", 1), PmxBuilder.Morph("b", 8))
        }.build()
        assertEquals(listOf("a", "b"), PmxMorphNames.read(file(full)))
        for (len in 0 until full.size) {
            val f = file(full.copyOf(len), "t$len.pmx")
            assertEquals("len=$len", emptyList<String>(), PmxMorphNames.read(f))
        }
    }

    private fun patchInt(b: ByteArray, at: Int, v: Int): ByteArray = b.copyOf().also {
        for (i in 0..3) it[at + i] = (v shr (8 * i)).toByte()
    }

    @Test fun hugeCountsAreRejectedQuickly() {
        val base = PmxBuilder().apply { morphs = listOf(PmxBuilder.Morph("a", 1)) }.build()
        val vertexCountAt = 8 + 1 + 8 + (4 + 6 * 2) * 0 + textsLen()
        for ((i, v) in listOf(Int.MAX_VALUE, -1, 3_000_000, 0x7FFFFFF0).withIndex()) {
            val t0 = System.nanoTime()
            assertEquals(emptyList<String>(), PmxMorphNames.read(file(patchInt(base, vertexCountAt, v), "h$i.pmx")))
            assertTrue("fast", (System.nanoTime() - t0) < 1_000_000_000L)
        }
    }

    /** Byte length of the four UTF-16 header texts written by the builder. */
    private fun textsLen(): Int = listOf("モデル", "model", "コメント", "comment").sumOf { 4 + it.length * 2 }

    @Test fun hugeMorphCountAndTextLengthAreEmpty() {
        val b = PmxBuilder().apply { morphs = listOf(PmxBuilder.Morph("a", 1)) }.build()
        // morph count is the int just before the first morph's name text: find it from the end.
        val firstMorphAt = b.size - (4 + 2 + 4 + 16 + 1 + 1 + 4 + (2 + 12)) - 4
        assertEquals(listOf("a"), PmxMorphNames.read(file(b)))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(patchInt(b, firstMorphAt, 1_000_000_000), "m1.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(patchInt(b, firstMorphAt + 4, 0x7FFFFFFF), "m2.pmx")))
        assertEquals(emptyList<String>(), PmxMorphNames.read(file(patchInt(b, firstMorphAt + 4, -4), "m3.pmx")))
    }

    @Test fun oversizedFileIsRejectedWithoutReading() {
        val f = tmp.newFile("big.pmx")
        RandomAccessFile(f, "rw").use { it.write(simple("a")); it.setLength(PmxMorphNames.MAX_FILE_BYTES + 1) }
        assertEquals(emptyList<String>(), PmxMorphNames.read(f))
    }

    @Test fun blankDuplicateAndControlNamesAreFiltered() {
        val b = simple("a", "", "a", "b\u0007c", "  ", "ok")
        assertEquals(listOf("a", "ok"), PmxMorphNames.read(file(b)))
    }

    @Test fun cacheReusesResultUntilFileChanges() {
        val f = file(simple("a"))
        assertEquals(listOf("a"), PmxMorphNames.readCached(f))
        f.writeBytes(simple("a", "b")); f.setLastModified(f.lastModified() + 5_000)
        assertEquals(listOf("a", "b"), PmxMorphNames.readCached(f))
        val before = PmxMorphNames.cacheSize()
        PmxMorphNames.readCached(f)
        assertEquals(before, PmxMorphNames.cacheSize())
    }

    @Test fun aTimedOutReadIsNotCached() {
        val f = file(PmxBuilder().apply { vertices = listOf(0, 1); morphs = listOf(PmxBuilder.Morph("a", 1)) }.build())
        val before = PmxMorphNames.cacheSize()
        assertEquals(emptyList<String>(), PmxMorphNames.readCached(f, 0L)) // deadline already passed
        assertEquals(before, PmxMorphNames.cacheSize())
        assertEquals(listOf("a"), PmxMorphNames.readCached(f))
    }

    @Test fun aDefinitivelyMalformedFileIsCached() {
        val f = file(ByteArray(40) { 1 }, "bad.pmx")
        val before = PmxMorphNames.cacheSize()
        assertEquals(emptyList<String>(), PmxMorphNames.readCached(f))
        assertEquals(before + 1, PmxMorphNames.cacheSize())
    }
}
