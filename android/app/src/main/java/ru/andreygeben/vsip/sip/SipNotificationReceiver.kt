package ru.andreygeben.vsip.sip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

/**
 * Кнопки действий в уведомлении SIP-звонка.
 */
class SipNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val accountId = intent.getStringExtra(SipNotifications.EXTRA_ACCOUNT_ID)
            ?: return
        val callId = intent.getIntExtra(SipNotifications.EXTRA_CALL_ID, -1)
        if (callId < 0) return

        when (intent.action) {
            SipNotifications.ACTION_ANSWER -> {
                SipBackgroundService.acceptCall(context, accountId, callId)
                NotificationManagerCompat.from(context).cancel(
                    SipNotifications.CALL_NOTIFICATION_ID
                )
            }
            SipNotifications.ACTION_DECLINE -> {
                SipBackgroundService.declineCall(context, accountId, callId)
                NotificationManagerCompat.from(context).cancel(
                    SipNotifications.CALL_NOTIFICATION_ID
                )
            }
            SipNotifications.ACTION_HANGUP -> {
                SipBackgroundService.hangUpCall(context, accountId, callId)
                NotificationManagerCompat.from(context).cancel(
                    SipNotifications.CALL_NOTIFICATION_ID
                )
            }
        }
    }
}
