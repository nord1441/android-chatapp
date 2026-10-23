package uk.nordtek.characterchat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyValidatorTest {
    private fun valid(raw: String) = (ApiKeyValidator.validate(raw) as ApiKeyValidator.Result.Valid).key
    private fun invalid(raw: String) = (ApiKeyValidator.validate(raw) as ApiKeyValidator.Result.Invalid).reason

    @Test fun typicalKeysAreValid() {
        listOf(
            "sk-proj-AbC123_def-GHI456",
            "sk-ant-api03-AbCdEf_123-xyz",
            "AIzaSyA-1234567890_abcdefghijklmnopqrs",
            "sak-0123456789abcdef",
        ).forEach { assertEquals(it, valid(it)) }
    }

    @Test fun surroundingWhitespaceIsTrimmed() {
        assertEquals("sk-abc", valid("  sk-abc\n"))
        assertEquals("sk-abc", valid("\tsk-abc\r\n"))
    }

    @Test fun emptyOrBlankIsRejected() {
        assertEquals(ApiKeyValidator.Reason.EMPTY, invalid(""))
        assertEquals(ApiKeyValidator.Reason.EMPTY, invalid("  \n\t"))
    }

    @Test fun innerWhitespaceAndControlCharactersAreRejected() {
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk- abc"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-\tabc"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-a\nbc"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-a\u0000bc"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-a\u007fbc"))
    }

    @Test fun nonAsciiIsRejected() {
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-キー"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-é"))
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("sk-　abc")) // ideographic space inside
    }

    @Test fun headerInjectionIsRejected() {
        assertEquals(ApiKeyValidator.Reason.ILLEGAL_CHARACTER, invalid("abc\r\nX-Evil: 1"))
    }

    @Test fun lengthIsCappedAt512() {
        assertEquals(512, valid("a".repeat(512)).length)
        assertEquals(ApiKeyValidator.Reason.TOO_LONG, invalid("a".repeat(513)))
        assertEquals(ApiKeyValidator.Reason.TOO_LONG, invalid("a".repeat(100_000)))
    }

    @Test fun resultsNeverPrintTheKey() {
        assertTrue(!ApiKeyValidator.validate("sk-secret-123").toString().contains("secret"))
    }
}
