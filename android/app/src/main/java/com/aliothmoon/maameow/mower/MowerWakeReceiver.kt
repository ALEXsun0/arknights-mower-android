package com.aliothmoon.maameow.mower

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

class MowerWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, "mower-guard", "mower-wake" ->
                synchronized(Companion) { deliver(context, intent) }
        }
    }

    private fun deliver(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("runtime-wake", 0)
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        // Elapsed time resets on reboot. Keep a new alarm scheduled before BOOT_COMPLETED.
        if (prefs.contains("due") && staleDeadline(context, prefs, boot)) {
            cancel(context)
            if (!boot) return
        }
        if (boot && !AndroidSystemSettings(context).enabled("restart_on_boot")) return
        if (!boot) {
            val guard = intent.action == "mower-guard"
            if (guard && !AndroidSystemSettings(context).enabled("wake_guard")) return
            val due = prefs.getLong("due", 0)
            if (!acceptWake(prefs.getBoolean("requested", false), due,
                    intent.getLongExtra("due", 0), android.os.SystemClock.elapsedRealtime())) return
        }
        runCatching { context.startForegroundService(Intent(context, MowerService::class.java)) }
            .onSuccess { if (!boot) cancel(context) }
            .onFailure { android.util.Log.w("Mower", "恢复服务失败", it) }
    }
    companion object {
        internal const val GUARD_ID = 7011
        private fun bootCount(context: Context) = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)

        private fun staleDeadline(context: Context, prefs: android.content.SharedPreferences, boot: Boolean): Boolean {
            val saved = prefs.getInt("boot_count", -1)
            val current = bootCount(context)
            return if (saved >= 0 && current >= 0) saved != current else boot
        }

        private fun pending(context: Context, due: Long) = PendingIntent.getBroadcast(context, 7010,
            Intent(context, MowerWakeReceiver::class.java).setAction("mower-wake").putExtra("due", due),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        @Synchronized fun schedule(context: Context, delaySeconds: Long) {
            if (delaySeconds <= 0) return cancel(context)
            val alarms = context.getSystemService(AlarmManager::class.java)
            val time = android.os.SystemClock.elapsedRealtime() + delaySeconds.coerceAtMost(7 * 86400) * 1000
            context.getSharedPreferences("runtime-wake", 0).edit()
                .putLong("due", time).putInt("boot_count", bootCount(context)).apply()
            val operation = pending(context, time)
            try {
                if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms())
                    alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, time, operation)
                else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, time, operation)
            } finally { refreshGuard(context) }
        }

        @Synchronized fun refreshGuard(context: Context) {
            runCatching {
                val jobs = context.getSystemService(android.app.job.JobScheduler::class.java)
                val prefs = context.getSharedPreferences("runtime-wake", 0)
                val due = prefs.getLong("due", 0)
                if (due <= 0 || staleDeadline(context, prefs, boot = false) || !prefs.getBoolean("requested", false) ||
                    !AndroidSystemSettings(context).enabled("wake_guard")) {
                    jobs.cancel(GUARD_ID)
                    return
                }
                val remaining = (due - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
                val job = android.app.job.JobInfo.Builder(GUARD_ID,
                    android.content.ComponentName(context, WakeGuard::class.java))
                    .setMinimumLatency(remaining).setOverrideDeadline(remaining)
                    .setExtras(android.os.PersistableBundle().apply { putLong("due", due) }).build()
                check(jobs.schedule(job) == android.app.job.JobScheduler.RESULT_SUCCESS)
            }.onFailure { android.util.Log.w("Mower", "无法更新定时唤醒保护", it) }
        }

        @Synchronized fun cancel(context: Context) {
            context.getSharedPreferences("runtime-wake", 0).edit().remove("due").remove("boot_count").apply()
            context.getSystemService(AlarmManager::class.java).cancel(pending(context, 0))
            refreshGuard(context)
        }
    }
}

internal fun acceptWake(requested: Boolean, due: Long, delivered: Long, now: Long) =
    requested && due > 0 && delivered == due && now >= due

/** 只投递原有唤醒时间。主进程核对当前预约并负责去重。 */
class WakeGuard : android.app.job.JobService() {
    override fun onStartJob(params: android.app.job.JobParameters): Boolean {
        sendBroadcast(Intent(this, MowerWakeReceiver::class.java).setAction("mower-guard")
            .putExtra("due", params.extras.getLong("due")))
        return false
    }
    override fun onStopJob(params: android.app.job.JobParameters) = false
}
