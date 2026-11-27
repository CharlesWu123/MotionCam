package com.local.motioncam

import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 检测到移动时的本地提醒：振动、提示音、通知，30 秒内不重复 */
class Alerts(private val context: Context, private val settings: Settings) {

    private var lastAlertAt = 0L

    fun onEvent() {
        val now = SystemClock.elapsedRealtime()
        if (lastAlertAt != 0L && now - lastAlertAt < COOLDOWN_MS) return
        lastAlertAt = now
        if (settings.alertVibrate) vibrate()
        if (settings.alertSound) playSound()
        if (settings.alertNotify) notifyEvent()
    }

    private fun vibrate() {
        @Suppress("DEPRECATION")
        val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        val pattern = longArrayOf(0, 400, 200, 400)
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        else @Suppress("DEPRECATION") v.vibrate(pattern, -1)
    }

    private fun playSound() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(context, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 28) {
                    audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
                }
                play()
            }
        } catch (_: Exception) {
        }
    }

    private fun notifyEvent() {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val n = NotificationCompat.Builder(context, App.CH_ALERT)
            .setSmallIcon(R.drawable.ic_videocam)
            .setContentTitle(context.getString(R.string.alert_title))
            .setContentText(context.getString(R.string.alert_text_fmt, time))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(App.relaunchIntent(context))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFY_ALERT, n)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        private const val COOLDOWN_MS = 30_000L
        private const val NOTIFY_ALERT = 2
    }
}
