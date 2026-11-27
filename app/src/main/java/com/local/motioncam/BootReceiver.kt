package com.local.motioncam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * 开机后恢复监控。系统不允许后台直接打开相机，所以先把 App 界面拉起来再由界面启动监控服务：
 * 有"显示在其他应用上层"权限时直接打开；没有时发一条通知，点一下即可恢复。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Settings(context).autoStartOnBoot) return
        relaunchOrNotify(context)
    }

    companion object {
        fun relaunchOrNotify(context: Context) {
            val canLaunch = Build.VERSION.SDK_INT < 29 || android.provider.Settings.canDrawOverlays(context)
            if (canLaunch) {
                try {
                    App.relaunchIntent(context).send()
                    return
                } catch (_: Exception) {
                }
            }
            val n = NotificationCompat.Builder(context, App.CH_WARN)
                .setSmallIcon(R.drawable.ic_videocam)
                .setContentTitle(context.getString(R.string.recover_title))
                .setContentText(context.getString(R.string.recover_text))
                .setContentIntent(App.relaunchIntent(context))
                .setAutoCancel(true)
                .build()
            try {
                NotificationManagerCompat.from(context).notify(NOTIFY_RECOVER, n)
            } catch (_: SecurityException) {
            }
        }

        const val NOTIFY_RECOVER = 3
    }
}
