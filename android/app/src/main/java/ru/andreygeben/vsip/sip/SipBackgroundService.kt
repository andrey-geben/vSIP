package ru.andreygeben.vsip.sip

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import net.gotev.sipservice.BroadcastEventReceiver
import net.gotev.sipservice.SipAccountData
import net.gotev.sipservice.SipAccountTransport
import net.gotev.sipservice.SipServiceCommand
import org.pjsip.pjsua2.pjsip_inv_state

/**
 * Foreground service SIP-режима FreePBX.
 *
 * Держит процесс живым, регистрирует SIP-аккаунт через PJSIP, принимает
 * входящие звонки и показывает уведомления с действиями. Сам SIP-стек
 * (net.gotev.sipservice.SipService) запускается в этом же процессе.
 */
class SipBackgroundService : Service() {

    private var receiver: BroadcastEventReceiver? = null

    private var currentAccountId: String? = null
    private var currentCall: SipCallState? = null
    private var registration = SipRegistration.OFF
    private var registrationError: String? = null
    private var lastError: String? = null
    private var missedPeer: String? = null
    private var running = false
    private var foregroundStarted = false
    private var shuttingDown = false
    private var sipStarted = false
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null

    override fun onCreate() {
        super.onCreate()
        SipNotifications.createChannels(this)
        SipServiceCommand.AGENT_NAME = "vSIP Android 1.0"
        val r = object : BroadcastEventReceiver() {
            override fun onRegistration(accountID: String?, registrationStateCode: Int) {
                handleRegistration(accountID, registrationStateCode)
            }

            override fun onIncomingCall(
                accountID: String?,
                callID: Int,
                displayName: String?,
                remoteUri: String?,
                isVideo: Boolean,
            ) {
                handleIncomingCall(accountID, callID, displayName, remoteUri, isVideo)
            }

            override fun onOutgoingCall(
                accountID: String?,
                callID: Int,
                number: String?,
                isVideo: Boolean,
                isVideoConference: Boolean,
                isTransfer: Boolean,
            ) {
                handleOutgoingCall(accountID, callID, number, isVideo)
            }

            override fun onCallState(
                accountID: String?,
                callID: Int,
                callStateCode: Int,
                callStatusCode: Int,
                connectTimestamp: Long,
                completedElsewhere: Boolean,
            ) {
                handleCallState(
                    accountID,
                    callID,
                    callStateCode,
                    completedElsewhere,
                )
            }

            override fun onMissedCall(displayName: String?, uri: String?) {
                handleMissedCall(displayName, uri)
            }

            override fun onStackStatus(started: Boolean) {
                if (!started && running && !shuttingDown) {
                    registration = SipRegistration.ERROR
                    registrationError = "SIP-стек остановлен"
                    refreshAll()
                }
            }
        }
        receiver = r
        try {
            r.register(this)
        } catch (e: Exception) {
            Log.w(TAG, "register receiver", e)
            lastError = "Не удалось зарегистрировать SIP-приёмник"
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        if (!ensureForeground()) {
            return START_NOT_STICKY
        }

        return when (action) {
            ACTION_DIAL -> {
                dialNumber(intent?.getStringExtra(EXTRA_NUMBER).orEmpty())
                START_STICKY
            }
            ACTION_START, null -> {
                val config = SipConfigStore(this).load()
                if (config == null || !config.isValid) {
                    lastError = "SIP не настроен: заполните сервер, логин и пароль"
                    registration = SipRegistration.ERROR
                    registrationError = lastError
                    refreshAll()
                    stopSelf()
                    START_NOT_STICKY
                } else {
                    startSip(config)
                    START_STICKY
                }
            }
            else -> START_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        shuttingDown = true
        stopRinging()
        try {
            receiver?.unregister(this)
        } catch (e: Exception) {
            Log.w(TAG, "unregister receiver", e)
        }
        receiver = null
        try {
            SipServiceCommand.stop(this)
        } catch (e: Exception) {
            Log.w(TAG, "stop pjsip service", e)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.cancel(SipNotifications.CALL_NOTIFICATION_ID)
        nm?.cancel(SipNotifications.MISSED_NOTIFICATION_ID)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        running = false
        registration = SipRegistration.OFF
        currentCall = null
        currentAccountId = null
        sipStarted = false
        SipUserActions.clear()
        SipRuntime.reset()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Запуск и остановка
    // ------------------------------------------------------------------

    private fun ensureForeground(): Boolean {
        if (!running) {
            running = true
            if (registration == SipRegistration.OFF) {
                registration = SipRegistration.STARTING
            }
        }
        refreshState()
        if (foregroundStarted) return true

        SipNotifications.createChannels(this)
        val notification = SipNotifications.serviceNotification(
            this,
            SipRuntime.state.value,
        )
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(
                    SipNotifications.SERVICE_NOTIFICATION_ID,
                    notification,
                    types,
                )
            } else {
                startForeground(
                    SipNotifications.SERVICE_NOTIFICATION_ID,
                    notification,
                )
            }
            foregroundStarted = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground", e)
            lastError = "Не удалось запустить SIP-службу: ${e.message ?: "ошибка"}"
            registration = SipRegistration.ERROR
            registrationError = lastError
            refreshState()
            stopSelf()
            false
        }
    }

    private fun startSip(config: SipConfig) {
        if (currentCall != null) {
            lastError = "Сначала завершите текущий звонок"
            refreshAll()
            return
        }

        val newAccountId = config.accountId
        val oldAccountId = currentAccountId
        if (sipStarted && oldAccountId != null && oldAccountId != newAccountId) {
            try {
                SipServiceCommand.removeAccount(this, oldAccountId)
            } catch (e: Exception) {
                Log.w(TAG, "remove old account", e)
            }
        }

        currentAccountId = newAccountId
        sipStarted = true
        registration = SipRegistration.STARTING
        registrationError = null
        lastError = null
        missedPeer = null
        refreshAll()

        val account = SipAccountData()
            .setUsername(config.normalizedUsername)
            .setPassword(config.password)
            .setRealm(config.effectiveRealm)
            .setHost(config.normalizedHost)
            .setPort(config.port.toLong())
            .setTransport(config.transport.toSipAccountTransport())
            .setRegExpirationTimeout(REG_EXPIRATION_SECONDS)
            .setAuthenticationType(SipAccountData.AUTH_TYPE_DIGEST)

        try {
            SipServiceCommand.start(this)
            SipServiceCommand.setAccount(this, account)
        } catch (e: Exception) {
            Log.e(TAG, "configure SIP account", e)
            registration = SipRegistration.ERROR
            registrationError = "Не удалось настроить SIP: ${e.message ?: "ошибка"}"
            refreshAll()
        }
    }

    private fun dialNumber(number: String) {
        val clean = number.trim()
        if (clean.isEmpty()) {
            lastError = "Введите номер для вызова"
            refreshAll()
            return
        }
        val accountId = currentAccountId
        if (accountId == null || registration != SipRegistration.REGISTERED) {
            lastError = "SIP-аккаунт ещё не зарегистрирован"
            refreshAll()
            return
        }
        if (currentCall != null) {
            lastError = "Уже идёт звонок"
            refreshAll()
            return
        }
        lastError = null
        try {
            SipServiceCommand.makeCall(this, accountId, clean)
            refreshAll()
        } catch (e: Exception) {
            Log.e(TAG, "makeCall", e)
            lastError = "Не удалось начать вызов: ${e.message ?: "ошибка"}"
            refreshAll()
        }
    }

    private fun shutdown() {
        shuttingDown = true
        stopRinging()
        currentAccountId?.let { accountId ->
            try {
                SipServiceCommand.removeAccount(this, accountId)
            } catch (e: Exception) {
                Log.w(TAG, "remove account", e)
            }
        }
        try {
            SipServiceCommand.stop(this)
        } catch (e: Exception) {
            Log.w(TAG, "stop pjsip service", e)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.cancel(SipNotifications.CALL_NOTIFICATION_ID)
        nm?.cancel(SipNotifications.MISSED_NOTIFICATION_ID)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        running = false
        registration = SipRegistration.OFF
        registrationError = null
        lastError = null
        currentCall = null
        currentAccountId = null
        sipStarted = false
        SipUserActions.clear()
        SipRuntime.reset()
        stopSelf()
    }

    // ------------------------------------------------------------------
    // События SIP
    // ------------------------------------------------------------------

    private fun handleRegistration(accountID: String?, code: Int) {
        if (shuttingDown || accountID == null || accountID != currentAccountId) {
            return
        }
        when {
            code == 200 -> {
                registration = SipRegistration.REGISTERED
                registrationError = null
                lastError = null
            }
            code == 0 -> {
                registration = SipRegistration.STARTING
                registrationError = null
            }
            else -> {
                registration = SipRegistration.ERROR
                registrationError = when (code) {
                    401, 403, 407 ->
                        "Ошибка авторизации SIP (код $code)"
                    else ->
                        "Ошибка регистрации SIP (код $code)"
                }
            }
        }
        refreshAll()
    }

    private fun handleIncomingCall(
        accountID: String?,
        callID: Int,
        displayName: String?,
        remoteUri: String?,
        isVideo: Boolean,
    ) {
        if (shuttingDown || accountID == null || accountID != currentAccountId) {
            return
        }
        if (currentCall != null && currentCall?.callId != callID) {
            return
        }
        val peer = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: remoteUri?.trim()?.takeIf { it.isNotEmpty() }
            ?: "SIP"
        currentCall = SipCallState(
            callId = callID,
            accountId = accountID,
            peer = peer,
            incoming = true,
            video = isVideo,
            phase = SipCallPhase.INCOMING,
        )
        missedPeer = null
        lastError = null
        startRinging()
        NotificationManagerCompat.from(this).cancel(
            SipNotifications.MISSED_NOTIFICATION_ID
        )
        refreshAll()
    }

    private fun handleOutgoingCall(
        accountID: String?,
        callID: Int,
        number: String?,
        isVideo: Boolean,
    ) {
        if (shuttingDown || accountID == null || accountID != currentAccountId) {
            return
        }
        val existing = currentCall
        if (existing != null && existing.callId != callID) {
            return
        }
        val peer = number?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing?.peer
            ?: "SIP"
        currentCall = SipCallState(
            callId = callID,
            accountId = accountID,
            peer = peer,
            incoming = false,
            video = isVideo,
            phase = SipCallPhase.OUTGOING,
        )
        lastError = null
        stopRinging()
        refreshAll()
    }

    private fun handleCallState(
        accountID: String?,
        callID: Int,
        callStateCode: Int,
        completedElsewhere: Boolean,
    ) {
        if (shuttingDown || accountID == null || accountID != currentAccountId) {
            return
        }
        val call = currentCall
        if (callStateCode == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED) {
            val handledByUser = SipUserActions.consumeHandled(callID)
            if (call != null && call.callId == callID) {
                val missed = call.incoming &&
                    call.phase == SipCallPhase.INCOMING &&
                    !completedElsewhere &&
                    !handledByUser
                val peer = call.peer
                currentCall = null
                stopRinging()
                if (missed) {
                    missedPeer = peer
                    postMissedNotification(peer)
                }
            }
            refreshAll()
            return
        }

        if (call != null && call.callId != callID) {
            return
        }

        val incoming = call?.incoming ?: (callStateCode == pjsip_inv_state.PJSIP_INV_STATE_INCOMING)
        val phase = when (callStateCode) {
            pjsip_inv_state.PJSIP_INV_STATE_INCOMING -> SipCallPhase.INCOMING
            pjsip_inv_state.PJSIP_INV_STATE_CALLING,
            pjsip_inv_state.PJSIP_INV_STATE_EARLY -> {
                // Для входящего вызова 180/183 не переводят его в
                // исходящий: до ответа пользователя он всё ещё звонит.
                if (incoming) SipCallPhase.INCOMING else SipCallPhase.OUTGOING
            }
            pjsip_inv_state.PJSIP_INV_STATE_CONNECTING -> SipCallPhase.CONNECTING
            pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED -> SipCallPhase.ACTIVE
            else -> call?.phase ?: SipCallPhase.CONNECTING
        }
        currentCall = SipCallState(
            callId = callID,
            accountId = accountID,
            peer = call?.peer ?: "SIP",
            incoming = incoming,
            video = call?.video ?: false,
            phase = phase,
        )
        if (phase != SipCallPhase.INCOMING) {
            stopRinging()
        }
        refreshAll()
    }

    private fun handleMissedCall(displayName: String?, uri: String?) {
        if (shuttingDown) return
        val peer = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: uri?.trim()?.takeIf { it.isNotEmpty() }
            ?: "SIP"
        missedPeer = peer
        lastError = null
        postMissedNotification(peer)
        refreshAll()
    }

    // ------------------------------------------------------------------
    // Состояние и уведомления
    // ------------------------------------------------------------------

    private fun refreshState() {
        val call = currentCall
        val statusText = when {
            call != null -> when {
                call.incoming && call.phase == SipCallPhase.INCOMING ->
                    "Входящий звонок: ${call.peer}"
                call.phase == SipCallPhase.ACTIVE ->
                    "Разговор: ${call.peer}"
                call.phase == SipCallPhase.OUTGOING ->
                    "Вызов: ${call.peer}"
                else -> "Соединение: ${call.peer}"
            }
            registration == SipRegistration.REGISTERED -> "Зарегистрирован"
            registration == SipRegistration.STARTING -> "Регистрация…"
            registration == SipRegistration.ERROR -> "Ошибка регистрации"
            else -> "SIP-режим отключён"
        }
        val state = SipState(
            running = running,
            registration = registration,
            statusText = statusText,
            accountId = currentAccountId,
            call = call,
            lastMissed = missedPeer,
            error = registrationError ?: lastError,
        )
        SipRuntime.update { state }
    }

    private fun refreshAll() {
        refreshState()
        if (foregroundStarted) {
            NotificationManagerCompat.from(this).notify(
                SipNotifications.SERVICE_NOTIFICATION_ID,
                SipNotifications.serviceNotification(
                    this,
                    SipRuntime.state.value,
                ),
            )
        }
        val call = currentCall
        if (call != null) {
            NotificationManagerCompat.from(this).notify(
                SipNotifications.CALL_NOTIFICATION_ID,
                SipNotifications.callNotification(this, call),
            )
        } else {
            NotificationManagerCompat.from(this).cancel(
                SipNotifications.CALL_NOTIFICATION_ID
            )
        }
    }

    private fun postMissedNotification(peer: String) {
        NotificationManagerCompat.from(this).notify(
            SipNotifications.MISSED_NOTIFICATION_ID,
            SipNotifications.missedNotification(this, peer),
        )
    }

    private fun startRinging() {
        if (ringtone?.isPlaying == true) return
        try {
            val uri: Uri? = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_RINGTONE
            )
            val r = uri?.let {
                RingtoneManager.getRingtone(applicationContext, it)
            }
            r?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                r?.setLooping(true)
            }
            r?.play()
            ringtone = r
        } catch (e: Exception) {
            Log.w(TAG, "ringtone", e)
        }
        startVibration()
    }

    private fun stopRinging() {
        try {
            ringtone?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stop ringtone", e)
        }
        ringtone = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
    }

    private fun startVibration() {
        try {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            v?.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0, 1_000, 1_000),
                    0,
                )
            )
            vibrator = v
        } catch (e: Exception) {
            Log.w(TAG, "vibration", e)
        }
    }

    companion object {
        private const val TAG = "SipBackgroundService"
        private const val REG_EXPIRATION_SECONDS = 300

        const val ACTION_START = "ru.andreygeben.vsip.sip.action.START"
        const val ACTION_STOP = "ru.andreygeben.vsip.sip.action.STOP"
        const val ACTION_DIAL = "ru.andreygeben.vsip.sip.action.DIAL"
        const val EXTRA_NUMBER = "number"

        fun start(context: Context) {
            val intent = Intent(context, SipBackgroundService::class.java)
                .setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SipBackgroundService::class.java)
                .setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stop service", e)
                context.stopService(
                    Intent(context, SipBackgroundService::class.java)
                )
            }
        }

        fun dial(context: Context, number: String) {
            context.startService(
                Intent(context, SipBackgroundService::class.java)
                    .setAction(ACTION_DIAL)
                    .putExtra(EXTRA_NUMBER, number)
            )
        }

        fun acceptCall(context: Context, accountId: String, callId: Int) {
            SipUserActions.markHandled(callId)
            SipServiceCommand.acceptIncomingCall(context, accountId, callId)
        }

        fun declineCall(context: Context, accountId: String, callId: Int) {
            SipUserActions.markHandled(callId)
            SipServiceCommand.declineIncomingCall(context, accountId, callId)
        }

        fun hangUpCall(context: Context, accountId: String, callId: Int) {
            SipUserActions.markHandled(callId)
            SipServiceCommand.hangUpCall(context, accountId, callId)
        }
    }
}

private fun SipTransport.toSipAccountTransport(): SipAccountTransport = when (this) {
    SipTransport.UDP -> SipAccountTransport.UDP
    SipTransport.TCP -> SipAccountTransport.TCP
    SipTransport.TLS -> SipAccountTransport.TLS
}
