package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Test

class MotionPathResolverTest {

    @Test
    fun keepsOnlyExistingCandidatesInOrder() {
        val result = MotionPathResolver.resolve(
            candidates = listOf("/a.vmd", "/missing.vmd", "/b.vmd"),
            exists = { it != "/missing.vmd" },
            sample = { "/sample.vmd" },
        )
        assertEquals(listOf("/a.vmd", "/b.vmd"), result)
    }

    @Test
    fun fallsBackToSampleWhenNoCandidateExists() {
        val result = MotionPathResolver.resolve(
            candidates = listOf("/gone.vmd"),
            exists = { false },
            sample = { "/sample.vmd" },
        )
        assertEquals(listOf("/sample.vmd"), result)
    }

    @Test
    fun fallsBackToSampleWhenCandidatesEmpty() {
        val result = MotionPathResolver.resolve(
            candidates = emptyList(),
            exists = { true },
            sample = { "/sample.vmd" },
        )
        assertEquals(listOf("/sample.vmd"), result)
    }

    @Test
    fun returnsEmptyWhenNoCandidateAndNoSample() {
        val result = MotionPathResolver.resolve(
            candidates = emptyList(),
            exists = { true },
            sample = { null },
        )
        assertEquals(emptyList<String>(), result)
    }
}
