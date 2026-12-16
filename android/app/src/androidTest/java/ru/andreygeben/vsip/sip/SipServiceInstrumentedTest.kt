package ru.andreygeben.vsip.sip

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import net.gotev.sipservice.BroadcastEventEmitter
import net.gotev.sipservice.SipServiceConstants
import org.pjsip.pjsua2.pjsip_inv_state
import ru.andreygeben.vsip.MainActivity
import java.net.Inet4Address
import java.net.NetworkInterface

@RunWith(AndroidJUnit4::class)
class SipServiceInstrumentedTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    @After
    fun cleanup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        SipBackgroundService.stop(context)
        waitFor("service stopped", 15_000) {
            !SipRuntime.state.value.running
        }
        SipConfigStore(context).clear()
    }

    @Test
    fun configStoreRoundTripsEncryptedPassword() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SipConfigStore(context)
        store.clear()
        val config = SipConfig(
            host = "pbx.example.test",
            realm = "pbx.example.test",
            port = 5061,
            username = "1001",
            password = "s3cr3t-password",
            transport = SipTransport.TLS,
        )
        store.save(config)
        val loaded = store.load()
        assertEquals(config.normalizedHost, loaded?.normalizedHost)
        assertEquals(config.realm, loaded?.realm)
        assertEquals(config.port, loaded?.port)
        assertEquals(config.username, loaded?.username)
        assertEquals(config.password, loaded?.password)
        assertEquals(config.transport, loaded?.transport)
        assertEquals(config.accountId, loaded?.accountId)
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun foregroundServiceStartsAndConfiguresSipAccount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = SipConfigStore(context)
        store.save(
            SipConfig(
                host = "127.0.0.1",
                realm = "127.0.0.1",
                port = 5999,
                username = "1001",
                password = "secret",
                transport = SipTransport.UDP,
            )
        )
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            SipBackgroundService.start(context)
            waitFor("SIP foreground service configures account", 30_000) {
                val state = SipRuntime.state.value
                state.running && state.accountId == "sip:1001@127.0.0.1"
            }
            val state = SipRuntime.state.value
            assertTrue("SIP service should be running", state.running)
            assertEquals("sip:1001@127.0.0.1", state.accountId)
            assertTrue(
                "unexpected SIP error: ${state.error}",
                state.registration != SipRegistration.OFF,
            )
        } finally {
            SipBackgroundService.stop(context)
            waitFor("SIP foreground service stopped", 15_000) {
                !SipRuntime.state.value.running
            }
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun registersAgainstInProcessFakeSipRegistrar() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = SipConfigStore(context)
        val localIp = deviceIpv4()
        val registrar = FakeSipRegistrar(
            port = 15060,
            realm = localIp,
            advertisedAddress = localIp,
        )
        store.save(
            SipConfig(
                host = localIp,
                realm = localIp,
                port = 15060,
                username = "1001",
                password = "secret",
                transport = SipTransport.UDP,
            )
        )
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            SipBackgroundService.start(context)
            waitFor("SIP registration", 35_000) {
                SipRuntime.state.value.registration == SipRegistration.REGISTERED
            }
            val state = SipRuntime.state.value
            assertTrue("SIP service must stay running", state.running)
            assertEquals("sip:1001@$localIp", state.accountId)
            assertTrue(
                "fake registrar must receive REGISTER",
                registrar.registerRequests.get() > 0,
            )
            assertTrue(
                "fake registrar must accept REGISTER",
                registrar.registrations.get() > 0,
            )
        } finally {
            SipBackgroundService.stop(context)
            registrar.close()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun incomingInviteFromRegistrarReachesForegroundService() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = SipConfigStore(context)
        val localIp = deviceIpv4()
        val registrar = FakeSipRegistrar(
            port = 15060,
            realm = localIp,
            advertisedAddress = localIp,
        )
        store.save(
            SipConfig(
                host = localIp,
                realm = localIp,
                port = 15060,
                username = "1001",
                password = "secret",
                transport = SipTransport.UDP,
            )
        )
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            SipBackgroundService.start(context)
            waitFor("SIP registration before INVITE", 35_000) {
                SipRuntime.state.value.registration == SipRegistration.REGISTERED
            }
            registrar.sendInvite()
            waitFor("incoming INVITE reaches service", 15_000) {
                val call = SipRuntime.state.value.call
                call != null && call.incoming && call.phase == SipCallPhase.INCOMING
            }
            waitFor("incoming INVITE notification", 5_000) {
                activeCallNotification(context)?.extras
                    ?.getCharSequence(Notification.EXTRA_TITLE)
                    ?.toString() == "Входящий звонок"
            }
            val call = SipRuntime.state.value.call
                ?: throw AssertionError("call state missing")
            SipBackgroundService.declineCall(context, call.accountId, call.callId)
            waitFor("declined incoming INVITE cleared", 15_000) {
                SipRuntime.state.value.call == null
            }
            assertNull(
                "declined INVITE must not be marked missed",
                SipRuntime.state.value.lastMissed,
            )
        } finally {
            SipBackgroundService.stop(context)
            registrar.close()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun incomingInviteCanBeAnsweredAndHungUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = SipConfigStore(context)
        val localIp = deviceIpv4()
        val registrar = FakeSipRegistrar(
            port = 15060,
            realm = localIp,
            advertisedAddress = localIp,
        )
        store.save(
            SipConfig(
                host = localIp,
                realm = localIp,
                port = 15060,
                username = "1001",
                password = "secret",
                transport = SipTransport.UDP,
            )
        )
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            SipBackgroundService.start(context)
            waitFor("SIP registration before answer", 35_000) {
                SipRuntime.state.value.registration == SipRegistration.REGISTERED
            }
            registrar.sendInvite()
            waitFor("incoming INVITE to answer", 15_000) {
                val call = SipRuntime.state.value.call
                call != null && call.incoming && call.phase == SipCallPhase.INCOMING
            }
            val incoming = SipRuntime.state.value.call
                ?: throw AssertionError("call state missing")
            SipBackgroundService.acceptCall(
                context,
                incoming.accountId,
                incoming.callId,
            )
            waitFor("SIP call active after answer", 20_000) {
                SipRuntime.state.value.call?.phase == SipCallPhase.ACTIVE
            }
            val active = SipRuntime.state.value.call
                ?: throw AssertionError("active call state missing")
            SipBackgroundService.hangUpCall(
                context,
                active.accountId,
                active.callId,
            )
            waitFor("answered SIP call cleared", 15_000) {
                SipRuntime.state.value.call == null
            }
            assertNull(
                "answered call must not be marked missed",
                SipRuntime.state.value.lastMissed,
            )
        } finally {
            SipBackgroundService.stop(context)
            registrar.close()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun incomingCallEventsUpdateForegroundServiceAndNotifications() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = SipConfigStore(context)
        store.save(
            SipConfig(
                host = "127.0.0.1",
                realm = "127.0.0.1",
                port = 5999,
                username = "1001",
                password = "secret",
                transport = SipTransport.UDP,
            )
        )
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            SipBackgroundService.start(context)
            waitFor("SIP foreground service", 25_000) {
                val state = SipRuntime.state.value
                state.running && state.accountId == "sip:1001@127.0.0.1"
            }
            val accountId = SipRuntime.state.value.accountId
                ?: throw AssertionError("accountId is null")

            sendEvent(
                context,
                BroadcastEventEmitter.getAction(
                    BroadcastEventEmitter.BroadcastAction.INCOMING_CALL
                ),
                mapOf(
                    SipServiceConstants.PARAM_ACCOUNT_ID to accountId,
                    SipServiceConstants.PARAM_CALL_ID to 1,
                    SipServiceConstants.PARAM_DISPLAY_NAME to "Тестовый абонент",
                    SipServiceConstants.PARAM_REMOTE_URI to "sip:2002@127.0.0.1",
                    SipServiceConstants.PARAM_IS_VIDEO to false,
                ),
            )
            waitFor("incoming SIP call state", 10_000) {
                SipRuntime.state.value.call?.callId == 1 &&
                    SipRuntime.state.value.call?.phase == SipCallPhase.INCOMING
            }
            waitFor("incoming call notification", 5_000) {
                activeCallNotification(context)?.extras
                    ?.getCharSequence(Notification.EXTRA_TITLE)
                    ?.toString() == "Входящий звонок"
            }

            sendCallState(
                context = context,
                accountId = accountId,
                callId = 1,
                state = pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED,
            )
            waitFor("confirmed SIP call", 10_000) {
                SipRuntime.state.value.call?.phase == SipCallPhase.ACTIVE
            }
            sendCallState(
                context = context,
                accountId = accountId,
                callId = 1,
                state = pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED,
            )
            waitFor("answered call cleared", 10_000) {
                SipRuntime.state.value.call == null
            }
            assertNull("answered call must not be missed", SipRuntime.state.value.lastMissed)

            sendEvent(
                context,
                BroadcastEventEmitter.getAction(
                    BroadcastEventEmitter.BroadcastAction.INCOMING_CALL
                ),
                mapOf(
                    SipServiceConstants.PARAM_ACCOUNT_ID to accountId,
                    SipServiceConstants.PARAM_CALL_ID to 2,
                    SipServiceConstants.PARAM_DISPLAY_NAME to "Пропущенный абонент",
                    SipServiceConstants.PARAM_REMOTE_URI to "sip:2003@127.0.0.1",
                    SipServiceConstants.PARAM_IS_VIDEO to false,
                ),
            )
            waitFor("second incoming SIP call", 10_000) {
                SipRuntime.state.value.call?.callId == 2
            }
            sendCallState(
                context = context,
                accountId = accountId,
                callId = 2,
                state = pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED,
            )
            waitFor("missed SIP call", 10_000) {
                SipRuntime.state.value.call == null &&
                    SipRuntime.state.value.lastMissed == "Пропущенный абонент"
            }
            val manager = context.getSystemService(NotificationManager::class.java)
            assertTrue(
                "missed call notification not posted",
                manager.activeNotifications.any {
                    it.id == SipNotifications.MISSED_NOTIFICATION_ID
                },
            )
        } finally {
            SipBackgroundService.stop(context)
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun activeCallNotification(context: Context): Notification? =
        context.getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.id == SipNotifications.CALL_NOTIFICATION_ID }
            ?.notification

    private fun sendCallState(
        context: Context,
        accountId: String,
        callId: Int,
        state: Int,
    ) {
        sendEvent(
            context,
            BroadcastEventEmitter.getAction(
                BroadcastEventEmitter.BroadcastAction.CALL_STATE
            ),
            mapOf(
                SipServiceConstants.PARAM_ACCOUNT_ID to accountId,
                SipServiceConstants.PARAM_CALL_ID to callId,
                SipServiceConstants.PARAM_CALL_STATE to state,
                SipServiceConstants.PARAM_CALL_STATUS to 486,
                SipServiceConstants.PARAM_CONNECT_TIMESTAMP to 0L,
                SipServiceConstants.PARAM_CALL_COMPLETED_ELSEWHERE to false,
            ),
        )
    }

    private fun sendEvent(
        context: Context,
        action: String,
        extras: Map<String, Any>,
    ) {
        val intent = Intent(action).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        extras.forEach { (key, value) ->
            when (value) {
                is String -> intent.putExtra(key, value)
                is Int -> intent.putExtra(key, value)
                is Long -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
            }
        }
        context.sendBroadcast(intent)
    }

    private fun deviceIpv4(): String {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (iface.isLoopback || !iface.isUp) continue
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    return address.hostAddress
                        ?: throw AssertionError("IPv4 address has no host address")
                }
            }
        }
        throw AssertionError("No non-loopback IPv4 interface")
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
