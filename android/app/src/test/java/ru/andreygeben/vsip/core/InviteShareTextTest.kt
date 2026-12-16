package ru.andreygeben.vsip.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class InviteShareTextTest {
    private val offerCode = "VSIP1-OFFER\nkey=abc\nsig=def"
    private val answerCode = "VSIP1-ANSWER\nkey=abc\nsig=def"

    @Test
    fun invitationShareContainsOnlyCode() {
        val message = InviteShareText.forSharing(offerCode)

        assertEquals(offerCode, message)
        assertFalse(message.contains("http"))
        assertEquals(offerCode, SignalingCodec.extractCode(message))
    }

    @Test
    fun answerShareContainsOnlyCode() {
        val message = InviteShareText.forSharing(answerCode)

        assertEquals(answerCode, message)
        assertFalse(message.contains("http"))
        assertEquals(answerCode, SignalingCodec.extractCode(message))
    }

    @Test
    fun connectPromptIsPlainTextWithoutLink() {
        assertEquals("Выходи на связь vSip", InviteShareText.CALL_TO_CONNECT)
        assertFalse(InviteShareText.CALL_TO_CONNECT.contains("http"))
    }
}
