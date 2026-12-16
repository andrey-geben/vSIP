package ru.andreygeben.vsip.sip

import java.util.concurrent.ConcurrentHashMap

/**
 * Отмечает звонки, по которым пользователь уже нажал «Ответить»,
 * «Отклонить» или «Завершить», чтобы не показывать их как пропущенные.
 */
object SipUserActions {
    private val handled = ConcurrentHashMap.newKeySet<Int>()

    fun markHandled(callId: Int) {
        handled.add(callId)
    }

    fun consumeHandled(callId: Int): Boolean = handled.remove(callId)

    fun clear() {
        handled.clear()
    }
}
