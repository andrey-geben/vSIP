package ru.andreygeben.vsip.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Прямая отправка сообщения с приглашением через установленный
 * мессенджер. Серверов и API-токенов не требуется: используется обычный
 * ACTION_SEND, а если мессенджер не установлен — системное меню «Поделиться».
 *
 * Порядок целей: MAX, ВК, Telegram.
 */
object ShareTargets {
    data class Target(
        val label: String,
        val packages: List<String>,
    )

    val MAX = Target("MAX", listOf("ru.oneme.app"))

    val VK = Target(
        "ВК",
        listOf(
            "com.vk.im",
            "com.vkontakte.android",
        ),
    )

    val TELEGRAM = Target(
        "Telegram",
        listOf(
            "org.telegram.messenger",
            "org.thunderdog.challegram",
        ),
    )

    val PRIORITY: List<Target> = listOf(MAX, VK, TELEGRAM)

    fun share(
        context: Context,
        target: Target,
        subject: String,
        message: String,
    ) {
        val base = shareIntent(subject, message)
        for (packageName in target.packages) {
            val explicit = Intent(base).setPackage(packageName)
            if (start(context, explicit)) return
        }
        Toast.makeText(
            context,
            "${target.label} не установлен — открываю системное меню",
            Toast.LENGTH_SHORT,
        ).show()
        shareViaChooser(context, base, subject)
    }

    fun shareAny(context: Context, subject: String, message: String) {
        shareViaChooser(context, shareIntent(subject, message), subject)
    }

    private fun shareViaChooser(
        context: Context,
        intent: Intent,
        subject: String,
    ) {
        val chooser = Intent.createChooser(intent, subject)
        if (context !is Activity) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
        }
    }

    private fun start(context: Context, intent: Intent): Boolean {
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun shareIntent(subject: String, message: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, message)
        }
}
