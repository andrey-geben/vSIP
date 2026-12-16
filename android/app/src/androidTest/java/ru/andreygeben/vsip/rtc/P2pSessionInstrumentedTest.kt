package ru.andreygeben.vsip.rtc

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.andreygeben.vsip.core.AndroidDeviceIdentity
import ru.andreygeben.vsip.core.DeviceIdentity
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

@RunWith(AndroidJUnit4::class)
class P2pSessionInstrumentedTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
    )

    private class TestIdentity(
        override val displayName: String,
    ) : DeviceIdentity {
        private val keyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }

        override val publicKeyEncoded: ByteArray = keyPair.public.encoded
        override val deviceId: String = MessageDigest.getInstance("SHA-256")
            .digest(publicKeyEncoded)
            .take(8)
            .joinToString("") { "%02X".format(it.toInt() and 0xFF) }

        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keyPair.private)
                update(data)
                sign()
            }
    }

    @Test
    fun manualSignalingAndDataChannelChat() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offerer = P2pSession(context, TestIdentity("Alice"))
        val joiner = P2pSession(context, TestIdentity("Bob"))
        try {
            connect(offerer, joiner)

            offerer.sendChat("hello from Alice")
            waitFor("chat Bob", 10_000) {
                joiner.state.value.messages.any {
                    it.text == "hello from Alice" && !it.fromMe
                }
            }
            joiner.sendChat("hello from Bob")
            waitFor("chat Alice", 10_000) {
                offerer.state.value.messages.any {
                    it.text == "hello from Bob" && !it.fromMe
                }
            }
            assertTrue(
                offerer.state.value.messages.any {
                    it.text == "hello from Alice" && it.fromMe
                }
            )
        } finally {
            offerer.close()
            joiner.close()
        }
    }

    @Test
    fun audioCallNegotiatesOverExistingDataChannel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offerer = P2pSession(context, TestIdentity("Alice"))
        val joiner = P2pSession(context, TestIdentity("Bob"))
        try {
            connect(offerer, joiner)

            offerer.startCall(video = false)
            waitFor("incoming call", 10_000) {
                joiner.state.value.call.status == CallStatus.INCOMING ||
                    joiner.state.value.phase == P2pPhase.ERROR
            }
            assertNoError(joiner, "incoming call")
            assertEquals(false, joiner.state.value.call.video)

            joiner.acceptIncomingCall()
            waitFor("active call", 25_000) {
                (offerer.state.value.call.status == CallStatus.ACTIVE &&
                    joiner.state.value.call.status == CallStatus.ACTIVE) ||
                    offerer.state.value.phase == P2pPhase.ERROR ||
                    joiner.state.value.phase == P2pPhase.ERROR ||
                    offerer.state.value.call.status == CallStatus.IDLE ||
                    joiner.state.value.call.status == CallStatus.IDLE
            }
            assertNoError(offerer, "call offerer")
            assertNoError(joiner, "call joiner")
            assertTrue(
                "offerer call status=${offerer.state.value.call.status}",
                offerer.state.value.call.status == CallStatus.ACTIVE,
            )
            assertTrue(
                "joiner call status=${joiner.state.value.call.status}",
                joiner.state.value.call.status == CallStatus.ACTIVE,
            )

            offerer.endCall()
            waitFor("call ended", 10_000) {
                offerer.state.value.call.status == CallStatus.IDLE &&
                    joiner.state.value.call.status == CallStatus.IDLE
            }
        } finally {
            offerer.close()
            joiner.close()
        }
    }

    @Test
    fun videoCallNegotiatesMediaTracks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offerer = P2pSession(context, TestIdentity("Alice"))
        val joiner = P2pSession(context, TestIdentity("Bob"))
        try {
            connect(offerer, joiner)

            offerer.startCall(video = true)
            waitFor("incoming video call", 10_000) {
                joiner.state.value.call.status == CallStatus.INCOMING ||
                    joiner.state.value.phase == P2pPhase.ERROR
            }
            assertNoError(joiner, "incoming video call")
            assertTrue(joiner.state.value.call.video)

            joiner.acceptIncomingCall()
            waitFor("active video call", 30_000) {
                (offerer.state.value.call.status == CallStatus.ACTIVE &&
                    joiner.state.value.call.status == CallStatus.ACTIVE) ||
                    offerer.state.value.phase == P2pPhase.ERROR ||
                    joiner.state.value.phase == P2pPhase.ERROR ||
                    offerer.state.value.call.status == CallStatus.IDLE ||
                    joiner.state.value.call.status == CallStatus.IDLE
            }
            assertNoError(offerer, "video offerer")
            assertNoError(joiner, "video joiner")
            assertTrue(
                "offerer video call status=${offerer.state.value.call.status}",
                offerer.state.value.call.status == CallStatus.ACTIVE,
            )
            assertTrue(
                "joiner video call status=${joiner.state.value.call.status}",
                joiner.state.value.call.status == CallStatus.ACTIVE,
            )
            waitFor("video tracks", 10_000) {
                offerer.state.value.localVideoTrack != null &&
                    joiner.state.value.localVideoTrack != null &&
                    offerer.state.value.remoteVideoTrack != null &&
                    joiner.state.value.remoteVideoTrack != null
            }
            assertTrue(offerer.state.value.localVideoTrack != null)
            assertTrue(joiner.state.value.localVideoTrack != null)
            assertTrue(offerer.state.value.remoteVideoTrack != null)
            assertTrue(joiner.state.value.remoteVideoTrack != null)

            offerer.endCall()
            waitFor("video call ended", 10_000) {
                offerer.state.value.call.status == CallStatus.IDLE &&
                    joiner.state.value.call.status == CallStatus.IDLE
            }
        } finally {
            offerer.close()
            joiner.close()
        }
    }

    @Test
    fun androidKeystoreIdentityWorks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = AndroidDeviceIdentity(context)
        assertTrue(identity.publicKeyEncoded.isNotEmpty())
        assertTrue(identity.deviceId.isNotBlank())
        assertTrue(identity.sign("test".toByteArray()).isNotEmpty())
    }

    private fun connect(offerer: P2pSession, joiner: P2pSession) {
        offerer.startAsOfferer()
        waitFor("offer generation", 30_000) {
            offerer.state.value.localCode != null ||
                offerer.state.value.phase == P2pPhase.ERROR
        }
        assertNoError(offerer, "offer")
        val offerCode = offerer.state.value.localCode!!
        assertTrue(offerCode.startsWith("VSIP1-OFFER\n"))

        joiner.acceptOffer(offerCode)
        waitFor("answer generation", 30_000) {
            joiner.state.value.localCode != null ||
                joiner.state.value.phase == P2pPhase.ERROR
        }
        assertNoError(joiner, "answer")
        val answerCode = joiner.state.value.localCode!!
        assertTrue(answerCode.startsWith("VSIP1-ANSWER\n"))

        offerer.applyAnswer(answerCode)
        waitFor("direct connection", 45_000) {
            (offerer.state.value.connected && joiner.state.value.connected) ||
                offerer.state.value.phase == P2pPhase.ERROR ||
                joiner.state.value.phase == P2pPhase.ERROR
        }
        assertNoError(offerer, "connect/offerer")
        assertNoError(joiner, "connect/joiner")
        assertTrue("offerer not connected", offerer.state.value.connected)
        assertTrue("joiner not connected", joiner.state.value.connected)
        assertEquals("Bob", offerer.state.value.peerName)
        assertEquals("Alice", joiner.state.value.peerName)
        assertEquals(
            "safety codes differ",
            offerer.state.value.safetyCode,
            joiner.state.value.safetyCode,
        )
    }

    private fun assertNoError(session: P2pSession, label: String) {
        val state = session.state.value
        if (state.phase == P2pPhase.ERROR) {
            throw AssertionError("$label failed: ${state.error ?: state.status}")
        }
    }

    private fun waitFor(
        description: String,
        timeoutMs: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("Timeout: $description")
    }
}
