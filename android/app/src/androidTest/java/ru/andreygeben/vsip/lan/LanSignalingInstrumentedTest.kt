package ru.andreygeben.vsip.lan

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.andreygeben.vsip.core.DeviceIdentity
import ru.andreygeben.vsip.rtc.P2pPhase
import ru.andreygeben.vsip.rtc.P2pSession
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

@RunWith(AndroidJUnit4::class)
class LanSignalingInstrumentedTest {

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
    fun tcpServerServesOfferAndAcceptsAnswer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offer = "VSIP1-OFFER\n" + "x".repeat(1_500)
        var received: String? = null
        val server = LanSignalingServer(
            context = context,
            identity = TestIdentity("Alice"),
            onAnswer = { received = it },
        )
        server.start(offer)
        try {
            val port = server.port
            assertTrue("server port should be positive", port > 0)

            val fetched = runBlocking {
                LanSignalingClient.fetchOffer("127.0.0.1", port)
            }
            assertEquals(offer, fetched)

            val accepted = runBlocking {
                LanSignalingClient.submitAnswer("127.0.0.1", port, "VSIP1-ANSWER\nanswer")
            }
            assertTrue("answer should be accepted", accepted)
            waitFor("answer callback", 5_000) { received != null }
            assertEquals("VSIP1-ANSWER\nanswer", received)

            val second = runBlocking {
                LanSignalingClient.submitAnswer("127.0.0.1", port, "VSIP1-ANSWER\nother")
            }
            assertTrue("second answer must be rejected", !second)
        } finally {
            server.stop()
        }
    }

    @Test
    fun lanSignalingCompletesSignedP2pHandshake() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val offererIdentity = TestIdentity("Alice")
        val joinerIdentity = TestIdentity("Bob")
        val offerer = P2pSession(context, offererIdentity)
        val joiner = P2pSession(context, joinerIdentity)
        var server: LanSignalingServer? = null
        try {
            offerer.startAsOfferer()
            waitFor("offer generation", 30_000) {
                offerer.state.value.localCode != null ||
                    offerer.state.value.phase == P2pPhase.ERROR
            }
            if (offerer.state.value.phase == P2pPhase.ERROR) {
                throw AssertionError("offer error: ${offerer.state.value.error}")
            }
            val offerCode = offerer.state.value.localCode!!
            server = LanSignalingServer(
                context = context,
                identity = offererIdentity,
                onAnswer = { answer -> offerer.applyAnswer(answer) },
            )
            server.start(offerCode)

            val fetched = runBlocking {
                LanSignalingClient.fetchOffer("127.0.0.1", server.port)
            }
            assertEquals(offerCode, fetched)

            joiner.acceptOffer(fetched)
            waitFor("answer generation", 30_000) {
                joiner.state.value.localCode != null ||
                    joiner.state.value.phase == P2pPhase.ERROR
            }
            if (joiner.state.value.phase == P2pPhase.ERROR) {
                throw AssertionError("answer error: ${joiner.state.value.error}")
            }
            val answerCode = joiner.state.value.localCode!!
            val accepted = runBlocking {
                LanSignalingClient.submitAnswer(
                    "127.0.0.1",
                    server.port,
                    answerCode,
                )
            }
            assertTrue("answer must be accepted", accepted)

            waitFor("LAN-connected peers", 45_000) {
                (offerer.state.value.connected && joiner.state.value.connected) ||
                    offerer.state.value.phase == P2pPhase.ERROR ||
                    joiner.state.value.phase == P2pPhase.ERROR
            }
            if (offerer.state.value.phase == P2pPhase.ERROR) {
                throw AssertionError("offerer error: ${offerer.state.value.error}")
            }
            if (joiner.state.value.phase == P2pPhase.ERROR) {
                throw AssertionError("joiner error: ${joiner.state.value.error}")
            }
            assertTrue("offerer not connected", offerer.state.value.connected)
            assertTrue("joiner not connected", joiner.state.value.connected)
            assertEquals(
                "safety codes differ",
                offerer.state.value.safetyCode,
                joiner.state.value.safetyCode,
            )
        } finally {
            server?.stop()
            offerer.close()
            joiner.close()
        }
    }

    @Test
    fun nsdDiscoveryFindsAdvertisedService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = TestIdentity("Alice")
        var serverError: String? = null
        val server = LanSignalingServer(
            context = context,
            identity = identity,
            onAnswer = {},
            onError = { serverError = it },
        )
        val discovery = LanDiscovery(context) { error ->
            serverError = error
        }
        try {
            server.start("VSIP1-OFFER\ntest")
            waitFor("NSD registration", 5_000) {
                server.port > 0
            }
            // Даём NSD зарегистрировать сервис и начинаем поиск.
            Thread.sleep(2_000)
            discovery.start()
            waitFor("discovered LAN service", 20_000) {
                discovery.peers.value.any {
                    it.deviceId == identity.deviceId && it.port == server.port
                }
            }
            val peer = discovery.peers.value.first {
                it.deviceId == identity.deviceId && it.port == server.port
            }
            assertTrue("peer host must not be empty", peer.host.isNotEmpty())
            assertTrue("unexpected LAN error: $serverError", serverError == null)
        } finally {
            discovery.stop()
            server.stop()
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
            Thread.sleep(100)
        }
        throw AssertionError("Timeout: $description")
    }
}
