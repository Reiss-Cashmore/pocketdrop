package dev.dropspike.ui

import android.app.Application
import android.content.Intent
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.dropspike.DropSpikeApp
import dev.dropspike.data.Account
import dev.dropspike.data.AccountInfo
import dev.dropspike.data.DiagLog
import dev.dropspike.data.Prefs
import dev.dropspike.service.AutoMine
import dev.dropspike.service.MinerService
import dev.dropspike.service.MinerState
import dev.dropspike.service.Mining
import dev.dropspike.service.MiningNotifications
import dev.dropspike.service.WakeWorker
import dev.dropspike.twitch.ApiOrigin
import dev.dropspike.twitch.BrowserProbe
import dev.dropspike.twitch.Campaign
import dev.dropspike.twitch.DashboardResult
import dev.dropspike.twitch.DeviceClient
import dev.dropspike.twitch.DeviceCode
import dev.dropspike.twitch.GameCatalog
import dev.dropspike.twitch.InvCampaign
import dev.dropspike.twitch.IntegrityMinter
import dev.dropspike.twitch.IntegrityToken
import dev.dropspike.twitch.MintPage
import dev.dropspike.twitch.MintSurface
import dev.dropspike.twitch.Queries
import dev.dropspike.twitch.Reward
import dev.dropspike.twitch.WatchedGame
import dev.dropspike.twitch.WebIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class AccountState(val login: String? = null, val clientId: String? = null, val busy: Boolean = false, val error: String? = null)

/** Device-code sign-in in progress: show [code] to the user while polling Twitch. */
data class DeviceLoginState(val code: DeviceCode? = null, val busy: Boolean = false, val error: String? = null)

data class IntegrityState(
    val page: MintPage = MintPage.Light,
    val surface: MintSurface = MintSurface.Visible,
    /** Non-null while an on-screen mint is waiting for its WebView. */
    val pendingVisibleMint: Long? = null,
    val busy: Boolean = false,
    val expiresAt: Long = 0,
    val isBadBot: String? = null,
    val probe: BrowserProbe? = null,
    val error: String? = null,
)

data class GamesState(
    val watched: List<WatchedGame> = emptyList(),
    val catalog: List<WatchedGame> = emptyList(),
    val catalogAt: Long = 0,
    val busy: Boolean = false,
    val error: String? = null,
    val onlyWatched: Boolean = false,
    val wakeIntervalMin: Int = 0,
    val lastWakeCheck: String = "",
    val autoMine: Boolean = true,
    /** Twitch reward campaigns (badges etc.) from the last catalogue refresh. */
    val rewardCampaigns: List<dev.dropspike.twitch.RewardCampaign> = emptyList(),
)

data class MiningSettings(
    val twoChannels: Boolean = false,
    val onlyCharging: Boolean = false,
    val onlyWifi: Boolean = false,
    val notifyClaims: Boolean = false,
    val mineUnlinked: Boolean = true,
    /** This account's mining switch. */
    val enabled: Boolean = true,
    val maxMining: Int = 4,
)

data class RewardsState(
    val account: List<Reward> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val updatedAt: Long = 0,
)

data class InventoryState(
    val campaigns: List<InvCampaign> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val updatedAt: Long = 0,
)

/** One request in the gate test. [ok]: true = pass, false = fail, null = informational. */
data class GateResult(val label: String, val ok: Boolean?, val text: String)

data class GateState(
    val busy: Boolean = false,
    val rows: List<GateResult> = emptyList(),
    val campaigns: List<Campaign>? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val registry = DropSpikeApp.instance.accounts
    private val settings = DropSpikeApp.instance.settings

    /** Every account, for the picker, Home and Settings. */
    val accounts: StateFlow<List<AccountInfo>> = registry.infos

    /** Home shows all accounts at once. */
    val showAll: StateFlow<Boolean> = registry.showAll

    private val _current = MutableStateFlow(registry.current)
    /** The account the per-account screens show; null only before the first sign-in. */
    val current: StateFlow<Account?> = _current

    /** The current account. Null only before the first sign-in. */
    private val acct: Account? get() = registry.current

    private val _account = MutableStateFlow(accountState())
    val account: StateFlow<AccountState> = _account

    private fun accountState(busy: Boolean = false, error: String? = null) =
        AccountState(login = acct?.prefs?.login, clientId = acct?.prefs?.takeIf { it.authToken != null }?.clientId, busy = busy, error = error)

    private val _integrity = MutableStateFlow(loadIntegrity())
    val integrity: StateFlow<IntegrityState> = _integrity

    private fun loadIntegrity(page: MintPage = MintPage.Light, surface: MintSurface = MintSurface.Visible): IntegrityState {
        val p = acct?.prefs ?: return IntegrityState(page = page, surface = surface)
        return IntegrityState(
            page = page,
            surface = surface,
            expiresAt = p.integrityExpiry,
            isBadBot = p.integrityToken?.let { IntegrityMinter.decodeClaims(it)?.opt("is_bad_bot")?.toString() },
        )
    }

    private val _games = MutableStateFlow(loadGames())
    val games: StateFlow<GamesState> = _games

    private fun loadGames(busy: Boolean = false, error: String? = null): GamesState {
        val prefs = acct?.prefs ?: return GamesState(wakeIntervalMin = settings.wakeIntervalMin)
        return GamesState(
            watched = prefs.watchedGames,
            catalog = prefs.gameCatalog,
            catalogAt = prefs.gameCatalogAt,
            busy = busy,
            error = error,
            onlyWatched = prefs.onlyWatched,
            wakeIntervalMin = settings.wakeIntervalMin,
            lastWakeCheck = prefs.lastWakeCheck,
            autoMine = prefs.autoMine,
            rewardCampaigns = prefs.rewardCampaigns,
        )
    }

    /** Re-read settings the background check may have changed (e.g. its last result). */
    fun reloadGames() {
        _games.value = loadGames(busy = _games.value.busy, error = _games.value.error)
    }

    fun refreshGameCatalog() = viewModelScope.launch {
        val a = acct ?: return@launch
        _games.value = loadGames(busy = true)
        val result = GameCatalog.refresh(getApplication(), a.prefs, a.api)
        if (acct?.key == a.key) _games.value = loadGames(error = result.exceptionOrNull()?.message)
    }

    private fun editWatched(change: (List<WatchedGame>) -> List<WatchedGame>) {
        val prefs = acct?.prefs ?: return
        prefs.locked { prefs.watchedGames = change(prefs.watchedGames) }
        reloadGames()
    }

    fun toggleWatched(game: WatchedGame) {
        var removing = false
        editWatched { current ->
            removing = current.any { it.slug == game.slug }
            if (removing) current.filterNot { it.slug == game.slug } else current + game
        }
        DiagLog.i("games: ${acct} ${if (removing) "unwatched" else "watching"} ${game.name}; list now ${_games.value.watched.joinToString { it.name }.ifEmpty { "empty" }}")
    }

    /** Put [game] at the top of the watch list (adding it if needed). */
    fun mineFirst(game: WatchedGame) {
        val catalog = acct?.prefs?.gameCatalog.orEmpty()
        editWatched { current ->
            val rest = current.filterNot { it.slug == game.slug || game.matches(it.id, it.name) }
            val entry = current.firstOrNull { it.slug == game.slug || game.matches(it.id, it.name) }
                ?: catalog.firstOrNull { game.matches(it.id, it.name) }
                ?: game
            listOf(entry) + rest
        }
        DiagLog.i("games: ${acct}: ${game.name} moved to the top; list now ${_games.value.watched.joinToString { it.name }}")
    }

    fun moveWatchedUp(game: WatchedGame) = editWatched { current ->
        val list = current.toMutableList()
        val i = list.indexOfFirst { it.slug == game.slug }
        if (i > 0) list.add(i - 1, list.removeAt(i))
        list
    }

    fun moveWatchedDown(game: WatchedGame) = editWatched { current ->
        val list = current.toMutableList()
        val i = list.indexOfFirst { it.slug == game.slug }
        if (i in 0 until list.lastIndex) list.add(i + 1, list.removeAt(i))
        list
    }

    /** Replaces the current account's watch list with a copy of [fromKey]'s (a copy, not a link). */
    fun copyWatchedFrom(fromKey: String) {
        val from = registry.get(fromKey) ?: return
        val list = from.prefs.watchedGames
        editWatched { list }
        DiagLog.i("games: ${acct}: copied ${list.size} games from $from")
    }

    fun setOnlyWatched(on: Boolean) {
        acct?.prefs?.onlyWatched = on
        DiagLog.i("games: only watched = $on")
        reloadGames()
    }

    fun setWakeInterval(minutes: Int) {
        settings.wakeIntervalMin = minutes
        WakeWorker.schedule(getApplication())
        DiagLog.i("wake: check ${if (minutes == 0) "off" else "every $minutes min"}")
        reloadGames()
    }

    /** Auto mine on (with a background check, 30 min unless one is already set) or off, for this account. */
    fun setAutoMine(on: Boolean) {
        val prefs = acct?.prefs ?: return
        prefs.autoMine = on
        prefs.autoMinePausedUntil = 0
        DiagLog.i("auto mine: ${acct} turned ${if (on) "on" else "off"}")
        if (on && settings.wakeIntervalMin == 0) setWakeInterval(30) else reloadGames()
        if (on) autoMineCheck("auto mine turned on")
    }

    /** Start mining without a tap if auto mine is on and a watched game is live. */
    fun autoMineCheck(trigger: String) = viewModelScope.launch {
        AutoMine.check(getApplication(), trigger)
        reloadGames()
    }

    // ---- Accounts ------------------------------------------------------------------------------

    fun select(key: String) {
        if (registry.get(key) == null) return
        registry.select(key)
    }

    fun showAllAccounts() = registry.showAllAccounts()

    /** An account's mining switch: on starts it (and the service if needed), off stops only it. */
    fun setMiningEnabled(key: String, on: Boolean) {
        val a = registry.get(key) ?: return
        a.prefs.miningEnabled = on
        if (on) a.prefs.autoMinePausedUntil = 0
        DiagLog.i("accounts: $a mining switched ${if (on) "on" else "off"}")
        registry.publish()
        _mining.value = loadMining()
        MinerService.reconcile(getApplication(), startIfStopped = on)
    }

    /** Start every signed-in account (switching them on). */
    fun startAll() {
        registry.accounts.value.filter { it.signedIn }.forEach {
            it.prefs.miningEnabled = true
            it.prefs.autoMinePausedUntil = 0
        }
        registry.publish()
        _mining.value = loadMining()
        settings.sessionActive = false
        MinerService.start(getApplication(), reason = "user tapped Start all")
    }

    fun stopAll() {
        if (registry.accounts.value.any { it.prefs.autoMine }) AutoMine.pauseAfterStop()
        MinerService.stop(getApplication())
    }

    fun moveAccount(key: String, delta: Int) {
        registry.move(key, delta)
        MinerService.reconcile(getApplication())
    }

    fun setMaxMining(n: Int) {
        settings.maxMining = n
        DiagLog.i("accounts: up to ${settings.maxMining} mining at once")
        _mining.value = loadMining()
        MinerService.reconcile(getApplication())
    }

    private val _addOpen = MutableStateFlow(false)
    /** The "Add a Twitch account" explanation is showing. */
    val addOpen: StateFlow<Boolean> = _addOpen
    fun openAddAccount() { _addOpen.value = true }
    fun closeAddAccount() { _addOpen.value = false }

    private val _added = MutableStateFlow<String?>(null)
    /** Key of an account just added, while the "which games?" step shows. */
    val added: StateFlow<String?> = _added

    /** Last step of adding an account: copy a watch list, and start it now or leave it switched off. */
    fun finishAdd(key: String, copyFrom: String?, startNow: Boolean) {
        _added.value = null
        val a = registry.get(key) ?: return
        copyFrom?.let { registry.get(it) }?.let { from -> a.prefs.watchedGames = from.prefs.watchedGames }
        a.prefs.miningEnabled = startNow
        registry.publish()
        reloadGames()
        _mining.value = loadMining()
        if (startNow) MinerService.reconcile(getApplication(), startIfStopped = true)
    }

    /** Names of an account's watched games, for the "copy from" choices. */
    fun watchedOf(key: String): List<String> = registry.get(key)?.prefs?.watchedGames?.map { it.name }.orEmpty()

    fun clearSignInError() = _account.update { it.copy(error = null) }

    private val _removing = MutableStateFlow<String?>(null)
    val removing: StateFlow<String?> = _removing

    /**
     * Removes an account: hidden at once, its miner stopped and awaited, then its files, key, history
     * and WebView profile deleted. If the app dies part-way, the next start finishes the job.
     */
    fun removeAccount(key: String) = viewModelScope.launch {
        val a = registry.get(key) ?: return@launch
        _removing.value = key
        val profile = a.prefs.webProfile
        DiagLog.i("accounts: removing $a")
        registry.markRemoving(key)
        Mining.stopAccount(key)
        withContext(Dispatchers.IO) { registry.purge(key) }
        WebIdentity.discard(profile)
        MiningNotifications.clearSignInNeeded(getApplication(), key)
        MinerState.forget(key)
        _removing.value = null
        MinerService.reconcile(getApplication())
    }

    // Sign-in: a new account gets a fresh key and WebView profile up front, so its cookies never
    // touch another account's. Signing in again reuses the account's own profile.
    private var pendingKey: String? = null
    private var pendingProfile: String? = null
    private var reauthKey: String? = null

    /** The LoginActivity intent for adding an account (null) or signing [reauth] in again. */
    fun signInIntent(reauth: String? = null): Intent {
        _addOpen.value = false
        prepareSignIn(reauth)
        return Intent(getApplication(), LoginActivity::class.java)
            .putExtra(LoginActivity.EXTRA_PROFILE, pendingProfile)
            .putExtra(LoginActivity.EXTRA_PROFILED, pendingProfile != null)
    }

    private fun prepareSignIn(reauth: String?) {
        val existing = reauth?.let { registry.get(it) }
        reauthKey = existing?.key
        pendingKey = existing?.key ?: registry.newKey()
        pendingProfile = existing?.prefs?.webProfile ?: pendingKey?.let { WebIdentity.profileFor(it) }
        _account.value = accountState()
    }

    /** LoginActivity finished: if it got a token, confirm it with Twitch and store it. */
    fun onLoginResult(ok: Boolean) {
        val result = LoginActivity.takeResult()
        if (!ok || result == null) {
            abandonSignIn()
            return
        }
        completeSignIn(result.token, result.deviceId)
    }

    private fun abandonSignIn() {
        val profile = pendingProfile
        if (reauthKey == null && profile != null) {
            viewModelScope.launch { WebIdentity.discard(profile) }
        }
        pendingKey = null
        pendingProfile = null
        reauthKey = null
    }

    private fun completeSignIn(token: String, deviceId: String?) = viewModelScope.launch {
        val key = pendingKey ?: registry.newKey().also { pendingKey = it }
        val profile = pendingProfile
        val reauth = reauthKey?.let { registry.get(it) }
        _account.update { it.copy(busy = true, error = null) }
        val validated = runCatching { (reauth ?: registry.draft(key)).api.validate(token) }
        validated.onSuccess { info ->
            if (reauth != null && reauth.prefs.userId != null && reauth.prefs.userId != info.userId) {
                DiagLog.i("account: signed in as @${info.login} while signing $reauth in again; not switching accounts")
                _account.value = accountState(error = "That's @${info.login}, not $reauth. Sign in as $reauth, or use Add account.")
                return@launch
            }
            val (account, added) = try {
                registry.register(key, token, info.clientId, info, deviceId, profile)
            } catch (e: IllegalStateException) {
                _account.value = accountState(error = e.message)
                abandonSignIn()
                return@launch
            }
            // Signed in to an account that was already here: the new profile isn't needed.
            if (!added && profile != null && profile != account.prefs.webProfile) WebIdentity.discard(profile)
            DiagLog.i("account: ${info.login}, client ${info.clientId}, ${if (info.expiresInSec == 0L) "never expires" else "expires in ${info.expiresInSec}s"}${if (added) ", added" else ", signed in again"}")
            MiningNotifications.clearSignInNeeded(getApplication(), account.key)
            pendingKey = null
            pendingProfile = null
            reauthKey = null
            registry.select(account.key)
            if (added && registry.accounts.value.size > 1) _added.value = account.key
            onAccountChanged()
            MinerService.reconcile(getApplication())
        }.onFailure { e ->
            DiagLog.i("account: validate failed: ${e.message}")
            _account.value = accountState(error = e.message)
            abandonSignIn()
        }
    }

    private var mintHost: CompletableDeferred<WebView>? = null

    /** Called by the screen once the on-screen mint WebView exists. */
    fun attachMintHost(view: WebView) {
        mintHost?.complete(view)
    }

    /** The WebView profile an on-screen mint for the current account must use. */
    val mintProfile: String? get() = acct?.prefs?.webProfile

    private val _inventory = MutableStateFlow(InventoryState())
    val inventory: StateFlow<InventoryState> = _inventory

    private val _themeMode = MutableStateFlow(settings.themeMode)
    val themeMode: StateFlow<String> = _themeMode

    fun setThemeMode(mode: String) {
        settings.themeMode = mode
        _themeMode.value = mode
        applyNightMode(getApplication(), mode)
        DiagLog.i("appearance: theme $mode")
    }

    private val _mining = MutableStateFlow(loadMining())
    val mining: StateFlow<MiningSettings> = _mining

    private fun loadMining(): MiningSettings {
        val p = acct?.prefs
        return MiningSettings(
            twoChannels = p?.twoChannels ?: false,
            onlyCharging = settings.onlyCharging,
            onlyWifi = settings.onlyWifi,
            notifyClaims = settings.notifyClaims,
            mineUnlinked = p?.mineUnlinked ?: true,
            enabled = p?.miningEnabled ?: true,
            maxMining = settings.maxMining,
        )
    }

    fun setMineUnlinked(on: Boolean) {
        acct?.prefs?.mineUnlinked = on
        DiagLog.i("mining: ${acct} mine campaigns needing an account link = $on")
        _mining.value = loadMining()
    }

    fun setTwoChannels(on: Boolean) {
        acct?.prefs?.twoChannels = on
        DiagLog.i("mining: ${acct} two channels = $on")
        _mining.value = loadMining()
    }

    fun setOnlyCharging(on: Boolean) {
        settings.onlyCharging = on
        DiagLog.i("mining: only while charging = $on")
        WakeWorker.schedule(getApplication())
        _mining.value = loadMining()
    }

    fun setOnlyWifi(on: Boolean) {
        settings.onlyWifi = on
        DiagLog.i("mining: only on Wi-Fi = $on")
        WakeWorker.schedule(getApplication())
        _mining.value = loadMining()
    }

    fun setNotifyClaims(on: Boolean) {
        settings.notifyClaims = on
        DiagLog.i("notifications: reward claimed = $on")
        _mining.value = loadMining()
    }

    private val _rewards = MutableStateFlow(RewardsState())
    val rewards: StateFlow<RewardsState> = _rewards

    /** Rewards on the account (Inventory gameEventDrops); PocketDrop's own claims come from ClaimLog. */
    fun refreshRewards() = viewModelScope.launch {
        val a = acct ?: return@launch
        if (a.prefs.authToken == null || _rewards.value.loading) return@launch
        _rewards.value = _rewards.value.copy(loading = true, error = null)
        val result = runCatching { a.api.rewards() }
        if (acct?.key != a.key) return@launch
        _rewards.value = RewardsState(
            account = result.getOrDefault(_rewards.value.account),
            loading = false,
            error = result.exceptionOrNull()?.message,
            updatedAt = if (result.isSuccess) System.currentTimeMillis() else _rewards.value.updatedAt,
        )
        DiagLog.i("rewards: ${a}: ${result.map { "${it.size} on the account" }.getOrElse { "failed: ${it.message}" }}")
    }

    private val _dynamicColor = MutableStateFlow(settings.dynamicColor)
    val dynamicColor: StateFlow<Boolean> = _dynamicColor

    /** Which watched game a Twitch reward campaign counts for ("" = none, don't mine it). */
    fun setRewardGame(rewardId: String, gameName: String) {
        val prefs = acct?.prefs ?: return
        prefs.locked { prefs.rewardGames = prefs.rewardGames + (rewardId to gameName) }
        DiagLog.i("games: ${acct}: reward $rewardId now counts for ${gameName.ifEmpty { "nothing" }}")
    }

    fun setDynamicColor(on: Boolean) {
        settings.dynamicColor = on
        _dynamicColor.value = on
    }

    /** Loads the inventory for the home screen (the miner publishes its own copy while running). */
    fun refreshInventory() {
        val a = acct ?: return
        if (a.prefs.authToken == null || _inventory.value.loading) return
        _inventory.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { a.api.inventoryCampaigns() }
            if (acct?.key != a.key) return@launch
            result
                .onSuccess { list -> _inventory.value = InventoryState(campaigns = list, updatedAt = System.currentTimeMillis()) }
                .onFailure { e -> _inventory.update { it.copy(loading = false, error = e.message) } }
        }
    }

    /** After a sign-in or switching account: fetch the game list quietly so the picker is ready. */
    private fun warmUp() {
        val prefs = acct?.prefs ?: return
        if (prefs.authToken == null) return
        refreshInventory()
        if (prefs.gameCatalog.isEmpty() || System.currentTimeMillis() - prefs.gameCatalogAt > 6 * 60 * 60 * 1000L) {
            refreshGameCatalog()
        }
    }

    /** Everything on screen follows the current account. */
    private fun onAccountChanged() {
        _current.value = acct
        _account.value = accountState()
        _integrity.update { loadIntegrity(it.page, it.surface) }
        _games.value = loadGames()
        _mining.value = loadMining()
        _inventory.value = InventoryState()
        _rewards.value = RewardsState()
        _gate.value = GateState()
        warmUp()
    }

    private val _deviceLogin = MutableStateFlow(DeviceLoginState())
    val deviceLogin: StateFlow<DeviceLoginState> = _deviceLogin
    private var deviceLoginJob: Job? = null

    private val _gate = MutableStateFlow(GateState())
    val gate: StateFlow<GateState> = _gate

    init {
        // Posted (not immediate) so it runs after every property is initialised.
        viewModelScope.launch(Dispatchers.Main) {
            var last: String? = "\u0000"
            registry.currentKey.collect { key ->
                if (key != last) {
                    last = key
                    onAccountChanged()
                }
            }
        }
        viewModelScope.launch(Dispatchers.Main) {
            // Clear out profiles of sign-ins that never finished (the app was closed mid-way).
            WebIdentity.sweep(registry.accounts.value.mapNotNull { it.prefs.webProfile }.toSet())
        }
    }

    /** Twitch's device-code flow: no embedded login page; the code is entered in any browser. */
    fun startDeviceLogin(client: DeviceClient, reauth: String? = null) {
        deviceLoginJob?.cancel()
        prepareSignIn(reauth)
        val key = pendingKey ?: return
        val api = (registry.get(key) ?: registry.draft(key)).api
        _deviceLogin.value = DeviceLoginState(busy = true)
        deviceLoginJob = viewModelScope.launch {
            val code = runCatching { api.startDeviceLogin(client) }.getOrElse { e ->
                DiagLog.i("device login (${client.label}): ${e.message}")
                _deviceLogin.value = DeviceLoginState(error = e.message)
                return@launch
            }
            DiagLog.i("device login (${client.label}): code issued, waiting for activation")
            _deviceLogin.value = DeviceLoginState(code = code, busy = true)
            while (System.currentTimeMillis() < code.expiresAtMs) {
                delay(code.intervalSec * 1000)
                val token = runCatching { api.pollDeviceLogin(code) }.getOrNull() ?: continue
                DiagLog.i("device login (${client.label}): activated")
                _deviceLogin.value = DeviceLoginState()
                completeSignIn(token, deviceId = null)
                return@launch
            }
            _deviceLogin.value = DeviceLoginState(error = "Code expired, try again")
        }
    }

    fun cancelDeviceLogin() {
        deviceLoginJob?.cancel()
        _deviceLogin.value = DeviceLoginState()
    }

    fun pasteToken(token: String, reauth: String? = null) {
        _addOpen.value = false
        prepareSignIn(reauth)
        completeSignIn(token.trim().removePrefix("OAuth ").removePrefix("oauth:"), deviceId = null)
    }

    fun setMintPage(p: MintPage) = _integrity.update { it.copy(page = p) }
    fun setMintSurface(s: MintSurface) = _integrity.update { it.copy(surface = s) }

    fun mint() {
        val prefs = acct?.prefs?.takeIf { it.authToken != null } ?: run {
            _integrity.update { it.copy(error = "Sign in first") }
            return
        }
        _integrity.update { it.copy(busy = true, error = null) }
        when (_integrity.value.surface) {
            // The screen shows a WebView and hands it over via attachMintHost; the mint itself
            // runs here, so recomposition can't cancel it.
            MintSurface.Visible -> {
                val host = CompletableDeferred<WebView>().also { mintHost = it }
                _integrity.update { it.copy(pendingVisibleMint = System.nanoTime()) }
                viewModelScope.launch {
                    val view = withTimeoutOrNull(10_000) { host.await() }
                    if (view == null) {
                        _integrity.update { it.copy(busy = false, pendingVisibleMint = null, error = "WebView never appeared") }
                    } else {
                        runMint(view)
                    }
                }
            }
            MintSurface.Offscreen -> viewModelScope.launch {
                val view = WebView(getApplication<Application>())
                WebIdentity.attach(view, prefs.webProfile)
                // Never attached to a window; give it a phone-sized layout so the page has a viewport.
                view.measure(1080, 2400)
                view.layout(0, 0, 1080, 2400)
                try {
                    runMint(view)
                } finally {
                    view.destroy()
                }
            }
        }
    }

    /** Runs on the main thread with a WebView supplied by the screen or by [mint]. */
    suspend fun runMint(view: WebView) {
        val a = acct ?: run {
            _integrity.update { it.copy(busy = false, pendingVisibleMint = null, error = "Sign in first") }
            return
        }
        val prefs = a.prefs
        val state = _integrity.value
        val site = a.api.defaultOrigin().url
        DiagLog.i("mint: start (${state.page.label}, ${state.surface.label}, $site, client ${prefs.clientId})")
        val token = prefs.authToken ?: run {
            _integrity.update { it.copy(busy = false, pendingVisibleMint = null, error = "Sign in first") }
            return
        }
        val headers = mapOf(
            "Client-ID" to prefs.clientId,
            "Authorization" to "OAuth $token",
            "Client-Session-Id" to prefs.sessionId,
        )
        val result = runCatching {
            WebIdentity.lock.withLock {
            IntegrityMinter(view, WebIdentity.cookies(prefs.webProfile)).mint(
                page = state.page,
                siteUrl = site,
                authToken = token,
                setSessionCookie = prefs.clientId == Prefs.WEB_CLIENT_ID,
                headers = headers,
                deviceId = prefs.deviceId,
                scriptUrl = prefs.kasadaScriptUrl,
                probeQuery = Queries.dashboard(),
            )
            }
        }
        result.onSuccess { t: IntegrityToken ->
            prefs.integrityToken = t.token
            prefs.integrityExpiry = t.expiresAtMs
            val mins = (t.expiresAtMs - System.currentTimeMillis()) / 60_000
            DiagLog.i("mint: ok, expires in ${mins}min, is_bad_bot=${t.isBadBot}, claims keys=${t.claims?.keys()?.asSequence()?.toList()}, format=${t.token.split('.').take(2).joinToString(".").take(24)}…")
            t.probe?.let { DiagLog.i("mint: in-WebView probe HTTP ${it.status}, campaigns=${it.campaigns}, errors=${it.errors}") }
            _integrity.update {
                it.copy(busy = false, pendingVisibleMint = null, expiresAt = t.expiresAtMs, isBadBot = t.isBadBot, probe = t.probe, error = null)
            }
        }.onFailure { e ->
            DiagLog.i("mint: failed: ${e.message}")
            _integrity.update { it.copy(busy = false, pendingVisibleMint = null, error = e.message ?: e.toString()) }
        }
    }

    /**
     * The go/no-go test, as a matrix so one run explains a failure: an ungated call (auth works
     * at all?), then the dashboard without/with the integrity token, claiming each site origin.
     */
    fun runGateTest() = viewModelScope.launch {
        val a = acct ?: return@launch
        val prefs = a.prefs
        val api = a.api
        _gate.value = GateState(busy = true)
        val rows = mutableListOf<GateResult>()
        var campaigns: List<Campaign>? = null

        val token = prefs.authToken
        val v = if (token == null) Result.failure(IllegalStateException("Not signed in")) else runCatching { api.validate(token) }
        rows += GateResult(
            "Token still valid",
            v.isSuccess,
            v.fold({ "yes, ${it.login}, client ${it.clientId.take(6)}…, ${if (it.expiresInSec == 0L) "no expiry" else "${it.expiresInSec / 3600}h left"}" }, { it.message ?: it.toString() }),
        )

        val inv = runCatching { api.inventory() }
        rows += GateResult(
            "Inventory (not gated)",
            inv.isSuccess,
            inv.fold({ "OK, ${it.size} drops" }, { it.message ?: it.toString() }),
        )

        val combos = buildList {
            ApiOrigin.entries.forEach { add(false to it) }
            if (prefs.integrityToken != null) ApiOrigin.entries.forEach { add(true to it) }
        }
        for ((useIntegrity, origin) in combos) {
            val label = "${if (useIntegrity) "With" else "Without"} token, ${origin.label}"
            val r = runCatching { api.dashboard(useIntegrity, origin) }
            val row = r.fold(
                { res ->
                    if (res.campaigns != null && campaigns == null) campaigns = res.campaigns
                    // Without a token "null" is the expected gated answer, so it isn't a failure.
                    GateResult(label, if (res.campaigns != null) true else if (useIntegrity) false else null, describe(res))
                },
                { GateResult(label, false, it.message ?: it.toString()) },
            )
            rows += row
            DiagLog.i("gate: $label → ${row.text}")
            _gate.value = GateState(busy = true, rows = rows.toList(), campaigns = campaigns)
        }
        if (prefs.integrityToken == null) rows += GateResult("With token", null, "No integrity token minted")
        DiagLog.i("gate: client ${prefs.clientId}; ${rows.take(2).joinToString { "${it.label} → ${it.text}" }}")
        _gate.value = GateState(busy = false, rows = rows.toList(), campaigns = campaigns)
    }

    fun inventoryOnce() = viewModelScope.launch {
        val api = acct?.api ?: return@launch
        runCatching { withContext(Dispatchers.IO) { api.inventory() } }
            .onSuccess { drops ->
                DiagLog.i("inventory: ${drops.size} drops")
                drops.take(10).forEach { DiagLog.i("  ${it.game} · ${it.drop}: ${it.minutes}/${it.required}${if (it.claimed) " (claimed)" else ""}") }
            }
            .onFailure { DiagLog.i("inventory: failed: ${it.message}") }
    }

    companion object {
        fun describe(r: DashboardResult): String = buildString {
            append(if (r.campaigns == null) "dropCampaigns: null" else "${r.campaigns.size} campaigns")
            if (r.errors.isNotEmpty()) append(" · errors: ${r.errors.joinToString()}")
        }
    }
}
