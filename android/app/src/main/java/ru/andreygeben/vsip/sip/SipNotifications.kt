package ru.andreygeben.vsip.sip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import ru.andreygeben.vsip.MainActivity
import ru.andreygeben.vsip.R

/**
 * Каналы и уведомления SIP-режима. Постоянное уведомление принадлежит
 * foreground service, а звонок и пропущенный звонок показываются отдельно.
 */
object SipNotifications {
    const val CHANNEL_SERVICE = "vsip_sip_service"
    const val CHANNEL_CALLS = "vsip_sip_calls"
    const val CHANNEL_MISSED = "vsip_sip_missed"

    const val SERVICE_NOTIFICATION_ID = 4101
    const val CALL_NOTIFICATION_ID = 4102
    const val MISSED_NOTIFICATION_ID = 4103

    const val ACTION_ANSWER = "ru.andreygeben.vsip.sip.action.ANSWER"
    const val ACTION_DECLINE = "ru.andreygeben.vsip.sip.action.DECLINE"
    const val ACTION_HANGUP = "ru.andreygeben.vsip.sip.action.HANGUP"
    const val EXTRA_ACCOUNT_ID = "accountId"
    const val EXTRA_CALL_ID = "callId"
    const val EXTRA_MISSED_PEER = "missedPeer"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "SIP-режим",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Постоянная регистрация на FreePBX и статус SIP"
            setSound(null, null)
            enableVibration(false)
        }
        val callChannel = NotificationChannel(
            CHANNEL_CALLS,
            "SIP-звонки",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Входящие и активные SIP-звонки"
            // Звук входящего вызова воспроизводит сервис, чтобы его можно
            // было зациклить до ответа.
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val missedChannel = NotificationChannel(
            CHANNEL_MISSED,
            "Пропущенные SIP-звонки",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Уведомления о пропущенных SIP-звонках"
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannels(
            listOf(serviceChannel, callChannel, missedChannel)
        )
    }

    fun serviceNotification(context: Context, state: SipState): Notification =
        NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_sip)
            .setContentTitle("vSIP SIP")
            .setContentText(state.statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(state.statusText))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(
                NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
            )
            .setContentIntent(openAppIntent(context))
            .build()

    fun callNotification(
        context: Context,
        call: SipCallState,
    ): Notification {
        val title = when {
            call.incoming && call.phase == SipCallPhase.INCOMING -> "Входящий звонок"
            call.incoming -> "SIP-звонок"
            call.phase == SipCallPhase.OUTGOING -> "Исходящий звонок"
            call.phase == SipCallPhase.ACTIVE -> "Разговор"
            else -> "Соединение…"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_stat_sip)
            .setContentTitle(title)
            .setContentText(call.peer)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openAppIntent(context))

        if (call.incoming && call.phase == SipCallPhase.INCOMING) {
            builder.addAction(
                R.drawable.ic_stat_sip,
                "Ответить",
                callActionIntent(context, ACTION_ANSWER, call),
            )
            builder.addAction(
                R.drawable.ic_stat_sip,
                "Отклонить",
                callActionIntent(context, ACTION_DECLINE, call),
            )
        } else {
            builder.addAction(
                R.drawable.ic_stat_sip,
                "Завершить",
                callActionIntent(context, ACTION_HANGUP, call),
            )
        }
        return builder.build()
    }

    fun missedNotification(
        context: Context,
        peer: String,
    ): Notification =
        NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_stat_sip)
            .setContentTitle("Пропущенный звонок")
            .setContentText("$peer — звонок обрабатывается АТС")
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context))
            .build()

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun callActionIntent(
        context: Context,
        action: String,
        call: SipCallState,
    ): PendingIntent {
        val intent = Intent(context, SipNotificationReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_ACCOUNT_ID, call.accountId)
            putExtra(EXTRA_CALL_ID, call.callId)
        }
        return PendingIntent.getBroadcast(
            context,
            action.hashCode() * 31 + call.callId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
