package uk.nordtek.characterchat.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FadeProfileTest {
    private val p = FadeProfile.DEFAULT

    @Test fun endpoints() {
        assertEquals(0f, p.alphaAt(0f), 0f)
        assertEquals(1f, p.alphaAt(1f), 0f)
    }

    @Test fun valuesAtStops() {
        assertEquals(0.25f, p.alphaAt(0.25f), 1e-6f)
        assertEquals(0.70f, p.alphaAt(0.55f), 1e-6f)
        assertEquals(1f, p.alphaAt(0.80f), 1e-6f)
    }

    @Test fun interpolatesLinearly() {
        assertEquals(0.125f, p.alphaAt(0.125f), 1e-6f)
        assertEquals(0.475f, p.alphaAt(0.40f), 1e-6f)
        assertEquals(0.85f, p.alphaAt(0.675f), 1e-6f)
    }

    @Test fun clampsOutOfRange() {
        assertEquals(0f, p.alphaAt(-3f), 0f)
        assertEquals(1f, p.alphaAt(7f), 0f)
    }

    @Test fun monotonicNonDecreasingTowardBottom() {
        var prev = -1f
        for (i in 0..1000) {
            val a = p.alphaAt(i / 1000f)
            assertTrue("alpha dropped at $i", a >= prev)
            prev = a
        }
    }

    @Test fun stopsAreSortedAndValid() {
        val s = p.stops
        assertTrue(s.zipWithNext().all { (a, b) -> a.position < b.position })
        assertTrue(s.all { it.alpha in 0f..1f && it.position in 0f..1f })
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsUnsortedStops() {
        FadeProfile(listOf(FadeStop(0.5f, 0f), FadeStop(0.2f, 1f)))
    }

    @Test fun blendTowardOpaque() {
        assertEquals(p.alphaAt(0.25f), p.alphaAt(0.25f, opaque = 0f), 1e-6f)
        assertEquals(1f, p.alphaAt(0f, opaque = 1f), 1e-6f)
        assertEquals(0.625f, p.alphaAt(0.25f, opaque = 0.5f), 1e-6f)
    }
}
