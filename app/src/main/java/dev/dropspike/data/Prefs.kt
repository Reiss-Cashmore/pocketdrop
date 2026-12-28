package dev.dropspike.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.dropspike.twitch.RewardCampaign
import dev.dropspike.twitch.WatchedGame
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One Twitch account's settings and mining memory, in its own file (`acct_<key>`). The sign-in
 * and integrity tokens are encrypted with that account's own Keystore key ([SecureStore.forAccount]);
 * everything else is plain. Phone-wide settings (charger and Wi-Fi rules, theme, …) are read
 * through to the shared [AppSettings], so code that only has an account's prefs still sees them.
 *
 * [key] is a local id that never changes, unlike the Twitch login.
 */
class Prefs(context: Context, val key: String, val settings: AppSettings) {
    private val sp: SharedPreferences = context.getSharedPreferences(fileName(key), Context.MODE_PRIVATE)
    private val store = SecureStore.forAccount(key)

    /** Runs [block] with this account's settings locked, for read-change-write updates. */
    fun <T> locked(block: () -> T): T = synchronized(this, block)

    /** WebView profile holding this account's twitch.tv cookies; null = the shared cookie jar. */
    var webProfile: String?
        get() = sp.getString("web_profile", null)
        set(v) = sp.edit { putString("web_profile", v) }

    /** Mine this account when mining runs (the account's switch). */
    var miningEnabled: Boolean
        get() = sp.getBoolean("mining_enabled", true)
        set(v) = sp.edit { putBoolean("mining_enabled", v) }

    /** Twitch rejected the sign-in; the account stays stopped until signed in again. */
    var needsSignIn: Boolean
        get() = sp.getBoolean("needs_sign_in", false)
        set(v) = sp.edit { putBoolean("needs_sign_in", v) }

    var addedAt: Long
        get() = sp.getLong("added_at", 0L)
        set(v) = sp.edit { putLong("added_at", v) }

    var authToken: String?
        get() = secret("auth_token")
        set(v) = setSecret("auth_token", v)

    /** Client ID the auth token was issued to (from /oauth2/validate). */
    var clientId: String
        get() = sp.getString("client_id", null) ?: WEB_CLIENT_ID
        set(v) = sp.edit { putString("client_id", v) }

    var login: String?
        get() = sp.getString("login", null)
        set(v) = sp.edit { putString("login", v) }

    var userId: String?
        get() = sp.getString("user_id", null)
        set(v) = sp.edit { putString("user_id", v) }

    /** Twitch's `unique_id` cookie when we have it, otherwise a stable random ID. */
    var deviceId: String
        get() = sp.getString("device_id", null) ?: UUID.randomUUID().toString().replace("-", "").also { deviceId = it }
        set(v) = sp.edit { putString("device_id", v) }

    /** Per-process session ID, sent both when minting and on GQL calls (as DropForge does). */
    val sessionId: String = UUID.randomUUID().toString().replace("-", "").take(16)

    var integrityToken: String?
        get() = secret("integrity_token")
        set(v) = setSecret("integrity_token", v)

    /** Epoch millis. */
    var integrityExpiry: Long
        get() = sp.getLong("integrity_expiry", 0L)
        set(v) = sp.edit { putLong("integrity_expiry", v) }

    var kasadaScriptUrl: String
        get() = settings.kasadaScriptUrl
        set(v) { settings.kasadaScriptUrl = v }

    // Background-session bookkeeping, so a process kill by the OS is visible afterwards.
    var sessionActive: Boolean
        get() = settings.sessionActive
        set(v) { settings.sessionActive = v }

    var sessionStartedAt: Long
        get() = settings.sessionStartedAt
        set(v) { settings.sessionStartedAt = v }

    var lastTickAt: Long
        get() = settings.lastTickAt
        set(v) { settings.lastTickAt = v }

    /** Games to prefer when mining, in the user's order. */
    var watchedGames: List<WatchedGame>
        get() = decodeGames(sp.getString("watched_games", null))
        set(v) = sp.edit { putString("watched_games", encodeGames(v)) }

    /** Last known games with active campaigns, for the picker. */
    var gameCatalog: List<WatchedGame>
        get() = decodeGames(sp.getString("game_catalog", null))
        set(v) = sp.edit { putString("game_catalog", encodeGames(v)) }

    /** Twitch reward campaigns (badges etc.) from the last catalogue refresh. */
    var rewardCampaigns: List<RewardCampaign>
        get() = runCatching {
            val a = JSONArray(sp.getString("reward_campaigns", null) ?: "[]")
            (0 until a.length()).map { i ->
                val j = a.getJSONObject(i)
                val rs = j.optJSONArray("rewards") ?: JSONArray()
                RewardCampaign(
                    j.optString("id"), j.optString("name"), j.optString("brand"), j.optString("game"),
                    j.optString("slug").ifEmpty { null }, j.optLong("startsAt"), j.optLong("endsAt"),
                    j.optInt("minutes"), j.optInt("subs"), List(rs.length()) { rs.getString(it) },
                    j.optString("image").ifEmpty { null }, j.optString("url").ifEmpty { null }, j.optString("summary"),
                    groups = (j.optJSONArray("groups") ?: JSONArray()).let { ga ->
                        List(ga.length()) { gi ->
                            val g = ga.getJSONObject(gi)
                            val gr = g.optJSONArray("rewards") ?: JSONArray()
                            dev.dropspike.twitch.RewardGroup(g.optString("id"), g.optInt("minutes"), g.optInt("subs"), List(gr.length()) { gr.getString(it) })
                        }
                    },
                )
            }
        }.getOrDefault(emptyList())
        set(v) = sp.edit {
            putString("reward_campaigns", JSONArray().apply {
                v.forEach { r ->
                    put(
                        JSONObject().put("id", r.id).put("name", r.name).put("brand", r.brand).put("game", r.game)
                            .put("slug", r.gameSlug ?: "").put("startsAt", r.startsAtMs).put("endsAt", r.endsAtMs)
                            .put("minutes", r.minutesGoal).put("subs", r.subsGoal).put("rewards", JSONArray(r.rewards))
                            .put("image", r.imageUrl ?: "").put("url", r.url ?: "").put("summary", r.summary)
                            .put("groups", JSONArray().apply {
                                r.groups.forEach { g -> put(JSONObject().put("id", g.id).put("minutes", g.minutes).put("subs", g.subs).put("rewards", JSONArray(g.rewards))) }
                            }),
                    )
                }
            }.toString())
        }

    /** What Twitch's live session last said about each reward campaign (see RewardWatch): id → state. */
    var rewardProgress: Map<String, dev.dropspike.service.RewardWatch.State>
        get() = runCatching {
            val o = JSONObject(sp.getString("reward_state", null) ?: "{}")
            o.keys().asSequence().associateWith { k -> dev.dropspike.service.RewardWatch.State.fromJson(o.getJSONObject(k)) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit {
            putString("reward_state", JSONObject().apply { v.forEach { (k, st) -> put(k, st.toJson()) } }.toString())
            remove("reward_progress")
        }

    /** The game the user chose for a reward campaign: id → game name ("" = none). */
    var rewardGames: Map<String, String>
        get() = runCatching {
            val o = JSONObject(sp.getString("reward_games", null) ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit { putString("reward_games", JSONObject(v).toString()) }

    var gameCatalogAt: Long
        get() = sp.getLong("game_catalog_at", 0L)
        set(v) = sp.edit { putLong("game_catalog_at", v) }

    /** Only mine watched games (otherwise watched first, then anything in progress). */
    var onlyWatched: Boolean
        get() = sp.getBoolean("only_watched", false)
        set(v) = sp.edit { putBoolean("only_watched", v) }

    /** Background check interval in minutes; 0 = off. */
    var wakeIntervalMin: Int
        get() = settings.wakeIntervalMin
        set(v) { settings.wakeIntervalMin = v }

    /** Start mining without a tap whenever the app wakes (background check, app opened, reboot, update). */
    var autoMine: Boolean
        get() = sp.getBoolean("auto_mine", true)
        set(v) = sp.edit { putBoolean("auto_mine", v) }

    /** Epoch millis until which auto mine holds off, after the user taps Stop. */
    var autoMinePausedUntil: Long
        get() = sp.getLong("auto_mine_paused_until", 0L)
        set(v) = sp.edit { putLong("auto_mine_paused_until", v) }

    /** Watch two channels (different games) at once. Twitch may not credit both consistently. */
    var twoChannels: Boolean
        get() = sp.getBoolean("two_channels", false)
        set(v) = sp.edit { putBoolean("two_channels", v) }

    /**
     * Also mine campaigns whose game account isn't linked. Twitch may count the time and keep
     * the drops earned-but-unclaimed until the account is linked; the miner logs when it does.
     */
    var mineUnlinked: Boolean
        get() = sp.getBoolean("mine_unlinked", true)
        set(v) = sp.edit { putBoolean("mine_unlinked", v) }

    /** Only mine while the phone is charging. */
    var onlyCharging: Boolean
        get() = settings.onlyCharging
        set(v) { settings.onlyCharging = v }

    /** Only mine on Wi-Fi (or Ethernet), never mobile data. */
    var onlyWifi: Boolean
        get() = settings.onlyWifi
        set(v) { settings.onlyWifi = v }

    /** App theme: "system", "light" or "dark". */
    var themeMode: String
        get() = settings.themeMode
        set(v) { settings.themeMode = v }

    /**
     * Drops Twitch keeps accepting claims for but never marks claimed: drop id → [attempts,
     * next attempt epoch ms]. Usually the game account isn't linked; see Miner.claimFinished.
     */
    var stuckClaims: Map<String, Pair<Int, Long>>
        get() = runCatching {
            val o = JSONObject(sp.getString("stuck_claims", null) ?: "{}")
            o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { it.getInt(0) to it.getLong(1) } }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit {
            putString("stuck_claims", JSONObject().apply { v.forEach { (k, p) -> put(k, JSONArray().put(p.first).put(p.second)) } }.toString())
        }

    /**
     * Games Twitch wouldn't start counting for (session 0/0 for 30 minutes, usually an unlinked
     * game account): game key → epoch ms until which the miner skips them. See Miner.checkCredit.
     */
    var notCounting: Map<String, Long>
        get() = runCatching {
            val o = JSONObject(sp.getString("not_counting", null) ?: "{}")
            o.keys().asSequence().associateWith { o.getLong(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit { putString("not_counting", JSONObject(v).toString()) }

    /**
     * Games whose active campaigns are all earned (checked through DropCampaignDetails, since a fully
     * claimed campaign leaves the inventory): game key → epoch ms until which the miner skips them.
     */
    var allEarned: Map<String, Long>
        get() = runCatching {
            val o = JSONObject(sp.getString("all_earned", null) ?: "{}")
            o.keys().asSequence().associateWith { o.getLong(it) }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit { putString("all_earned", JSONObject(v).toString()) }

    /**
     * Games whose open campaigns only count on certain channels (e.g. Once Human's streamer drops):
     * game key → (epoch ms the restriction holds until, allowed logins). Lets the background wake check,
     * which starts with nothing cached, look only at those channels.
     */
    var channelOnly: Map<String, Pair<Long, List<String>>>
        get() = runCatching {
            val o = JSONObject(sp.getString("channel_only", null) ?: "{}")
            o.keys().asSequence().associateWith { k ->
                val e = o.getJSONObject(k)
                val logins = e.getJSONArray("logins")
                e.getLong("until") to List(logins.length()) { logins.getString(it) }
            }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit {
            putString("channel_only", JSONObject().apply {
                v.forEach { (k, e) -> put(k, JSONObject().put("until", e.first).put("logins", org.json.JSONArray(e.second))) }
            }.toString())
        }

    /**
     * Campaigns already known for games in [notCounting], [allEarned] or [channelOnly]: game key → campaign
     * ids. Any other active campaign is new, and ends the skip. See Miner.recheckSkipped.
     */
    var seenCampaigns: Map<String, List<String>>
        get() = runCatching {
            val o = JSONObject(sp.getString("seen_campaigns", null) ?: "{}")
            o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } } }
        }.getOrDefault(emptyMap())
        set(v) = sp.edit {
            putString("seen_campaigns", JSONObject().apply { v.forEach { (k, ids) -> put(k, org.json.JSONArray(ids)) } }.toString())
        }

    /** Sort order of the game picker (a GamePicker sort name). */
    var pickerSort: String
        get() = settings.pickerSort
        set(v) { settings.pickerSort = v }

    /** Material You wallpaper colours instead of the PocketDrop palette. */
    var dynamicColor: Boolean
        get() = settings.dynamicColor
        set(v) { settings.dynamicColor = v }

    var lastWakeCheck: String
        get() = sp.getString("last_wake_check", null).orEmpty()
        set(v) = sp.edit { putString("last_wake_check", v) }

    fun signOut() {
        sp.edit {
            remove("auth_token"); remove("auth_token_enc"); remove("client_id"); remove("login"); remove("user_id")
            remove("integrity_token"); remove("integrity_token_enc"); remove("integrity_expiry")
        }
        secrets.clear()
    }

    /** Writes a fresh sign-in: token, its client, and who it belongs to. */
    fun storeSignIn(token: String, clientId: String, login: String, userId: String) {
        clearIntegrity()
        authToken = token
        this.clientId = clientId
        this.login = login
        this.userId = userId
        needsSignIn = false
    }

    fun clearIntegrity() {
        sp.edit { remove("integrity_token"); remove("integrity_token_enc"); remove("integrity_expiry") }
        secrets.remove("integrity_token")
    }

    // Secrets live encrypted under "<name>_enc". A plain value from an older version is
    // encrypted and removed the first time it's read.
    // Decrypted values are cached in memory: tokens are read on every API call.
    private val secrets = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun secret(name: String): String? {
        secrets[name]?.let { return it }
        sp.getString("${name}_enc", null)?.let { enc -> return store.decrypt(enc)?.also { secrets[name] = it } }
        val legacy = sp.getString(name, null) ?: return null
        setSecret(name, legacy)
        DiagLog.i("prefs: moved $name into encrypted storage")
        return legacy
    }

    private fun setSecret(name: String, value: String?) = sp.edit {
        if (value == null) { secrets.remove(name) } else { secrets[name] = value }
        remove(name)
        if (value == null) remove("${name}_enc") else putString("${name}_enc", store.encrypt(value))
    }

    private fun encodeGames(games: List<WatchedGame>) = JSONArray().apply {
        games.forEach { put(
                JSONObject().put("id", it.id).put("name", it.name).put("slug", it.slug).put("campaigns", it.campaigns)
                    .put("needsLink", it.needsLink).put("linkUrl", it.linkUrl ?: "")
                    .put("endsAt", it.endsAtMs).put("startsAt", it.startsAtMs),
            ) }
    }.toString()

    private fun decodeGames(raw: String?): List<WatchedGame> = runCatching {
        JSONArray(raw ?: return emptyList()).let { a ->
            (0 until a.length()).map { i ->
                val j = a.getJSONObject(i)
                WatchedGame(
                    j.optString("id"), j.optString("name"), j.optString("slug"), j.optInt("campaigns"),
                    needsLink = j.optBoolean("needsLink"), linkUrl = j.optString("linkUrl").ifEmpty { null },
                    endsAtMs = j.optLong("endsAt"), startsAtMs = j.optLong("startsAt"),
                )
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        fun fileName(key: String) = "acct_$key"

        /** Encrypted values, stored as "<name>_enc". */
        val SECRETS = listOf("auth_token", "integrity_token")

        /**
         * Everything in the old single-account file that belongs to the account, for the one-time
         * move into its own file (AccountRegistry.migrateLegacy).
         */
        val ACCOUNT_KEYS = listOf(
            "client_id", "login", "user_id", "device_id", "integrity_expiry",
            "watched_games", "game_catalog", "game_catalog_at", "reward_campaigns", "reward_state", "reward_games",
            "only_watched", "auto_mine", "auto_mine_paused_until", "two_channels", "mine_unlinked",
            "stuck_claims", "not_counting", "all_earned", "channel_only", "last_wake_check",
        )

        const val WEB_CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"

        // Same Kasada loader Streamlink injects (plugins/twitch.py, TwitchClientIntegrity).
        // Twitch rotates it occasionally; it is editable in the app.
        const val DEFAULT_KASADA_URL =
            "https://k.twitchcdn.net/149e9513-01fa-4fb0-aad4-566afd725d1b/2d206a39-8ed7-437e-a3be-862e0f06eea3/p.js"
    }
}
