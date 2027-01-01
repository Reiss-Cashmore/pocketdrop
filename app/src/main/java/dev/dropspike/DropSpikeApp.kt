package dev.dropspike

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.webkit.WebSettings
import android.webkit.WebView
import dev.dropspike.data.AccountRegistry
import dev.dropspike.data.AppSettings
import dev.dropspike.data.ClaimLog
import dev.dropspike.data.DiagLog
import dev.dropspike.data.SystemInfo
import dev.dropspike.data.UptimeLog
import dev.dropspike.service.WakeWorker
import dev.dropspike.ui.applyNightMode

class DropSpikeApp : Application() {

    /** Phone-wide settings. Anything about a Twitch account lives in that [dev.dropspike.data.Account]. */
    lateinit var settings: AppSettings
        private set

    /** The Twitch accounts, each with its own settings, keys and Twitch client. */
    lateinit var accounts: AccountRegistry
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        DiagLog.init(this)
        installCrashLogger()
        settings = AppSettings(this)
        UptimeLog.init(this)
        ClaimLog.init(this)
        DiagLog.i("process start: DropSpike ${SystemInfo.appVersion(this)} · ${SystemInfo.device()} · WebView ${SystemInfo.webView()}")
        SystemInfo.power(this).forEach { (k, v) -> DiagLog.i("process start: $k = $v") }
        // The most recent exit tells us how the previous process died (memory, user, crash, …).
        SystemInfo.exitReasons(this, max = 3).forEach { DiagLog.i("previous exit: $it") }
        // Debug builds only: lets chrome://inspect on a desktop attach to the app's WebViews
        // (which hold a signed-in Twitch session) over USB.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        // Use the WebView's own user agent for API calls so requests look like they come
        // from the same browser that minted the integrity token.
        // Built after the logs: moving a pre-multi-account sign-in over also moves its history.
        accounts = AccountRegistry(this, settings, userAgent = WebSettings.getDefaultUserAgent(this))
        DiagLog.i("process start: ${accounts.accounts.value.size} account(s)${if (BuildConfig.BETA) ", beta build" else ""}")
        applyNightMode(this, settings.themeMode)
        WakeWorker.schedule(this)

        getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_MINER, getString(R.string.channel_miner), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_REWARDS, getString(R.string.channel_rewards), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    /** Write uncaught exceptions to the persistent log before the process dies. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                DiagLog.e("CRASH on thread ${thread.name}", e)
                e.stackTrace.take(25).forEach { DiagLog.e("    at $it") }
                e.cause?.let { c -> DiagLog.e("  caused by ${c.javaClass.name}: ${c.message}") }
            }
            previous?.uncaughtException(thread, e)
        }
    }

    companion object {
        const val CHANNEL_MINER = "miner"
        const val CHANNEL_REWARDS = "rewards"
        lateinit var instance: DropSpikeApp
            private set
    }
}
