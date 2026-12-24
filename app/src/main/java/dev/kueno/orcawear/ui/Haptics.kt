package dev.kueno.orcawear.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

enum class HapticCue {
    SENT,
    RECEIVED,
    ERROR,
    TAP
}

class HapticFeedbackHelper(private val context: Context) {
    fun play(cue: HapticCue) {
        val vibrator = resolveVibrator() ?: return
        if (!vibrator.hasVibrator()) return

        runCatching {
            val effect = when (cue) {
                HapticCue.SENT -> VibrationEffect.createOneShot(24L, 165)
                HapticCue.RECEIVED -> VibrationEffect.createOneShot(18L, 120)
                HapticCue.TAP -> VibrationEffect.createOneShot(12L, 100)
                HapticCue.ERROR -> VibrationEffect.createWaveform(
                    longArrayOf(0L, 35L, 55L, 55L),
                    intArrayOf(0, 210, 0, 230),
                    -1
                )
            }
            vibrator.vibrate(effect)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }
}
