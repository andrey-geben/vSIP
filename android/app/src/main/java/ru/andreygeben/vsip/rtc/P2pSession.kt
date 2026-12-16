package ru.andreygeben.vsip.rtc

import android.content.Context
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import ru.andreygeben.vsip.core.DeviceIdentity
import ru.andreygeben.vsip.core.SignalingCodec
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Одна P2P-сессия: чат через DataChannel, ручной обмен подписанными
 * offer/answer и 1:1 аудио/видеозвонки через renegotiation того же
 * PeerConnection.
 *
 * TURN не используется — только публичный STUN и прямые кандидаты.
 * Управляющие сообщения звонка идут по уже аутентифицированному
 * DataChannel; SDP подписан на этапе первичного ручного обмена.
 */
class P2pSession(
    context: Context,
    private val identity: DeviceIdentity,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(P2pState())
    val state: StateFlow<P2pState> = _state.asStateFlow()

    @Volatile
    private var closed = false

    @Volatile
    private var peerConnection: PeerConnection? = null

    @Volatile
    private var dataChannel: DataChannel? = null

    @Volatile
    private var iceGathering: CompletableDeferred<Unit>? = null

    private var localOfferCode: String? = null

    private var activeCallId: String? = null
    private var activeCallVideo = false

    // Локальные медиа-объекты живут столько же, сколько сессия:
    // треки переиспользуются между звонками, камера стартует/стопается.
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrack: VideoTrack? = null
    private var videoSource: VideoSource? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoCapturing = false

    private var audioModeSaved = false
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedSpeakerphone = false

    // ------------------------------------------------------------------
    // Публичные операции
    // ------------------------------------------------------------------

    fun startAsOfferer() {
        scope.launch {
            if (closed) return@launch
            try {
                _state.value = P2pState(
                    phase = P2pPhase.CREATING_OFFER,
                    status = "Создаём приглашение…",
                )
                localOfferCode = null
                releasePeerConnection()

                val pc = createPeerConnection()
                val channel = pc.createDataChannel(
                    "vsip",
                    DataChannel.Init().apply {
                        ordered = true
                        protocol = "vsip/1"
                    },
                ) ?: error("Не удалось создать DataChannel")
                attachDataChannel(channel)

                val sdp = createOfferAndGather(pc)
                val code = SignalingCodec.createOffer(identity, sdp)
                localOfferCode = code
                _state.update {
                    it.copy(
                        phase = P2pPhase.WAITING_ANSWER,
                        status = "Приглашение готово. Отправьте его собеседнику " +
                            "и вставьте полученный ответ.",
                        localCode = code,
                        codeIsAnswer = false,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Не удалось создать приглашение: ${describe(e)}", e)
            }
        }
    }

    fun acceptOffer(offerCode: String) {
        scope.launch {
            if (closed) return@launch
            try {
                val offer = SignalingCodec.parseOffer(offerCode)
                _state.update {
                    it.copy(
                        phase = P2pPhase.ACCEPTING_OFFER,
                        status = "Обрабатываем приглашение…",
                        error = null,
                        localCode = null,
                        codeIsAnswer = true,
                        peerName = offer.displayName,
                        safetyCode = null,
                        connected = false,
                        messages = emptyList(),
                        call = CallInfo(),
                    )
                }
                localOfferCode = null
                releasePeerConnection()

                val pc = createPeerConnection()
                pc.setRemoteDescriptionAwait(
                    SessionDescription(
                        SessionDescription.Type.OFFER,
                        offer.sdp,
                    )
                )

                iceGathering = CompletableDeferred()
                val answer = pc.createAnswerAwait()
                pc.setLocalDescriptionAwait(answer)
                awaitIceGathering()

                val sdp = pc.localDescription?.description
                    ?: error("Локальный SDP не готов")
                val answerCode = SignalingCodec.createAnswer(
                    identity, offerCode, sdp
                )
                _state.update {
                    it.copy(
                        phase = P2pPhase.ANSWER_READY,
                        status = "Ответ готов. Отправьте его пригласившему " +
                            "и ждите соединения.",
                        localCode = answerCode,
                        codeIsAnswer = true,
                        peerName = offer.displayName,
                        safetyCode = SignalingCodec.safetyCode(
                            offer.publicKeyEncoded,
                            identity.publicKeyEncoded,
                        ),
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Не удалось принять приглашение: ${describe(e)}", e)
            }
        }
    }

    fun applyAnswer(answerCode: String) {
        scope.launch {
            if (closed) return@launch
            try {
                val offerCode = localOfferCode
                    ?: error("Нет созданного приглашения")
                val expectedHash = SignalingCodec.offerHash(offerCode)
                val answer = SignalingCodec.parseAnswer(answerCode, expectedHash)
                val pc = peerConnection ?: error("Соединение не создано")

                _state.update {
                    it.copy(
                        phase = P2pPhase.CONNECTING,
                        status = "Проверяем ответ и устанавливаем соединение…",
                        error = null,
                        peerName = answer.displayName,
                        safetyCode = SignalingCodec.safetyCode(
                            identity.publicKeyEncoded,
                            answer.publicKeyEncoded,
                        ),
                    )
                }
                pc.setRemoteDescriptionAwait(
                    SessionDescription(
                        SessionDescription.Type.ANSWER,
                        answer.sdp,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Не удалось применить ответ: ${describe(e)}", e)
            }
        }
    }

    fun sendChat(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > MAX_CHAT_LENGTH) {
            updateStatus(
                if (clean.isEmpty()) "Пустое сообщение"
                else "Сообщение слишком длинное"
            )
            return
        }
        val channel = dataChannel
        if (channel == null || channel.state() != DataChannel.State.OPEN) {
            updateStatus("Соединение ещё не готово")
            return
        }
        val messageId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val envelope = JSONObject().apply {
            put("v", 1)
            put("type", "chat")
            put("id", messageId)
            put("ts", now)
            put("text", clean)
        }
        if (!sendEnvelope(envelope)) {
            updateStatus("Не удалось отправить сообщение")
            return
        }
        addMessage(ChatMessage(messageId, clean, fromMe = true, timestampMs = now))
    }

    fun startCall(video: Boolean) {
        scope.launch {
            if (closed) return@launch
            if (!_state.value.connected) {
                updateStatus("Сначала установите P2P-соединение")
                return@launch
            }
            if (_state.value.call.status != CallStatus.IDLE) return@launch

            val callId = UUID.randomUUID().toString()
            activeCallId = callId
            activeCallVideo = video
            _state.update {
                it.copy(
                    call = CallInfo(
                        status = CallStatus.OUTGOING,
                        video = video,
                        videoEnabled = video,
                    ),
                    error = null,
                )
            }
            if (!sendCall("invite", callId, video = video)) {
                endCallLocally()
                _state.update {
                    it.copy(
                        status = "Не удалось отправить приглашение к звонку",
                        error = "Не удалось отправить приглашение к звонку",
                    )
                }
            }
        }
    }

    fun acceptIncomingCall() {
        scope.launch {
            if (closed) return@launch
            val callId = activeCallId ?: return@launch
            if (_state.value.call.status != CallStatus.INCOMING) return@launch
            _state.update {
                it.copy(
                    call = it.call.copy(status = CallStatus.NEGOTIATING),
                    error = null,
                )
            }
            try {
                ensureLocalMedia(activeCallVideo)
                if (!sendCall("accept", callId)) {
                    error("Не удалось отправить ответ на звонок")
                }
            } catch (e: Exception) {
                abortCall(
                    "Не удалось принять звонок: ${describe(e)}",
                    callId,
                    sendReject = true,
                )
            }
        }
    }

    fun rejectIncomingCall() {
        scope.launch {
            if (closed) return@launch
            if (_state.value.call.status != CallStatus.INCOMING) return@launch
            val callId = activeCallId
            if (callId != null) {
                sendCall("reject", callId)
            }
            endCallLocally("Вызов отклонён")
        }
    }

    fun endCall() {
        scope.launch {
            if (closed) return@launch
            if (_state.value.call.status == CallStatus.IDLE) return@launch
            val callId = activeCallId
            if (callId != null) {
                sendCall("hangup", callId)
            }
            endCallLocally("Вызов завершён")
        }
    }

    fun setMicMuted(muted: Boolean) {
        scope.launch {
            if (closed) return@launch
            if (_state.value.call.status == CallStatus.IDLE) return@launch
            localAudioTrack?.setEnabled(!muted)
            _state.update { it.copy(call = it.call.copy(micMuted = muted)) }
        }
    }

    fun setVideoEnabled(enabled: Boolean) {
        scope.launch {
            if (closed) return@launch
            if (_state.value.call.status == CallStatus.IDLE) return@launch
            localVideoTrack?.setEnabled(enabled)
            if (enabled) {
                startVideoCapture()
            } else {
                stopVideoCapture()
            }
            _state.update {
                it.copy(call = it.call.copy(videoEnabled = enabled))
            }
        }
    }

    fun close() {
        if (closed) return
        if (_state.value.call.status != CallStatus.IDLE) {
            activeCallId?.let { sendCall("hangup", it) }
        }
        closed = true
        scope.cancel()
        endCallLocally()
        releasePeerConnection()
        disposeLocalMedia()
        _state.update {
            it.copy(
                phase = P2pPhase.CLOSED,
                connected = false,
                call = CallInfo(),
                status = "Сеанс закрыт",
            )
        }
    }

    // ------------------------------------------------------------------
    // WebRTC
    // ------------------------------------------------------------------

    private fun createPeerConnection(): PeerConnection {
        val factory: PeerConnectionFactory = WebRtcEnv.get(appContext)
        // Google STUN недоступен в некоторых сетях, поэтому нужны резервные
        // серверы: иначе в интернет-сценарии не появляется SRFLX-кандидат.
        val iceServers = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun.cloudflare.com:3478",
            "stun:stun.sipnet.ru:3478",
            "stun:stun.miwifi.com:3478",
        ).map { url ->
            PeerConnection.IceServer.builder(url).createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }
        val pc = factory.createPeerConnection(config, observer)
            ?: error("Не удалось создать PeerConnection")
        peerConnection = pc
        return pc
    }

    private suspend fun createOfferAndGather(pc: PeerConnection): String {
        iceGathering = CompletableDeferred()
        val offer = pc.createOfferAwait()
        pc.setLocalDescriptionAwait(offer)
        awaitIceGathering()
        return pc.localDescription?.description
            ?: error("Локальный SDP не готов")
    }

    private suspend fun awaitIceGathering() {
        val deferred = iceGathering ?: return
        withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) {
            deferred.await()
        }
        iceGathering = null
    }

    private fun attachDataChannel(channel: DataChannel) {
        if (closed) return
        dataChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                handleChannelState(channel)
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = readBytes(buffer)
                if (closed) return
                scope.launch {
                    handleRemoteMessage(bytes)
                }
            }
        })
        handleChannelState(channel)
    }

    private fun handleChannelState(channel: DataChannel) {
        if (closed || dataChannel !== channel) return
        when (channel.state()) {
            DataChannel.State.OPEN -> {
                _state.update {
                    it.copy(
                        connected = true,
                        phase = P2pPhase.CONNECTED,
                        status = "Соединение установлено",
                        error = null,
                    )
                }
            }
            DataChannel.State.CLOSED -> {
                _state.update { current ->
                    if (current.phase == P2pPhase.ERROR) {
                        current.copy(connected = false)
                    } else {
                        current.copy(
                            connected = false,
                            phase = P2pPhase.CLOSED,
                            status = "Соединение закрыто",
                        )
                    }
                }
                scope.launch {
                    if (!closed) {
                        endCallLocally("Соединение закрыто")
                    }
                }
            }
            DataChannel.State.CONNECTING,
            DataChannel.State.CLOSING -> Unit
        }
    }

    private fun readBytes(buffer: DataChannel.Buffer): ByteArray {
        val data = buffer.data
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        return bytes
    }

    private suspend fun handleRemoteMessage(bytes: ByteArray) {
        try {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            if (json.optInt("v", 0) != 1) return
            when (json.optString("type")) {
                "chat" -> handleRemoteChat(json)
                "call" -> handleCallMessage(json)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Некорректное сообщение DataChannel", e)
        }
    }

    private fun handleRemoteChat(json: JSONObject) {
        val text = json.optString("text")
        if (text.isEmpty()) return
        val now = json.optLong("ts", System.currentTimeMillis())
        val id = json.optString("id", UUID.randomUUID().toString())
        addMessage(
            ChatMessage(
                id = id,
                text = text,
                fromMe = false,
                timestampMs = now,
            )
        )
    }

    private suspend fun handleCallMessage(json: JSONObject) {
        val action = json.optString("action")
        val callId = json.optString("callId")
        when (action) {
            "invite" -> {
                val video = json.optBoolean("video", false)
                val currentStatus = _state.value.call.status
                if (currentStatus != CallStatus.IDLE) {
                    sendCall("reject", callId, video = video)
                    if (currentStatus == CallStatus.OUTGOING) {
                        // Одновременный исходящий вызов: отменяем свой,
                        // чтобы обе стороны не зависли в ожидании.
                        activeCallId?.let { sendCall("hangup", it) }
                        endCallLocally("Одновременный вызов — попробуйте снова")
                    }
                    return
                }
                activeCallId = callId
                activeCallVideo = video
                _state.update {
                    it.copy(
                        call = CallInfo(
                            status = CallStatus.INCOMING,
                            video = video,
                            videoEnabled = video,
                        ),
                        error = null,
                    )
                }
            }

            "accept" -> {
                if (callId != activeCallId ||
                    _state.value.call.status != CallStatus.OUTGOING
                ) return
                _state.update {
                    it.copy(call = it.call.copy(status = CallStatus.NEGOTIATING))
                }
                try {
                    ensureLocalMedia(activeCallVideo)
                    val pc = peerConnection ?: error("Соединение не создано")
                    val offer = pc.createOfferAwait()
                    pc.setLocalDescriptionAwait(offer)
                    val sdp = pc.localDescription?.description
                        ?: error("Локальный SDP не готов")
                    if (!sendCall("offer", callId, sdp = sdp)) {
                        error("Не удалось отправить offer")
                    }
                } catch (e: Exception) {
                    abortCall(
                        "Не удалось начать звонок: ${describe(e)}",
                        callId,
                    )
                }
            }

            "offer" -> {
                if (callId != activeCallId ||
                    _state.value.call.status != CallStatus.NEGOTIATING
                ) return
                val sdp = json.optString("sdp")
                try {
                    val pc = peerConnection ?: error("Соединение не создано")
                    ensureLocalMedia(activeCallVideo)
                    pc.setRemoteDescriptionAwait(
                        SessionDescription(
                            SessionDescription.Type.OFFER,
                            sdp,
                        )
                    )
                    val answer = pc.createAnswerAwait()
                    pc.setLocalDescriptionAwait(answer)
                    val answerSdp = pc.localDescription?.description
                        ?: error("Локальный SDP не готов")
                    if (!sendCall("answer", callId, sdp = answerSdp)) {
                        error("Не удалось отправить answer")
                    }
                    _state.update {
                        it.copy(call = it.call.copy(status = CallStatus.ACTIVE))
                    }
                } catch (e: Exception) {
                    abortCall(
                        "Не удалось принять медиа-поток: ${describe(e)}",
                        callId,
                    )
                }
            }

            "answer" -> {
                if (callId != activeCallId ||
                    _state.value.call.status != CallStatus.NEGOTIATING
                ) return
                val sdp = json.optString("sdp")
                try {
                    val pc = peerConnection ?: error("Соединение не создано")
                    pc.setRemoteDescriptionAwait(
                        SessionDescription(
                            SessionDescription.Type.ANSWER,
                            sdp,
                        )
                    )
                    _state.update {
                        it.copy(call = it.call.copy(status = CallStatus.ACTIVE))
                    }
                } catch (e: Exception) {
                    abortCall(
                        "Не удалось применить answer: ${describe(e)}",
                        callId,
                    )
                }
            }

            "reject" -> {
                if (callId != activeCallId) return
                endCallLocally("Вызов отклонён")
            }

            "hangup" -> {
                if (callId != activeCallId) return
                endCallLocally("Вызов завершён")
            }
        }
    }

    private fun sendEnvelope(envelope: JSONObject): Boolean {
        val channel = dataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        val payload = envelope.toString().toByteArray(Charsets.UTF_8)
        return try {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(payload), false))
        } catch (e: Exception) {
            Log.w(TAG, "sendEnvelope", e)
            false
        }
    }

    private fun sendCall(
        action: String,
        callId: String,
        video: Boolean? = null,
        sdp: String? = null,
    ): Boolean {
        val envelope = JSONObject().apply {
            put("v", 1)
            put("type", "call")
            put("action", action)
            put("callId", callId)
            if (video != null) put("video", video)
            if (sdp != null) put("sdp", sdp)
        }
        return sendEnvelope(envelope)
    }

    private fun addMessage(message: ChatMessage) {
        _state.update { current ->
            current.copy(messages = current.messages + message)
        }
    }

    private fun updateStatus(status: String) {
        _state.update { it.copy(status = status) }
    }

    private fun fail(message: String, error: Throwable? = null) {
        Log.w(TAG, message, error)
        _state.update {
            it.copy(
                phase = P2pPhase.ERROR,
                connected = false,
                status = message,
                error = message,
            )
        }
    }

    private fun abortCall(
        message: String,
        callId: String?,
        sendReject: Boolean = false,
    ) {
        if (callId != null) {
            sendCall(if (sendReject) "reject" else "hangup", callId)
        }
        endCallLocally()
        _state.update {
            it.copy(
                status = message,
                error = message,
            )
        }
    }

    private fun endCallLocally(statusMessage: String? = null) {
        stopVideoCapture()
        localAudioTrack?.setEnabled(false)
        localVideoTrack?.setEnabled(false)
        restoreCallAudio()
        activeCallId = null
        activeCallVideo = false
        _state.update {
            it.copy(
                call = CallInfo(),
                status = statusMessage ?: it.status,
            )
        }
    }

    private fun releasePeerConnection() {
        val channel = dataChannel
        dataChannel = null
        if (channel != null) {
            try {
                channel.unregisterObserver()
            } catch (_: Exception) {
            }
            try {
                channel.close()
            } catch (_: Exception) {
            }
            try {
                channel.dispose()
            } catch (_: Exception) {
            }
        }
        val pc = peerConnection
        peerConnection = null
        if (pc != null) {
            try {
                pc.close()
            } catch (_: Exception) {
            }
            try {
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        iceGathering?.cancel()
        iceGathering = null
    }

    // ------------------------------------------------------------------
    // Локальные медиа
    // ------------------------------------------------------------------

    private fun ensureLocalMedia(video: Boolean) {
        val pc = peerConnection ?: error("Соединение не создано")
        val factory = WebRtcEnv.get(appContext)
        enterCallAudio(video)

        if (localAudioTrack == null) {
            val source = factory.createAudioSource(MediaConstraints())
            val track = factory.createAudioTrack("vsip-audio", source)
            localAudioSource = source
            localAudioTrack = track
            pc.addTrack(track, listOf("vsip"))
        }
        localAudioTrack?.setEnabled(!_state.value.call.micMuted)

        if (video) {
            ensureVideoTrack(pc, factory)
            localVideoTrack?.setEnabled(true)
            startVideoCapture()
            localVideoTrack?.let { track ->
                _state.update { it.copy(localVideoTrack = track) }
            }
        } else {
            localVideoTrack?.setEnabled(false)
            stopVideoCapture()
        }
    }

    private fun ensureVideoTrack(
        pc: PeerConnection,
        factory: PeerConnectionFactory,
    ) {
        if (localVideoTrack != null) return

        val enumerator: CameraEnumerator =
            if (Camera2Enumerator.isSupported(appContext)) {
                Camera2Enumerator(appContext)
            } else {
                Camera1Enumerator(false)
            }
        val names = enumerator.deviceNames
        val cameraName = names.firstOrNull { enumerator.isFrontFacing(it) }
            ?: names.firstOrNull()
            ?: error("Камера не найдена")
        val capturer = enumerator.createCapturer(cameraName, null)
            ?: error("Не удалось открыть камеру")
        val eglBase = WebRtcEnv.eglBase()
            ?: error("WebRTC не инициализирован")
        val source = factory.createVideoSource(false)
        val helper = SurfaceTextureHelper.create(
            "vsip-camera",
            eglBase.eglBaseContext,
        )
        capturer.initialize(helper, appContext, source.capturerObserver)
        val track = factory.createVideoTrack("vsip-video", source)
        pc.addTrack(track, listOf("vsip"))

        videoCapturer = capturer
        surfaceTextureHelper = helper
        videoSource = source
        localVideoTrack = track
        _state.update { it.copy(localVideoTrack = track) }
    }

    private fun startVideoCapture() {
        val capturer = videoCapturer ?: return
        if (videoCapturing) return
        try {
            capturer.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS)
            videoCapturing = true
        } catch (e: Exception) {
            Log.w(TAG, "startCapture", e)
        }
    }

    private fun stopVideoCapture() {
        val capturer = videoCapturer ?: return
        if (!videoCapturing) return
        try {
            capturer.stopCapture()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "stopCapture", e)
        }
        videoCapturing = false
    }

    private fun disposeLocalMedia() {
        stopVideoCapture()
        restoreCallAudio()
        try {
            localAudioTrack?.dispose()
        } catch (_: Exception) {
        }
        try {
            localAudioSource?.dispose()
        } catch (_: Exception) {
        }
        try {
            localVideoTrack?.dispose()
        } catch (_: Exception) {
        }
        try {
            videoSource?.dispose()
        } catch (_: Exception) {
        }
        try {
            videoCapturer?.dispose()
        } catch (_: Exception) {
        }
        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        localAudioTrack = null
        localAudioSource = null
        localVideoTrack = null
        videoSource = null
        videoCapturer = null
        surfaceTextureHelper = null
    }

    private fun enterCallAudio(video: Boolean) {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager ?: return
        try {
            if (!audioModeSaved) {
                savedAudioMode = am.mode
                savedSpeakerphone = am.isSpeakerphoneOn
                audioModeSaved = true
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = video
        } catch (e: Exception) {
            Log.w(TAG, "AudioManager", e)
        }
    }

    private fun restoreCallAudio() {
        if (!audioModeSaved) return
        val am = appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        if (am != null) {
            try {
                am.mode = savedAudioMode
                am.isSpeakerphoneOn = savedSpeakerphone
            } catch (e: Exception) {
                Log.w(TAG, "AudioManager restore", e)
            }
        }
        audioModeSaved = false
    }

    // ------------------------------------------------------------------
    // Наблюдатель PeerConnection
    // ------------------------------------------------------------------

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(
            newState: PeerConnection.SignalingState,
        ) = Unit

        override fun onIceConnectionChange(
            newState: PeerConnection.IceConnectionState,
        ) {
            if (closed) return
            when (newState) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    _state.update { current ->
                        if (current.connected) current
                        else current.copy(status = "ICE-соединение установлено")
                    }
                }
                PeerConnection.IceConnectionState.CHECKING -> {
                    _state.update { current ->
                        if (current.connected) current
                        else current.copy(status = "Проверка соединения…")
                    }
                }
                PeerConnection.IceConnectionState.FAILED -> {
                    val callStatus = _state.value.call.status
                    if (callStatus != CallStatus.IDLE) {
                        scope.launch {
                            if (!closed) {
                                endCallLocally("Соединение потеряно")
                            }
                        }
                    }
                    fail("Не удалось установить прямое соединение (NAT/STUN)")
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    _state.update { current ->
                        current.copy(status = "Связь прерывается…")
                    }
                }
                PeerConnection.IceConnectionState.CLOSED,
                PeerConnection.IceConnectionState.NEW -> Unit
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(
            newState: PeerConnection.IceGatheringState,
        ) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                iceGathering?.complete(Unit)
            }
        }

        override fun onIceCandidate(candidate: IceCandidate) = Unit

        override fun onIceCandidatesRemoved(
            candidates: Array<out IceCandidate>,
        ) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onDataChannel(channel: DataChannel) {
            if (!closed) {
                attachDataChannel(channel)
            }
        }

        override fun onRenegotiationNeeded() = Unit

        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track() ?: return
            if (track is VideoTrack) {
                _state.update { it.copy(remoteVideoTrack = track) }
            }
        }
    }

    // ------------------------------------------------------------------
    // SDP-операции как suspend-вызовы
    // ------------------------------------------------------------------

    private suspend fun PeerConnection.createOfferAwait(): SessionDescription =
        suspendCancellableCoroutine { continuation ->
            createOffer(object : EmptySdpObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    if (continuation.isActive) continuation.resume(sdp)
                }

                override fun onCreateFailure(error: String) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException(error)
                        )
                    }
                }
            }, MediaConstraints())
        }

    private suspend fun PeerConnection.createAnswerAwait(): SessionDescription =
        suspendCancellableCoroutine { continuation ->
            createAnswer(object : EmptySdpObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    if (continuation.isActive) continuation.resume(sdp)
                }

                override fun onCreateFailure(error: String) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException(error)
                        )
                    }
                }
            }, MediaConstraints())
        }

    private suspend fun PeerConnection.setLocalDescriptionAwait(
        description: SessionDescription,
    ) = suspendCancellableCoroutine { continuation ->
        setLocalDescription(object : EmptySdpObserver() {
            override fun onSetSuccess() {
                if (continuation.isActive) continuation.resume(Unit)
            }

            override fun onSetFailure(error: String) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        IllegalStateException(error)
                    )
                }
            }
        }, description)
    }

    private suspend fun PeerConnection.setRemoteDescriptionAwait(
        description: SessionDescription,
    ) = suspendCancellableCoroutine { continuation ->
        setRemoteDescription(object : EmptySdpObserver() {
            override fun onSetSuccess() {
                if (continuation.isActive) continuation.resume(Unit)
            }

            override fun onSetFailure(error: String) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        IllegalStateException(error)
                    )
                }
            }
        }, description)
    }

    private open class EmptySdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) = Unit
        override fun onSetFailure(error: String) = Unit
    }

    private fun describe(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() }
            ?: error.javaClass.simpleName

    private companion object {
        const val TAG = "P2pSession"
        const val ICE_GATHERING_TIMEOUT_MS = 8_000L
        const val MAX_CHAT_LENGTH = 8_000
        const val VIDEO_WIDTH = 640
        const val VIDEO_HEIGHT = 480
        const val VIDEO_FPS = 30
    }
}
