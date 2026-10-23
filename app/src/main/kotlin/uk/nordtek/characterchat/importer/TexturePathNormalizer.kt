package uk.nordtek.characterchat.importer

object TexturePathNormalizer {
    fun normalize(raw: String): String {
        val posix = raw.replace('\\', '/').removePrefix("./")
        require(posix.split('/').none { it == ".." }) { "path traversal not allowed: $raw" }
        return posix
    }
}
