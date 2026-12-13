package dev.dropspike.service

import android.content.Context
import android.os.SystemClock
import dev.dropspike.DropSpikeApp
import dev.dropspike.data.Account
import dev.dropspike.data.Conditions
import dev.dropspike.data.DiagLog
import dev.dropspike.data.MinuteStatus
import dev.dropspike.data.UptimeLog
import dev.dropspike.twitch.InvCampaign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** Where one account's mining stands. */
enum class RunState(val label: String) {
    Off("Off"),
    Starting("Starting"),
    Mining("Mining"),
    Searching("Searching"),
    Waiting("Waiting"),
    Paused("Paused"),
    Resting("Resting"),
    NeedsSignIn("Sign in"),
    Error("Error"),
}

data class MinerStatus(
    val key: String = "",
    val state: RunState = RunState.Off,
    val running: Boolean = false,
    val ticks: Int = 0,
    val maxGapSec: Long = 0,
    val lastTickAt: Long = 0,
    val summary: String = "",
    /** Miner internals for the report. */
    val detail: List<Pair<String, String>> = emptyList(),
    val startedAt: Long = 0,
    val now: MiningNow? = null,
    /** The second channel, when watching two. */
    val second: MiningNow? = null,
    /** Set while the charging / Wi-Fi rule is holding mining back. */
    val waiting: String? = null,
    val campaigns: List<InvCampaign> = emptyList(),
)

/** The mining service as a whole. */
data class ServiceStatus(val running: Boolean = false, val startedAt: Long = 0, val waiting: String? = null)

object MinerState {
    private val _service = MutableStateFlow(ServiceStatus())
    val service: StateFlow<ServiceStatus> = _service

    private val _accounts = MutableStateFlow<Map<String, MinerStatus>>(emptyMap())
    /** Account key → that account's mining status. */
    val accounts: StateFlow<Map<String, MinerStatus>> = _accounts

    fun of(key: String): MinerStatus = _accounts.value[key] ?: MinerStatus(key = key)

    fun running(key: String) = _accounts.value[key]?.running == true

    internal fun updateService(f: (ServiceStatus) -> ServiceStatus) = _service.update(f)

    internal fun update(key: String, f: (MinerStatus) -> MinerStatus) =
        _accounts.update { all -> all + (key to f(all[key] ?: MinerStatus(key = key))) }

    internal fun forget(key: String) = _accounts.update { it - key }
}

/**
 * One account's miner: its own coroutine, on its own single-thread lane so its ticks and pulses
 * never overlap, with every log line tagged "@login". A failure here never reaches another account.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountRunner(
    private val context: Context,
    val account: Account,
    scope: CoroutineScope,
    /** Where in the minute this account ticks, so accounts don't all hit Twitch at once. */
    private val offsetMs: Long,
    private val keepAwake: () -> Unit,
) {
    private val key = account.key
    val miner = Miner(context, account.prefs, account.api)

    /** Consecutive ticks with nothing to mine. */
    @Volatile var idleTicks = 0
        private set

    private val lane = Dispatchers.Default.limitedParallelism(1)

    private val job: Job = scope.launch(lane + CoroutineName("acct-$key") + DiagLog.tag.asContextElement("@${account.login}")) {
        try {
            run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Shouldn't happen (run() catches per tick), but never let it take the service down.
            DiagLog.e("runner: stopped by an unexpected error", e)
            MinerState.update(key) { it.copy(running = false, state = RunState.Error, summary = "Stopped: ${e.message}") }
        }
    }

    val active get() = job.isActive

    suspend fun stop() {
        job.cancelAndJoin()
        MinerState.update(key) { it.copy(running = false, now = null, second = null, waiting = null) }
    }

    private suspend fun run() {
        val settings = DropSpikeApp.instance.settings
        val startedAt = System.currentTimeMillis()
        DiagLog.i("runner: started (ticks at +${offsetMs / 1000}s)")
        MinerState.update(key) { MinerStatus(key = key, state = RunState.Starting, running = true, startedAt = startedAt, summary = "Starting") }
        delay(offsetMs)
        var last = SystemClock.elapsedRealtime()
        var tick = 0
        var failures = 0
        var checkedAuthAt = 0L
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            keepAwake()
            val started = SystemClock.elapsedRealtime()
            val gap = (started - last) / 1000
            last = started
            tick++
            if (tick > 1 && gap > 90) DiagLog.w("runner: tick $tick is late, ${gap}s since the previous one (expected ~60s)")

            val waiting = Conditions.blocked(context, settings)
            var threw = false
            val (status, note) = if (waiting != null) {
                MinuteStatus.Idle to "Paused: $waiting"
            } else try {
                miner.tick()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                threw = true
                DiagLog.e("runner: miner tick threw", e)
                MinuteStatus.Failed to "Miner error: ${e.message}"
            }
            failures = if (threw) failures + 1 else 0
            idleTicks = if (waiting != null) 0 else miner.idleTicks
            UptimeLog.record(key, status, note)
            DiagLog.i("runner: tick $tick (gap ${gap}s, took ${SystemClock.elapsedRealtime() - started}ms) → $status · $note")

            // Twitch answered 401 since the last check: is the sign-in itself gone?
            val rejectedAt = account.api.authRejectedAt
            if (rejectedAt > checkedAuthAt) {
                checkedAuthAt = rejectedAt
                if (signInRejected()) {
                    onSignInRejected()
                    return
                }
            }

            val now = miner.now
            MinerState.update(key) {
                it.copy(
                    running = true,
                    state = when {
                        waiting != null -> RunState.Paused
                        threw -> RunState.Error
                        now != null -> RunState.Mining
                        else -> RunState.Searching
                    },
                    ticks = tick,
                    maxGapSec = if (tick == 1) 0 else maxOf(it.maxGapSec, gap),
                    lastTickAt = System.currentTimeMillis(),
                    summary = if (waiting != null) "Paused, $waiting" else miner.describe,
                    detail = miner.detail(),
                    now = if (waiting != null) null else now,
                    second = if (waiting != null) null else miner.second,
                    waiting = waiting,
                    campaigns = miner.campaigns,
                )
            }

            // Repeated errors back off (1, 2, 5, then 10 minutes) instead of hammering Twitch.
            val backoffMs = when (failures) {
                0, 1 -> 0L
                2 -> 60_000L
                3 -> 2 * 60_000L
                4 -> 5 * 60_000L
                else -> 10 * 60_000L
            }
            if (backoffMs > 0) {
                DiagLog.w("runner: $failures failed ticks in a row, waiting ${backoffMs / 60_000} min")
                delay(backoffMs)
                continue
            }
            // Watch the stream about every 20 s, with the minute tick once a minute from its start.
            if (waiting == null) {
                for (n in 1 until PULSES_PER_TICK) {
                    val at = started + n * TICK_MS / PULSES_PER_TICK
                    delay((at - SystemClock.elapsedRealtime()).coerceAtLeast(1_000))
                    runCatching { miner.pulse() }.onFailure { if (it is CancellationException) throw it }
                }
            }
            delay((started + TICK_MS - SystemClock.elapsedRealtime()).coerceAtLeast(1_000))
        }
    }

    /** True only when Twitch itself says the sign-in token is invalid (not on a network error). */
    private suspend fun signInRejected(): Boolean {
        val token = account.prefs.authToken ?: return true
        return try {
            account.api.validate(token)
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            val rejected = e.message.orEmpty().startsWith("validate HTTP 401")
            DiagLog.w("runner: sign-in check ${if (rejected) "failed: Twitch rejected the token" else "inconclusive: ${e.message}"}")
            rejected
        }
    }

    private fun onSignInRejected() {
        account.prefs.needsSignIn = true
        account.prefs.clearIntegrity()
        DropSpikeApp.instance.accounts.publish()
        DiagLog.w("runner: Twitch signed this account out; it stays stopped until signed in again")
        MinerState.update(key) {
            it.copy(running = false, state = RunState.NeedsSignIn, summary = "Twitch signed this account out", now = null, second = null)
        }
        MiningNotifications.signInNeeded(context, account)
    }

    companion object {
        const val TICK_MS = 60_000L
        private const val PULSES_PER_TICK = 3
    }
}

/**
 * Runs one [AccountRunner] per account that should mine, within the "accounts mining at once"
 * limit, in account order ([SlotPlanner]). Lives as long as [MinerService]; everything that starts or
 * stops a runner goes through [mutex], so a removal can't race a start.
 */
object Mining {
    private val mutex = Mutex()
    private val runners = LinkedHashMap<String, AccountRunner>()
    private val restingUntil = HashMap<String, Long>()
    private var scope: CoroutineScope? = null
    private var keepAwake: () -> Unit = {}

    /** Accounts resting after having nothing to mine for this long give their slot to waiting ones. */
    private const val IDLE_TICKS = 10
    private const val REST_MS = 30 * 60_000L

    fun runningKeys(): Set<String> = synchronized(runners) { runners.filterValues { it.active }.keys.toSet() }

    fun runner(key: String): AccountRunner? = synchronized(runners) { runners[key] }

    internal suspend fun attach(scope: CoroutineScope, keepAwake: () -> Unit) = mutex.withLock {
        this.scope = scope
        this.keepAwake = keepAwake
    }

    /** Brings the running set in line with the accounts, their switches and the limit. */
    suspend fun reconcile(context: Context) = mutex.withLock {
        val scope = scope ?: return@withLock
        val app = DropSpikeApp.instance
        val accounts = app.accounts.accounts.value
        val now = System.currentTimeMillis()
        restingUntil.entries.removeAll { it.value <= now }

        // Runners whose account was removed.
        synchronized(runners) { runners.keys.filter { k -> accounts.none { it.key == k } } }.forEach { stopLocked(it) }
        // Runners that ended on their own (signed out).
        synchronized(runners) { runners.filterValues { !it.active }.keys.toList() }.forEach { k -> synchronized(runners) { runners.remove(k) } }

        val plan = SlotPlanner.plan(
            accounts.map { a ->
                val r = synchronized(runners) { runners[a.key] }
                SlotPlanner.Candidate(
                    key = a.key,
                    eligible = a.prefs.miningEnabled && a.signedIn,
                    resting = a.key in restingUntil,
                    running = r?.active == true,
                    idle = (r?.idleTicks ?: 0) >= IDLE_TICKS,
                )
            },
            app.settings.maxMining,
        )
        plan.stop.forEach { stopLocked(it) }
        plan.rest.forEach { k ->
            stopLocked(k)
            restingUntil[k] = now + REST_MS
            DiagLog.i("mining: ${app.accounts.get(k)} has had nothing to mine for $IDLE_TICKS min, resting 30 min so a waiting account can mine")
        }
        plan.start.forEach { k ->
            val account = app.accounts.get(k) ?: return@forEach
            // Spread over the minute: the n-th running account ticks n × 15 s after the first.
            val slot = synchronized(runners) { runners.size }
            val offset = (slot * TICK_STAGGER_MS) % AccountRunner.TICK_MS
            synchronized(runners) { runners[k] = AccountRunner(context.applicationContext, account, scope, offset, keepAwake) }
            DiagLog.i("mining: started $account")
        }
        // States for accounts that aren't running.
        for (a in accounts) {
            if (synchronized(runners) { runners[a.key]?.active } == true) continue
            val state = when {
                a.prefs.needsSignIn || a.prefs.authToken == null -> RunState.NeedsSignIn
                !a.prefs.miningEnabled -> RunState.Off
                a.key in restingUntil -> RunState.Resting
                a.key in plan.waiting -> RunState.Waiting
                else -> RunState.Off
            }
            val summary = when (state) {
                RunState.Resting -> "Nothing to mine; looks again at ${dev.dropspike.data.SystemInfo.time(restingUntil[a.key] ?: now)}"
                RunState.Waiting -> "Waiting: ${app.settings.maxMining} accounts are already mining"
                RunState.NeedsSignIn -> "Twitch signed this account out"
                else -> "Switched off"
            }
            MinerState.update(a.key) { it.copy(running = false, state = state, summary = summary, now = null, second = null) }
        }
        accounts.filter { it.key !in MinerState.accounts.value }.forEach { MinerState.update(it.key) { s -> s } }
        MinerState.accounts.value.keys.filter { k -> accounts.none { it.key == k } }.forEach { MinerState.forget(it) }
    }

    /** Stops one account's runner and waits until it has fully stopped. Safe when it isn't running. */
    suspend fun stopAccount(key: String) = mutex.withLock { stopLocked(key) }

    /** Everything is idle: no runner, or every runner has had nothing to mine for a while, and no one waits. */
    fun allIdle(): Boolean = synchronized(runners) {
        val active = runners.values.filter { it.active }
        active.all { it.idleTicks >= IDLE_TICKS } &&
            MinerState.accounts.value.values.none { it.state == RunState.Waiting }
    }

    /** No account could mine at all (all switched off or signed out). */
    fun nothingEligible(): Boolean = DropSpikeApp.instance.accounts.accounts.value.none { it.prefs.miningEnabled && it.signedIn }

    fun nextRestEnds(): Long? = restingUntil.values.minOrNull()

    suspend fun detach() = mutex.withLock {
        synchronized(runners) { runners.keys.toList() }.forEach { stopLocked(it) }
        restingUntil.clear()
        scope = null
        keepAwake = {}
    }

    /** The service died: its scope already cancelled every runner, so just drop them. */
    fun forgetAll() {
        val keys = synchronized(runners) { runners.keys.toList().also { runners.clear() } }
        restingUntil.clear()
        scope = null
        keepAwake = {}
        keys.forEach { k -> MinerState.update(k) { it.copy(running = false, state = RunState.Off, now = null, second = null, waiting = null) } }
    }

    private suspend fun stopLocked(key: String) {
        val r = synchronized(runners) { runners.remove(key) } ?: return
        r.stop()
        DiagLog.i("mining: stopped ${r.account}")
    }

    private const val TICK_STAGGER_MS = 15_000L
}
