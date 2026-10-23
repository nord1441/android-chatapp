package uk.nordtek.characterchat.avatar

import java.io.ByteArrayOutputStream

/** Builds synthetic PMX 2.0/2.1 files. Payload bytes of skipped records are a filler pattern (0x7F). */
class PmxBuilder(
    val version: Float = 2.0f,
    val utf8: Boolean = false,
    val addUv: Int = 0,
    val vertexIdx: Int = 2,
    val textureIdx: Int = 1,
    val materialIdx: Int = 1,
    val boneIdx: Int = 2,
    val morphIdx: Int = 2,
    val rigidIdx: Int = 1,
) {
    data class Bone(val name: String, val flags: Int, val ikLinks: List<Boolean> = emptyList())
    data class Morph(val name: String, val type: Int, val offsets: Int = 1)
    data class Material(val name: String, val sharedToon: Boolean)

    var vertices: List<Int> = emptyList() // weight types 0..4
    var faceIndices: Int = 0
    var textures: List<String> = emptyList()
    var materials: List<Material> = emptyList()
    var bones: List<Bone> = emptyList()
    var morphs: List<Morph> = emptyList()
    /** When set, header globals count is this (>= 8; extra bytes are 0). */
    var globalsCount = 8

    class Out {
        val b = ByteArrayOutputStream()
        fun u8(v: Int) = b.write(v and 0xFF)
        fun i16(v: Int) { u8(v); u8(v shr 8) }
        fun i32(v: Int) { i16(v); i16(v shr 16) }
        fun f32(v: Float) = i32(java.lang.Float.floatToIntBits(v))
        fun raw(n: Int) { repeat(n) { u8(0x7F) } }
        fun bytes(a: ByteArray) = b.write(a)
        fun idx(v: Int, size: Int) { when (size) { 1 -> u8(v); 2 -> i16(v); else -> i32(v) } }
    }

    private fun Out.text(s: String) {
        val d = if (utf8) s.toByteArray(Charsets.UTF_8) else s.toByteArray(Charsets.UTF_16LE)
        i32(d.size); bytes(d)
    }

    fun build(): ByteArray {
        val o = Out()
        o.bytes("PMX ".toByteArray(Charsets.US_ASCII))
        o.f32(version)
        o.u8(globalsCount)
        listOf(if (utf8) 1 else 0, addUv, vertexIdx, textureIdx, materialIdx, boneIdx, morphIdx, rigidIdx).forEach { o.u8(it) }
        repeat(globalsCount - 8) { o.u8(0) }
        o.text("モデル"); o.text("model"); o.text("コメント"); o.text("comment")

        o.i32(vertices.size)
        for (w in vertices) {
            o.raw(12 + 12 + 8 + 16 * addUv)
            o.u8(w)
            when (w) {
                0 -> o.idx(1, boneIdx)
                1 -> { o.idx(1, boneIdx); o.idx(2, boneIdx); o.f32(0.5f) }
                2, 4 -> { repeat(4) { o.idx(1, boneIdx) }; o.raw(16) }
                3 -> { o.idx(1, boneIdx); o.idx(2, boneIdx); o.f32(0.5f); o.raw(36) }
            }
            o.raw(4) // edge scale
        }
        o.i32(faceIndices); o.raw(faceIndices * vertexIdx)
        o.i32(textures.size); textures.forEach { o.text(it) }
        o.i32(materials.size)
        for (m in materials) {
            o.text(m.name); o.text("mat-en")
            o.raw(16 + 12 + 4 + 12); o.u8(0x1F); o.raw(16 + 4)
            o.idx(0, textureIdx); o.idx(0, textureIdx); o.u8(1)
            if (m.sharedToon) { o.u8(1); o.u8(3) } else { o.u8(0); o.idx(0, textureIdx) }
            o.text("memo"); o.i32(3)
        }
        o.i32(bones.size)
        for (b in bones) {
            o.text(b.name); o.text("bone-en"); o.raw(12)
            o.idx(0, boneIdx); o.i32(0); o.i16(b.flags)
            if (b.flags and 0x0001 != 0) o.idx(1, boneIdx) else o.raw(12)
            if (b.flags and 0x0300 != 0) { o.idx(0, boneIdx); o.f32(1f) }
            if (b.flags and 0x0400 != 0) o.raw(12)
            if (b.flags and 0x0800 != 0) o.raw(24)
            if (b.flags and 0x2000 != 0) o.i32(5)
            if (b.flags and 0x0020 != 0) {
                o.idx(1, boneIdx); o.i32(40); o.f32(0.1f); o.i32(b.ikLinks.size)
                for (limited in b.ikLinks) { o.idx(2, boneIdx); o.u8(if (limited) 1 else 0); if (limited) o.raw(24) }
            }
        }
        o.i32(morphs.size)
        for (m in morphs) {
            o.text(m.name); o.text("morph-en"); o.u8(1); o.u8(m.type); o.i32(m.offsets)
            repeat(m.offsets) {
                when (m.type) {
                    0, 9 -> { o.idx(0, morphIdx); o.f32(1f) }
                    1 -> { o.idx(0, vertexIdx); o.raw(12) }
                    2 -> { o.idx(0, boneIdx); o.raw(28) }
                    3, 4, 5, 6, 7 -> { o.idx(0, vertexIdx); o.raw(16) }
                    8 -> { o.idx(0, materialIdx); o.u8(0); o.raw(112) }
                    10 -> { o.idx(0, rigidIdx); o.u8(0); o.raw(24) }
                    else -> o.raw(8)
                }
            }
        }
        return o.b.toByteArray()
    }
}
