package dev.kueno.orcawear

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.kueno.orcawear.model.BackgroundNotifyMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the single ntfy stream alive while MainActivity is
 * in the background. It observes [ChatRepository.state] so Smart Window expiry,
 * mode changes and outgoing messages (which refresh the 15-minute window) are
 * handled without extra IPC.
 */
class NtfyListenerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var stateJob: Job? = null
    private var expiryJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repository = (application as OrcaWearApplication).chatRepository

        // Always promote to foreground first: Wear OS 5 (targetSdk 35) throws
        // ForegroundServiceDidNotStartInTimeException when stopSelf() runs before
        // startForeground() was called (e.g. quick onStop -> onStart around voice input).
        try {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.LISTENER_NOTIFICATION_ID,
                NotificationHelper.buildListenerNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (repository.state.value.isAppInForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        repository.startServiceStream()
        observeRepositoryState(repository)
        return START_STICKY
    }

    private fun observeRepositoryState(repository: ChatRepository) {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            repository.state
                .map { state ->
                    WindowKey(
                        lastOutgoingAtMs = state.lastOutgoingAtMs,
                        mode = state.settings.backgroundNotifyMode,
                        inForeground = state.isAppInForeground,
                        topicBlank = state.config.ntfyTopic.isBlank()
                    )
                }
                .distinctUntilChanged()
                .collect { key ->
                    when {
                        key.inForeground || key.topicBlank || key.mode == BackgroundNotifyMode.OFF -> {
                            stopSelf()
                        }

                        key.mode == BackgroundNotifyMode.SMART_WINDOW -> {
                            scheduleSmartWindowExpiry(repository)
                        }

                        else -> {
                            expiryJob?.cancel()
                            expiryJob = null
                        }
                    }
                }
        }
    }

    private fun scheduleSmartWindowExpiry(repository: ChatRepository) {
        expiryJob?.cancel()
        val remaining = repository.smartWindowRemainingMs()
        if (remaining <= 0L) {
            stopSelf()
            return
        }
        expiryJob = serviceScope.launch {
            delay(remaining)
            stopSelf()
        }
    }

    override fun onDestroy() {
        stateJob?.cancel()
        expiryJob?.cancel()
        serviceScope.cancel()
        (application as? OrcaWearApplication)?.chatRepository?.onListenerServiceDestroyed()
        super.onDestroy()
    }

    private data class WindowKey(
        val lastOutgoingAtMs: Long,
        val mode: BackgroundNotifyMode,
        val inForeground: Boolean,
        val topicBlank: Boolean
    )

    companion object {
        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, NtfyListenerService::class.java)
                )
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, NtfyListenerService::class.java))
            }
        }
    }
}
