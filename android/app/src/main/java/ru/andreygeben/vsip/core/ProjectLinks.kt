package ru.andreygeben.vsip.core

/**
 * Публичные ссылки проекта.
 *
 * Используются только как текст в приглашениях и README. Само приложение
 * не обращается к этим адресам: установка APK остаётся действием пользователя.
 */
object ProjectLinks {
    const val REPOSITORY_URL = "https://github.com/andrey-geben/vSIP"
    const val RELEASES_URL = "$REPOSITORY_URL/releases/latest"

    /**
     * Прямая ссылка на APK из последнего релиза GitHub.
     * Имя файла должно оставаться одинаковым в каждом релизе.
     */
    const val APK_DOWNLOAD_URL = "$RELEASES_URL/download/VSipClient-android.apk"
}
