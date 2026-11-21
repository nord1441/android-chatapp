package uk.nordtek.characterchat.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnRegistryTest {
    @Test
    fun nestedBeginsAreCounted_andEachSessionIsIndependent() {
        val r = TurnRegistry()
        assertFalse(r.isBusy(1))
        r.begin(1); r.begin(1); r.begin(2)
        assertTrue(r.isBusy(1))
        r.end(1)
        assertTrue(r.isBusy(1)) // the wait is over but the turn is still running
        r.end(1)
        assertFalse(r.isBusy(1))
        assertTrue(r.isBusy(2))
    }

    @Test
    fun anExtraEndNeverMakesTheNextBeginInvisible() {
        val r = TurnRegistry()
        r.end(7); r.end(7)
        assertFalse(r.isBusy(7))
        r.begin(7)
        assertTrue(r.isBusy(7))
        r.end(7)
        assertFalse(r.isBusy(7))
    }
}
