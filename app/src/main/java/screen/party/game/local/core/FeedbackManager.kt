package screen.party.game.local.core

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Offline lightweight tactile + synthesized tone feedback (no external audio assets).
 */
class FeedbackManager(context: Context) {
    private val appContext = context.applicationContext
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private var toneGenerator: ToneGenerator? = runCatching {
        ToneGenerator(AudioManager.STREAM_MUSIC, 55)
    }.getOrNull()

    fun tapSuccess(sound: Boolean, vibration: Boolean) {
        if (vibration) vibrateMs(35L)
        if (sound) playTone(ToneGenerator.TONE_PROP_ACK, 85)
    }

    fun tapError(sound: Boolean, vibration: Boolean) {
        if (vibration) vibrateMs(110L)
        if (sound) playTone(ToneGenerator.TONE_PROP_NACK, 130)
    }

    fun subtleTick(sound: Boolean, vibration: Boolean) {
        if (vibration) vibrateMs(18L)
        if (sound) playTone(ToneGenerator.TONE_PROP_BEEP, 50)
    }

    fun victory(sound: Boolean, vibration: Boolean) {
        if (vibration) vibrateMs(180L)
        if (sound) playTone(ToneGenerator.TONE_PROP_BEEP2, 220)
    }

    private fun vibrateMs(ms: Long) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(ms)
            }
        }
    }

    private fun playTone(type: Int, durationMs: Int) {
        runCatching { toneGenerator?.startTone(type, durationMs) }
    }

    fun release() {
        runCatching { toneGenerator?.release() }
        toneGenerator = null
    }
}
