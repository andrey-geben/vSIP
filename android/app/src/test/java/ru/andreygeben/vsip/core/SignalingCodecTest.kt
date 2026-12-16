package ru.andreygeben.vsip.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class SignalingCodecTest {
    private class SoftwareIdentity(
        override val displayName: String,
    ) : DeviceIdentity {
        private val keyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }

        override val publicKeyEncoded: ByteArray = keyPair.public.encoded
        override val deviceId: String = CryptoUtil.deviceId(publicKeyEncoded)

        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keyPair.private)
                update(data)
                sign()
            }
    }

    private val alice = SoftwareIdentity("Алиса")
    private val bob = SoftwareIdentity("Bob")
    private val sdp = buildString {
        append("v=0\r\no=- 1 1 IN IP4 192.168.1.5\r\n")
        append("s=vSIP\r\n")
        append("a=candidate:1 1 udp 2130706431 192.168.1.5 54321 typ host\r\n")
        repeat(6) {
            append("a=rtpmap:111 opus/48000/2\r\n")
            append("a=fmtp:111 minptime=10;useinbandfec=1\r\n")
        }
        append("a=end-of-candidates\r\n")
    }

    @Test
    fun offerRoundTripKeepsSdpAndIdentity() {
        val code = SignalingCodec.createOffer(alice, sdp)
        assertTrue(code.startsWith("VSIP1-OFFER\n"))

        val offer = SignalingCodec.parseOffer(code)
        assertEquals("Алиса", offer.displayName)
        assertEquals(alice.deviceId, offer.deviceId)
        assertEquals(sdp, offer.sdp)
        assertEquals(alice.publicKeyEncoded.toList(),
            offer.publicKeyEncoded.toList())
    }

    @Test
    fun answerRoundTripAndOfferBinding() {
        val offerCode = SignalingCodec.createOffer(alice, sdp)
        val answerCode = SignalingCodec.createAnswer(bob, offerCode, sdp)
        assertTrue(answerCode.startsWith("VSIP1-ANSWER\n"))

        val answer = SignalingCodec.parseAnswer(
            answerCode,
            SignalingCodec.offerHash(offerCode),
        )
        assertEquals("Bob", answer.displayName)
        assertEquals(bob.deviceId, answer.deviceId)
        assertEquals(sdp, answer.sdp)
        assertEquals(
            SignalingCodec.offerHash(offerCode).toList(),
            answer.offerHash.toList(),
        )
    }

    @Test
    fun answerForDifferentOfferIsRejected() {
        val firstOffer = SignalingCodec.createOffer(alice, sdp)
        val secondOffer = SignalingCodec.createOffer(alice, sdp)
        val answerCode = SignalingCodec.createAnswer(bob, firstOffer, sdp)

        assertThrows(IllegalArgumentException::class.java) {
            SignalingCodec.parseAnswer(
                answerCode,
                SignalingCodec.offerHash(secondOffer),
            )
        }
    }

    @Test
    fun tamperedOfferIsRejected() {
        val code = SignalingCodec.createOffer(alice, sdp)
        val tampered = code.dropLast(4) + "AAAA"

        assertThrows(IllegalArgumentException::class.java) {
            SignalingCodec.parseOffer(tampered)
        }
    }

    @Test
    fun safetyCodeIsStableAndSymmetric() {
        val code1 = SignalingCodec.safetyCode(
            alice.publicKeyEncoded, bob.publicKeyEncoded
        )
        val code2 = SignalingCodec.safetyCode(
            bob.publicKeyEncoded, alice.publicKeyEncoded
        )
        assertEquals(6, code1.length)
        assertEquals(code1, code2)
        assertNotEquals(
            code1,
            SignalingCodec.safetyCode(
                alice.publicKeyEncoded, alice.publicKeyEncoded
            ),
        )
    }

    @Test
    fun nameWithUnicodeSurvivesCompression() {
        val identity = SoftwareIdentity("Иван Иванов 📱")
        val code = SignalingCodec.createOffer(identity, sdp)
        val offer = SignalingCodec.parseOffer(code)
        assertEquals("Иван Иванов 📱", offer.displayName)
    }

    @Test
    fun sharedOfferWithDownloadLinkParsesAndBindsAnswer() {
        val offerCode = SignalingCodec.createOffer(alice, sdp)
        val message = InviteShareText.forSharing(
            offerCode,
            includeDownloadLink = true,
        )
        assertTrue(message.contains(ProjectLinks.APK_DOWNLOAD_URL))

        val offer = SignalingCodec.parseOffer(message)
        assertEquals(offerCode, offer.code)
        assertEquals("Алиса", offer.displayName)

        val answerCode = SignalingCodec.createAnswer(bob, message, sdp)
        val answer = SignalingCodec.parseAnswer(
            answerCode,
            SignalingCodec.offerHash(offerCode),
        )
        assertEquals(answerCode, answer.code)
        assertEquals("Bob", answer.displayName)
    }

    @Test
    fun sharedAnswerWithExtraTextParses() {
        val offerCode = SignalingCodec.createOffer(alice, sdp)
        val answerCode = SignalingCodec.createAnswer(bob, offerCode, sdp)
        val message = InviteShareText.forSharing(
            answerCode,
            includeDownloadLink = false,
        )

        val answer = SignalingCodec.parseAnswer(
            message,
            SignalingCodec.offerHash(offerCode),
        )
        assertEquals(answerCode, answer.code)
        assertEquals("Bob", answer.displayName)
        assertEquals(sdp, answer.sdp)
    }

    @Test
    fun codeWrappedInWindowsLineEndingsParses() {
        val offerCode = SignalingCodec.createOffer(alice, sdp)
        val wrapped = "Привет!\r\n\r\n$offerCode\r\n\r\nСсылка ниже."

        val offer = SignalingCodec.parseOffer(wrapped)
        assertEquals(offerCode, offer.code)
        assertEquals(alice.deviceId, offer.deviceId)
    }
}
