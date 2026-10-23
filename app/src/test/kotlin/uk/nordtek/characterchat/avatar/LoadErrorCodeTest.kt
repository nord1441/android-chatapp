package uk.nordtek.characterchat.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadErrorCodeTest {

    // -------------------------------------------------------------------------
    // isOk
    // -------------------------------------------------------------------------

    @Test
    fun isOk_trueForZero() {
        assertTrue(LoadErrorCode.isOk(0))
    }

    @Test
    fun isOk_falseForNegative() {
        assertFalse(LoadErrorCode.isOk(-1))
        assertFalse(LoadErrorCode.isOk(-5))
    }

    @Test
    fun isOk_falseForPositiveUnknown() {
        assertFalse(LoadErrorCode.isOk(1))
    }

    // -------------------------------------------------------------------------
    // modelMessage — known codes
    // -------------------------------------------------------------------------

    @Test
    fun modelMessage_zero_isSuccess() {
        val msg = LoadErrorCode.modelMessage(0)
        assertTrue("Expected success message, got: $msg", msg.contains("success", ignoreCase = true))
    }

    @Test
    fun modelMessage_minus1_mentionsNullPath() {
        val msg = LoadErrorCode.modelMessage(-1)
        assertTrue("Expected null path mention, got: $msg", msg.contains("null path", ignoreCase = true))
    }

    @Test
    fun modelMessage_minus3_mentionsPmx() {
        val msg = LoadErrorCode.modelMessage(-3)
        assertTrue("Expected PMX mention, got: $msg", msg.contains("PMX", ignoreCase = true))
    }

    @Test
    fun modelMessage_minus4_mentionsVertices() {
        val msg = LoadErrorCode.modelMessage(-4)
        assertTrue("Expected vertices mention, got: $msg", msg.contains("vertices", ignoreCase = true))
    }

    @Test
    fun modelMessage_minus5_mentionsIndex() {
        val msg = LoadErrorCode.modelMessage(-5)
        assertTrue("Expected index mention, got: $msg", msg.contains("index", ignoreCase = true))
    }

    @Test
    fun modelMessage_unknownCode_includesCodeValue() {
        val msg = LoadErrorCode.modelMessage(-99)
        assertTrue("Expected code value in message, got: $msg", msg.contains("-99"))
    }

    // -------------------------------------------------------------------------
    // All defined model codes produce non-empty messages
    // -------------------------------------------------------------------------

    @Test
    fun modelMessage_allDefinedCodes_nonEmpty() {
        val codes = listOf(0, -1, -2, -3, -4, -5)
        for (code in codes) {
            val msg = LoadErrorCode.modelMessage(code)
            assertTrue("Empty message for model code $code", msg.isNotEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // motionAggregateMessage / motionAllLoaded
    // -------------------------------------------------------------------------

    @Test
    fun aggregate_noneRequested_saysNoMotion() {
        val msg = LoadErrorCode.motionAggregateMessage(rc = -1, requested = 0)
        assertTrue("got: $msg", msg.contains("no motion", ignoreCase = true))
    }

    @Test
    fun aggregate_allLoaded_mentionsCount() {
        val msg = LoadErrorCode.motionAggregateMessage(rc = 3, requested = 3)
        assertTrue("got: $msg", msg.contains("3"))
        assertTrue("got: $msg", msg.contains("loaded", ignoreCase = true))
        assertTrue(LoadErrorCode.motionAllLoaded(3, 3))
    }

    @Test
    fun aggregate_partial_isNotAllLoaded() {
        val msg = LoadErrorCode.motionAggregateMessage(rc = 2, requested = 3)
        assertTrue("got: $msg", msg.contains("2"))
        assertTrue("got: $msg", msg.contains("3"))
        assertFalse(LoadErrorCode.motionAllLoaded(2, 3))
    }

    @Test
    fun aggregate_noneApplied_isFailure() {
        val msg = LoadErrorCode.motionAggregateMessage(rc = -3, requested = 2)
        assertTrue("got: $msg", msg.contains("fail", ignoreCase = true))
        assertFalse(LoadErrorCode.motionAllLoaded(-3, 2))
    }

    @Test
    fun aggregate_noModel_mentionsModel() {
        val msg = LoadErrorCode.motionAggregateMessage(rc = -2, requested = 1)
        assertTrue("got: $msg", msg.contains("model", ignoreCase = true))
    }
}

class LoadErrorCodeFatalTest {
    @org.junit.Test
    fun fatalCodesAreDistinctNegativeAndExistingCodesUnchanged() {
        val codes = listOf(LoadErrorCode.EGL_INIT_FAILED, LoadErrorCode.NATIVE_INIT_FAILED, LoadErrorCode.RENDER_FAILED)
        org.junit.Assert.assertEquals(3, codes.toSet().size)
        org.junit.Assert.assertTrue(codes.all { it < -5 })
        codes.forEach { org.junit.Assert.assertFalse(LoadErrorCode.modelMessage(it).contains("unknown")) }
        org.junit.Assert.assertEquals("Model load failed: could not parse PMX file", LoadErrorCode.modelMessage(-3))
    }
}
