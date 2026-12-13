package dev.dropspike.twitch

import dev.dropspike.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.dropspike.data.DiagLog
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class TokenInfo(val login: String, val userId: String, val clientId: String, val expiresInSec: Long)

data class Campaign(
    val id: String,
    val name: String,
    val game: String,
    val status: String,
    val linked: Boolean?,
    val gameId: String = "",
    val gameSlug: String? = null,
    val endsAtMs: Long = Long.MAX_VALUE,
    val startsAtMs: Long = 0,
    /** Where to link the game account, when the campaign needs one. */
    val linkUrl: String? = null,
)

/**
 * One unlockable part of a reward campaign. Its id is what Twitch's live session (DropCurrentSessionContext)
 * reports as the drop it is counting, which is how progress on a watch-time group is read.
 */
data class RewardGroup(val id: String, val minutes: Int, val subs: Int, val rewards: List<String>)

/**
 * A Twitch reward campaign (the dashboard's rewardCampaignsAvailableToUser): a Twitch-side reward such
 * as a chat badge for watching a category or subscribing. Separate from drop campaigns; the dashboard
 * gives no progress, but the live session does (see [RewardGroup]).
 */
data class RewardCampaign(
    val id: String,
    val name: String,
    val brand: String,
    val game: String,
    val gameSlug: String?,
    val startsAtMs: Long,
    val endsAtMs: Long,
    /** Minutes of watching needed, 0 when the campaign isn't watch-time based. */
    val minutesGoal: Int,
    val subsGoal: Int,
    val rewards: List<String>,
    val imageUrl: String?,
    val url: String?,
    val summary: String,
    val groups: List<RewardGroup> = emptyList(),
) {
    /** Groups earned by watching (not by subscribing). */
    val watchGroups get() = groups.filter { it.minutes > 0 && it.subs == 0 }
}

/** `campaigns == null` means Twitch returned `dropCampaigns: null`, i.e. the integrity gate. */
data class DashboardResult(val campaigns: List<Campaign>?, val errors: List<String>, val rewards: List<RewardCampaign> = emptyList())

/**
 * Clients whose device-code login Twitch still accepted on 2026-09-23 (rangermix/TwitchDropsMiner#118).
 * Smart TV tokens work on GQL (campaign list gated). Mobile-web tokens validate but GQL answered
 * every request with 401 "Authorization token is invalid" in testing on 2026-09-28.
 */
enum class DeviceClient(val label: String, val clientId: String) {
    SmartTv("Smart TV", "ue6666qo983tsx6so1t0vnawi233wa"),
    MobileWeb("Mobile web", "r8s4dac0uhzifbpu9sjdiwzctle17ff"),
}

/** Which Twitch site the GQL request claims to come from (Origin/Referer). */
enum class ApiOrigin(val label: String, val url: String) {
    Www("www", "https://www.twitch.tv"),
    Mobile("m.", "https://m.twitch.tv"),
}

data class DeviceCode(
    val client: DeviceClient,
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSec: Long,
    val expiresAtMs: Long,
)

data class InvDrop(
    val id: String,
    val name: String,
    val required: Int,
    val minutes: Int,
    val claimed: Boolean,
    val instanceId: String?,
    val preconditionsMet: Boolean,
    val endsAtMs: Long,
    /** The reward's picture (first benefit), for the rewards history. */
    val imageUrl: String? = null,
    /** Subscriptions to the campaign's channels (subscribing or gifting) the drop needs; watching can't earn these. */
    val requiredSubs: Int = 0,
    val currentSubs: Int = 0,
    /** Ids of the drop's rewards, matched against the account's rewards (gameEventDrops). */
    val benefitIds: List<String> = emptyList(),
) {
    /** Earned only by subscribing, not by watching. */
    val subOnly get() = required == 0 && requiredSubs > 0

    // Twitch only hands out a drop instance id once a sub drop is earned, so that counts too
    // in case the inventory doesn't report currentSubs.
    val done get() = required in 1..minutes || (subOnly && (currentSubs >= requiredSubs || instanceId != null))
}

data class InvCampaign(
    val id: String,
    val name: String,
    val gameId: String,
    val gameName: String,
    val gameSlug: String?,
    val endsAtMs: Long,
    /** Non-empty when only these channels count towards the campaign. */
    val allowedLogins: List<String>,
    val drops: List<InvDrop>,
    /** False when the campaign needs a linked game account that isn't linked yet. */
    val accountConnected: Boolean = true,
    val linkUrl: String? = null,
    val startsAtMs: Long = 0,
)

/** A game the user asked to mine; also the entries of the game picker. */
data class WatchedGame(
    val id: String,
    val name: String,
    val slug: String,
    val campaigns: Int = 0,
    /** Every active campaign for this game needs a linked game account, and none is linked. */
    val needsLink: Boolean = false,
    val linkUrl: String? = null,
    /** When this game's soonest-ending active campaign ends; 0 if unknown. For sorting the picker. */
    val endsAtMs: Long = 0,
    /** When this game's newest active campaign started; 0 if unknown. */
    val startsAtMs: Long = 0,
) {
    /** Twitch box art by game id (IGDB-backed games use the `_IGDB` variant). */
    fun boxArt(width: Int = 144, height: Int = 192): List<String> = if (id.isEmpty()) emptyList() else listOf(
        "https://static-cdn.jtvnw.net/ttv-boxart/${id}_IGDB-${width}x$height.jpg",
        "https://static-cdn.jtvnw.net/ttv-boxart/$id-${width}x$height.jpg",
    )

    fun matches(gameId: String, gameName: String) =
        (id.isNotEmpty() && id == gameId) || name.equals(gameName, ignoreCase = true)
}

data class LiveStream(
    val channelId: String,
    val login: String,
    val broadcastId: String,
    val gameId: String,
    val gameName: String,
    val viewers: Int,
)

/** A reward on the account (Inventory gameEventDrops): everything ever earned, newest first. */
data class Reward(
    val id: String,
    val name: String,
    val gameName: String,
    val imageUrl: String?,
    val lastAwardedAtMs: Long,
    val count: Int,
)

/** What Twitch is counting on a channel right now (DropCurrentSessionContext). */
data class DropSession(val dropId: String, val minutes: Int, val required: Int, val gameName: String?) {
    /** Past the requirement: the session is stuck on a finished drop and won't count anything else. */
    val stuck get() = required > 0 && minutes > required
    override fun toString() = "drop ${dropId.take(8)}…, $minutes/$required min" + (gameName?.let { ", game $it" } ?: "")
}

data class DropProgress(val campaign: String, val game: String, val drop: String, val minutes: Int, val required: Int, val claimed: Boolean)

class TwitchApi(private val prefs: Prefs, private val userAgent: String) {

    /** One connection pool for every account; requests carry each account's own headers. */
    private val http get() = sharedHttp

    /**
     * When Twitch last answered 401 to this account's sign-in (0 = never). The miner's supervisor
     * checks the token when this is set and asks for a new sign-in if Twitch rejects it.
     */
    @Volatile
    var authRejectedAt: Long = 0L

    suspend fun validate(token: String): TokenInfo = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://id.twitch.tv/oauth2/validate")
            .tag(String::class.java, "validate")
            .header("Authorization", "OAuth $token")
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) throw IOException("validate HTTP ${resp.code}: ${body.take(200)}")
            val j = JSONObject(body)
            TokenInfo(
                login = j.optString("login"),
                userId = j.optString("user_id"),
                clientId = j.optString("client_id"),
                expiresInSec = j.optLong("expires_in"),
            )
        }
    }

    /** Step 1 of Twitch's device-code login (DropForge `_oauth_login`). No scopes are needed. */
    suspend fun startDeviceLogin(client: DeviceClient): DeviceCode = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://id.twitch.tv/oauth2/device")
            .tag(String::class.java, "device-code (${client.label})")
            .post(FormBody.Builder().add("client_id", client.clientId).add("scopes", "").build())
            .header("Client-Id", client.clientId)
            .header("X-Device-Id", prefs.deviceId)
            .header("User-Agent", userAgent)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body.string()
            val j = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            if (resp.code != 200 || !j.has("device_code")) {
                val reason = j.optString("message").ifEmpty { j.optString("error") }.ifEmpty { body.take(200) }
                throw IOException("Twitch device login failed (HTTP ${resp.code}): $reason")
            }
            DeviceCode(
                client = client,
                deviceCode = j.getString("device_code"),
                userCode = j.getString("user_code"),
                verificationUri = j.getString("verification_uri"),
                intervalSec = j.optLong("interval", 5),
                expiresAtMs = System.currentTimeMillis() + j.optLong("expires_in", 1800) * 1000,
            )
        }
    }

    /** Step 2: one poll. Returns the access token, or null while the user hasn't entered the code. */
    suspend fun pollDeviceLogin(code: DeviceCode): String? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://id.twitch.tv/oauth2/token")
            .tag(String::class.java, "device-token poll")
            .post(
                FormBody.Builder()
                    .add("client_id", code.client.clientId)
                    .add("device_code", code.deviceCode)
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .build(),
            )
            .header("Client-Id", code.client.clientId)
            .header("X-Device-Id", prefs.deviceId)
            .header("User-Agent", userAgent)
            .build()
        http.newCall(req).execute().use { resp ->
            // Twitch answers 400 until the code has been entered.
            if (resp.code != 200) return@withContext null
            JSONObject(resp.body.string()).getString("access_token")
        }
    }

    /** The site that matches the signed-in client: m.twitch.tv for mobile-web tokens. */
    fun defaultOrigin(): ApiOrigin =
        if (prefs.clientId == DeviceClient.MobileWeb.clientId) ApiOrigin.Mobile else ApiOrigin.Www

    suspend fun dashboard(useIntegrity: Boolean, origin: ApiOrigin = defaultOrigin()): DashboardResult {
        // The current web version (Nov 2026) also lists each reward campaign's groups; fall back to the
        // older one if Twitch stops knowing it.
        var root = gql(Queries.dashboard(), useIntegrity, origin)
        if (root.errorMessages().contains("PersistedQueryNotFound")) root = gql(Queries.dashboardLegacy(), useIntegrity, origin)
        val errors = root.errorMessages()
        val data = root.optJSONObject("data")
        val rewards = (data?.optJSONArray("rewardCampaignsAvailableToUser")
            ?: data?.optJSONObject("currentUser")?.optJSONArray("rewardCampaignsAvailableToUser"))
            ?.objects()?.map(::parseReward).orEmpty()
        val arr = data?.optJSONObject("currentUser")?.optJSONArray("dropCampaigns")
            ?: return DashboardResult(null, errors, rewards)
        val list = arr.objects().map { c ->
            Campaign(
                id = c.optString("id"),
                name = c.optString("name"),
                game = c.optJSONObject("game")?.let { it.optString("displayName").ifEmpty { it.optString("name") } }.orEmpty(),
                gameId = c.optJSONObject("game")?.optString("id").orEmpty(),
                gameSlug = c.optJSONObject("game")?.optString("slug")?.ifEmpty { null },
                endsAtMs = parseTime(c.optString("endAt")),
                startsAtMs = parseTime(c.optString("startAt")).takeIf { it != Long.MAX_VALUE } ?: 0L,
                linkUrl = realLinkUrl(c.optString("accountLinkURL")),
                status = c.optString("status"),
                linked = c.optJSONObject("self")?.takeIf { it.has("isAccountConnected") }?.optBoolean("isAccountConnected"),
            )
        }
        return DashboardResult(list, errors, rewards)
    }

    private fun parseReward(r: JSONObject): RewardCampaign {
        val game = r.optJSONObject("game")
        val req = r.optJSONObject("unlockRequirements")
        fun str(o: JSONObject?, k: String) = o?.optString(k)?.takeIf { it.isNotBlank() && it != "null" }
        return RewardCampaign(
            id = r.optString("id"),
            name = r.optString("name"),
            brand = str(r, "brand").orEmpty(),
            game = (str(game, "displayName") ?: str(game, "name")).orEmpty(),
            gameSlug = str(game, "slug"),
            startsAtMs = parseTime(r.optString("startsAt")).takeIf { it != Long.MAX_VALUE } ?: 0L,
            endsAtMs = parseTime(r.optString("endsAt")),
            minutesGoal = req?.optInt("minuteWatchedGoal") ?: 0,
            subsGoal = req?.optInt("subsGoal") ?: 0,
            rewards = (r.optJSONArray("rewards") ?: JSONArray()).objects().mapNotNull { str(it, "name") },
            imageUrl = str(r.optJSONObject("image"), "image1xURL")
                ?: (r.optJSONArray("rewards") ?: JSONArray()).objects().firstNotNullOfOrNull { str(it.optJSONObject("thumbnailImage"), "image1xURL") },
            url = (str(r, "aboutURL") ?: str(r, "externalURL"))?.takeIf { it.startsWith("http") },
            summary = listOfNotNull(str(r, "summary"), str(r, "instructions")).joinToString("\n"),
            groups = (r.optJSONArray("rewardGroups") ?: JSONArray()).objects().map { g ->
                val u = g.optJSONObject("unlockRequirements")
                RewardGroup(
                    id = g.optString("id"),
                    minutes = u?.optInt("minuteWatchedGoal") ?: 0,
                    subs = u?.optInt("subsGoal") ?: 0,
                    rewards = (g.optJSONArray("rewards") ?: JSONArray()).objects().mapNotNull { str(it, "name") },
                )
            }.ifEmpty {
                // Older query without groups: the campaign itself is the one group.
                listOf(RewardGroup(r.optString("id"), req?.optInt("minuteWatchedGoal") ?: 0, req?.optInt("subsGoal") ?: 0, emptyList()))
            },
        )
    }

    /** Inventory is not integrity-gated today, so it works for background polling. */
    suspend fun inventory(): List<DropProgress> = inventoryCampaigns().flatMap { c ->
        c.drops.map { d -> DropProgress(c.name, c.gameName, d.name, d.minutes, d.required, d.claimed) }
    }

    /** In-progress campaigns with everything the miner needs (fields as DropForge's inventory.py). */
    suspend fun inventoryCampaigns(): List<InvCampaign> = inventoryJson().let(::parseCampaigns)

    /** Rewards already on the account, newest first. Same (ungated) Inventory query. */
    suspend fun rewards(): List<Reward> {
        val inventory = inventoryJson() ?: return emptyList()
        return (inventory.optJSONArray("gameEventDrops") ?: JSONArray()).objects().map { r ->
            val game = r.optJSONObject("game")
            Reward(
                id = r.optString("id"),
                name = r.optString("name"),
                gameName = game?.optString("displayName")?.ifEmpty { null } ?: game?.optString("name").orEmpty(),
                imageUrl = r.optString("imageURL").takeIf { it.startsWith("http") },
                lastAwardedAtMs = parseTime(r.optString("lastAwardedAt")).takeIf { it != Long.MAX_VALUE } ?: 0L,
                count = r.optInt("totalCount", 1),
            )
        }.sortedByDescending { it.lastAwardedAtMs }
    }

    private suspend fun inventoryJson(): JSONObject? {
        val root = gql(Queries.inventory(), useIntegrity = false)
        root.errorMessages().takeIf { it.isNotEmpty() }?.let { throw IOException("Inventory: ${it.joinToString()}") }
        return root.optJSONObject("data")?.optJSONObject("currentUser")?.optJSONObject("inventory")
    }

    private fun parseCampaigns(inventory: JSONObject?): List<InvCampaign> {
        val campaigns = inventory?.optJSONArray("dropCampaignsInProgress") ?: return emptyList()
        return campaigns.objects().map(::parseCampaign)
    }

    /**
     * Every active campaign of [game] with this account's progress, from the (integrity-gated)
     * dashboard and DropCampaignDetails. Includes campaigns Twitch leaves out of the inventory
     * (not started, fully claimed, or counted in the session but not listed).
     */
    suspend fun gameCampaigns(game: WatchedGame): List<InvCampaign> {
        val ids = dashboard(useIntegrity = true).campaigns.orEmpty()
            .filter { it.status == "ACTIVE" && game.matches(it.gameId, it.game) }
            .map { it.id }
        return withProgress(ids.mapNotNull { campaignDetails(it) })
    }

    /**
     * The campaigns a live channel counts towards (DropsHighlightService_AvailableDrops, as
     * TwitchDropsMiner's channel.py), with our progress. Finds campaigns the dashboard leaves out
     * (Escape from Tarkov and The Witcher 3 in Oct 2026 counted in the session but weren't listed).
     */
    suspend fun channelCampaigns(channelId: String): List<InvCampaign> {
        val root = gql(Queries.availableDrops(channelId), useIntegrity = true)
        val ids = (root.optJSONObject("data")?.optJSONObject("channel")?.optJSONArray("viewerDropCampaigns") ?: JSONArray())
            .objects().map { it.optString("id") }.filter { it.isNotEmpty() }.distinct()
        return withProgress(ids.mapNotNull { campaignDetails(it) })
    }

    // DropCampaignDetails can come back without our progress (Once Human, Oct 2026: claimed drops
    // read 0/60), so a drop whose rewards are on the account since the campaign started counts as
    // claimed, as TwitchDropsMiner does with gameEventDrops.
    private suspend fun withProgress(campaigns: List<InvCampaign>): List<InvCampaign> {
        if (campaigns.isEmpty()) return campaigns
        val awarded = runCatching { rewards() }.getOrDefault(emptyList()).associate { it.id to it.lastAwardedAtMs }
        return campaigns.map { c ->
            c.copy(drops = c.drops.map { d ->
                val got = d.benefitIds.isNotEmpty() && d.benefitIds.all { (awarded[it] ?: -1L) >= c.startsAtMs }
                if (got && !d.claimed) d.copy(claimed = true, minutes = maxOf(d.minutes, d.required)) else d
            })
        }
    }

    private suspend fun campaignDetails(id: String): InvCampaign? {
        val root = gql(Queries.campaignDetails(prefs.userId.orEmpty(), id), useIntegrity = true)
        return root.optJSONObject("data")?.optJSONObject("user")?.optJSONObject("dropCampaign")?.let(::parseCampaign)
    }

    private fun parseCampaign(c: JSONObject): InvCampaign {
        val game = c.optJSONObject("game") ?: JSONObject()
        val allow = c.optJSONObject("allow")
        val allowEnabled = allow?.optBoolean("isEnabled", true) ?: false
        return InvCampaign(
            id = c.optString("id"),
            name = c.optString("name"),
            gameId = game.optString("id"),
            gameName = game.optString("displayName").ifEmpty { game.optString("name") },
            gameSlug = game.optString("slug").ifEmpty { null },
            endsAtMs = parseTime(c.optString("endAt")),
            startsAtMs = parseTime(c.optString("startAt")).takeIf { it != Long.MAX_VALUE } ?: 0L,
            // Twitch reports "not connected" for campaigns with nothing to link (e.g. Just Chatting),
            // so only a real link page counts as a link requirement.
            accountConnected = (c.optJSONObject("self")?.optBoolean("isAccountConnected", true) ?: true) ||
                realLinkUrl(c.optString("accountLinkURL")) == null,
            linkUrl = realLinkUrl(c.optString("accountLinkURL")),
            allowedLogins = if (allowEnabled) {
                (allow?.optJSONArray("channels") ?: JSONArray()).objects().map { it.optString("name") }.filter { it.isNotEmpty() }
            } else emptyList(),
            drops = (c.optJSONArray("timeBasedDrops") ?: JSONArray()).objects().map { d ->
                val self = d.optJSONObject("self")
                InvDrop(
                    id = d.optString("id"),
                    name = d.optString("name"),
                    required = d.optInt("requiredMinutesWatched"),
                    minutes = self?.optInt("currentMinutesWatched") ?: 0,
                    claimed = self?.optBoolean("isClaimed") ?: false,
                    instanceId = self?.optString("dropInstanceID")?.takeIf { it.isNotEmpty() && it != "null" },
                    preconditionsMet = self?.optBoolean("hasPreconditionsMet", true) ?: true,
                    endsAtMs = parseTime(d.optString("endAt")),
                    requiredSubs = d.optInt("requiredSubs"),
                    currentSubs = self?.optInt("currentSubs") ?: 0,
                    benefitIds = (d.optJSONArray("benefitEdges") ?: JSONArray()).objects()
                        .mapNotNull { e -> e.optJSONObject("benefit")?.optString("id")?.takeIf { it.isNotEmpty() } },
                    imageUrl = (d.optJSONArray("benefitEdges") ?: JSONArray()).objects().firstNotNullOfOrNull { e ->
                        e.optJSONObject("benefit")?.optString("imageAssetURL")?.takeIf { it.startsWith("http") }
                    },
                )
            },
        )
    }

    /** Live, drops-enabled streams for a game (DropForge get_live_streams). */
    suspend fun liveStreams(game: InvCampaign, limit: Int = 20): List<LiveStream> =
        liveStreams(WatchedGame(game.gameId, game.gameName, game.gameSlug ?: slugOf(game.gameName)), limit)

    /**
     * Which channels are live for a game is the same for every account, so the answer is shared
     * for a minute: several accounts mining one game make one directory call, not one each.
     */
    suspend fun liveStreams(game: WatchedGame, limit: Int = 20): List<LiveStream> {
        val cacheKey = game.name.lowercase().ifEmpty { game.slug }
        val now = System.currentTimeMillis()
        liveCache[cacheKey]?.let { (at, size, list) ->
            if (now - at < LIVE_CACHE_MS && size >= limit) return list.take(limit)
        }
        return fetchLiveStreams(game, limit).also { liveCache[cacheKey] = Triple(now, limit, it) }
    }

    private suspend fun fetchLiveStreams(game: WatchedGame, limit: Int): List<LiveStream> {
        val nameKey = game.name.lowercase()
        val known = resolvedSlugs[nameKey]
        val slug = known?.second ?: game.slug
        var root = gql(Queries.gameDirectory(slug, limit), useIntegrity = false)
        // No game behind the slug: the name-derived slug is wrong (Overwatch, renamed from Overwatch 2,
        // kept its old slug), so ask Twitch for the real one by name. Failures retry after a while.
        if (root.optJSONObject("data")?.optJSONObject("game") == null && game.name.isNotBlank() &&
            (known == null || (known.second == null && System.currentTimeMillis() - known.first > SLUG_RETRY_MS))
        ) {
            val real = runCatching { gameSlug(game.name) }.getOrNull()
            resolvedSlugs[nameKey] = System.currentTimeMillis() to real
            DiagLog.i("games: ${game.name}: no Twitch category at /$slug; " + (real?.let { "its slug is $it" } ?: "couldn't look up its slug"))
            if (real != null && real != slug) root = gql(Queries.gameDirectory(real, limit), useIntegrity = false)
        }
        val edges = root.optJSONObject("data")?.optJSONObject("game")?.optJSONObject("streams")?.optJSONArray("edges")
            ?: return emptyList()
        return edges.objects().mapNotNull { e ->
            val node = e.optJSONObject("node") ?: return@mapNotNull null
            val caster = node.optJSONObject("broadcaster") ?: return@mapNotNull null
            val g = node.optJSONObject("game")
            LiveStream(
                channelId = caster.optString("id"),
                login = caster.optString("login"),
                broadcastId = node.optString("id"),
                gameId = g?.optString("id") ?: game.id,
                gameName = g?.optString("displayName")?.ifEmpty { g.optString("name") } ?: game.name,
                viewers = node.optInt("viewersCount"),
            )
        }
    }

    /** A game's directory slug from its name (DirectoryGameRedirect, as TwitchDropsMiner's SlugRedirect). */
    private suspend fun gameSlug(name: String): String? =
        gql(Queries.gameSlug(name), useIntegrity = false)
            .optJSONObject("data")?.optJSONObject("game")?.optString("slug")?.takeIf { it.isNotBlank() }

    /** One channel's live stream, or null if offline (GetStreamInfo). */
    suspend fun streamInfo(login: String): LiveStream? {
        val root = gql(Queries.streamInfo(login), useIntegrity = false)
        val user = root.optJSONObject("data")?.optJSONObject("user") ?: return null
        val stream = user.optJSONObject("stream") ?: return null
        val game = user.optJSONObject("broadcastSettings")?.optJSONObject("game")
        return LiveStream(
            channelId = user.optString("id"),
            login = login,
            broadcastId = stream.optString("id"),
            gameId = game?.optString("id").orEmpty(),
            gameName = game?.optString("displayName")?.ifEmpty { game.optString("name") }.orEmpty(),
            viewers = stream.optInt("viewersCount"),
        )
    }

    /**
     * The channel's spade (analytics) URL, scraped from its page as DropForge get_spade_url does:
     * directly from the page, or via the page's settings.<hash>.js.
     */
    suspend fun spadeUrl(login: String): String = withContext(Dispatchers.IO) {
        fun get(url: String, label: String): String = http.newCall(
            Request.Builder().url(url).tag(String::class.java, label).header("User-Agent", userAgent).build(),
        ).execute().use { it.body.string() }

        val spade = Regex("\"spade_?url\": ?\"(https://[.\\w\\-/]+)\"", RegexOption.IGNORE_CASE)
        val settings = Regex("src=\"(https://[\\w.]+/config/settings\\.[0-9a-f]{32}\\.js)\"", RegexOption.IGNORE_CASE)
        val html = get("https://www.twitch.tv/$login", "channel page $login")
        spade.find(html)?.groupValues?.get(1)?.let { return@withContext it }
        val settingsUrl = settings.find(html)?.groupValues?.get(1) ?: throw IOException("spade URL: no settings script on channel page")
        spade.find(get(settingsUrl, "settings script"))?.groupValues?.get(1) ?: throw IOException("spade URL: not in settings script")
    }

    /** One "minute-watched" heartbeat (DropForge send_watch). Twitch answers 204 when accepted. */
    /**
     * The URL of the channel's lowest-quality HLS playlist, as the web player gets it:
     * a PlaybackAccessToken, then usher's list of qualities (TwitchDropsMiner Stream.get_stream_url).
     * Null when the channel is offline.
     */
    suspend fun streamPlaylistUrl(login: String): String? {
        val root = gql(Queries.playbackToken(login), useIntegrity = IntegrityRenewer.isFresh(prefs))
        val token = root.optJSONObject("data")?.optJSONObject("streamPlaybackAccessToken")
            ?: throw IOException("PlaybackAccessToken: ${root.errorMessages().joinToString().ifEmpty { "no token" }}")
        return withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder().scheme("https").host("usher.ttvnw.net")
                .addPathSegments("api/channel/hls/$login.m3u8")
                .addQueryParameter("sig", token.optString("signature"))
                .addQueryParameter("token", token.optString("value"))
                .build()
            val text = http.newCall(
                Request.Builder().url(url).tag(String::class.java, "usher qualities $login").header("User-Agent", userAgent).build(),
            ).execute().use { it.body.string() }
            if (text.trimStart().startsWith("[") || text.trimStart().startsWith("{")) {
                DiagLog.i("usher $login: ${text.take(200)}")
                return@withContext null
            }
            // The last entry is usually the lowest quality, the cheapest to "watch".
            text.lines().map { it.trim() }.lastOrNull { it.startsWith("http") }
        }
    }

    /**
     * One "watch" of the stream: fetch the live playlist and send a HEAD request for each video
     * chunk in it, without downloading any video. Twitch counts this as watching; it replaced the
     * minute-watched heartbeat, which stopped earning drops on 7 Oct 2026 (TwitchDropsMiner
     * f693b0c). Returns the number of chunks; throws when the stream can't be read.
     */
    suspend fun watchPlaylist(playlistUrl: String): Int = withContext(Dispatchers.IO) {
        val text = http.newCall(
            Request.Builder().url(playlistUrl).tag(String::class.java, QUIET + "playlist")
                .header("User-Agent", userAgent).header("Connection", "close").build(),
        ).execute().use { resp ->
            if (resp.code >= 400) throw IOException("playlist HTTP ${resp.code} (offline?)")
            resp.body.string()
        }
        if (text.trimStart().startsWith("[") || text.trimStart().startsWith("{")) throw IOException("playlist: ${text.take(200)}")
        val chunks = text.lines().map { it.trim() }.filter { it.startsWith("http") }
        if (chunks.isEmpty()) throw IOException("playlist has no chunks")
        for (chunk in chunks) {
            val code = http.newCall(
                Request.Builder().url(chunk).head().tag(String::class.java, QUIET + "chunk").header("User-Agent", userAgent).build(),
            ).execute().use { it.code }
            if (code != 200) throw IOException("chunk HEAD HTTP $code")
        }
        chunks.size
    }

    suspend fun sendMinuteWatched(spadeUrl: String, stream: LiveStream): Int = withContext(Dispatchers.IO) {
        val event = JSONArray().put(
            JSONObject()
                .put("event", "minute-watched")
                .put(
                    "properties",
                    JSONObject()
                        .put("broadcast_id", stream.broadcastId)
                        .put("channel_id", stream.channelId)
                        .put("channel", stream.login)
                        .put("client_time", java.time.Instant.now().toString())
                        .put("game", stream.gameName)
                        .put("game_id", stream.gameId)
                        .put("hidden", false)
                        .put("is_live", true)
                        .put("live", true)
                        .put("logged_in", true)
                        .put("minutes_logged", 1)
                        .put("muted", false)
                        .put("user_id", prefs.userId.orEmpty()),
                ),
        )
        val data = android.util.Base64.encodeToString(event.toString().toByteArray(), android.util.Base64.NO_WRAP)
        val req = Request.Builder()
            .url(spadeUrl)
            .tag(String::class.java, "heartbeat ${stream.login} (broadcast ${stream.broadcastId}, game ${stream.gameName})")
            .post(FormBody.Builder().add("data", data).build())
            .header("User-Agent", userAgent)
            .build()
        http.newCall(req).execute().use { it.code }
    }

    /**
     * What Twitch considers the drop being earned right now on [channelId]
     * (DropCurrentSessionContext). Diagnostic: shows a session stuck on a finished campaign.
     */
    suspend fun currentDrop(channelId: String): DropSession? {
        val root = gql(Queries.currentDrop(channelId), useIntegrity = prefs.integrityToken != null)
        root.errorMessages().takeIf { it.isNotEmpty() }?.let { throw IOException(it.joinToString()) }
        val session = root.optJSONObject("data")?.optJSONObject("currentUser")?.optJSONObject("dropCurrentSession")
            ?: return null
        return DropSession(
            dropId = session.optString("dropID"),
            minutes = session.optInt("currentMinutesWatched"),
            required = session.optInt("requiredMinutesWatched"),
            gameName = session.optJSONObject("game")?.optString("displayName")?.ifEmpty { null },
        )
    }

    /** Claims a finished drop (DropsPage_ClaimDropRewards, integrity-gated). Returns Twitch's status. */
    suspend fun claimDrop(instanceId: String): String {
        val root = gql(Queries.claimDrop(instanceId), useIntegrity = true)
        root.errorMessages().takeIf { it.isNotEmpty() }?.let { throw IOException("Claim: ${it.joinToString()}") }
        return root.optJSONObject("data")?.optJSONObject("claimDropRewards")?.optString("status") ?: "no result"
    }

    private suspend fun gql(
        body: JSONObject,
        useIntegrity: Boolean,
        origin: ApiOrigin = defaultOrigin(),
    ): JSONObject = withContext(Dispatchers.IO) {
        val token = prefs.authToken ?: throw IOException("Not signed in")
        val builder = Request.Builder()
            .url("https://gql.twitch.tv/gql")
            .tag(String::class.java, "gql ${body.optString("operationName")}${if (useIntegrity) " +integrity" else ""} (${origin.label})")
            .post(body.toString().toRequestBody(JSON))
            .header("Client-Id", prefs.clientId)
            .header("Authorization", "OAuth $token")
            .header("X-Device-Id", prefs.deviceId)
            .header("Client-Session-Id", prefs.sessionId)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US")
            .header("User-Agent", userAgent)
            .header("Origin", origin.url)
            .header("Referer", "${origin.url}/")
        if (useIntegrity) {
            val integrity = prefs.integrityToken ?: throw IOException("No integrity token; mint one first")
            builder.header("Client-Integrity", integrity)
        }
        val request = builder.build()
        // Twitch sometimes answers PersistedQueryNotFound once; DropForge retries after a second.
        var root = JSONObject()
        for (attempt in 0..1) {
            GqlGate.acquire()
            root = http.newCall(request).execute().use { resp ->
                val text = resp.body.string()
                when (resp.code) {
                    401 -> authRejectedAt = System.currentTimeMillis()
                    429 -> GqlGate.slowDown(resp.header("Retry-After")?.toLongOrNull())
                }
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${text.take(300)}")
                JSONObject(text)
            }
            root.errorMessages().takeIf { it.isNotEmpty() }?.let {
                DiagLog.w("gql ${body.optString("operationName")} errors: ${it.joinToString()}")
            }
            if (attempt == 0 && root.errorMessages().contains("PersistedQueryNotFound")) delay(1_000) else break
        }
        // A token Twitch rejects stays rejected until it expires (now hours away), so drop it and
        // let the next caller mint a fresh one instead of failing until then.
        if (useIntegrity && root.errorMessages().contains("IntegrityCheckFailed")) {
            prefs.clearIntegrity()
            DiagLog.w("integrity: Twitch rejected the token (IntegrityCheckFailed); discarded it")
        }
        root
    }

    private fun JSONObject.errorMessages(): List<String> =
        (optJSONArray("errors") ?: JSONArray()).objects().map { e ->
            // Integrity failures carry either this message or extensions.code == IntegrityCheckFailed.
            e.optJSONObject("extensions")?.optString("code")?.takeIf { it == "IntegrityCheckFailed" }
                ?: e.optString("message")
        }

    companion object {
        private val JSON = "application/json".toMediaType()

        private val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .addInterceptor(Interceptor { logCall(it) })
                .build()
        }

        /** One log line per request: what it was (tag), status, time, size. Never headers or bodies. */
        private fun logCall(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val label = req.tag(String::class.java) ?: "${req.url.host}${req.url.encodedPath}"
            val started = System.nanoTime()
            return try {
                chain.proceed(req).also { resp ->
                    val ms = (System.nanoTime() - started) / 1_000_000
                    val size = resp.body.contentLength().takeIf { it >= 0 }?.let { " ${it}B" } ?: ""
                    val line = "http ${label.removePrefix(QUIET)} → ${resp.code} in ${ms}ms$size"
                    when {
                        !resp.isSuccessful -> DiagLog.w(line)
                        // Dozens of these a minute; the miner logs one summary line instead.
                        !label.startsWith(QUIET) -> DiagLog.i(line)
                    }
                }
            } catch (e: IOException) {
                DiagLog.e("http $label failed after ${(System.nanoTime() - started) / 1_000_000}ms", e)
                throw e
            }
        }

        /** An account-link page, or null for blank values and Twitch's placeholder (its own home page). */
        fun realLinkUrl(raw: String?): String? {
            val u = raw?.trim().orEmpty()
            if (!u.startsWith("http")) return null
            val uri = runCatching { java.net.URI(u) }.getOrNull() ?: return null
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host == "twitch.tv" && uri.path.orEmpty().trim('/').isEmpty()) return null
            return u
        }

        /** Game name (lowercase) → (when looked up, real directory slug or null if the lookup failed). */
        private val resolvedSlugs = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String?>>()
        private const val SLUG_RETRY_MS = 30 * 60_000L

        /** Game name (lowercase) → (fetched at, how many asked for, live streams). Shared by all accounts. */
        private val liveCache = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, Int, List<LiveStream>>>()
        private const val LIVE_CACHE_MS = 60_000L
    }
}

/**
 * Spaces out GQL requests from every account together (at most one per [SPACING_MS]), and makes
 * them all wait when Twitch answers 429 Too Many Requests. Shared because Twitch sees one phone.
 */
internal object GqlGate {
    private const val SPACING_MS = 100L
    private const val DEFAULT_BACKOFF_MS = 30_000L
    private val mutex = Mutex()
    private var nextAt = 0L
    @Volatile private var pausedUntil = 0L

    private fun now() = System.nanoTime() / 1_000_000

    suspend fun acquire() = mutex.withLock {
        val wait = maxOf(nextAt, pausedUntil) - now()
        if (wait > 0) delay(wait)
        nextAt = now() + SPACING_MS
    }

    fun slowDown(retryAfterSec: Long?) {
        val ms = retryAfterSec?.takeIf { it in 1..600 }?.times(1000) ?: DEFAULT_BACKOFF_MS
        pausedUntil = maxOf(pausedUntil, now() + ms)
        DiagLog.w("twitch: 429 Too Many Requests, every account waits ${ms / 1000}s")
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

/** Persisted-query hashes copied from DevilXD/TwitchDropsMiner constants.py. */
/** Request-tag prefix for high-volume calls the interceptor logs only when they fail. */
private const val QUIET = "quiet:"

internal object Queries {
    private fun persisted(name: String, sha: String, vars: JSONObject) = JSONObject()
        .put("operationName", name)
        .put("variables", vars)
        .put(
            "extensions",
            JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", sha)),
        )

    // twitch.tv/drops/campaigns, Nov 2026: adds rewardCampaignsAvailableToUser.rewardGroups.
    fun dashboard() = persisted(
        "ViewerDropsDashboard",
        "69750554e0a81492f2d343558f84bdf3e324767650a2dbb6e79a3c629b4548cf",
        JSONObject().put("fetchRewardCampaigns", true),
    )

    fun dashboardLegacy() = persisted(
        "ViewerDropsDashboard",
        "c16bb890cc8ce7647a96ee69cd313d423a378a3dedadf630a1017cde18975feb",
        JSONObject().put("fetchRewardCampaigns", true),
    )

    fun gameSlug(name: String) = persisted(
        "DirectoryGameRedirect",
        "1f0300090caceec51f33c5e20647aceff9017f740f223c3c532ba6fa59f6b6cc",
        JSONObject().put("name", name),
    )

    fun gameDirectory(slug: String, limit: Int) = persisted(
        "DirectoryPage_Game",
        "86bcceb4e8b1a51256ff8eed8bd8aae4acacf80d737efe904f84f3aeadf8cafd",
        JSONObject()
            .put("limit", limit)
            .put("slug", slug)
            .put("imageWidth", 50)
            .put("includeCostreaming", false)
            .put(
                "options",
                JSONObject()
                    .put("broadcasterLanguages", JSONArray())
                    .put("freeformTags", JSONObject.NULL)
                    .put("includeRestricted", JSONArray().put("SUB_ONLY_LIVE"))
                    .put("recommendationsContext", JSONObject().put("platform", "web"))
                    .put("sort", "RELEVANCE")
                    .put("systemFilters", JSONArray().put("DROPS_ENABLED"))
                    .put("tags", JSONArray())
                    .put("requestID", "JIRA-VXP-2397"),
            )
            .put("sortTypeIsRecency", false),
    )

    fun streamInfo(login: String) = persisted(
        "VideoPlayerStreamInfoOverlayChannel",
        "198492e0857f6aedead9665c81c5a06d67b25b58034649687124083ff288597d",
        JSONObject().put("channel", login),
    )

    fun currentDrop(channelId: String) = persisted(
        "DropCurrentSessionContext",
        "4d06b702d25d652afb9ef835d2a550031f1cf762b193523a92166f40ea3d142b",
        JSONObject().put("channelID", channelId).put("channelLogin", ""),
    )

    // TwitchDropsMiner constants.py CampaignDetails; channelLogin is the user's id there too.
    fun campaignDetails(userId: String, campaignId: String) = persisted(
        "DropCampaignDetails",
        "039277bf98f3130929262cc7c6efd9c141ca3749cb6dca442fc8ead9a53f77c1",
        JSONObject().put("channelLogin", userId).put("dropID", campaignId),
    )

    // TwitchDropsMiner constants.py AvailableDrops.
    fun availableDrops(channelId: String) = persisted(
        "DropsHighlightService_AvailableDrops",
        "782dad0f032942260171d2d80a654f88bdd0c5a9dddc392e9bc92218a0f42d20",
        JSONObject().put("channelID", channelId),
    )

    fun claimDrop(instanceId: String) = persisted(
        "DropsPage_ClaimDropRewards",
        "a455deea71bdc9015b78eb49f4acfbce8baa7ccbedd28e549bb025bd0f751930",
        JSONObject().put("input", JSONObject().put("dropInstanceID", instanceId)),
    )

    // The web player's token request (TwitchDropsMiner constants.py PlaybackAccessToken).
    fun playbackToken(login: String) = persisted(
        "PlaybackAccessToken",
        "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9",
        JSONObject().put("isLive", true).put("isVod", false).put("login", login)
            .put("platform", "web").put("playerType", "site").put("vodID", ""),
    )

    fun inventory() = persisted(
        "Inventory",
        "8337eb8541b314040b0edde0c09c5c7a2783ba1960aa9edfbf3bac16d0fec404",
        JSONObject().put("fetchRewardCampaigns", false),
    )
}

/** DropForge Game.slug: lowercase, drop apostrophes, non-alphanumerics to single dashes. */
internal fun slugOf(name: String): String =
    name.lowercase().replace("'", "").replace(Regex("\\W+"), "-").replace(Regex("-{2,}"), "-").trim('-')

internal fun parseTime(iso: String): Long =
    runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrDefault(Long.MAX_VALUE)
