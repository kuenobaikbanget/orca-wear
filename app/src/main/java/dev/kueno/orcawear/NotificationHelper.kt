package dev.kueno.orcawear

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import dev.kueno.orcawear.model.BotConfig
import dev.kueno.orcawear.model.ChatAction
import dev.kueno.orcawear.model.ChatMessage

object NotificationHelper {

    const val CHANNEL_LISTENER_ID = "orca_wear_listener"
    const val CHANNEL_REPLIES_ID = "orca_wear_replies"
    const val LISTENER_NOTIFICATION_ID = 4201
    const val EXTRA_BOT_ID = MainActivity.EXTRA_BOT_ID
    const val REMOTE_INPUT_KEY = "orca_wear_direct_reply"
    const val ACTION_TRIGGER_MESSAGE_ACTION = "dev.kueno.orcawear.action.TRIGGER_MESSAGE_ACTION"
    const val EXTRA_MESSAGE_ID = "extra_message_id"
    const val EXTRA_ACTION_ID = "extra_action_id"
    const val EXTRA_ACTION_LABEL = "extra_action_label"
    const val EXTRA_ACTION_PAYLOAD = "extra_action_payload"
    const val MAX_NOTIFICATION_ACTIONS = 2

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        if (manager.getNotificationChannel(CHANNEL_LISTENER_ID) == null) {
            val listenerChannel = NotificationChannel(
                CHANNEL_LISTENER_ID,
                "Orca Listener",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Status koneksi latar belakang Orca Wear"
                setShowBadge(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(listenerChannel)
        }

        if (manager.getNotificationChannel(CHANNEL_REPLIES_ID) == null) {
            val repliesChannel = NotificationChannel(
                CHANNEL_REPLIES_ID,
                "Balasan Bot",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Balasan masuk dari bot Orca"
            }
            manager.createNotificationChannel(repliesChannel)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun buildListenerNotification(context: Context): Notification {
        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_LISTENER_ID)
            .setSmallIcon(R.drawable.ic_notification_orca)
            .setContentTitle("Orca Wear")
            .setContentText("Mendengarkan balasan bot…")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .build()
    }

    fun postReplyNotification(context: Context, bot: BotConfig, message: ChatMessage) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)
        val notification = buildReplyNotification(context, bot, message)
        runCatching {
            NotificationManagerCompat.from(context).notify(replyNotificationId(bot.id), notification)
        }
    }

    /**
     * Notification preview line for an incoming message. Image-only messages have
     * blank text, so they fall back to a friendly label instead of an empty preview.
     */
    internal fun previewText(message: ChatMessage): String {
        val text = message.text.trim()
        val body = when {
            text.isNotEmpty() -> text
            message.imageUrl != null -> "📷 Gambar"
            else -> "📎 ${message.attachmentName ?: "Lampiran"}"
        }
        val sender = message.senderName?.trim().orEmpty()
        return if (sender.isNotEmpty()) "$sender: $body" else body
    }

    fun cancelReplyNotification(context: Context, botId: String) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(replyNotificationId(botId))
        }
    }

    private fun buildReplyNotification(context: Context, bot: BotConfig, message: ChatMessage): Notification {
        val text = previewText(message)
        val requestCode = bot.id.hashCode()
        val openIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_BOT_ID, bot.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val replyIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, NotificationReplyReceiver::class.java).putExtra(EXTRA_BOT_ID, bot.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(REMOTE_INPUT_KEY)
            .setLabel("Balas ${bot.name}…")
            .build()
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_check,
            "Balas",
            replyIntent
        ).addRemoteInput(remoteInput).build()

        val builder = NotificationCompat.Builder(context, CHANNEL_REPLIES_ID)
            .setSmallIcon(R.drawable.ic_notification_orca)
            .setContentTitle(bot.name)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openIntent)

        // One-tap action buttons (Allow / Deny / choices) BEFORE the Balas reply
        // action — only while the message is still unresolved.
        if (message.resolvedActionId == null) {
            message.actions.take(MAX_NOTIFICATION_ACTIONS).forEachIndexed { index, action ->
                builder.addAction(buildMessageAction(context, bot, message, action, index))
            }
        }
        builder.addAction(replyAction)
        return builder.build()
    }

    /**
     * One-tap notification button for a [ChatAction]:
     * a broadcast to [NotificationReplyReceiver] with action
     * [ACTION_TRIGGER_MESSAGE_ACTION]. Each button gets a unique request code so
     * Android never collapses distinct PendingIntents into one.
     */
    private fun buildMessageAction(
        context: Context,
        bot: BotConfig,
        message: ChatMessage,
        action: ChatAction,
        index: Int
    ): NotificationCompat.Action {
        val requestCode = (bot.id.hashCode() * 131) + (message.id.hashCode() * 17) + index
        val intent = Intent(context, NotificationReplyReceiver::class.java)
            .setAction(ACTION_TRIGGER_MESSAGE_ACTION)
            .putExtra(EXTRA_BOT_ID, bot.id)
            .putExtra(EXTRA_MESSAGE_ID, message.id)
            .putExtra(EXTRA_ACTION_ID, action.id)
            .putExtra(EXTRA_ACTION_LABEL, action.label)
            .putExtra(EXTRA_ACTION_PAYLOAD, action.payload)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action.Builder(
            R.drawable.ic_check,
            action.label,
            pendingIntent
        ).build()
    }

    private fun replyNotificationId(botId: String): Int {
        return 4300 + (botId.hashCode() and 0x7FFFFFFF) % 1000
    }
}
