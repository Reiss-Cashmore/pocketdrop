package dev.dropspike.data

import android.content.Context
import androidx.core.content.edit
import dev.dropspike.twitch.TokenInfo
import dev.dropspike.twitch.TwitchApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.security.SecureRandom

/**
 * One Twitch account: its settings and its own Twitch client. Built once per process and
 * account ([AccountRegistry.get]), so every part of the app shares the same instance.
 */
class Account(val key: String, val prefs: Prefs, val api: TwitchApi) {
    val login: String get() = prefs.login ?: "account $key"
    val signedIn: Boolean get() = prefs.authToken != null && !prefs.needsSignIn
    fun info() = AccountInfo(key, login, prefs.userId, signedIn, prefs.needsSignIn, prefs.miningEnabled)
    override fun toString() = "@$login"
}

/** A snapshot for the screens; a new one is published whenever something about an account changes. */
data class AccountInfo(
    val key: String,
    val login: String,
    val userId: String?,
    val signedIn: Boolean,
    val needsSignIn: Boolean,
    val miningEnabled: Boolean,
)

/**
 * The accounts, in priority order (first mines first when more accounts want to mine than
 * [AppSettings.maxMining] allows). The list is stored as keys in the app settings file and
 * written with commit(), which replaces the file atomically.
 *
 * Removal is two-step so a process death can't leave half an account: [markRemoving] hides the
 * account at once, then [purge] deletes its files and key; anything still marked at the next
 * start is purged then.
 */
class AccountRegistry(private val context: Context, val settings: AppSettings, private val userAgent: String) {
    private val sp get() = settings.sp
    private val cache = HashMap<String, Account>()
    private val prefsDir get() = java.io.File(context.applicationInfo.dataDir, "shared_prefs")

    private val _accounts = MutableStateFlow<List<Account>>(emptyList())
    val accounts: StateFlow<List<Account>> = _accounts

    private val _infos = MutableStateFlow<List<AccountInfo>>(emptyList())
    val infos: StateFlow<List<AccountInfo>> = _infos

    /** The account the per-account screens show. */
    private val _currentKey = MutableStateFlow<String?>(null)
    val currentKey: StateFlow<String?> = _currentKey

    /** Home shows every account at once (only meaningful with two or more). */
    private val _showAll = MutableStateFlow(sp.getBoolean("show_all", true))
    val showAll: StateFlow<Boolean> = _showAll

    init {
        migrateLegacy()
        storedKeys().filter { it in removingKeys() }.forEach { purge(it) }
        sweepAbandoned()
        publish()
        _currentKey.value = sp.getString("selected", null)?.takeIf { k -> _accounts.value.any { it.key == k } }
            ?: _accounts.value.firstOrNull()?.key
    }

    val current: Account? get() = _currentKey.value?.let { get(it) } ?: _accounts.value.firstOrNull()

    fun get(key: String): Account? = synchronized(this) {
        cache[key] ?: if (key in storedKeys() && key !in removingKeys()) open(key) else null
    }

    /**
     * An account object for a sign-in in progress (its Twitch client is needed to validate the token or
     * run the code sign-in). Not in the list until [register]; its file is cleaned up at the next start
     * if the sign-in is abandoned.
     */
    fun draft(key: String): Account = synchronized(this) { open(key) }

    fun byUserId(userId: String): Account? = _accounts.value.firstOrNull { it.prefs.userId == userId }

    fun select(key: String) {
        _currentKey.value = key
        _showAll.value = false
        sp.edit { putString("selected", key); putBoolean("show_all", false) }
    }

    fun showAllAccounts() {
        _showAll.value = true
        sp.edit { putBoolean("show_all", true) }
    }

    /** Re-reads every account's state for the screens (after a sign-in, a switch, a rejection). */
    fun publish() = synchronized(this) {
        val list = storedKeys().filterNot { it in removingKeys() }.map { open(it) }
        _accounts.value = list
        _infos.value = list.map { it.info() }
        if (_currentKey.value != null && list.none { it.key == _currentKey.value }) _currentKey.value = list.firstOrNull()?.key
    }

    /** A new local key, unused by any account or leftover file. */
    fun newKey(): String {
        val random = SecureRandom()
        while (true) {
            val key = (1..6).joinToString("") { "0123456789abcdef"[random.nextInt(16)].toString() }
            if (key !in storedKeys() && !java.io.File(prefsDir, Prefs.fileName(key) + ".xml").exists()) return key
        }
    }

    val full: Boolean get() = _accounts.value.size >= AppSettings.MAX_ACCOUNTS

    /**
     * Stores a validated sign-in. If Twitch says it's an account already here (same user id), that
     * account's sign-in is updated instead and `added` is false: the same account is never added twice.
     */
    fun register(key: String, token: String, clientId: String, info: TokenInfo, deviceId: String?, profile: String?): Pair<Account, Boolean> {
        synchronized(this) {
            byUserId(info.userId)?.let { existing ->
                existing.prefs.storeSignIn(token, clientId, info.login, info.userId)
                DiagLog.i("accounts: signed in again to @${info.login} (${existing.key})")
                publish()
                return existing to false
            }
            check(!full) { "You can add up to ${AppSettings.MAX_ACCOUNTS} accounts" }
            val account = open(key)
            account.prefs.storeSignIn(token, clientId, info.login, info.userId)
            deviceId?.takeIf { it.isNotBlank() }?.let { account.prefs.deviceId = it }
            account.prefs.webProfile = profile
            account.prefs.addedAt = System.currentTimeMillis()
            writeKeys(storedKeys() + key)
            DiagLog.i("accounts: added @${info.login} as $key (profile ${profile ?: "shared"})")
            if (_currentKey.value == null) _currentKey.value = key
            publish()
            return account to true
        }
    }

    /** Moves an account up (-1) or down (+1) in priority. */
    fun move(key: String, delta: Int) {
        synchronized(this) {
            val list = storedKeys().toMutableList()
            val i = list.indexOf(key)
            val j = i + delta
            if (i < 0 || j !in list.indices) return
            list.add(j, list.removeAt(i))
            writeKeys(list)
            publish()
        }
    }

    fun markRemoving(key: String) = synchronized(this) {
        sp.edit(commit = true) { putString("removing", JSONArray((removingKeys() + key).toList()).toString()) }
        publish()
    }

    /** Deletes an account's files, key and history. Its miner must already be stopped. */
    fun purge(key: String) = synchronized(this) {
        cache.remove(key)
        runCatching { context.deleteSharedPreferences(Prefs.fileName(key)) }
        SecureStore.forAccount(key).deleteKey()
        ClaimLog.removeAccount(key)
        UptimeLog.removeAccount(key)
        writeKeys(storedKeys() - key)
        sp.edit(commit = true) { putString("removing", JSONArray((removingKeys() - key).toList()).toString()) }
        DiagLog.i("accounts: removed $key")
        publish()
    }

    /** Deletes files of sign-ins that never finished (an account file with no account). */
    private fun sweepAbandoned() {
        val keep = storedKeys().toSet()
        prefsDir.listFiles()?.forEach { f ->
            val key = f.name.removeSuffix(".xml").removePrefix("acct_")
            if (f.name.startsWith("acct_") && f.name.endsWith(".xml") && key !in keep) {
                runCatching { context.deleteSharedPreferences(Prefs.fileName(key)) }
                DiagLog.i("accounts: removed the leftover of an unfinished sign-in ($key)")
            }
        }
    }

    private fun open(key: String): Account = cache.getOrPut(key) {
        val prefs = Prefs(context, key, settings)
        Account(key, prefs, TwitchApi(prefs, userAgent))
    }

    private fun storedKeys(): List<String> = runCatching {
        val a = JSONArray(sp.getString("accounts", null) ?: "[]")
        List(a.length()) { a.getString(it) }
    }.getOrDefault(emptyList()).distinct()

    private fun removingKeys(): Set<String> = runCatching {
        val a = JSONArray(sp.getString("removing", null) ?: "[]")
        List(a.length()) { a.getString(it) }.toSet()
    }.getOrDefault(emptySet())

    private fun writeKeys(keys: List<String>) {
        sp.edit(commit = true) { putString("accounts", JSONArray(keys.distinct()).toString()) }
    }

    /**
     * Versions before multi-account kept one account in the app settings file. Copy it into its own
     * file (re-encrypting the tokens under its own key), give it the existing WebView cookies so it
     * stays signed in, then remove it from the old file. Each step can be repeated, and the old
     * values are only removed after schema 2 is written, so dying part-way just runs it again.
     */
    private fun migrateLegacy() {
        if (settings.schema >= 2) return
        val old = sp
        val hasAccount = old.contains("auth_token_enc") || old.contains("auth_token")
        if (hasAccount) {
            val key = storedKeys().firstOrNull() ?: newKey()
            val target = SecureStore.forAccount(key)
            val all = old.all
            context.getSharedPreferences(Prefs.fileName(key), Context.MODE_PRIVATE).edit(commit = true) {
                for (k in Prefs.ACCOUNT_KEYS) {
                    when (val v = all[k]) {
                        is String -> putString(k, v)
                        is Long -> putLong(k, v)
                        is Int -> putInt(k, v)
                        is Boolean -> putBoolean(k, v)
                        is Float -> putFloat(k, v)
                    }
                }
                for (name in Prefs.SECRETS) {
                    val plain = old.getString("${name}_enc", null)?.let { SecureStore.legacy.decrypt(it) } ?: old.getString(name, null)
                    if (plain != null) putString("${name}_enc", target.encrypt(plain))
                }
                putString("web_profile", LEGACY_PROFILE)
                putLong("added_at", System.currentTimeMillis())
            }
            ClaimLog.adopt(key)
            UptimeLog.adopt(key)
            if (key !in storedKeys()) writeKeys(storedKeys() + key)
            sp.edit(commit = true) { putString("selected", key) }
            DiagLog.i("accounts: moved the signed-in account into its own storage as $key")
        }
        settings.schema = 2
        old.edit(commit = true) {
            (Prefs.ACCOUNT_KEYS + Prefs.SECRETS + Prefs.SECRETS.map { "${it}_enc" }).forEach { remove(it) }
        }
        if (hasAccount) SecureStore.legacy.deleteKey()
    }

    companion object {
        /** The WebView's default profile: where the pre-multi-account sign-in's cookies are. */
        const val LEGACY_PROFILE = "Default"
    }
}
