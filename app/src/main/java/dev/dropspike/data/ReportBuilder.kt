package dev.dropspike.data

import android.content.Context
import android.os.Process
import android.os.SystemClock
import dev.dropspike.DropSpikeApp
import dev.dropspike.service.MinerState
import dev.dropspike.service.WakeWorker
import dev.dropspike.twitch.IntegrityRenewer
import dev.dropspike.twitch.WebIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The shareable diagnostics report: every piece of state that explains what the miner did and
 * why, plus the uptime history and the persistent log. Contains no tokens (only whether they
 * exist, when they expire and their format prefix).
 */
object ReportBuilder {
    private const val MINUTE = 60_000L
    private const val LOG_LINES = 6000
    private val hm = SimpleDateFormat("HH:mm", Locale.US)
    private val dayHour = SimpleDateFormat("MM-dd HH:00", Locale.US)

    suspend fun build(context: Context): String = withContext(Dispatchers.IO) {
        val app = DropSpikeApp.instance
        val now = System.currentTimeMillis()
        val out = StringBuilder()

        fun section(title: String) = out.append("\n==== ").append(title).append(" ====\n")
        fun kv(k: String, v: Any?) = out.append("  ").append(k).append(": ").append(v).append('\n')
        fun line(s: String) {
            out.append("  ").append(s).append('\n')
        }

        out.append("PocketDrop diagnostics report\n")
        kv("Generated", SystemInfo.time(now))
        kv("App", SystemInfo.appVersion(context))
        kv("Device", SystemInfo.device())
        kv("Signing key", if (SystemInfo.signedWithPublicKey(context)) "public throwaway key (keystore/spike.jks)" else "private key")
        kv("WebView", SystemInfo.webView())
        kv("Process", "pid ${Process.myPid()}, up ${(SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 60_000} min")

        val settings = app.settings
        val service = MinerState.service.value
        val accounts = app.accounts.accounts.value

        section("Phone-wide settings")
        kv("Accounts", accounts.joinToString { "${it} (${it.key})" }.ifEmpty { "none" })
        kv("Accounts mining at once", settings.maxMining)
        kv("Data layout", "schema ${settings.schema}")
        kv("Cookie isolation", WebIdentity.mode)
        kv("Background check", if (settings.wakeIntervalMin == 0) "off" else "every ${settings.wakeIntervalMin} min")
        kv("Only while charging", settings.onlyCharging)
        kv("Only on Wi-Fi", settings.onlyWifi)
        kv("Notify when a reward is claimed", settings.notifyClaims)
        kv("Theme", settings.themeMode)

        section("Power, permissions, network")
        SystemInfo.power(context).forEach { (k, v) -> kv(k, v) }

        section("Background check (WorkManager)")
        kv("WorkManager", WakeWorker.describe(context))

        section("Mining service")
        kv("Running", service.running)
        kv("Session started", SystemInfo.time(settings.sessionStartedAt))
        kv("Last supervisor tick", SystemInfo.time(settings.lastTickAt) + if (settings.lastTickAt > 0) " (${(now - settings.lastTickAt) / 1000}s ago)" else "")
        kv("Ended without Stop (killed?)", !service.running && settings.sessionActive)
        kv("Paused by charging/Wi-Fi rule", service.waiting ?: "no")

        for (account in accounts) {
            val prefs = account.prefs
            val status = MinerState.of(account.key)
            out.append("\n######## ").append(account.toString()).append(" (").append(account.key).append(") ########\n")

            section("$account · account")
            kv("User id", prefs.userId ?: "?")
            kv("Client id", prefs.clientId + if (prefs.clientId == Prefs.WEB_CLIENT_ID) " (web)" else "")
            kv("Auth token stored", prefs.authToken != null)
            kv("Needs sign-in", prefs.needsSignIn)
            kv("Device id", prefs.deviceId.take(6) + "…")
            kv("WebView profile", prefs.webProfile ?: "shared cookie jar")

            section("$account · integrity token")
            val integrity = prefs.integrityToken
            kv("Stored", integrity != null)
            if (integrity != null) {
                kv("Format", integrity.split('.').take(2).joinToString(".").take(16) + "…")
                kv("Expires", "${SystemInfo.time(prefs.integrityExpiry)} (${(prefs.integrityExpiry - now) / MINUTE} min from now)")
                kv("Fresh enough for background use", IntegrityRenewer.isFresh(prefs))
            }

            section("$account · settings")
            kv("Mining switched on", prefs.miningEnabled)
            kv("Watched games", prefs.watchedGames.mapIndexed { i, g -> "${i + 1}. ${g.name} [${g.slug}]" }.joinToString("  ").ifEmpty { "none" })
            kv("Only mine watched games", prefs.onlyWatched)
            kv("Auto mine", prefs.autoMine)
            kv("Watch two channels", prefs.twoChannels)
            kv("Mine before linking accounts", prefs.mineUnlinked)
            kv("Claims recorded by PocketDrop", ClaimLog.forAccount(account.key).size)
            kv("Game list", "${prefs.gameCatalog.size} games, updated ${SystemInfo.time(prefs.gameCatalogAt)}")
            kv("Last background check", prefs.lastWakeCheck.ifEmpty { "none yet" })

            section("$account · mining")
            kv("State", status.state.label)
            kv("Ticks", status.ticks)
            kv("Largest gap between ticks", "${status.maxGapSec}s")
            kv("Doing", status.summary.ifEmpty { "—" })
            status.detail.forEach { (k, v) -> kv(k, v) }

            val entries = UptimeLog.entries.value.filter { it.account == account.key }.sortedBy { it.atMs }
            uptimeHourly(entries, now, status.running, ::line)
            uptimeDetail(entries, now, ::line)

            section("$account · inventory snapshot (fetched now)")
            val inventory = withTimeoutOrNull(20_000) { runCatching { account.api.inventoryCampaigns() } }
            when {
                prefs.authToken == null -> line("not signed in")
                inventory == null -> line("timed out")
                inventory.isFailure -> line("failed: ${inventory.exceptionOrNull()?.message}")
                else -> inventory.getOrThrow().sortedBy { it.gameName.lowercase() }.forEach { c ->
                    line(
                        "${c.gameName} · ${c.name} · ends ${SystemInfo.time(c.endsAtMs)}" +
                            (if (c.allowedLogins.isNotEmpty()) " · ${c.allowedLogins.size} allowed channels" else ""),
                    )
                    c.drops.forEach { d ->
                        val state = when {
                            d.claimed -> "claimed"
                            d.done -> "DONE, unclaimed"
                            !d.preconditionsMet -> "locked (needs earlier drop)"
                            d.subOnly -> "subscription drop (${d.currentSubs}/${d.requiredSubs} subs, can't be mined)"
                            else -> "open"
                        }
                        line("    - ${d.name}: ${d.minutes}/${d.required} min, $state")
                    }
                }
            }
        }

        section("How previous processes ended")
        SystemInfo.exitReasons(context).forEach(::line)

        section("Log (last $LOG_LINES lines, persistent across restarts)")
        DiagLog.readAll().takeLast(LOG_LINES).forEach { out.append(it).append('\n') }
        out.toString()
    }

    /** Per-hour counts for the last 24h, with missed minutes derived from gaps between ticks. */
    private fun uptimeHourly(entries: List<MinuteEntry>, now: Long, running: Boolean, line: (String) -> Unit) {
        line("")
        line("---- Uptime by hour (last 24h) ----")
        val start = now - 24 * 60 * MINUTE
        val missed = missedMinutes(entries, now, running).filter { it >= start }
        val inWindow = entries.filter { it.atMs >= start }
        if (inWindow.isEmpty() && missed.isEmpty()) {
            line("no mining recorded in the last 24h")
            return
        }
        line("hour         credited  sent  failed  idle  missed")
        val byHour = inWindow.groupBy { it.atMs / (60 * MINUTE) }
        val missedByHour = missed.groupingBy { it / (60 * MINUTE) }.eachCount()
        (byHour.keys + missedByHour.keys).toSortedSet().forEach { h ->
            val es = byHour[h].orEmpty()
            fun n(s: MinuteStatus) = es.count { it.status == s }
            line(
                "%s   %8d  %4d  %6d  %4d  %6d".format(
                    dayHour.format(Date(h * 60 * MINUTE)),
                    n(MinuteStatus.Credited), n(MinuteStatus.Sent), n(MinuteStatus.Failed), n(MinuteStatus.Idle), missedByHour[h] ?: 0,
                ),
            )
        }
        val total = inWindow.size + missed.size
        val credited = inWindow.count { it.status == MinuteStatus.Credited }
        line("total: $total minutes tracked, $credited credited (${if (total > 0) credited * 100 / total else 0}%), ${missed.size} missed")
    }

    /** Every recorded minute for the last 6h, with gaps called out. */
    private fun uptimeDetail(entries: List<MinuteEntry>, now: Long, line: (String) -> Unit) {
        line("")
        line("---- Uptime minute by minute (last 6h) ----")
        val recent = entries.filter { it.atMs >= now - 6 * 60 * MINUTE }
        if (recent.isEmpty()) {
            line("nothing recorded")
            return
        }
        var previous: MinuteEntry? = null
        for (e in recent) {
            previous?.let { p ->
                val gap = e.atMs - p.atMs
                if (gap > 90_000) line("        … ${gap / MINUTE} min gap ${if (p.status == MinuteStatus.Idle) "(paused: nothing to mine)" else if (gap < 3 * 60 * MINUTE) "(MISSED: service not ticking)" else "(stopped)"} …")
            }
            line("${hm.format(Date(e.atMs))}  ${e.status.name.padEnd(8)}  ${e.note}")
            previous = e
        }
    }

    /** Minute timestamps where a tick should have happened but didn't (same rule as the chart). */
    private fun missedMinutes(entries: List<MinuteEntry>, now: Long, running: Boolean): List<Long> {
        val out = mutableListOf<Long>()
        fun fill(from: Long, to: Long) {
            var t = from + MINUTE
            while (t < to) { out += t; t += MINUTE }
        }
        entries.zipWithNext().forEach { (a, b) ->
            val gap = b.atMs - a.atMs
            if (gap > 90_000 && gap < 3 * 60 * MINUTE && a.status != MinuteStatus.Idle) fill(a.atMs, b.atMs)
        }
        entries.lastOrNull()?.let { if (running && it.status != MinuteStatus.Idle && now - it.atMs > 90_000) fill(it.atMs, now) }
        return out
    }

    /** Writes the report to a shareable file (see the FileProvider in the manifest). */
    fun writeFile(context: Context, text: String): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return File(dir, "pocketdrop-report-$stamp.txt").apply { writeText(text) }
    }
}
