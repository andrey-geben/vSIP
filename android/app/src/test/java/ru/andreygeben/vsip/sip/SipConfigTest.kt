package ru.andreygeben.vsip.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipConfigTest {
    @Test
    fun accountIdUsesHostAsDefaultRealm() {
        val config = SipConfig(
            host = "pbx.example.test",
            username = "1001",
            password = "secret",
        )
        assertEquals("pbx.example.test", config.effectiveRealm)
        assertEquals("sip:1001@pbx.example.test", config.accountId)
        assertTrue(config.isValid)
    }

    @Test
    fun explicitRealmOverridesHost() {
        val config = SipConfig(
            host = "192.0.2.10",
            realm = "voice.example.test",
            username = "1001",
            password = "secret",
            port = 5061,
            transport = SipTransport.TLS,
        )
        assertEquals("voice.example.test", config.effectiveRealm)
        assertEquals("sip:1001@voice.example.test", config.accountId)
        assertTrue(config.isValid)
    }

    @Test
    fun invalidWhenRequiredFieldsAreMissingOrPortIsOutOfRange() {
        assertFalse(SipConfig().isValid)
        assertFalse(
            SipConfig(host = "h", username = "u", password = "").isValid
        )
        assertFalse(
            SipConfig(host = "h", username = "", password = "p").isValid
        )
        assertFalse(
            SipConfig(host = "h", username = "u", password = "p", port = 0)
                .isValid
        )
        assertFalse(
            SipConfig(host = "h", username = "u", password = "p", port = 65536)
                .isValid
        )
    }

    @Test
    fun toStringDoesNotExposePassword() {
        val text = SipConfig(
            host = "h",
            username = "1001",
            password = "top-secret",
        ).toString()
        assertFalse(text.contains("top-secret"))
        assertTrue(text.contains("password=***"))
    }
}
