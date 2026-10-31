package uk.nordtek.characterchat.voice

import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVoicePortTest {
    @Test fun sendsWhenTheChatIsIdle() {
        val sent = mutableListOf<String>()
        val port = ChatVoicePort(isBusy = { false }, send = { sent += it }, replies = emptyFlow())
        assertTrue(port.trySend("こんにちは"))
        assertEquals(listOf("こんにちは"), sent)
    }

    @Test fun refusesWhileTheChatIsBusy() {
        val sent = mutableListOf<String>()
        val port = ChatVoicePort(isBusy = { true }, send = { sent += it }, replies = emptyFlow())
        assertFalse(port.trySend("こんにちは"))
        assertTrue(sent.isEmpty())
    }
}
