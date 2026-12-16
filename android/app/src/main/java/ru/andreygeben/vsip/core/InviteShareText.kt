package ru.andreygeben.vsip.core

/**
 * Текст для системного share-меню MAX/Telegram.
 *
 * Приглашение отправляется двумя отдельными сообщениями: сначала короткий
 * вызов «Выходи на связь vSip», затем только технический код. Никаких ссылок на
 * сайт или APK в сообщениях нет. Ответ (answer) отправляется одним сообщением
 * с кодом.
 */
object InviteShareText {
    const val CALL_TO_CONNECT = "Выходи на связь vSip"

    fun forSharing(code: String): String = code.trim()
}
