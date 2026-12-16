package ru.andreygeben.vsip.core

/**
 * Готовит текст сообщения для отправки через системный share-шелл.
 *
 * Приглашение (offer) отправляется вместе со ссылкой на последний APK,
 * чтобы у получателя без vSIP был путь установки. Ответ (answer) идёт
 * только с кодом: у пригласившей стороны приложение уже есть.
 *
 * Сам код остаётся обычным текстом перед подсказкой; SignalingCodec умеет
 * выделить его из полного сообщения, поэтому получатель может вставить
 * в поле ввода всё сообщение целиком.
 */
object InviteShareText {
    fun forSharing(code: String, includeDownloadLink: Boolean): String =
        buildString {
            appendLine(code.trim())
            appendLine()
            if (includeDownloadLink) {
                appendLine(
                    "Это приглашение в vSIP. Установите приложение и вставьте " +
                        "это сообщение целиком в поле «Код-приглашение»."
                )
                appendLine("Скачать vSIP: ${ProjectLinks.APK_DOWNLOAD_URL}")
            } else {
                append(
                    "Это ответ vSIP. Отправьте это сообщение целиком пригласившему."
                )
            }
        }
}
