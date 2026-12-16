package ru.andreygeben.vsip.sip

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class SipRegistration { OFF, STARTING, REGISTERED, ERROR }

enum class SipCallPhase { INCOMING, OUTGOING, CONNECTING, ACTIVE }

data class SipCallState(
    val callId: Int,
    val accountId: String,
    val peer: String,
    val incoming: Boolean,
    val video: Boolean = false,
    val phase: SipCallPhase = SipCallPhase.INCOMING,
)

data class SipState(
    val running: Boolean = false,
    val registration: SipRegistration = SipRegistration.OFF,
    val statusText: String = "SIP-режим отключён",
    val accountId: String? = null,
    val call: SipCallState? = null,
    val lastMissed: String? = null,
    val error: String? = null,
)

/**
 * Общее состояние SIP-режима для foreground service, уведомлений и UI.
 * Заполняется сервисом; UI только читает.
 */
object SipRuntime {
    private val _state = MutableStateFlow(SipState())
    val state: StateFlow<SipState> = _state.asStateFlow()

    internal fun update(transform: (SipState) -> SipState) {
        _state.update(transform)
    }

    fun clearMissed() {
        _state.update { it.copy(lastMissed = null) }
    }

    fun reset() {
        _state.value = SipState()
    }
}
