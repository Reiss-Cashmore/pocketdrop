package dev.dropspike.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.dropspike.DropSpikeApp
import dev.dropspike.data.Conditions
import dev.dropspike.data.DiagLog
import dev.dropspike.data.SystemInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Spike version of the background miner: a foreground service that wakes every minute
 * (the cadence real watch heartbeats need) and polls inventory progress every few ticks.
 * The tick counter and the largest gap between ticks show whether Android lets it run.
 */
class MinerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private var systemEvents: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        DiagLog.i("service: onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagLog.i(
            "service: onStartCommand startId=$startId flags=$flags action=${intent?.action}" +
                (if (intent == null) " (restarted by the system after being killed)" else "") +
                ", loop ${if (loop == null) "not running" else "running"}",
        )
        if (intent?.action == ACTION_RECONCILE && loop != null) {
            reconcileSoon()
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            DiagLog.i("service: stop requested from notification or app")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this, MiningNotifications.ONGOING_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } catch (e: Exception) {
            DiagLog.e("service: startForeground refused", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop == null) start() else reconcileSoon()
        return START_STICKY
    }

    private fun start() {
        val settings = DropSpikeApp.instance.settings
        settings.sessionActive = true
        settings.sessionStartedAt = System.currentTimeMillis()
        // Not reference-counted, and re-acquired every tick with a short timeout: it can never
        // silently expire mid-run (a single 12h acquire used to), and can't leak if we die.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropSpike:miner")
            .apply { setReferenceCounted(false) }
        MinerState.updateService { ServiceStatus(running = true, startedAt = settings.sessionStartedAt) }
        DiagLog.i("service: started mining session (${DropSpikeApp.instance.accounts.accounts.value.size} accounts, up to ${settings.maxMining} at once)")
        SystemInfo.power(this).forEach { (k, v) -> DiagLog.i("service: $k = $v") }
        registerSystemEvents()

        loop = scope.launch {
            // Runners hang off the service scope (a SupervisorJob): one failing never cancels the others.
            Mining.attach(scope, ::keepAwake)
            var waitMinutes = 0
            while (isActive) {
                keepAwake()
                settings.lastTickAt = System.currentTimeMillis()
                Mining.reconcile(this@MinerService)
                val waiting = Conditions.blocked(this@MinerService, settings)
                MinerState.updateService { it.copy(waiting = waiting) }
                waitMinutes = if (waiting != null) waitMinutes + 1 else 0
                if (Mining.nothingEligible()) {
                    DiagLog.i("service: no account is switched on and signed in, stopping")
                    stopSelf()
                    break
                }
                // With the wake timer on, don't burn battery idling: stop and let the next check restart us.
                if (settings.wakeIntervalMin > 0 && (Mining.allIdle() || waitMinutes >= IDLE_STOP_MINUTES)) {
                    DiagLog.i("service: ${if (waitMinutes > 0) waiting else "nothing to mine on any account"}, stopping until the next wake check")
                    stopSelf()
                    break
                }
                refreshNotification()
                delay(SUPERVISOR_MS)
            }
        }
    }

    private fun keepAwake() {
        wakeLock?.acquire(WAKELOCK_MS)
    }

    /** Re-plans right away (an account was switched on or off, added, or the limit changed). */
    private fun reconcileSoon() {
        scope.launch {
            Mining.reconcile(this@MinerService)
            refreshNotification()
        }
    }

    private fun refreshNotification() {
        runCatching {
            getSystemService(android.app.NotificationManager::class.java).notify(MiningNotifications.ONGOING_ID, notification())
        }
    }

    /** Log everything that could explain a stalled overnight session. */
    private fun registerSystemEvents() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val pm = getSystemService(PowerManager::class.java)
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> DiagLog.i("event: screen on")
                    Intent.ACTION_SCREEN_OFF -> DiagLog.i("event: screen off")
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> DiagLog.i("event: Doze ${if (pm.isDeviceIdleMode) "entered" else "exited"}")
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> DiagLog.i("event: power saver ${if (pm.isPowerSaveMode) "on" else "off"}")
                    Intent.ACTION_POWER_CONNECTED -> DiagLog.i("event: charger connected")
                    Intent.ACTION_POWER_DISCONNECTED -> DiagLog.i("event: charger disconnected")
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        systemEvents = receiver

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = DiagLog.i("event: network available (${SystemInfo.network(this@MinerService)})")
            override fun onLost(network: Network) = DiagLog.w("event: network lost")
        }
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.i("service: app swiped away from recents (service keeps running)")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        DiagLog.w("service: onTrimMemory level $level")
        super.onTrimMemory(level)
    }

    override fun onLowMemory() {
        DiagLog.w("service: onLowMemory")
        super.onLowMemory()
    }

    // Android 15+: called when a time-limited foreground service type runs out of time.
    override fun onTimeout(startId: Int, fgsType: Int) {
        DiagLog.e("service: onTimeout startId=$startId type=$fgsType (Android foreground-service time limit)")
        stopSelf()
    }

    override fun onDestroy() {
        val settings = DropSpikeApp.instance.settings
        val ranFor = (System.currentTimeMillis() - settings.sessionStartedAt) / 60_000
        DiagLog.i("service: onDestroy after $ranFor min")
        scope.cancel()
        Mining.forgetAll()
        wakeLock?.takeIf { it.isHeld }?.release()
        systemEvents?.let { runCatching { unregisterReceiver(it) } }
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        settings.sessionActive = false
        MinerState.updateService { it.copy(running = false, waiting = null) }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MinerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val accounts = DropSpikeApp.instance.accounts.accounts.value
        val states = accounts.map { it to MinerState.of(it.key) }
        val mining = states.count { it.second.running }
        val waiting = MinerState.service.value.waiting
        val title = when {
            waiting != null -> "PocketDrop is paused, $waiting"
            mining == 0 -> "PocketDrop is starting"
            accounts.size == 1 -> "PocketDrop is mining"
            else -> "Mining on $mining of ${accounts.size} accounts"
        }
        val lines = states.map { (a, st) ->
            if (accounts.size == 1) st.summary.ifEmpty { st.state.label } else "$a · ${st.summary.ifEmpty { st.state.label }}"
        }
        return MiningNotifications.ongoing(this, title, lines, stop)
    }

    companion object {
        private const val ACTION_STOP = "dev.dropspike.STOP"
        private const val ACTION_RECONCILE = "dev.dropspike.RECONCILE"
        private const val SUPERVISOR_MS = 60_000L
        private const val IDLE_STOP_MINUTES = 10
        private const val WAKELOCK_MS = 3 * 60 * 1000L

        fun start(context: Context, reason: String = "user tapped Start") {
            DiagLog.i("service: start requested ($reason)")
            ContextCompat.startForegroundService(context, Intent(context, MinerService::class.java))
        }

        fun stop(context: Context) {
            DiagLog.i("service: stop requested (user tapped Stop)")
            context.startService(Intent(context, MinerService::class.java).setAction(ACTION_STOP))
        }

        /**
         * After an account is switched on or off, added or removed, or the limit changes: re-plan now
         * if mining, or start mining if [startIfStopped] and something is switched on.
         */
        fun reconcile(context: Context, startIfStopped: Boolean = false) {
            if (MinerState.service.value.running) {
                runCatching { context.startService(Intent(context, MinerService::class.java).setAction(ACTION_RECONCILE)) }
            } else if (startIfStopped && !Mining.nothingEligible()) {
                start(context, reason = "an account was switched on")
            }
        }
    }
}
