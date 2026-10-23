package uk.nordtek.characterchat.background

/**
 * Background media kind. A picked file is classified by its MIME type: anything
 * starting with "video/" is a video, everything else (including unknown/null) is
 * treated as an image.
 */
enum class BackgroundType {
    IMAGE, VIDEO;

    companion object {
        fun fromMimeType(mime: String?): BackgroundType =
            if (mime != null && mime.startsWith("video/")) VIDEO else IMAGE
    }
}
