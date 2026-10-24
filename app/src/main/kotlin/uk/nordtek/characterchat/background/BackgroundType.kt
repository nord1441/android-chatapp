package uk.nordtek.characterchat.background

/**
 * Background media kind. A picked file is classified by its MIME type: anything
 * starting with "video/" is a video, everything else (including unknown/null) is
 * treated as an image. When the provider reports no MIME type at all, the file-name extension decides.
 */
enum class BackgroundType {
    IMAGE, VIDEO;

    companion object {
        fun fromMimeType(mime: String?): BackgroundType =
            if (mime != null && mime.startsWith("video/")) VIDEO else IMAGE

        private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mkv", "mov", "3gp")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")

        /** Lower-cased extension of [name] when it is one of the known media extensions, else null. */
        internal fun knownExtension(name: String?): String? {
            val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
            return ext.takeIf { it in VIDEO_EXTENSIONS || it in IMAGE_EXTENSIONS }
        }

        /** [fromMimeType] when the MIME type is known; otherwise by [name]'s extension (unknown -> IMAGE). */
        fun resolve(mime: String?, name: String?): BackgroundType =
            if (mime != null) fromMimeType(mime) else if (knownExtension(name) in VIDEO_EXTENSIONS) VIDEO else IMAGE
    }
}
