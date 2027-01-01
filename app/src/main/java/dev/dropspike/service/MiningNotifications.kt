package dev.dropspike.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.dropspike.DropSpikeApp
import dev.dropspike.R
import dev.dropspike.data.Account
import dev.dropspike.data.ClaimEntry
import dev.dropspike.ui.MainActivity

/**
 * The service's one ongoing notification (a line per account) and per-account alerts. Every
 * per-account notification and tap action gets its own id and request code from the account's
 * key, so one account's alert can never replace or reuse another's.
 */
object MiningNotifications {
    const val ONGOING_ID = 1
    const val EXTRA_ACCOUNT = "dev.dropspike.ACCOUNT"

    private fun accountId(key: String, kind: Int) = 1_000 + kind * 1_000 + Math.floorMod(key.hashCode(), 997)

    fun openApp(context: Context, key: String? = null, requestCode: Int = 0): PendingIntent = PendingIntent.getActivity(
        context, requestCode,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (key != null) putExtra(EXTRA_ACCOUNT, key)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun ongoing(context: Context, title: String, lines: List<String>, stop: PendingIntent): Notification =
        NotificationCompat.Builder(context, DropSpikeApp.CHANNEL_MINER)
            .setSmallIcon(R.drawable.ic_stat_drop)
            .setContentTitle(title)
            .setContentText(lines.firstOrNull() ?: "")
            .setStyle(NotificationCompat.InboxStyle().also { s -> lines.take(8).forEach { s.addLine(it) } })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .addAction(0, "Stop all", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    fun signInNeeded(context: Context, account: Account) {
        val id = accountId(account.key, kind = 1)
        val n = NotificationCompat.Builder(context, DropSpikeApp.CHANNEL_MINER)
            .setSmallIcon(R.drawable.ic_stat_drop)
            .setContentTitle("$account needs you to sign in")
            .setContentText("Twitch signed this account out. Your other accounts keep mining.")
            .setContentIntent(openApp(context, account.key, requestCode = id))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, n) }
    }

    /** Rewards just claimed on the account with local key [key]; off unless switched on in Settings. */
    fun claimed(context: Context, key: String, claims: List<ClaimEntry>) {
        val app = DropSpikeApp.instance
        if (!app.settings.notifyClaims) return
        val account = app.accounts.accounts.value.takeIf { it.size > 1 }?.firstOrNull { it.key == key }
        val text = ClaimNotice.of(claims, account?.toString()) ?: return
        val id = accountId(key, kind = 2)
        val n = NotificationCompat.Builder(context, DropSpikeApp.CHANNEL_REWARDS)
            .setSmallIcon(R.drawable.ic_stat_drop)
            .setContentTitle(text.title)
            .setContentText(text.lines.first())
            .setStyle(NotificationCompat.InboxStyle().also { s -> text.lines.take(8).forEach { s.addLine(it) } })
            .setContentIntent(openApp(context, key, requestCode = id))
            .setAutoCancel(true)
            .build()
        // The tag keeps each notification separate, so a later claim doesn't replace an unread one.
        runCatching { NotificationManagerCompat.from(context).notify("claim-${System.currentTimeMillis()}", id, n) }
    }

    fun clearSignInNeeded(context: Context, key: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(accountId(key, kind = 1)) }
    }
}
