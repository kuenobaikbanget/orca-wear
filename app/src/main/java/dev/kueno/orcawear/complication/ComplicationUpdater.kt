package dev.kueno.orcawear.complication

import android.content.ComponentName
import android.content.Context
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester

/**
 * Pushes complication refreshes to Wear OS. Call after any unread/attention
 * state change so active watch faces re-render immediately (the provider runs
 * with update period 0 — purely event-driven). Failures (e.g. no watch face
 * bound on the other side) are swallowed: a stale complication is not fatal.
 */
object ComplicationUpdater {

    fun requestUpdate(context: Context) {
        runCatching {
            ComplicationDataSourceUpdateRequester
                .create(context, ComponentName(context, OrcaWearComplicationService::class.java))
                .requestUpdateAll()
        }
    }
}
