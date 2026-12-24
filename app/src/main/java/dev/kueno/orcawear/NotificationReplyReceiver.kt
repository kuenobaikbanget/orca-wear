package dev.kueno.orcawear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * Handles Wear OS Direct Reply actions from reply notifications. The typed/spoken
 * reply is dispatched through the shared [ChatRepository], which also refreshes
 * the 15-minute Smart Window.
 */
class NotificationReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val botId = intent.getStringExtra(NotificationHelper.EXTRA_BOT_ID) ?: return
        val results = RemoteInput.getResultsFromIntent(intent)
        val text = results?.getCharSequence(NotificationHelper.REMOTE_INPUT_KEY)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return

        val app = context.applicationContext as? OrcaWearApplication ?: return
        app.chatRepository.sendDirectReply(botId, text)
        // Dismiss the notification so the Wear OS Direct Reply UI stops spinning.
        NotificationHelper.cancelReplyNotification(context, botId)
    }
}
