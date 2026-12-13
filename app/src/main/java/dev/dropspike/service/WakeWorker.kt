package dev.dropspike.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.dropspike.DropSpikeApp
import dev.dropspike.R
import dev.dropspike.data.Conditions
import dev.dropspike.data.DiagLog
import dev.dropspike.data.SystemInfo
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Periodic background check: is a watched (or in-progress) game live with drops? If so, start
 * the mining service. Android only lets a background job start a foreground service when the app
 * is exempt from battery optimisation; otherwise we post a "tap to start" notification instead.
 */
class WakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = DropSpikeApp.instance
        val settings = app.settings
        val stamp = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        val trigger = inputData.getString(KEY_TRIGGER) ?: "every ${settings.wakeIntervalMin} min"
        val accounts = app.accounts.accounts.value.filter { it.signedIn && it.prefs.miningEnabled }
        DiagLog.i("wake: check started ($trigger, attempt $runAttemptCount, ${accounts.size} account(s) to check, id ${id.toString().take(8)})")
        SystemInfo.power(applicationContext).filter { it.first.startsWith("Battery") || it.first.startsWith("App standby") || it.first.startsWith("Device idle") }
            .forEach { (k, v) -> DiagLog.i("wake: $k = $v") }
        if (accounts.isEmpty()) {
            DiagLog.i("wake: no account signed in and switched on, skipping")
            return Result.success()
        }
        Conditions.blocked(applicationContext, settings)?.let {
            DiagLog.i("wake: $it, skipping")
            accounts.forEach { a -> a.prefs.lastWakeCheck = "$stamp · $it" }
            return Result.success()
        }
        if (MinerState.service.value.running) {
            DiagLog.i("wake: already mining, nothing to do")
            accounts.forEach { a -> a.prefs.lastWakeCheck = "$stamp · already mining" }
            return Result.success()
        }
        // Accounts auto mine may start come first; the rest only get a "drops available" notice.
        val auto = AutoMine.autoAccounts()
        val manual = accounts.filter { a -> auto.none { it.key == a.key } }
        val found = try {
            AutoMine.firstWork(applicationContext, auto + manual, stamp, trigger)
        } catch (e: kotlinx.coroutines.CancellationException) {
            DiagLog.w("wake: check stopped by the system (stop reason ${if (Build.VERSION.SDK_INT >= 31) stopReason else "?"})")
            throw e
        }
        if (found == null) {
            DiagLog.i("wake: nothing to mine on any account")
            return Result.success()
        }
        val (account, what) = found
        if (auto.none { it.key == account.key }) {
            val why = if (account.prefs.autoMine) "paused after Stop" else "auto mine off"
            account.prefs.lastWakeCheck = "$stamp · $what · $why, sent notification"
            DiagLog.i("wake: $account, $what → $why, notifying")
            notifyAvailable("$account: $what")
            return Result.success()
        }
        val started = runCatching { MinerService.start(applicationContext, reason = "wake check ($trigger): $account, $what") }
        account.prefs.lastWakeCheck = "$stamp · $what · ${if (started.isSuccess) "started mining" else "sent notification"}"
        DiagLog.i("wake: $account, $what → ${started.exceptionOrNull()?.let { "start blocked (${it.javaClass.simpleName}), notifying" } ?: "started mining"}")
        if (started.isFailure) notifyAvailable("$account: $what")
        return Result.success()
    }

    private fun notifyAvailable(what: String) {
        val ctx = applicationContext
        // A tap is a user action, so starting the foreground service from it is allowed.
        val start = PendingIntent.getForegroundService(
            ctx, 2, Intent(ctx, MinerService::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(ctx, DropSpikeApp.CHANNEL_MINER)
            .setSmallIcon(R.drawable.ic_stat_drop)
            .setContentTitle("Drops available")
            .setContentText("$what. Tap to start mining.")
            .setContentIntent(start)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(NOTIFY_ID, notification) }
    }

    companion object {
        private const val NAME = "wake-check"
        const val KEY_TRIGGER = "trigger"
        private const val NOTIFY_ID = 2

        /** WorkManager's view of the check, for the report. */
        fun describe(context: Context): String = runCatching {
            val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(NAME).get()
            if (infos.isEmpty()) "not scheduled" else infos.joinToString { info ->
                "state ${info.state}, attempts ${info.runAttemptCount}" +
                    (if (Build.VERSION.SDK_INT >= 31) ", stop reason ${info.stopReason}" else "") +
                    ", next run ${SystemInfo.time(info.nextScheduleTimeMillis)}"
            }
        }.getOrElse { "unknown: ${it.message}" }

        /** (Re)schedule for the saved interval, or cancel when it is 0. */
        fun schedule(context: Context) {
            val prefs = DropSpikeApp.instance.settings
            val minutes = prefs.wakeIntervalMin
            val wm = WorkManager.getInstance(context)
            if (minutes <= 0) {
                wm.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<WakeWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (prefs.onlyWifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
                        .setRequiresCharging(prefs.onlyCharging)
                        .build(),
                )
                .build()
            wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
            DiagLog.i("wake: scheduled every $minutes min${if (prefs.onlyCharging) ", only while charging" else ""}${if (prefs.onlyWifi) ", only on Wi-Fi" else ""}")
        }
    }
}
