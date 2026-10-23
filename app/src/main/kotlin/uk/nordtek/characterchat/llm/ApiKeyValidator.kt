package uk.nordtek.characterchat.llm

/**
 * Pure validation of a user-typed API key. Keys end up in HTTP header values, and OkHttp's header-validation
 * exception can echo the VALUE into its message, so anything that is not plain printable ASCII (0x21..0x7E) is
 * rejected before the key reaches the secret store. Surrounding whitespace (pasting) is trimmed first.
 */
object ApiKeyValidator {
    const val MAX_LENGTH = 512

    enum class Reason { EMPTY, TOO_LONG, ILLEGAL_CHARACTER }

    sealed interface Result {
        /** [key] is the trimmed key; its toString is redacted. */
        class Valid(val key: String) : Result { override fun toString() = "Valid(key=***)" }
        data class Invalid(val reason: Reason) : Result
    }

    fun validate(raw: String): Result {
        val key = raw.trim()
        if (key.isEmpty()) return Result.Invalid(Reason.EMPTY)
        if (key.length > MAX_LENGTH) return Result.Invalid(Reason.TOO_LONG)
        if (key.any { it.code !in 0x21..0x7E }) return Result.Invalid(Reason.ILLEGAL_CHARACTER)
        return Result.Valid(key)
    }
}
