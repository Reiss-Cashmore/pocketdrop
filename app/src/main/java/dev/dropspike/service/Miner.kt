package dev.dropspike.service

import android.content.Context
import dev.dropspike.data.ClaimEntry
import dev.dropspike.data.ClaimLog
import dev.dropspike.data.DiagLog
import dev.dropspike.data.MinuteStatus
import dev.dropspike.data.Prefs
import dev.dropspike.data.SystemInfo
import dev.dropspike.twitch.DropSession
import dev.dropspike.twitch.IntegrityRenewer
import dev.dropspike.twitch.InvCampaign
import dev.dropspike.twitch.InvDrop
import dev.dropspike.twitch.LiveStream
import dev.dropspike.twitch.RewardCampaign
import dev.dropspike.twitch.TwitchApi
import dev.dropspike.twitch.WatchedGame
import dev.dropspike.twitch.slugOf

/**
 * The mining loop, one [tick] per minute. A minimal port of DropForge's watch flow:
 * pick a game (watched games first, in the user's order, then the in-progress drop closest to
 * completion), find a live drops-enabled channel for it (respecting a campaign's channel
 * allow-list), and send that channel's "minute-watched" heartbeat.
 *
 * Progress is read back from the ungated inventory as the total unclaimed minutes for the
 * game, so a watched game whose campaign hasn't started yet is credited as soon as Twitch
 * adds it to the inventory. Finished drops are claimed (integrity-gated; the token is
 * renewed off screen first).
 */
/** Snapshot of the current target for the UI. [drop] is null until Twitch starts the campaign. */
data class MiningNow(
    val game: WatchedGame,
    val channel: String,
    val viewers: Int,
    val campaign: String?,
    val drop: String?,
    val minutes: Int,
    val required: Int,
    val since: Long,
)

class Miner(private val context: Context, private val prefs: Prefs, private val api: TwitchApi) {

    private data class Target(val game: WatchedGame, val stream: LiveStream, val spadeUrl: String)

    /** One channel being watched, with its own credit bookkeeping. */
    private class Slot(
        val target: Target,
        var lastMinutes: Int,
        /** Drop id → minutes when this channel was picked. */
        val startMinutes: Map<String, Int> = emptyMap(),
    ) {
        var withoutCredit = 0
        var onTarget = 0
        var credited = false
        val since = System.currentTimeMillis()
        /** The stream's lowest-quality playlist, fetched on first watch and after a failure. */
        var playlist: String? = null
        /** Successful playlist watches this minute (the service pulses every ~20 s). */
        var watches = 0
        /** What Twitch's live session is counting for this game, while the inventory doesn't show it. */
        var live: DropSession? = null
        /** False when the channel was picked only for a Twitch reward campaign's watch time. */
        var forDrops = true
    }

    /** What is being mined right now, for the home screen (the first channel). */
    var now: MiningNow? = null
        private set

    /** The second channel, when "Watch two channels" is on and a second game is live. */
    var second: MiningNow? = null
        private set

    /** The inventory as of the last tick, so the UI doesn't have to fetch it again. */
    var campaigns: List<InvCampaign> = emptyList()
        private set

    private val slots = mutableListOf<Slot>()

    /** Games already reported as earning without a linked account (logged once each). */
    private val unlinkedEarning = mutableSetOf<String>()

    /** Game key → until when it is skipped because watching it earned nothing. */
    private val cooldown = mutableMapOf<String, Long>()

    /**
     * Channel login → until when it is skipped because Twitch stopped crediting on it (Overwatch, Nov 2026:
     * ta1yo_tv stuck at 543/600 for an hour while the miner kept going back to it every 30 minutes).
     */
    private val badChannels = mutableMapOf<String, Long>()

    private fun usable(login: String) = (badChannels[login] ?: 0L) < System.currentTimeMillis()

    /**
     * Game key → channels in a row that stopped crediting it, with no credit in between. One stalled
     * channel only skips that channel; the game itself cools down from the second (Dec 2026: Tarkov, the
     * user's first game, was dropped for 30 min after one channel stalled while 900+ others could count it).
     */
    private val stalls = mutableMapOf<String, Int>()

    /** Game key → (unclaimed minutes it last stalled at, rests in a row at those minutes). */
    private val stalledAt = mutableMapOf<String, Pair<Int, Int>>()

    /** When the reward campaign list was last refreshed from here (see [refreshRewardsIfStale]). */
    private var rewardsRefreshedAt = 0L

    /**
     * Game key → minutes watched without credit while its campaign hasn't started on the account.
     * Per game rather than per channel, so switching channels doesn't reset it.
     */
    private val uncounted = mutableMapOf<String, Int>()

    /** Finished drops of other games Twitch's session keeps reporting, logged once each. */
    private val leftoverSessions = mutableSetOf<String>()

    /** Drop id → minutes at the last inventory reading, to spot credit for games not watched here. */
    private var dropMinutes: Map<String, Int> = emptyMap()

    /** Game key → when it was last watched here. */
    private val recentlyWatched = mutableMapOf<String, Long>()

    /** Game key → when credit elsewhere was last logged for it. */
    private val elsewhereLoggedAt = mutableMapOf<String, Long>()

    /** The last credit seen for a game not watched here, for the report. */
    private var creditedElsewhere: String? = null

    /** Drop id → when we last tried to claim it outside the inventory (see claimDirect). */
    private val liveClaimAttempts = mutableMapOf<String, Long>()

    /** Game key → (fetched at, every active campaign with our progress); see gameDetails. */
    private val details = mutableMapOf<String, Pair<Long, List<InvCampaign>>>()

    /** Channel id → (fetched at, the campaigns that channel counts towards); see channelCampaigns. */
    private val channelDetails = mutableMapOf<String, Pair<Long, List<InvCampaign>>>()

    /** Campaigns found outside the inventory (dashboard or channel lookups), by id, shown on the home screen. */
    private val discovered = mutableMapOf<String, InvCampaign>()

    /** Game key → the last channel Twitch credited it on; some campaigns only count certain channels. */
    private val creditedOn = mutableMapOf<String, String>()

    /**
     * (Channel login, campaign id) → the campaign Twitch counted there instead of it. Campaigns normally
     * count together on one channel; this is what was seen when they didn't. See ChannelPlanner.
     */
    private val countedInstead = mutableMapOf<Pair<String, String>, String>()

    /** Drops known to be claimed that Twitch's live session may keep reporting (see alreadyClaimed). */
    private val claimedDrops = mutableSetOf<String>()

    /** Game key → when a new campaign ended its skip, so a lower game being watched gives way. */
    private val reopened = mutableMapOf<String, Long>()

    /** When skipped games were last checked for new campaigns (see [recheckSkipped]). */
    private var skippedCheckedAt = 0L

    /** Game key → the live session last read for it, kept across channel switches. */
    private val lastLive = mutableMapOf<String, DropSession>()

    /** instanceId → when we last tried to claim it, so a failing claim isn't retried every minute. */
    private val claimAttempts = mutableMapOf<String, Long>()

    /** A claim Twitch accepted, waiting for it to show as claimed. */
    private class Accepted(val campaign: InvCampaign, val drop: InvDrop, val at: Long)

    /** Drop id → accepted claim (see [confirmGone]). */
    private val accepted = mutableMapOf<String, Accepted>()

    /** Claims recorded during this tick, for the notification. */
    private val newClaims = mutableListOf<ClaimEntry>()

    /** Consecutive ticks with nothing to mine (the service uses it to stop itself). */
    var idleTicks = 0
        private set

    /** What the miner is doing, for the UI. */
    var describe: String = "Starting"
        private set

    private val maxSlots get() = if (prefs.twoChannels) 2 else 1

    /** Internal state, for the report. */
    fun detail(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        val perSlot = slots.flatMapIndexed { i, s ->
            val t = s.target
            val p = if (slots.size > 1) "Channel ${i + 1}: " else ""
            listOf(
                "${p}Target game" to "${t.game.name} (id ${t.game.id.ifEmpty { "?" }}, slug ${t.game.slug})",
                "${p}Channel" to "${t.stream.login} (channel ${t.stream.channelId}, broadcast ${t.stream.broadcastId}, ${t.stream.viewers} viewers, playing ${t.stream.gameName})",
                "${p}Spade host" to android.net.Uri.parse(t.spadeUrl).host.orEmpty(),
                "${p}Unclaimed minutes at last reading" to s.lastMinutes.toString(),
                "${p}Minutes without credit" to s.withoutCredit.toString(),
                "${p}Minutes on this channel" to s.onTarget.toString(),
            )
        }
        return listOf("Channels" to "${slots.size} of $maxSlots") +
            (perSlot.ifEmpty { listOf("Target game" to "none") }) +
            listOf(
                "Idle ticks in a row" to idleTicks.toString(),
                "Channels skipped (stopped crediting)" to badChannels.filterValues { it > now }.entries.joinToString { "${it.key} until ${SystemInfo.time(it.value)}" }.ifEmpty { "none" },
                "Games cooling down" to cooldown.filterValues { it > now }.entries.joinToString { "${it.key} until ${SystemInfo.time(it.value)}" }.ifEmpty { "none" },
                "Minutes not counted (campaign not started)" to uncounted.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "none" },
                "All drops earned (skipped)" to prefs.allEarned.filterValues { it > now }.entries.joinToString { "${it.key} until ${SystemInfo.time(it.value)}" }.ifEmpty { "none" },
                "Twitch not counting (skipped)" to prefs.notCounting.filterValues { it > now }.entries.joinToString { "${it.key} until ${SystemInfo.time(it.value)}" }.ifEmpty { "none" },
                "Campaigns not counted alongside another" to countedInstead.entries.joinToString { (k, other) -> "${k.second.take(8)}… on ${k.first} (${other.take(8)}… counted instead)" }.ifEmpty { "none" },
                "Claims attempted" to claimAttempts.entries.joinToString { "${it.key.take(8)}… at ${SystemInfo.time(it.value)}" }.ifEmpty { "none" },
                "Twitch rewards" to prefs.rewardCampaigns.filter { RewardWatch.active(it, now) }.joinToString("; ") { r ->
                    val st = prefs.rewardProgress[r.id]
                    "${r.name} (groups ${r.watchGroups.joinToString { "${it.id.take(8)}… ${it.minutes} min" }}) → " +
                        (RewardWatch.gameFor(r, prefs.watchedGames, prefs.rewardGames)?.name ?: "not mined (suggested ${RewardWatch.suggest(r, prefs.watchedGames, st) ?: "none"})") +
                        (st?.let { " · session ${it.minutes}/${it.required}, today ${it.todayMinutes(now)} min, at ${SystemInfo.time(it.seenAt)}" + (if (it.pausedUntil > now) " · paused until ${SystemInfo.time(it.pausedUntil)} (${it.pauseReason})" else "") + " · days done ${it.doneDays.size}" } ?: "")
                }.ifEmpty { "none" },
                "Credited while not watched here (mined elsewhere?)" to (creditedElsewhere ?: "not seen"),
                "Claims Twitch accepts but hasn't delivered" to prefs.stuckClaims.entries.joinToString { "${it.key.take(8)}… ×${it.value.first}" }.ifEmpty { "none" },
            )
    }

    /**
     * Reward campaigns come with the game list, which may be hours old or saved by a version that didn't
     * keep their groups (then no reward can be matched to Twitch's session). Refresh it from here then.
     */
    private suspend fun refreshRewardsIfStale() {
        val now = System.currentTimeMillis()
        if (now - rewardsRefreshedAt < REWARDS_REFRESH_MS) return
        val stale = prefs.rewardCampaigns.any { it.groups.isEmpty() } || now - prefs.gameCatalogAt > REWARDS_REFRESH_MS
        if (!stale) return
        rewardsRefreshedAt = now
        dev.dropspike.twitch.GameCatalog.refresh(context, prefs, api)
            .onSuccess { DiagLog.i("miner: refreshed the game list for Twitch reward campaigns (${prefs.rewardCampaigns.size})") }
            .onFailure { DiagLog.i("miner: couldn't refresh Twitch reward campaigns: ${it.message}") }
    }

    suspend fun tick(): Pair<MinuteStatus, String> = try {
        mine()
    } finally {
        if (newClaims.isNotEmpty()) {
            MiningNotifications.claimed(context, prefs.key, newClaims.toList())
            newClaims.clear()
        }
    }

    /** Adds a claim to the rewards history, and to this minute's notification if it's new and [ours]. */
    private fun recordClaim(entry: ClaimEntry, ours: Boolean = true) {
        if (ClaimLog.record(entry) && ours) newClaims += entry
    }

    private suspend fun mine(): Pair<MinuteStatus, String> {
        refreshRewardsIfStale()
        val campaigns = try {
            api.inventoryCampaigns()
        } catch (e: Exception) {
            return MinuteStatus.Failed to "Inventory failed: ${e.message}"
        }
        this.campaigns = withDiscovered(campaigns)
        noteCreditElsewhere(campaigns)
        val openCount = campaigns.sumOf { openDrops(it).size }
        val doneUnclaimed = campaigns.sumOf { c -> c.drops.count { it.done && !it.claimed } }
        val channelCampaigns = campaigns.count { c -> c.drops.any { it.subOnly } }
        DiagLog.i("miner: inventory ${campaigns.size} campaigns ($channelCampaigns with sub drops), $openCount open drops, $doneUnclaimed finished-unclaimed")
        claimFinished(campaigns)
        forgetNotCounting(campaigns)
        recheckSkipped(campaigns)

        // Credit check per channel: did the game's unclaimed minutes go up since the last reading?
        for (slot in slots.toList()) {
            val reason = checkCredit(slot, campaigns) ?: higherReady(slot)
            if (reason != null) {
                DiagLog.i("miner: leaving ${slot.target.stream.login} (${slot.target.game.name}): $reason")
                slots.remove(slot)
            }
        }
        // Turning "two channels" off mid-session drops the second one.
        while (slots.size > maxSlots) slots.removeAt(slots.lastIndex).also { DiagLog.i("miner: leaving ${it.target.stream.login}: two channels turned off") }

        while (slots.size < maxSlots) {
            val taken = slots.map { key(it.target.game) }.toSet()
            val t = select(campaigns, exclude = taken) ?: break
            val rewardOnly = !hasOpenDrops(campaigns, t.game) && RewardWatch.due(prefs).any { key(it.game) == key(t.game) }
            val startMinutes = openFor(t.game, campaigns).flatMap { it.drops }.associate { it.id to it.minutes }
            slots += Slot(t, lastMinutes = gameMinutes(campaigns, t.game), startMinutes = startMinutes).apply {
                live = lastLive[key(t.game)]
                forDrops = !rewardOnly
            }
            DiagLog.i("miner: watching ${t.stream.login} for ${t.game.name}${if (slots.size > 1) " (second channel)" else ""}")
        }

        if (slots.isEmpty()) {
            now = null
            second = null
            idleTicks++
            describe = "Nothing to mine right now"
            return MinuteStatus.Idle to "No watched or in-progress game has a live drops channel"
        }
        idleTicks = 0

        val notes = mutableListOf<String>()
        var anyCredited = false
        var anySent = false
        for (slot in slots.toList()) {
            val t = slot.target
            slot.onTarget++
            val progress = "${t.game.name} · ${progressText(campaigns, t.game, slot.live)} via ${t.stream.login}"
            // Watching is the playlist pulse (watch() here, then twice more before the next tick).
            // The minute-watched heartbeat no longer earns drops but is still what the web player
            // sends, so it's kept, best effort.
            runCatching { api.sendMinuteWatched(t.spadeUrl, t.stream) }
                .onFailure { DiagLog.i("miner: heartbeat ${t.stream.login} failed: ${it.message}") }
            val watched = watch(slot)
            DiagLog.i("miner: ${t.stream.login}: ${slot.watches} playlist watch(es) in the last minute${if (watched) "" else ", latest failed"}")
            val ok = slot.watches > 0
            slot.watches = 0
            if (!ok) {
                slots.remove(slot)
                notes += "Couldn't watch ${t.stream.login}'s stream · $progress"
                continue
            }
            anySent = true
            if (slot.credited) anyCredited = true
            notes += if (slot.forDrops) progress else "${t.game.name} · ${rewardText(t.game)} via ${t.stream.login}"
        }
        this.campaigns = withDiscovered(campaigns)
        now = slots.getOrNull(0)?.let { snapshot(it, campaigns, now) }
        second = slots.getOrNull(1)?.let { snapshot(it, campaigns, second) }
        describe = slots.joinToString(" + ") { "${it.target.game.name} · ${if (it.forDrops) progressText(campaigns, it.target.game, it.live) else rewardText(it.target.game)}" }.ifEmpty { "Finding a channel" }
        val note = notes.joinToString(" + ")
        return when {
            anyCredited -> MinuteStatus.Credited to note
            anySent -> MinuteStatus.Sent to note
            else -> MinuteStatus.Failed to note
        }
    }

    /**
     * Twitch credits a couple of streams per account at a time. If a game this account isn't watching
     * here gains minutes, something else is mining the account (the other PocketDrop app, another
     * device, a browser tab) and may be taking the credit from the game watched here. Dec 2026:
     * Marathon went 170 → 180 while the beta watched Escape from Tarkov, which got nothing.
     */
    private fun noteCreditElsewhere(campaigns: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        for (slot in slots) recentlyWatched[key(slot.target.game)] = now
        val previous = dropMinutes
        dropMinutes = campaigns.flatMap { c -> c.drops.filter { it.required > 0 }.map { it.id to it.minutes } }.toMap()
        if (previous.isEmpty()) return
        for (c in campaigns) {
            // Credit can arrive minutes late, so a game watched here lately doesn't count.
            val gameKey = c.gameId.ifEmpty { c.gameName.lowercase() }
            val lately = recentlyWatched.entries.any { (k, at) -> now - at < RECENT_WATCH_MS && (k == gameKey || k == c.gameName.lowercase()) }
            if (lately) continue
            val gained = c.drops.firstOrNull { d -> d.required > 0 && (previous[d.id] ?: d.minutes) < d.minutes } ?: continue
            if (now - (elsewhereLoggedAt[gameKey] ?: 0L) < ELSEWHERE_LOG_MS) continue
            elsewhereLoggedAt[gameKey] = now
            val what = "${c.gameName} · ${gained.name} ${previous[gained.id]} → ${gained.minutes}"
            creditedElsewhere = "$what at ${SystemInfo.time(now)}"
            DiagLog.w(
                "miner: Twitch credited $what, which isn't being watched here: something else is mining this account " +
                    "(the other PocketDrop app, another device or a browser tab). Twitch only counts a couple of streams " +
                    "per account at a time, so the game watched here may get nothing",
            )
        }
    }

    /** Watches every current channel once; the service calls this between minute ticks. */
    suspend fun pulse() {
        for (slot in slots.toList()) watch(slot)
    }

    /** One playlist watch for [slot]: fetch the playlist URL if needed, then HEAD its chunks. */
    private suspend fun watch(slot: Slot): Boolean {
        val login = slot.target.stream.login
        return try {
            val url = slot.playlist ?: api.streamPlaylistUrl(login)?.also { slot.playlist = it }
                ?: throw java.io.IOException("no playable stream (offline?)")
            api.watchPlaylist(url)
            slot.watches++
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            slot.playlist = null // the URL expires; fetch a fresh one next time
            DiagLog.i("miner: playlist watch $login failed: ${e.message}")
            false
        }
    }

    /** Updates [slot]'s credit bookkeeping; returns why to leave the channel, or null to stay. */
    private suspend fun checkCredit(slot: Slot, campaigns: List<InvCampaign>): String? {
        val t = slot.target
        val minutes = gameMinutes(campaigns, t.game)
        val started = hasOpenDrops(campaigns, t.game)
        // Watching only for a Twitch reward campaign: there is no drop credit to check, just time.
        val due = if (started || slot.live != null) emptyList() else RewardWatch.due(prefs).filter { key(it.game) == key(t.game) }
        if (!started && slot.live == null && (due.isNotEmpty() || !slot.forDrops)) {
            slot.lastMinutes = minutes
            if (due.isEmpty()) return "no Twitch reward to watch for here now"
            slot.forDrops = false
            // Twitch's session on this channel says which reward group it is counting, and how far along.
            val session = runCatching { api.currentDrop(t.stream.channelId) }
                .onFailure { DiagLog.i("miner: session check on ${t.stream.login} failed: ${it.message}") }.getOrNull()
            val before = prefs.rewardProgress
            val stillDue = RewardWatch.observe(prefs, t.game, session) { r, groupId -> claimReward(r, groupId) }
            val after = prefs.rewardProgress
            slot.credited = due.any { d -> (after[d.reward.id]?.minutes ?: 0) > (before[d.reward.id]?.minutes ?: 0) && after[d.reward.id]?.seenAt != before[d.reward.id]?.seenAt }
            DiagLog.i("miner: ${t.game.name} on ${t.stream.login} for ${due.joinToString { it.reward.name }}; Twitch session ${session ?: "0/0"}")
            if (!stillDue) return "Twitch reward done or not counting here"
            return if (slot.onTarget >= 30) "periodic re-check" else null
        }
        // Twitch's inventory can leave out a campaign it is counting (Escape from Tarkov and Hearthstone
        // in Oct 2026 showed 356/480 and 63/420 in the session while missing from the inventory), so
        // while the game has nothing open there, the live session is read every minute and is the credit.
        val session = if (started) null else runCatching { api.currentDrop(t.stream.channelId) }
        // A Twitch reward campaign's group (e.g. GTA VI's daily hour) isn't a drop: RewardWatch handles it.
        val rewardGroupIds = prefs.rewardCampaigns.flatMap { r -> r.groups.map { it.id } }.toSet()
        val reading = session?.getOrNull()?.takeIf { it.required > 0 && it.dropId !in rewardGroupIds && t.game.matches("", it.gameName ?: t.game.name) }
        // Twitch can keep reporting a drop that was claimed long ago (Tarkov, Dec 2026: 602/15). That is
        // neither credit nor something to claim: go by the game's campaigns instead.
        val leftover = reading != null && reading.minutes >= reading.required && alreadyClaimed(t.game, reading.dropId, t.stream)
        val live = reading.takeUnless { leftover }
        val previous = slot.live
        val liveCredited = live != null && (previous?.let { it.dropId != live.dropId || live.minutes > it.minutes } ?: false)
        slot.live = live
        session?.getOrNull()?.let { RewardWatch.note(prefs, t.game, it) }
        if (live != null) lastLive[key(t.game)] = live else lastLive.remove(key(t.game))
        // The session went back to 0/0 right as a drop finished: that drop is waiting to be claimed
        // (Escape from Tarkov, Oct 2026: 479/480, then nothing counted until it was claimed).
        if (!started && live == null && previous != null && previous.minutes >= previous.required - 1) claimLive(t.game, previous.dropId, t.stream)
        slot.credited = (slot.lastMinutes >= 0 && minutes > slot.lastMinutes) || liveCredited
        // Evidence for "unlinked accounts still earn": say so the first time it happens per game.
        if (slot.credited && unlinkedEarning.add(key(t.game))) {
            val unlinkedCampaigns = campaigns.filter { t.game.matches(it.gameId, it.gameName) && !it.accountConnected }
            val watchedNeedsLink = prefs.watchedGames.any { it.needsLink && it.matches(t.game.id, t.game.name) }
            if (unlinkedCampaigns.isNotEmpty() || watchedNeedsLink) {
                DiagLog.i(
                    "miner: ${t.game.name} credited WITHOUT a linked game account (${unlinkedCampaigns.joinToString { it.name }.ifEmpty { "campaign not in inventory yet" }}): " +
                        "Twitch counts the time; the drops will need linking to claim",
                )
            }
        }
        if (slot.credited) {
            creditedOn[key(t.game)] = t.stream.login
            stalls.remove(key(t.game))
        }
        slot.withoutCredit = if (slot.credited) 0 else slot.withoutCredit + 1
        if (started || live != null) uncounted.remove(key(t.game)) else uncounted[key(t.game)] = (uncounted[key(t.game)] ?: 0) + 1
        DiagLog.i(
            "miner: ${t.game.name} unclaimed minutes ${slot.lastMinutes} → $minutes" +
                (if (started) "" else ", Twitch session ${live ?: "0/0"}") +
                " (${if (slot.credited) "credited" else "no change"}), ${slot.withoutCredit} min without credit, ${slot.onTarget} min on ${t.stream.login}",
        )
        slot.lastMinutes = minutes
        // A drop finished in the session but missing from the inventory has no claim button here; claim it directly.
        if (live != null && live.minutes >= live.required) {
            val claimed = claimLive(t.game, live.dropId, t.stream)
            // Twitch keeps counting a finished drop until it's claimed (The Witcher 3, Oct 2026: 383/180),
            // and nothing else counts meanwhile. If it can't be claimed from here, stop watching for it.
            if (!claimed && live.dropId !in claimedDrops && live.minutes >= live.required + FINISHED_GRACE_MIN) {
                // Another campaign of the game may still count (Tarkov, Dec 2026: the session stayed on one
                // campaign's finished drop while the next one was credited), so don't skip the game for it.
                gameDetails(t.game)
                val others = openFor(t.game, campaigns).filter { c -> c.drops.none { it.id == live.dropId } }
                if (others.isNotEmpty()) {
                    claimedDrops += live.dropId
                    slot.live = null
                    lastLive.remove(key(t.game))
                    DiagLog.w(
                        "miner: ${t.game.name} drop ${live.dropId.take(8)}… is finished (${live.minutes}/${live.required}) but couldn't be claimed from here; " +
                            "claim it at twitch.tv/drops/inventory. Carrying on with ${others.joinToString { it.name }}",
                    )
                    return "looking for a channel for the game's other drops"
                }
                val until = System.currentTimeMillis() + NOT_COUNTING_RETRY_MS
                prefs.notCounting = prefs.notCounting + (key(t.game) to until)
                sawCampaigns(t.game)
                DiagLog.w(
                    "miner: ${t.game.name} drop ${live.dropId.take(8)}… is finished (${live.minutes}/${live.required}) but couldn't be claimed from here; " +
                        "claim it at twitch.tv/drops/inventory. Skipping the game until ${SystemInfo.time(until)}",
                )
                return "finished drop waiting to be claimed on Twitch"
            }
        }
        // What's left may only count on other channels, or nothing may be left at all.
        if ((started || leftover) && RewardWatch.due(prefs).none { key(it.game) == key(t.game) }) {
            if (leftover) gameDetails(t.game)
            val open = openFor(t.game, campaigns)
            val known = details[key(t.game)]?.second.orEmpty()
            if (open.isEmpty() && known.isNotEmpty()) {
                markAllEarned(t.game, known)
                return "all drops earned"
            }
            if (open.isNotEmpty() && open.none { countsOn(it, t.stream.login) }) return "the drops left only count on other channels"
        }
        if (started && slot.withoutCredit == SESSION_CHECK_AT) {
            // Twitch can stop one minute short of a drop (Escape from Tarkov: 479/480 in Oct 2026, 59/60 for
            // 50 min on three channels in Dec 2026). Try claiming it; nothing else moves until it's done.
            val short = campaigns.filter { t.game.matches(it.gameId, it.gameName) }
                .flatMap { c -> openDrops(c).filter { it.minutes == it.required - 1 }.map { c to it } }
            for ((c, d) in short) {
                DiagLog.i("miner: ${t.game.name} · ${d.name} is stuck at ${d.minutes}/${d.required}; trying to claim it")
                if (claimDirect(c, d)) return "claimed ${d.name} one minute short"
            }
        }
        if (slot.withoutCredit == SESSION_CHECK_AT || slot.withoutCredit == SESSION_CHECK_AT * 2) {
            // Is Twitch still counting towards something else, e.g. a finished drop (the 4171/30 case)?
            val check = session ?: runCatching { api.currentDrop(t.stream.channelId) }
            DiagLog.i("miner: ${slot.withoutCredit} min without credit on ${t.stream.login}; Twitch current drop session: ${check.getOrNull() ?: check.exceptionOrNull()?.message ?: "none"}")
            val s = check.getOrNull()?.takeUnless { it.stuck && t.game.matches("", it.gameName ?: t.game.name) && alreadyClaimed(t.game, it.dropId, t.stream) }
            val otherGame = s?.gameName?.let { !t.game.matches("", it) } == true
            // A long-finished drop of another game that Twitch never lets go of (Dec 2026: a Just Chatting
            // drop at 4499/20, reported on every channel while GRAIN ROT credited normally) says nothing
            // about this channel; the usual no-credit limits decide instead.
            if (s != null && s.stuck && otherGame) {
                if (leftoverSessions.add(s.dropId)) {
                    DiagLog.i("miner: ignoring Twitch's leftover session ($s): it's another game's finished drop and doesn't stop ${t.game.name} counting")
                }
            } else if (s != null && (s.stuck || otherGame)) {
                cooldown[key(t.game)] = System.currentTimeMillis() + COOLDOWN_MS
                return if (s.stuck) "Twitch session stuck on a finished drop ($s)" else "Twitch is counting another game (${s.gameName})"
            }
        }
        // A campaign that hasn't started on the account gets longer: Twitch can take a while to add it.
        // If for NOT_COUNTING_LIMIT minutes in a row Twitch's session hasn't counted a drop for this
        // game (0/0), it won't (usually the game account isn't linked): skip the game for a while.
        if (!started && (uncounted[key(t.game)] ?: 0) >= NOT_COUNTING_LIMIT) {
            uncounted.remove(key(t.game))
            // Before blaming the account, look at the game's campaigns: everything may be earned already
            // (a fully claimed campaign leaves the inventory too, as Once Human's did in Oct 2026).
            val known = gameDetails(t.game, maxAgeMs = 0)
            if (known != null) {
                claimDetails(known)
                if (known.isNotEmpty() && known.none { openDrops(it).isNotEmpty() }) {
                    markAllEarned(t.game, known)
                    return "all drops earned"
                }
            }
            val until = System.currentTimeMillis() + NOT_COUNTING_RETRY_MS
            prefs.notCounting = prefs.notCounting + (key(t.game) to until)
            sawCampaigns(t.game)
            val unlinked = known?.firstOrNull { openDrops(it).isNotEmpty() && !it.accountConnected }
            val link = unlinked?.linkUrl ?: prefs.watchedGames.firstOrNull { it.matches(t.game.id, t.game.name) }?.linkUrl
            DiagLog.w(
                "miner: Twitch didn't count ${t.game.name} for $NOT_COUNTING_LIMIT min (session 0/0); " +
                    (if (unlinked != null) "the game account isn't linked for ${unlinked.name}" else "the game account may need linking") +
                    "${link?.let { " ($it)" } ?: ""}. Skipping it until ${SystemInfo.time(until)}",
            )
            return "Twitch isn't counting this game (0/0 for $NOT_COUNTING_LIMIT min)"
        }
        return when {
            // Twitch credits in bursts (sometimes 6+ minutes apart), so give it a while before giving up.
            (started || live != null) && slot.withoutCredit >= NO_CREDIT_LIMIT -> "no progress in $NO_CREDIT_LIMIT min".also {
                val k = key(t.game)
                val streak = (stalls[k] ?: 0) + 1
                stalls[k] = streak
                badChannels[t.stream.login] = System.currentTimeMillis() + BAD_CHANNEL_MS
                if (streak >= STALLS_BEFORE_COOLDOWN) {
                    // Stalled again at the same progress: Twitch isn't going to move it soon, so each
                    // rest doubles (30 min, 1 h, 2 h, 4 h) instead of coming back every 30 min to wait
                    // another 20 (Dec 2026: Tarkov at 59/60 pulled the miner off games that were counting).
                    val again = stalledAt[k]?.takeIf { it.first == minutes }?.second?.plus(1) ?: 0
                    stalledAt[k] = minutes to again
                    cooldown[k] = System.currentTimeMillis() + COOLDOWN_MS * (1L shl again.coerceAtMost(3))
                    DiagLog.i("miner: skipping ${t.stream.login}; ${t.game.name} stalled on $streak channels in a row, so it rests until ${SystemInfo.time(cooldown.getValue(k))}")
                } else {
                    DiagLog.i("miner: skipping ${t.stream.login} for ${t.game.name} until ${SystemInfo.time(badChannels.getValue(t.stream.login))}; trying another of its channels")
                }
            }
            // Everything for this game is earned (and it isn't just not started yet).
            hasCampaign(campaigns, t.game) && openFor(t.game, campaigns).isEmpty() && live == null -> "all drops earned"
            // Re-check the pick periodically: the channel may have gone offline or changed game.
            slot.onTarget >= 30 -> "periodic re-check".also { noteCountedTogether(slot, campaigns) }
            else -> null
        }
    }

    /**
     * Leave a game when one higher in the user's order has come off its cooldown while this one was being
     * watched, rather than staying up to 30 min (Dec 2026: Warhammer, 25th, kept the slot after Tarkov's
     * cooldown ended). Fires once per cooldown: a slot started after it ended doesn't see it.
     */
    private fun higherReady(slot: Slot): String? {
        val now = System.currentTimeMillis()
        val order = prefs.watchedGames
        val mine = order.indexOfFirst { key(it) == key(slot.target.game) }.let { if (it < 0) order.size else it }
        val back = order.take(mine).firstOrNull { g ->
            listOfNotNull(cooldown[key(g)], reopened[key(g)]).any { it in slot.since..now }
        } ?: return null
        return "${back.name} is higher in your list and can be tried again"
    }

    /**
     * Claims a drop the live session shows as finished; the inventory doesn't list it, so its campaign is
     * looked up, first among the game's dashboard campaigns, then the ones [stream]'s channel counts towards.
     * True when Twitch accepted the claim.
     */
    private suspend fun claimLive(game: WatchedGame, dropId: String, stream: LiveStream): Boolean {
        if (System.currentTimeMillis() - (liveClaimAttempts[dropId] ?: 0L) < COOLDOWN_MS) return false
        fun find(list: List<InvCampaign>?) = list?.firstNotNullOfOrNull { c -> c.drops.firstOrNull { it.id == dropId }?.let { c to it } }
        val found = find(gameDetails(game, maxAgeMs = 0)) ?: find(channelCampaigns(stream, maxAgeMs = 0))
        if (found == null) {
            liveClaimAttempts[dropId] = System.currentTimeMillis()
            DiagLog.i("miner: ${game.name} drop ${dropId.take(8)}… finished, but no campaign Twitch lists has it; claim it on Twitch")
            return false
        }
        if (found.second.claimed) {
            claimedDrops += dropId
            return true
        }
        return claimDirect(found.first, found.second)
    }

    /** Whether a finished drop the live session reports is one the account has already claimed. */
    private suspend fun alreadyClaimed(game: WatchedGame, dropId: String, stream: LiveStream): Boolean {
        if (dropId in claimedDrops) return true
        fun find(list: List<InvCampaign>?) = list?.firstNotNullOfOrNull { c -> c.drops.firstOrNull { it.id == dropId } }
        val drop = find(gameDetails(game)) ?: find(channelCampaigns(stream)) ?: return false
        if (!drop.claimed) return false
        claimedDrops += dropId
        DiagLog.i("miner: ignoring Twitch's leftover session on ${game.name} · ${drop.name}: it's already claimed")
        return true
    }

    /** Claims every finished, unclaimed drop in [known] (campaigns from gameDetails). */
    private suspend fun claimDetails(known: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        for (c in known) for (d in c.drops) {
            if (d.required > 0 && d.done && !d.claimed && (prefs.stuckClaims[d.id]?.second ?: 0L) <= now) claimDirect(c, d)
        }
    }

    /**
     * Claims a drop found outside the inventory. Without an instance id the claim id is built as
     * TwitchDropsMiner does (inventory.py generate_claim): "userId#campaignId#dropId".
     */
    private suspend fun claimDirect(c: InvCampaign, d: InvDrop): Boolean {
        val now = System.currentTimeMillis()
        if (now - (liveClaimAttempts[d.id] ?: 0L) < COOLDOWN_MS) return false
        liveClaimAttempts[d.id] = now
        val userId = prefs.userId ?: return false
        if (!IntegrityRenewer.ensureFresh(context, prefs, api.defaultOrigin().url)) {
            DiagLog.i("miner: ${c.gameName} · ${d.name} is finished, but no integrity token to claim it")
            return false
        }
        val result = runCatching { api.claimDrop(d.instanceId ?: "$userId#${c.id}#${d.id}") }
        DiagLog.i("miner: claim ${c.gameName} · ${d.name} (not in the inventory) → ${result.getOrElse { it.message }}")
        val status = result.getOrNull() ?: return false
        val ok = status == "ELIGIBLE_FOR_ALL" || status == "DROP_INSTANCE_ALREADY_CLAIMED"
        if (ok) {
            recordClaim(ClaimEntry(now, c.gameName, c.gameId, c.name, d.name, d.imageUrl, "CLAIMED", prefs.key), ours = status == "ELIGIBLE_FOR_ALL")
            details.remove(key(WatchedGame(c.gameId, c.gameName, "")))
            channelDetails.clear() // they hold the same drops, as unclaimed
            discovered[c.id] = c.copy(drops = c.drops.map { if (it.id == d.id) it.copy(claimed = true) else it })
        }
        return ok
    }

    /**
     * Every active campaign of [game] with our progress (dashboard + DropCampaignDetails), cached for
     * [maxAgeMs]. Null when it couldn't be read. For games with nothing open in the inventory.
     */
    private suspend fun gameDetails(game: WatchedGame, maxAgeMs: Long = DETAILS_MAX_AGE_MS): List<InvCampaign>? {
        val now = System.currentTimeMillis()
        details[key(game)]?.let { (at, list) -> if (now - at <= maxAgeMs) return list }
        if (!IntegrityRenewer.ensureFresh(context, prefs, api.defaultOrigin().url)) return null
        val list = runCatching { api.gameCampaigns(game) }
            .onFailure { DiagLog.i("miner: reading ${game.name}'s campaigns failed: ${it.message}") }
            .getOrNull() ?: return null
        details[key(game)] = now to list
        remember(list)
        DiagLog.i("miner: ${game.name} campaigns: ${describeCampaigns(list)}")
        return list
    }

    /**
     * The campaigns [stream]'s channel counts towards (any game), cached for [maxAgeMs]; null when
     * they couldn't be read. Finds campaigns the dashboard doesn't list.
     */
    private suspend fun channelCampaigns(stream: LiveStream, maxAgeMs: Long = DETAILS_MAX_AGE_MS): List<InvCampaign>? {
        val now = System.currentTimeMillis()
        channelDetails[stream.channelId]?.let { (at, list) -> if (now - at <= maxAgeMs) return list.filter { rewardFor(it) == null } }
        if (!IntegrityRenewer.ensureFresh(context, prefs, api.defaultOrigin().url)) return null
        val list = runCatching { api.channelCampaigns(stream.channelId) }
            .onFailure { DiagLog.i("miner: reading ${stream.login}'s campaigns failed: ${it.message}") }
            .getOrNull() ?: return null
        channelDetails[stream.channelId] = now to list
        remember(list)
        DiagLog.i("miner: ${stream.login} counts towards: ${describeCampaigns(list, withGame = true)}")
        return list.filter { rewardFor(it) == null }
    }

    private fun remember(list: List<InvCampaign>) {
        for (c in list) if (c.drops.any { it.required > 0 } && rewardFor(c) == null) discovered[c.id] = c
    }

    /**
     * The Twitch reward campaign [c] is the drop-campaign side of, if any. Twitch lists reward campaigns
     * (GTAVI Launch Celebration, Nov 2026) as drop campaigns too, under the game "Special Events", with an
     * account link and no progress. They're shown and mined as rewards, not as drop campaigns.
     */
    private fun rewardFor(c: InvCampaign): RewardCampaign? {
        val ids = c.drops.map { it.id }.toSet()
        return prefs.rewardCampaigns.firstOrNull { r ->
            r.id == c.id || r.name.equals(c.name, ignoreCase = true) || r.groups.any { it.id in ids }
        }
    }

    /**
     * Claims a finished reward group (on Twitch: opening its chest). Tries the id built as for drops,
     * "userId#campaignId#groupId", with the reward campaign's id and then its drop-campaign twin's.
     */
    private suspend fun claimReward(r: RewardCampaign, groupId: String): Boolean {
        val now = System.currentTimeMillis()
        val key = "reward:$groupId"
        if (now - (claimAttempts[key] ?: 0L) < COOLDOWN_MS) return false
        claimAttempts[key] = now
        val userId = prefs.userId ?: return false
        if (!IntegrityRenewer.ensureFresh(context, prefs, api.defaultOrigin().url)) {
            DiagLog.i("rewards: ${r.name}: finished, but no integrity token to claim it")
            return false
        }
        val twins = (channelDetails.values.flatMap { it.second } + discovered.values)
            .filter { rewardFor(it)?.id == r.id && it.id != r.id }.map { it.id }.distinct()
        for (campaignId in listOf(r.id) + twins) {
            val result = runCatching { api.claimDrop("$userId#$campaignId#$groupId") }
            DiagLog.i("rewards: claim ${r.name} group ${groupId.take(8)}… via campaign ${campaignId.take(8)}… → ${result.getOrElse { it.message }}")
            val status = result.getOrNull() ?: continue
            // "Already claimed" can mean an earlier day's chest, so only a fresh claim counts.
            if (status == "ELIGIBLE_FOR_ALL") {
                recordClaim(ClaimEntry(now, r.game.ifEmpty { r.brand }, "", r.name, r.rewards.joinToString().ifEmpty { "Twitch reward" }, r.imageUrl, "CLAIMED", prefs.key))
                return true
            }
        }
        return false
    }

    private fun describeCampaigns(list: List<InvCampaign>, withGame: Boolean = false) = list.joinToString { c ->
        (if (withGame) "${c.gameName}: " else "") + "${c.name} [" + c.drops.filter { it.required > 0 || it.subOnly }.joinToString { d ->
            if (d.subOnly) "${d.requiredSubs} sub(s)${if (d.claimed) " claimed" else ""}"
            else "${d.minutes}/${d.required}${if (d.claimed) " claimed" else if (d.done) " done" else ""}"
        } + "]" + (if (c.allowedLogins.isNotEmpty()) " only on ${c.allowedLogins.take(3).joinToString()}" else "") +
            (if (!c.accountConnected) " (not linked)" else "")
    }.ifEmpty { "none active" }

    /**
     * The inventory plus campaigns found elsewhere (e.g. Once Human's streamer-only ones, which Twitch's
     * inventory only lists once they've started), with the live session's minutes on the drop it's counting.
     */
    private fun withDiscovered(inventory: List<InvCampaign>): List<InvCampaign> {
        val now = System.currentTimeMillis()
        val have = inventory.map { it.id }.toSet()
        val lives = slots.mapNotNull { it.live }.associateBy { it.dropId }
        val extra = discovered.values.filter { c ->
            c.id !in have && rewardFor(c) == null && c.endsAtMs > now && c.drops.any { d -> d.required > 0 && !d.claimed && d.endsAtMs > now }
        }.map { c ->
            c.copy(drops = c.drops.map { d -> lives[d.id]?.let { d.copy(minutes = maxOf(d.minutes, it.minutes)) } ?: d })
        }
        return inventory + extra
    }

    private fun markAllEarned(game: WatchedGame, known: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        val until = minOf(known.maxOfOrNull { it.endsAtMs } ?: now, now + ALL_EARNED_RETRY_MS).coerceAtLeast(now + COOLDOWN_MS)
        prefs.allEarned = prefs.allEarned + (key(game) to until)
        sawCampaigns(game, known)
        DiagLog.i("miner: every drop of ${game.name} is earned; skipping it until ${SystemInfo.time(until)}")
    }

    private fun snapshot(slot: Slot, campaigns: List<InvCampaign>, previous: MiningNow?): MiningNow {
        val t = slot.target
        val drop = campaigns.filter { t.game.matches(it.gameId, it.gameName) }
            .flatMap { c -> openDrops(c).map { c to it } }
            .maxByOrNull { (_, d) -> d.minutes.toFloat() / d.required }
        val live = slot.live.takeIf { drop == null }
        return MiningNow(
            game = t.game.copy(id = t.game.id.ifEmpty { t.stream.gameId }),
            channel = t.stream.login,
            viewers = t.stream.viewers,
            campaign = drop?.first?.name,
            drop = drop?.second?.name ?: live?.let { "Drop in progress" },
            minutes = drop?.second?.minutes ?: live?.minutes ?: 0,
            required = drop?.second?.required ?: live?.required ?: 0,
            since = previous?.takeIf { it.channel == t.stream.login }?.since ?: slot.since,
        )
    }

    /** Records which of [game]'s campaigns were known when it was skipped or tied to certain channels. */
    private fun sawCampaigns(game: WatchedGame, known: List<InvCampaign> = details[key(game)]?.second.orEmpty()) {
        val k = key(game)
        val seen = prefs.seenCampaigns
        val now = (seen[k].orEmpty() + known.map { it.id }).distinct()
        if (seen[k] != now) prefs.seenCampaigns = seen + (k to now)
    }

    /**
     * Looks for campaigns that appeared since a watched game was skipped (everything earned, or not
     * counted) or tied to certain channels, and tries the game again at once when there is one. Dec 2026:
     * Tarkov's day 2 started while the game was being skipped for hours, and neither the miner nor the
     * wake check looked at it. One request covers every game.
     */
    private suspend fun recheckSkipped(campaigns: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        if (now - skippedCheckedAt < SKIPPED_CHECK_MS) return
        val skipped = (prefs.allEarned + prefs.notCounting).filterValues { it > now }.keys + prefs.channelOnly.filterValues { it.first > now }.keys
        val games = prefs.watchedGames.filter { key(it) in skipped }
        if (games.isEmpty()) return
        skippedCheckedAt = now
        if (!IntegrityRenewer.ensureFresh(context, prefs, api.defaultOrigin().url)) return
        val active = runCatching { api.dashboard(useIntegrity = true).campaigns }
            .onFailure { DiagLog.i("miner: checking skipped games for new drops failed: ${it.message}") }
            .getOrNull()?.filter { it.status == "ACTIVE" && it.endsAtMs > now } ?: return
        val seen = prefs.seenCampaigns
        val updated = seen.toMutableMap()
        for (game in games) {
            val k = key(game)
            val current = active.filter { game.matches(it.gameId, it.game) }
            // Kept to what's active now, so each new campaign ends a skip once and old ones are forgotten.
            updated[k] = current.map { it.id }
            val fresh = current.filter { c -> c.id !in seen[k].orEmpty() && campaigns.none { it.id == c.id && openDrops(it).isEmpty() } }
            if (fresh.isEmpty()) continue
            DiagLog.i("miner: ${game.name} has new drops (${fresh.joinToString { it.name }}); trying it again")
            prefs.allEarned = prefs.allEarned - k
            prefs.notCounting = prefs.notCounting - k
            prefs.channelOnly = prefs.channelOnly - k
            details.remove(k)
            uncounted.remove(k)
            reopened[k] = now
        }
        if (updated != seen) prefs.seenCampaigns = updated
        DiagLog.i("miner: checked ${games.size} skipped game(s) for new drops: ${games.joinToString { it.name }}")
    }

    /** Is anything minable right now? Used by the background wake check; sends nothing. */
    suspend fun hasWork(): String? {
        val campaigns = api.inventoryCampaigns()
        recheckSkipped(campaigns)
        var canAsk = true
        for (game in candidates(campaigns)) {
            val forReward = RewardWatch.due(prefs).any { key(it.game) == key(game) }
            // Ask Twitch about campaigns the inventory doesn't list when they decide the answer: the game was
            // just given another try, or what the inventory has is earned or tied to certain channels.
            val anywhere = campaigns.any { game.matches(it.gameId, it.gameName) && it.allowedLogins.isEmpty() && openDrops(it).isNotEmpty() }
            if (canAsk && !anywhere && (key(game) in reopened || hasCampaign(campaigns, game))) canAsk = gameDetails(game) != null
            val known = details[key(game)]?.second.orEmpty()
            if (!forReward && openFor(game, campaigns).isEmpty() && (known.isNotEmpty() || hasCampaign(campaigns, game))) {
                if (known.isNotEmpty() && known.none { c -> c.drops.any { it.done && !it.claimed } }) markAllEarned(game, known)
                continue
            }
            val stream = runCatching { streamFor(game, campaigns, forReward, probe = false) }.getOrNull() ?: continue
            return "${game.name} is live on ${stream.login}"
        }
        return null
    }

    /** Watched games first (user order), then in-progress games closest to finishing. */
    private fun candidates(campaigns: List<InvCampaign>): List<WatchedGame> {
        val now = System.currentTimeMillis()
        val watched = prefs.watchedGames.filter {
            // A watched game is worth trying unless its campaigns are in the inventory and fully earned
            // (and Twitch, once asked, lists no others),
            // or (with "mine unlinked" off) none of its campaigns can be claimed without a linked account.
            (!hasCampaign(campaigns, it) || openFor(it, campaigns).isNotEmpty() || key(it) !in details) &&
                (prefs.mineUnlinked || !(it.needsLink && !hasCampaign(campaigns, it)))
        }
        val inProgress = if (prefs.onlyWatched) emptyList() else campaigns
            .filter { it.endsAtMs > now }
            .flatMap { c -> openDrops(c).map { c to it } }
            .sortedByDescending { (_, d) -> d.minutes.toFloat() / d.required }
            .map { (c, _) -> WatchedGame(c.gameId, c.gameName, c.gameSlug ?: slugOf(c.gameName)) }
        val notCounting = prefs.notCounting
        val allEarned = prefs.allEarned
        // Games owed time for a Twitch reward campaign are candidates whatever their drops say (the
        // reward's minutes don't show in the inventory), but in their place in the user's order: a
        // reward on game 23 mustn't jump ahead of drops on game 1 (Dec 2026: Fallout 76 over Tarkov).
        val rewardKeys = RewardWatch.due(prefs, now).map { key(it.game) }.toSet()
        val usable = (watched + inProgress)
            .filter { (cooldown[key(it)] ?: 0L) < now && (notCounting[key(it)] ?: 0L) < now && (allEarned[key(it)] ?: 0L) < now }
        val usableKeys = usable.map { key(it) }.toSet()
        val watchedInOrder = prefs.watchedGames.filter { key(it) in rewardKeys || key(it) in usableKeys }
        return (watchedInOrder + usable).distinctBy { key(it) }
    }

    /** Clears "not counting" and "all earned" marks that have expired, or whose game has open drops again. */
    private fun forgetNotCounting(campaigns: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        fun keep(marks: Map<String, Long>) = marks.filter { (k, until) ->
            until > now && campaigns.none { key(WatchedGame(it.gameId, it.gameName, "")) == k && openDrops(it).isNotEmpty() }
        }
        val marks = prefs.notCounting
        val kept = keep(marks)
        if (kept.size != marks.size) {
            DiagLog.i("miner: counting again: ${(marks.keys - kept.keys).joinToString()}")
            prefs.notCounting = kept
        }
        val earned = prefs.allEarned
        val earnedKept = keep(earned)
        if (earnedKept.size != earned.size) prefs.allEarned = earnedKept
    }

    private suspend fun select(campaigns: List<InvCampaign>, exclude: Set<String> = emptySet()): Target? {
        val list = candidates(campaigns).filter { key(it) !in exclude }
        val now = System.currentTimeMillis()
        val cooling = cooldown.filterValues { it > now }.keys
        val unlinked = if (prefs.mineUnlinked) emptyList() else prefs.watchedGames.filter { it.needsLink && !hasCampaign(campaigns, it) }
        DiagLog.i(
            "miner: choosing from ${list.size} candidate game(s): ${list.joinToString { it.name }.ifEmpty { "none" }}" +
                (if (unlinked.isNotEmpty()) " · skipped, account not linked: ${unlinked.joinToString { it.name }}" else "") +
                (if (cooling.isNotEmpty()) " · cooling down: ${cooling.joinToString()}" else "") +
                " · watched=${prefs.watchedGames.size}, onlyWatched=${prefs.onlyWatched}",
        )
        val rewardDue = RewardWatch.due(prefs)
        if (rewardDue.isNotEmpty()) DiagLog.i("miner: Twitch rewards to watch for: ${rewardDue.joinToString { "${it.reward.name} → ${it.game.name}" + (it.state?.takeIf { s -> s.required > 0 }?.let { s -> " (last seen ${s.minutes}/${s.required} min)" } ?: "") }}")
        for (game in list) {
            val forReward = rewardDue.any { key(it.game) == key(game) }
            // The inventory only lists campaigns that have started on the account, so ask Twitch for the
            // rest: with something open, there may be more drops that count on certain channels; with
            // nothing open, it may be not started, fully claimed or finished but unclaimed.
            val started = hasOpenDrops(campaigns, game)
            if (!forReward || started) {
                val known = gameDetails(game)
                if (known != null && !started) {
                    claimDetails(known)
                    if (known.isNotEmpty() && known.none { openDrops(it).isNotEmpty() }) {
                        markAllEarned(game, known)
                        continue
                    }
                }
                // Everything the inventory has is earned, and no other campaign is known.
                if (!forReward && hasCampaign(campaigns, game) && openFor(game, campaigns).isEmpty()) continue
            }
            val stream = runCatching { streamFor(game, campaigns, forReward) }.getOrElse {
                DiagLog.i("miner: channel search for ${game.name} failed: ${it.message}")
                null
            } ?: run {
                DiagLog.i("miner: ${game.name}: no live drops-enabled channel")
                null
            } ?: continue
            DiagLog.i("miner: ${game.name}: picked ${stream.login} (${stream.viewers} viewers, broadcast ${stream.broadcastId}, playing ${stream.gameName})")
            val spade = runCatching { api.spadeUrl(stream.login) }.getOrElse {
                DiagLog.i("miner: spade URL for ${stream.login} failed: ${it.message}")
                null
            } ?: continue
            DiagLog.i("miner: ${stream.login}: spade endpoint ${android.net.Uri.parse(spade).host}")
            return Target(game, stream, spade)
        }
        return null
    }

    /** [findStream], and for a reward campaign's game any live drops-enabled channel playing it. */
    private suspend fun streamFor(game: WatchedGame, campaigns: List<InvCampaign>, forReward: Boolean, probe: Boolean = true): LiveStream? {
        findStream(game, campaigns, probe)?.let { return it }
        if (!forReward) return null
        return api.liveStreams(game).firstOrNull { usable(it.login) }
            ?.also { DiagLog.i("miner: ${game.name}: no channel for its drops, watching ${it.login} for its Twitch reward") }
    }

    /**
     * [game]'s campaigns with something left to watch for: the inventory's, plus those only [gameDetails]
     * knows (not started on the account yet, e.g. Once Human's streamer-only ones).
     */
    private fun openFor(game: WatchedGame, campaigns: List<InvCampaign>): List<InvCampaign> {
        val inventory = campaigns.filter { game.matches(it.gameId, it.gameName) }
        val have = inventory.map { it.id }.toSet()
        val others = details[key(game)]?.second.orEmpty()
            .filter { it.id !in have && rewardFor(it) == null && (prefs.mineUnlinked || it.accountConnected) }
        return (inventory + others).filter { openDrops(it).isNotEmpty() }
    }

    private fun countsOn(c: InvCampaign, login: String) =
        c.allowedLogins.isEmpty() || c.allowedLogins.any { it.equals(login, ignoreCase = true) }

    /**
     * After half an hour on a channel that should count towards several of the game's campaigns: did they
     * all move? If only some did, Twitch counts them one at a time there, and the next pick allows for it.
     */
    private fun noteCountedTogether(slot: Slot, campaigns: List<InvCampaign>) {
        val login = slot.target.stream.login.lowercase()
        val here = openFor(slot.target.game, campaigns).filter { c -> countsOn(c, login) && c.drops.all { it.id in slot.startMinutes } }
        if (here.size < 2) return
        val gained = here.associateWith { c -> c.drops.maxOf { it.minutes - slot.startMinutes.getValue(it.id) } }
        val counted = here.filter { gained.getValue(it) > 0 }
        val best = counted.maxByOrNull { gained.getValue(it) } ?: return
        if (gained.getValue(best) < COUNTED_MIN) return
        counted.forEach { countedInstead.remove(login to it.id) }
        val missed = here - counted.toSet()
        missed.forEach { countedInstead[login to it.id] = best.id }
        DiagLog.i(
            "miner: in ${slot.onTarget} min on $login Twitch counted ${counted.joinToString { "${it.name} (${it.id.take(8)}…) +${gained.getValue(it)}" }}" +
                if (missed.isEmpty()) "" else ", but not ${missed.joinToString { "${it.name} (${it.id.take(8)}…)" }}",
        )
    }

    /** The first of [logins] (at most 15 are asked) that is live and playing [game]. */
    private suspend fun firstLive(game: WatchedGame, logins: List<String>): LiveStream? {
        for (login in logins.filter(::usable).take(15)) {
            val s = runCatching { api.streamInfo(login) }.getOrNull() ?: continue
            if (game.matches(s.gameId, s.gameName)) return s
            DiagLog.i("miner: ${game.name}: $login is live but playing ${s.gameName}")
        }
        return null
    }

    /** The best live channel for [game]'s unfinished campaigns, by [ChannelPlanner]'s rules. */
    private suspend fun bestStream(game: WatchedGame, open: List<InvCampaign>): LiveStream? {
        val tied = open.filter { it.allowedLogins.isNotEmpty() }
        // A long list of allowed channels (Tarkov, Dec 2026: 953) is mostly offline, so look for them among
        // the game's live drops-enabled channels first, and ask one by one only when none is there.
        val directory = runCatching { api.liveStreams(game, limit = if (tied.isEmpty()) 20 else 100) }
            .onFailure { DiagLog.i("miner: ${game.name}: reading its live channels failed: ${it.message}") }
            .getOrDefault(emptyList())
            .filter { usable(it.login) }
        DiagLog.i("miner: ${game.name} (slug ${game.slug}): ${directory.size} live drops-enabled channel(s)${directory.take(3).joinToString(prefix = if (directory.isEmpty()) "" else ": ") { "${it.login}/${it.viewers}" }}")
        // Escape from Tarkov (Oct 2026) counted on mrs_boocifer but stayed 0/0 on realkraftyy: between
        // channels that count towards the same campaigns, go back to the one that last counted.
        val last = creditedOn[key(game)]?.takeIf(::usable)?.let { login ->
            directory.firstOrNull { it.login.equals(login, ignoreCase = true) } ?: firstLive(game, listOf(login))
        }
        val listed = (listOfNotNull(last) + directory).distinctBy { it.login.lowercase() }
        val asked = tied.filter { c -> listed.none { countsOn(c, it.login) } }.mapNotNull { c ->
            DiagLog.i("miner: ${game.name}: ${c.name} only counts on ${c.allowedLogins.size} channel(s), checking ${c.allowedLogins.filter(::usable).take(15).joinToString()}")
            firstLive(game, c.allowedLogins)
        }
        val streams = (listed + asked).distinctBy { it.login.lowercase() }
        val options = streams.map { s -> ChannelPlanner.Option(s.login, dropsEnabled = listed.any { it.login == s.login }) }
        val goals = open.map { c ->
            val left = openDrops(c)
            // Drops that only start once an earlier one is claimed come on top.
            val later = c.drops.filter { !it.claimed && !it.done && !it.preconditionsMet && it.required > 0 }.sumOf { it.required - it.minutes }
            ChannelPlanner.Goal(
                id = c.id,
                only = c.allowedLogins.map { it.lowercase() }.toSet(),
                next = left.minOf { it.required - it.minutes },
                remaining = left.maxOf { it.required - it.minutes } + later,
                endsAtMs = c.endsAtMs,
            )
        }
        val pick = ChannelPlanner.pick(options, goals, System.currentTimeMillis(), countedInstead) ?: return null
        if (open.size > 1) {
            val counts = ChannelPlanner.covers(pick, goals, countedInstead).map { it.id }.toSet()
            DiagLog.i("miner: ${game.name}: ${pick.login} counts towards ${counts.size} of ${open.size} unfinished campaigns: ${open.filter { it.id in counts }.joinToString { "${it.name} (${it.id.take(8)}…)" }}")
        }
        return streams.first { it.login == pick.login }
    }

    private suspend fun findStream(game: WatchedGame, campaigns: List<InvCampaign>, probe: Boolean = true): LiveStream? {
        val open = openFor(game, campaigns)
        val k = key(game)
        if (open.isNotEmpty()) {
            // Remember when what's left only counts on certain channels, for the wake check's fresh miner.
            val list = if (open.any { it.allowedLogins.isEmpty() }) emptyList() else open.flatMap { it.allowedLogins }.distinct()
            val stored = prefs.channelOnly
            if (list.isNotEmpty()) {
                val until = open.minOf { it.endsAtMs }
                if (stored[k] != until to list) prefs.channelOnly = stored + (k to (until to list))
                sawCampaigns(game)
            } else if (k in stored) {
                prefs.channelOnly = stored - k
            }
            return bestStream(game, open)
        }
        val acl = prefs.channelOnly[k]?.takeIf { it.first > System.currentTimeMillis() }?.second.orEmpty()
        if (acl.isNotEmpty()) {
            val allowed = acl.map { it.lowercase() }.toSet()
            runCatching { api.liveStreams(game, limit = 100) }.getOrNull().orEmpty()
                .firstOrNull { it.login.lowercase() in allowed && usable(it.login) }
                ?.let { return it }
            return firstLive(game, acl)
        }
        // Nothing is known about the game's campaigns (they can be missing from the dashboard too): go back
        // to the channel that last counted.
        creditedOn[key(game)]?.takeIf(::usable)?.let { login ->
            val s = runCatching { api.streamInfo(login) }.getOrNull()
            if (s != null && game.matches(s.gameId, s.gameName)) return s
        }
        val streams = api.liveStreams(game).filter { usable(it.login) }
        DiagLog.i("miner: ${game.name} (slug ${game.slug}): ${streams.size} live drops-enabled channel(s)${streams.take(3).joinToString(prefix = if (streams.isEmpty()) "" else ": ") { "${it.login}/${it.viewers}" }}")
        // Nothing about this game's campaigns is known (not in the inventory, not on the dashboard): ask a
        // few channels what they count towards and take one with an open watch campaign for the game.
        if (probe && streams.isNotEmpty()) {
            var asked = 0
            for (s in streams.take(CHANNEL_PROBES)) {
                val counts = channelCampaigns(s) ?: continue
                asked++
                val claimable = counts.filter { game.matches(it.gameId, it.gameName) }
                claimDetails(claimable)
                if (claimable.any { openDrops(it).isNotEmpty() }) return s
            }
            if (asked > 0) {
                DiagLog.i("miner: ${game.name}: none of $asked channel(s) asked counts towards an open watch campaign for it")
                return null
            }
        }
        return streams.firstOrNull()
    }

    private fun openDrops(c: InvCampaign) = c.drops.filter {
        !it.claimed && !it.done && it.preconditionsMet && it.required > 0 && it.endsAtMs > System.currentTimeMillis()
    }

    // Only campaigns with something to watch for: a subscription-only campaign in the inventory
    // (e.g. a chat badge) says nothing about whether the game's watch campaign is finished.
    private fun hasCampaign(campaigns: List<InvCampaign>, game: WatchedGame) =
        campaigns.any { c -> game.matches(c.gameId, c.gameName) && c.drops.any { it.required > 0 } }

    private fun hasOpenDrops(campaigns: List<InvCampaign>, game: WatchedGame) =
        campaigns.any { game.matches(it.gameId, it.gameName) && openDrops(it).isNotEmpty() }

    private fun gameMinutes(campaigns: List<InvCampaign>, game: WatchedGame) =
        campaigns.filter { game.matches(it.gameId, it.gameName) }.sumOf { c -> c.drops.filter { !it.claimed }.sumOf { it.minutes } }

    private fun rewardText(game: WatchedGame): String {
        val states = prefs.rewardProgress
        return RewardWatch.due(prefs).filter { key(it.game) == key(game) }.joinToString { d ->
            val st = states[d.reward.id]
            d.reward.name + (st?.takeIf { it.required > 0 && System.currentTimeMillis() - it.seenAt < 10 * 60_000L }?.let { " ${it.todayMinutes()}/${it.required} min today" } ?: " (waiting for Twitch to count it)")
        }.ifEmpty { "Twitch reward" }
    }

    private fun progressText(campaigns: List<InvCampaign>, game: WatchedGame, live: DropSession? = null): String {
        val drop = campaigns.filter { game.matches(it.gameId, it.gameName) }.flatMap { openDrops(it) }
            .maxByOrNull { it.minutes.toFloat() / it.required }
        return drop?.let { "${it.name} ${it.minutes}/${it.required}" }
            ?: live?.let { "drop in progress ${it.minutes}/${it.required} (not in inventory yet)" }
            ?: "campaign not started yet"
    }

    private suspend fun claimFinished(campaigns: List<InvCampaign>) {
        val now = System.currentTimeMillis()
        var stuck = prefs.stuckClaims
        val present = campaigns.flatMap { c -> c.drops.map { it.id } }.toSet()

        // Claims are recorded once Twitch's inventory confirms them, not when the mutation answers:
        // Twitch can answer ELIGIBLE_FOR_ALL and still never deliver the drop.
        for (c in campaigns) for (d in c.drops) {
            if (d.claimed && stuck.containsKey(d.id)) {
                recordClaim(ClaimEntry(now, c.gameName, c.gameId, c.name, d.name, d.imageUrl, "CLAIMED", prefs.key))
                DiagLog.i("miner: ${c.gameName} · ${d.name} is now claimed")
                stuck = stuck - d.id
            }
        }
        confirmGone(present)
        stuck = stuck.filterKeys { it in present } // campaign ended or drop gone

        val finished = campaigns.flatMap { c -> c.drops.filter { it.done && !it.claimed && it.instanceId != null }.map { c to it } }
            .filter { (_, d) -> now - (claimAttempts[d.id] ?: 0L) > COOLDOWN_MS && (stuck[d.id]?.second ?: 0L) <= now }
        if (finished.isEmpty()) {
            prefs.stuckClaims = stuck
            return
        }
        DiagLog.i("miner: ${finished.size} finished drop(s) to claim: ${finished.joinToString { (c, d) -> "${c.gameName} · ${d.name}" }}")
        val origin = api.defaultOrigin().url
        if (!IntegrityRenewer.ensureFresh(context, prefs, origin)) {
            DiagLog.i("miner: ${finished.size} drop(s) ready to claim, but no integrity token")
            prefs.stuckClaims = stuck
            return
        }
        var reminted = false
        for ((c, d) in finished) {
            val id = d.instanceId ?: continue
            claimAttempts[d.id] = now
            var result = runCatching { api.claimDrop(id) }
            // The token was rejected (TwitchApi has discarded it): mint a new one once and retry.
            if (!reminted && result.exceptionOrNull()?.message?.contains("IntegrityCheckFailed") == true) {
                reminted = true
                DiagLog.i("miner: claim rejected the integrity token; minting a fresh one and retrying")
                if (IntegrityRenewer.ensureFresh(context, prefs, origin)) result = runCatching { api.claimDrop(id) }
            }
            DiagLog.i("miner: claim ${c.gameName} · ${d.name} → ${result.getOrElse { it.message }}")
            if (result.exceptionOrNull()?.message?.contains("IntegrityCheckFailed") == true) {
                DiagLog.i("miner: integrity still rejected after renewing; trying again later")
                break
            }
            val status = result.getOrNull() ?: continue
            if (status != "ELIGIBLE_FOR_ALL" && status != "DROP_INSTANCE_ALREADY_CLAIMED") continue
            details.remove(key(WatchedGame(c.gameId, c.gameName, "")))
            // Accepted. If this keeps happening without the drop becoming claimed, stop retrying
            // every 30 minutes and tell the user: Twitch won't deliver it from here.
            val attempts = (stuck[d.id]?.first ?: 0) + 1
            val next = if (attempts >= STUCK_AFTER) now + STUCK_RETRY_MS else 0L
            stuck = stuck + (d.id to (attempts to next))
            accepted[d.id] = Accepted(c, d, now)
            if (attempts == STUCK_AFTER) {
                DiagLog.w(
                    "miner: Twitch accepted the claim for ${c.gameName} · ${d.name} $attempts times but hasn't delivered it" +
                        (if (!c.accountConnected) "; the game account isn't linked (${c.linkUrl ?: "no link URL"})" else "") +
                        "; retrying every ${STUCK_RETRY_MS / 3_600_000} h",
                )
            }
        }
        prefs.stuckClaims = stuck
    }

    /**
     * Claiming a campaign's last drop takes the campaign out of the inventory, so that claim is never seen
     * confirmed there. Ask the game's campaign list instead. [present] holds the inventory's drop ids.
     */
    private suspend fun confirmGone(present: Set<String>) {
        val now = System.currentTimeMillis()
        for ((id, a) in accepted.toMap()) {
            if (id in present) continue
            val c = a.campaign
            val claimed = gameDetails(WatchedGame(c.gameId, c.gameName, c.gameSlug ?: slugOf(c.gameName)))
                ?.any { known -> known.drops.any { it.id == id && it.claimed } } == true
            if (claimed) {
                recordClaim(ClaimEntry(a.at, c.gameName, c.gameId, c.name, a.drop.name, a.drop.imageUrl, "CLAIMED", prefs.key))
                DiagLog.i("miner: ${c.gameName} · ${a.drop.name} is claimed (its campaign is finished)")
            }
            if (claimed || now - a.at > CONFIRM_MS) accepted.remove(id)
        }
    }

    companion object {
        private const val CONFIRM_MS = 60 * 60 * 1000L
        private const val COOLDOWN_MS = 30 * 60 * 1000L
        private const val BAD_CHANNEL_MS = 2 * 60 * 60 * 1000L
        private const val REWARDS_REFRESH_MS = 60 * 60 * 1000L
        private const val STUCK_AFTER = 3
        private const val STUCK_RETRY_MS = 6 * 60 * 60 * 1000L

        /** Twitch keeps accepting claims for this drop without delivering it (see claimFinished). */
        fun isStuck(prefs: Prefs, dropId: String) = (prefs.stuckClaims[dropId]?.first ?: 0) >= STUCK_AFTER

        /** When Twitch wouldn't count [game], until when the miner skips it; null if it isn't skipped. */
        fun notCountingUntil(prefs: Prefs, game: WatchedGame) =
            prefs.notCounting[key(game)]?.takeIf { it > System.currentTimeMillis() }

        /** When every drop of [game] is earned, until when the miner skips it; null if it isn't. */
        fun allEarnedUntil(prefs: Prefs, game: WatchedGame) =
            prefs.allEarned[key(game)]?.takeIf { it > System.currentTimeMillis() }

        private fun key(g: WatchedGame) = g.id.ifEmpty { g.name.lowercase() }

        private const val NO_CREDIT_LIMIT = 10
        private const val STALLS_BEFORE_COOLDOWN = 2
        private const val NOT_COUNTING_LIMIT = 30
        private const val NOT_COUNTING_RETRY_MS = 6 * 60 * 60 * 1000L
        private const val ALL_EARNED_RETRY_MS = 12 * 60 * 60 * 1000L
        private const val DETAILS_MAX_AGE_MS = 30 * 60 * 1000L
        private const val CHANNEL_PROBES = 4
        private const val FINISHED_GRACE_MIN = 10
        private const val SKIPPED_CHECK_MS = 10 * 60 * 1000L
        private const val COUNTED_MIN = 15
        private const val SESSION_CHECK_AT = 3
        private const val RECENT_WATCH_MS = 15 * 60 * 1000L
        private const val ELSEWHERE_LOG_MS = 60 * 60 * 1000L
    }
}
