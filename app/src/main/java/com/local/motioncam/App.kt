package com.local.motioncam

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock

class App : Application() {

    /** 应用锁：进入后台超过 LOCK_GRACE_MS 后再回来需要重新输入 PIN */
    var unlocked = false
    private var startedActivities = 0
    private var backgroundSince = 0L

    override fun onCreate() {
        super.onCreate()
        createChannels()
        installCrashRecovery()
        registerActivityLifecycleCallbacks(lockTracker)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CH_SERVICE, getString(R.string.channel_service), NotificationManager.IMPORTANCE_LOW
        ))
        nm.createNotificationChannel(NotificationChannel(
            CH_ALERT, getString(R.string.channel_alert), NotificationManager.IMPORTANCE_HIGH
        ).apply { setSound(null, null); enableVibration(false) })
        nm.createNotificationChannel(NotificationChannel(
            CH_WARN, getString(R.string.channel_warn), NotificationManager.IMPORTANCE_DEFAULT
        ))
    }

    /** 崩溃后 3 秒自动重新打开 App 并恢复监控（需要"显示在其他应用上层"权限才能从后台拉起） */
    private fun installCrashRecovery() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                RunLog.add(this, RunLog.Kind.CRASH, "${e.javaClass.simpleName}: ${e.message ?: ""}".take(300))
                val s = Settings(this)
                if (s.autoRecover && s.armed) scheduleRelaunch(this, 3000)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, e)
        }
    }

    private val lockTracker = object : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (startedActivities++ == 0 && backgroundSince > 0 &&
                SystemClock.elapsedRealtime() - backgroundSince > LOCK_GRACE_MS
            ) unlocked = false
            if (activity !is LockActivity && !unlocked && Settings(this@App).pinHash != null) {
                activity.startActivity(Intent(activity, LockActivity::class.java))
            }
        }

        override fun onActivityStopped(activity: Activity) {
            if (--startedActivities == 0) backgroundSince = SystemClock.elapsedRealtime()
        }

        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }

    companion object {
        const val CH_SERVICE = "service"
        const val CH_ALERT = "alert"
        const val CH_WARN = "warn"
        const val EXTRA_AUTO_START = "auto_start"
        private const val LOCK_GRACE_MS = 60_000L

        fun relaunchIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_AUTO_START, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun scheduleRelaunch(context: Context, delayMs: Long) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, relaunchIntent(context))
        }
    }
}
