package dev.kueno.orcawear.complication

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import dev.kueno.orcawear.MainActivity
import dev.kueno.orcawear.OrcaWearApplication
import dev.kueno.orcawear.R
import dev.kueno.orcawear.data.ChatStore
import dev.kueno.orcawear.data.ConfigLoader
import java.io.File

/**
 * Watch-face complication data source for Orca: SHORT_TEXT (unread count / "!"),
 * RANGED_VALUE (unread gauge), MONOCHROMATIC_IMAGE and SMALL_IMAGE (Orca icon).
 *
 * Updates are push/event-driven (METADATA_KEY_UPDATE_PERIOD_SECONDS = 0 in the
 * manifest) — callers poke [ComplicationUpdater.requestUpdate] whenever unread
 * or attention state changes, so there is zero periodic background battery drain.
 */
class OrcaWearComplicationService : SuspendingComplicationDataSourceService() {

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val summary = loadSummary()
        return buildComplicationData(request.complicationType, summary)
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData {
        // Watch-face picker preview: a plausible "2 unread from one bot" state.
        val preview = ComplicationSummary(
            totalUnread = 2,
            attentionBotCount = 1,
            targetBotId = null,
            targetBotName = "Orca"
        )
        return buildComplicationData(type, preview, includeTapAction = false)
            ?: buildComplicationData(ComplicationType.SHORT_TEXT, preview, includeTapAction = false)!!
    }

    /**
     * Reads the current config + persisted unread counts & pending attention bot ids
     * and folds them into a [ComplicationSummary].
     */
    internal fun loadSummary(): ComplicationSummary {
        val context = applicationContext
        val bots = ConfigLoader.load(context).config.bots
        val store = (context as? OrcaWearApplication)?.chatRepository?.store
            ?: ChatStore(File(context.filesDir, ChatStore.STORE_FILENAME))
        val unreadCountsByBot = store.getUnreadCounts()
        val attentionBotIds = store.getPendingAttentionBotIds()
        return ComplicationStateFormatter.summarize(bots, unreadCountsByBot, attentionBotIds)
    }

    private fun buildComplicationData(
        type: ComplicationType,
        summary: ComplicationSummary,
        includeTapAction: Boolean = true
    ): ComplicationData? {
        val tapAction = if (includeTapAction) buildTapAction(summary) else null
        val contentDescription = PlainComplicationText.Builder(
            ComplicationStateFormatter.contentDescription(summary)
        ).build()
        val shortText = PlainComplicationText.Builder(
            ComplicationStateFormatter.shortText(summary)
        ).build()
        val shortTitle = PlainComplicationText.Builder(
            ComplicationStateFormatter.shortTitle(summary)
        ).build()
        val orcaIcon = Icon.createWithResource(this, R.drawable.ic_notification_orca)
        val monochromaticImage = MonochromaticImage.Builder(orcaIcon).build()
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                shortText,
                contentDescription
            )
                .setTitle(shortTitle)
                .setMonochromaticImage(monochromaticImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                ComplicationStateFormatter.rangedValue(summary),
                ComplicationStateFormatter.RANGED_MIN,
                ComplicationStateFormatter.RANGED_MAX,
                contentDescription
            )
                .setText(shortText)
                .setTitle(shortTitle)
                .setMonochromaticImage(monochromaticImage)
                .setTapAction(tapAction)
                .build()

            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(
                monochromaticImage,
                contentDescription
            )
                .setTapAction(tapAction)
                .build()

            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                SmallImage.Builder(orcaIcon, SmallImageType.ICON).build(),
                contentDescription
            )
                .setTapAction(tapAction)
                .build()

            else -> null
        }
    }

    /**
     * Tap opens MainActivity on the target bot's thread. EXTRA_START_VOICE is
     * always false from the watch face: when there is anything to read the user
     * reads first, and when idle the thread simply opens (no voice overlay).
     */
    private fun buildTapAction(summary: ComplicationSummary): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            summary.targetBotId?.let { putExtra(MainActivity.EXTRA_BOT_ID, it) }
            putExtra(MainActivity.EXTRA_START_VOICE, false)
        }
        return PendingIntent.getActivity(
            this,
            TAP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private companion object {
        const val TAP_REQUEST_CODE = 1
    }
}
