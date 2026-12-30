package dev.kueno.orcawear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles Wear OS Direct Reply actions from reply notifications. The typed/spoken
 * reply is dispatched through the shared [ChatRepository], which also refreshes
 * the 15-minute Smart Window.
 *
 * Uses [goAsync] so the broadcast process is kept alive until the webhook HTTP POST
 * completes — without it the system could freeze/kill the process mid-send on
 * Wear OS. [pendingResult.finish] is always called in a finally block, bounded by
 * [DIRECT_REPLY_TIMEOUT_MS] so the broadcast can never ANR.
 */
class NotificationReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // One-tap action button (Allow / Deny / choice) on a reply notification:
        // resolve the action on the message and dispatch its payload to the webhook.
        if (intent.action == NotificationHelper.ACTION_TRIGGER_MESSAGE_ACTION) {
            handleTriggerMessageAction(context, intent)
            return
        }

        val botId = intent.getStringExtra(NotificationHelper.EXTRA_BOT_ID) ?: return
        val results = RemoteInput.getResultsFromIntent(intent)
        val text = results?.getCharSequence(NotificationHelper.REMOTE_INPUT_KEY)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return

        // Dismiss the notification so the Wear OS Direct Reply UI stops spinning.
        NotificationHelper.cancelReplyNotification(context, botId)

        val app = context.applicationContext as? OrcaWearApplication ?: return
        val pendingResult = goAsync()
        receiverScope.launch {
            // join() is cancellation-aware, so the timeout below bounds the wait
            // even when the underlying blocking HTTP call outlives it.
            val sendJob = launch { app.chatRepository.sendDirectReplyAndAwait(botId, text) }
            try {
                withTimeoutOrNull(DIRECT_REPLY_TIMEOUT_MS) { sendJob.join() }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleTriggerMessageAction(context: Context, intent: Intent) {
        val botId = intent.getStringExtra(NotificationHelper.EXTRA_BOT_ID) ?: return
        val messageId = intent.getStringExtra(NotificationHelper.EXTRA_MESSAGE_ID) ?: return
        val actionId = intent.getStringExtra(NotificationHelper.EXTRA_ACTION_ID) ?: return
        val label = intent.getStringExtra(NotificationHelper.EXTRA_ACTION_LABEL).orEmpty()
        val payload = intent.getStringExtra(NotificationHelper.EXTRA_ACTION_PAYLOAD).orEmpty()

        // Dismiss the notification so the one-tap button cannot fire twice.
        NotificationHelper.cancelReplyNotification(context, botId)

        val app = context.applicationContext as? OrcaWearApplication ?: return
        val pendingResult = goAsync()
        receiverScope.launch {
            val actionJob = launch {
                app.chatRepository.triggerMessageActionAndAwait(
                    botId = botId,
                    messageId = messageId,
                    actionId = actionId,
                    label = label,
                    payload = payload
                )
            }
            try {
                withTimeoutOrNull(DIRECT_REPLY_TIMEOUT_MS) { actionJob.join() }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private companion object {
        const val DIRECT_REPLY_TIMEOUT_MS = 15_000L
        val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
