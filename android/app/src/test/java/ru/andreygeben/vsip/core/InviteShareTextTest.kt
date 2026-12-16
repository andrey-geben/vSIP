package ru.andreygeben.vsip.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteShareTextTest {
    private val offerCode = "VSIP1-OFFER\nkey=abc\nsig=def"
    private val answerCode = "VSIP1-ANSWER\nkey=abc\nsig=def"

    @Test
    fun invitationContainsDownloadLink() {
        val message = InviteShareText.forSharing(
            offerCode,
            includeDownloadLink = true,
        )

        assertTrue(message.startsWith(offerCode))
        assertTrue(message.contains(ProjectLinks.APK_DOWNLOAD_URL))
        assertTrue(message.contains("Код-приглашение"))
        assertEquals(offerCode, SignalingCodec.extractCode(message))
    }

    @Test
    fun answerDoesNotAdvertiseDownload() {
        val message = InviteShareText.forSharing(
            answerCode,
            includeDownloadLink = false,
        )

        assertTrue(message.startsWith(answerCode))
        assertFalse(message.contains(ProjectLinks.APK_DOWNLOAD_URL))
        assertEquals(answerCode, SignalingCodec.extractCode(message))
    }
}
