package uk.nordtek.characterchat.ui.chat

/** Test tags (the only non-resource literals in the chat composables). */
object ChatTags {
    const val INPUT = "chat_input"
    const val NOTION_LOGIN = "chat_notion_login"
    const val HISTORY = "chat_history"
    const val ONLINE = "chat_online"
    const val OFFLINE = "chat_offline"
    const val TYPING = "chat_typing"
    const val ATTACH = "chat_attach"
    const val ATTACH_CAMERA = "chat_attach_camera"
    const val ATTACH_GALLERY = "chat_attach_gallery"
    const val BUBBLE_PHOTO = "bubble_photo"
    const val RETRY_WITHOUT_PHOTOS = "retry_without_photos"
    const val PHOTO_VIEWER = "photo_viewer"
    const val BRANCH_EDIT = "branch_edit"
    const val BRANCH_BANNER = "branch_banner"
    const val BRANCH_CANCEL = "branch_cancel"

    /** Thumbnail [index] in the draft strip. */
    fun draftPhoto(index: Int) = "draft_photo_$index"
}
