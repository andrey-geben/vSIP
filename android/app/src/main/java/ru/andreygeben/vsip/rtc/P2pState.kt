package ru.andreygeben.vsip.rtc

import org.webrtc.VideoTrack

enum class P2pMode { OFFER, JOIN }

enum class P2pPhase {
    IDLE,
    CREATING_OFFER,
    WAITING_ANSWER,
    ACCEPTING_OFFER,
    ANSWER_READY,
    CONNECTING,
    CONNECTED,
    CLOSED,
    ERROR,
}

enum class CallStatus { IDLE, OUTGOING, INCOMING, NEGOTIATING, ACTIVE }

data class CallInfo(
    val status: CallStatus = CallStatus.IDLE,
    val video: Boolean = false,
    val micMuted: Boolean = false,
    val videoEnabled: Boolean = true,
)

data class ChatMessage(
    val id: String,
    val text: String,
    val fromMe: Boolean,
    val timestampMs: Long,
)

data class P2pState(
    val phase: P2pPhase = P2pPhase.IDLE,
    val status: String = "Готово",
    val localCode: String? = null,
    val codeIsAnswer: Boolean = false,
    val peerName: String? = null,
    val safetyCode: String? = null,
    val connected: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
    val call: CallInfo = CallInfo(),
    val localVideoTrack: VideoTrack? = null,
    val remoteVideoTrack: VideoTrack? = null,
)
