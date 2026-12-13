@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dropspike.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dropspike.data.Account
import dev.dropspike.data.AccountInfo
import dev.dropspike.data.AppSettings
import dev.dropspike.data.ClaimLog
import dev.dropspike.data.Prefs
import dev.dropspike.service.MinerState
import dev.dropspike.service.MinerStatus
import dev.dropspike.service.RunState
import java.util.Calendar

/** The account the per-account screens show. Provided by the main shell. */
internal val LocalAccount = staticCompositionLocalOf<Account> { error("No account") }

/** Opens Twitch's sign-in: null adds an account, a key signs that account in again. */
internal val LocalSignIn = staticCompositionLocalOf<(String?) -> Unit> { {} }

private val AVATAR_COLORS = listOf(
    Color(0xFFCDB8FF), Color(0xFF6FDCC6), Color(0xFFFFC97A), Color(0xFFFFB4C8),
    Color(0xFF9FCBFF), Color(0xFFC5E57A), Color(0xFFFFB59A), Color(0xFFB8C4D0),
)

/** A fixed colour per account, so it's recognisable everywhere. */
internal fun accountColor(key: String) = AVATAR_COLORS[Math.floorMod(key.hashCode(), AVATAR_COLORS.size)]

@Composable
internal fun AccountAvatar(info: AccountInfo, size: Dp = 32.dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(CircleShape).background(if (info.signedIn) accountColor(info.key) else Color(0xFF9A93A3)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            info.login.take(1).uppercase(),
            style = if (size >= 40.dp) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge,
            color = Color(0xFF1A1020),
        )
    }
}

/** One line on what an account is doing. */
internal fun accountLine(info: AccountInfo, st: MinerStatus): String {
    val now = st.now
    return when {
        info.needsSignIn || !info.signedIn -> "Twitch signed this account out"
        now != null && now.drop != null && now.required > 0 -> "${now.game.name} · ${now.minutes} of ${now.required} min"
        now != null -> "${now.game.name} · ${now.channel}"
        !info.miningEnabled -> "Switched off"
        st.summary.isNotEmpty() && st.state != RunState.Off -> st.summary
        else -> "Not mining"
    }
}

@Composable
internal fun StatePill(info: AccountInfo, st: MinerStatus) {
    val scheme = MaterialTheme.colorScheme
    val state = if (info.needsSignIn || !info.signedIn) RunState.NeedsSignIn else st.state
    when (state) {
        RunState.Mining -> Pill("Mining", scheme.tertiaryContainer, scheme.onTertiaryContainer, dot = StatusColors.good, live = true)
        RunState.Searching, RunState.Starting -> Pill(state.label, scheme.secondaryContainer, scheme.onSecondaryContainer, dot = StatusColors.warning, live = true)
        RunState.NeedsSignIn, RunState.Error -> Pill(state.label, scheme.errorContainer, scheme.onErrorContainer, dot = StatusColors.critical)
        RunState.Off -> if (!info.miningEnabled) Pill("Off", scheme.surfaceContainerHighest, scheme.onSurfaceVariant) else Unit
        else -> Pill(state.label, scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
    }
}

/** The avatar chip at the top of Home, Games and Rewards; opens the account picker. */
@Composable
internal fun AccountChip(vm: MainViewModel, allowAll: Boolean, onManage: () -> Unit) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val showAll by vm.showAll.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    val haptics = rememberHaptics()
    val all = allowAll && showAll && accounts.size >= 2
    val me = accounts.firstOrNull { it.key == current?.key } ?: accounts.firstOrNull() ?: return
    Surface(
        onClick = { haptics.tick(); open = true },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(Modifier.padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (all) {
                Box {
                    accounts.take(3).forEachIndexed { i, a ->
                        AccountAvatar(a, 26.dp, Modifier.offset(x = (i * 16).dp).border(2.dp, MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape))
                    }
                    Spacer(Modifier.width((26 + (accounts.take(3).size - 1) * 16).dp))
                }
                Spacer(Modifier.width(6.dp))
                Text("All", style = MaterialTheme.typography.labelLarge)
            } else {
                AccountAvatar(me, 28.dp)
                Spacer(Modifier.width(8.dp))
                Text(me.login, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 2.dp))
            }
            Icon(Icons.Default.ArrowDropDown, "Switch account")
        }
    }
    if (open) AccountSheet(vm, allowAll, onDismiss = { open = false }, onManage = onManage)
}

@Composable
internal fun AccountSheet(vm: MainViewModel, allowAll: Boolean, onDismiss: () -> Unit, onManage: () -> Unit) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val showAll by vm.showAll.collectAsStateWithLifecycle()
    val statuses by MinerState.accounts.collectAsStateWithLifecycle()
    val signIn = LocalSignIn.current
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp).navigationBarsPadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Accounts", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
            if (allowAll && accounts.size >= 2) {
                SheetRow(selected = showAll, onClick = { vm.showAllAccounts(); onDismiss() }) {
                    Text("All accounts", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Hint("${statuses.values.count { it.running }} mining")
                }
                Hint("Switch on = mine this account", Modifier.padding(start = 8.dp, top = 8.dp))
            }
            accounts.forEach { info ->
                val st = statuses[info.key] ?: MinerStatus(key = info.key)
                SheetRow(
                    selected = (!showAll || !allowAll || accounts.size < 2) && current?.key == info.key,
                    onClick = { vm.select(info.key); onDismiss() },
                ) {
                    AccountAvatar(info, 36.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(info.login, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            accountLine(info, st),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (info.needsSignIn) scheme.error else scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (info.needsSignIn || !info.signedIn) {
                        TextButton(onClick = { onDismiss(); signIn(info.key) }) { Text("Sign in") }
                    } else {
                        Switch(checked = info.miningEnabled, onCheckedChange = { haptics.tick(); vm.setMiningEnabled(info.key, it) })
                    }
                }
            }
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(
                    onClick = { onDismiss(); vm.openAddAccount() },
                    enabled = accounts.size < AppSettings.MAX_ACCOUNTS,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add account")
                }
                TextButton(onClick = { onDismiss(); onManage() }) { Text("Manage") }
            }
        }
    }
}

@Composable
private fun SheetRow(selected: Boolean, onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** Home with two or more accounts: a card per account, in priority order. */
@Composable
internal fun AllAccountsHome(vm: MainViewModel, onManage: () -> Unit) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val statuses by MinerState.accounts.collectAsStateWithLifecycle()
    val service by MinerState.service.collectAsStateWithLifecycle()
    val claims by ClaimLog.entries.collectAsStateWithLifecycle()
    val perms = rememberPermissionState()
    val signIn = LocalSignIn.current
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val mining = statuses.values.count { it.running }
    val today = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
    val claimedToday = claims.count { it.atMs >= today && accounts.any { a -> a.key == it.account } }

    ScreenList {
        item(key = "header") {
            ScreenHeader("PocketDrop", leading = { AppLogo(48.dp) }, trailing = { AccountChip(vm, allowAll = true, onManage = onManage) })
        }
        item(key = "summary") {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = scheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        when {
                            service.waiting != null -> "Paused, ${service.waiting}"
                            mining > 0 -> "Mining on $mining of ${accounts.size}"
                            service.running -> "Starting…"
                            else -> "Not mining"
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        color = scheme.onPrimaryContainer,
                    )
                    Hint(
                        "$claimedToday drop${if (claimedToday == 1) "" else "s"} claimed today" +
                            if (service.running) " · since ${formatTime(service.startedAt)}" else "",
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (service.running) {
                            OutlinedButton(onClick = { haptics.confirm(); vm.stopAll() }, modifier = Modifier.weight(1f).height(48.dp)) { Text("Stop all") }
                        }
                        val someOff = accounts.any { it.signedIn && !it.miningEnabled }
                        if (!service.running || someOff) {
                            Button(
                                onClick = {
                                    haptics.confirm()
                                    if (!perms.notificationsOk) perms.requestNotifications()
                                    vm.startAll()
                                },
                                enabled = accounts.any { it.signedIn },
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) { Text("Start all") }
                        }
                    }
                }
            }
        }
        items(accounts.size, key = { accounts[it].key }) { i ->
            val info = accounts[i]
            val st = statuses[info.key] ?: MinerStatus(key = info.key)
            AccountCard(info, st, onOpen = { vm.select(info.key) }, onSignIn = { signIn(info.key) }, modifier = Modifier.animateItem())
        }
        item(key = "add") {
            TextButton(onClick = vm::openAddAccount, enabled = accounts.size < AppSettings.MAX_ACCOUNTS) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Add account")
            }
        }
    }
}

@Composable
private fun AccountCard(info: AccountInfo, st: MinerStatus, onOpen: () -> Unit, onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(onClick = onOpen, shape = MaterialTheme.shapes.extraLarge, color = scheme.surfaceContainerLow, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AccountAvatar(info, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(info.login, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        accountLine(info, st),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (info.needsSignIn) scheme.error else scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                StatePill(info, st)
            }
            val now = st.now
            if (now != null && now.drop != null && now.required > 0) {
                Progress(now.minutes.toFloat() / now.required, color = accountColor(info.key))
                Hint("${now.drop} · watching ${now.channel}" + (st.second?.let { " · also ${it.game.name}" } ?: ""))
            }
            if (info.needsSignIn || !info.signedIn) {
                FilledTonalButton(onClick = onSignIn) { Text("Sign in again") }
            }
        }
    }
}

/** Step 1 of adding an account: what happens, and the Twitch rules risk, once. */
@Composable
internal fun AddAccountDialog(vm: MainViewModel) {
    val open by vm.addOpen.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    val signIn = LocalSignIn.current
    val count = vm.accounts.collectAsStateWithLifecycle().value.size
    if (open) {
        AlertDialog(
            onDismissRequest = vm::closeAddAccount,
            title = { Text("Add a Twitch account") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Step("1", "Sign in on a clean page", "Twitch opens with no cookies from your other accounts, so you won't land back in one of them.")
                    Step("2", "Pick its games", "Copy a watch list from another account, or start empty.")
                    Step("3", "Link game accounts", "Each Twitch account needs its own linked game accounts. Many games allow one game account per Twitch account.")
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.large) {
                        Row(Modifier.padding(12.dp)) {
                            Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Some drop campaigns allow one account per person. Twitch can withhold rewards from, or suspend, accounts that break those rules. PocketDrop doesn't hide that your accounts share this phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Hint("$count of ${AppSettings.MAX_ACCOUNTS} accounts used")
                    Row {
                        TextButton(onClick = { vm.closeAddAccount(); code = true }) { Text("Use a code") }
                        TextButton(onClick = { vm.closeAddAccount(); paste = true }) { Text("Paste a token") }
                    }
                }
            },
            confirmButton = { Button(onClick = { signIn(null) }) { Text("Continue to Twitch") } },
            dismissButton = { TextButton(onClick = vm::closeAddAccount) { Text("Cancel") } },
        )
    }
    if (code) DeviceLoginDialog(vm, onDismiss = { code = false; vm.cancelDeviceLogin() })
    if (paste) PasteTokenDialog(onDismiss = { paste = false }, onToken = { paste = false; vm.pasteToken(it) })
}

@Composable
private fun Step(n: String, title: String, body: String) {
    Row {
        Box(Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
            Text(n, style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Hint(body)
        }
    }
}

/** Step 3 of adding an account: copy a watch list (a one-off copy, not a link) and whether to start. */
@Composable
internal fun AccountAddedDialog(vm: MainViewModel) {
    val key by vm.added.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val k = key ?: return
    val me = accounts.firstOrNull { it.key == k } ?: return
    val others = accounts.filter { it.key != k }
    var copyFrom by remember(k) { mutableStateOf(others.firstOrNull()?.key) }
    var startNow by remember(k) { mutableStateOf(true) }
    val games = remember(k) { others.associate { o -> o.key to (vm.watchedOf(o.key)) } }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Added ${me.login}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Which games should it mine?", style = MaterialTheme.typography.titleSmall)
                others.forEach { o ->
                    val list = games[o.key].orEmpty()
                    ChoiceRow(copyFrom == o.key, "Copy from ${o.login}", list.take(4).joinToString().ifEmpty { "No games chosen" } + if (list.size > 4) ", +${list.size - 4}" else "") { copyFrom = o.key }
                }
                ChoiceRow(copyFrom == null, "Start empty", "Choose games later") { copyFrom = null }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Start mining now", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Switch(checked = startNow, onCheckedChange = { startNow = it })
                }
            }
        },
        confirmButton = { Button(onClick = { vm.finishAdd(k, copyFrom, startNow) }) { Text("Done") } },
    )
}

@Composable
private fun ChoiceRow(selected: Boolean, title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Hint(subtitle)
        }
    }
}

/** Settings: the accounts, their order (priority), adding, and the "mining at once" limit. */
@Composable
internal fun AccountsSection(vm: MainViewModel) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val statuses by MinerState.accounts.collectAsStateWithLifecycle()
    val mining by vm.mining.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()
    Section(
        "Accounts",
        if (accounts.size >= 2) "Top mines first when more accounts want to mine than the limit allows. Tap one for its settings." else null,
        icon = Icons.Default.Person,
    ) {
        accounts.forEachIndexed { i, info ->
            val st = statuses[info.key] ?: MinerStatus(key = info.key)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .background(if (current?.key == info.key) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { vm.select(info.key) }
                    .padding(vertical = 6.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AccountAvatar(info, 36.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(info.login, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(accountLine(info, st), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (accounts.size >= 2) {
                    IconButton(onClick = { haptics.tick(); vm.moveAccount(info.key, -1) }, enabled = i > 0) { Icon(Icons.Default.KeyboardArrowUp, "Higher priority") }
                    IconButton(onClick = { haptics.tick(); vm.moveAccount(info.key, +1) }, enabled = i < accounts.lastIndex) { Icon(Icons.Default.KeyboardArrowDown, "Lower priority") }
                }
            }
        }
        FilledTonalButton(onClick = vm::openAddAccount, enabled = accounts.size < AppSettings.MAX_ACCOUNTS) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Add account")
        }
        if (accounts.size >= 2) {
            SettingRow("Accounts mining at once", "The rest wait their turn, in the order above") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { haptics.tick(); vm.setMaxMining(mining.maxMining - 1) }, enabled = mining.maxMining > 1) { Text("−", style = MaterialTheme.typography.titleLarge) }
                    Text("${mining.maxMining}", style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = { haptics.tick(); vm.setMaxMining(mining.maxMining + 1) }, enabled = mining.maxMining < AppSettings.MAX_MINING) { Text("+", style = MaterialTheme.typography.titleLarge) }
                }
            }
        }
    }
}

/** Settings for the current account: its switch, how it mines, sign in again, remove. */
@Composable
internal fun ThisAccountSection(vm: MainViewModel) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val mining by vm.mining.collectAsStateWithLifecycle()
    val integrity by vm.integrity.collectAsStateWithLifecycle()
    val removing by vm.removing.collectAsStateWithLifecycle()
    val signIn = LocalSignIn.current
    val haptics = rememberHaptics()
    var confirmRemove by remember { mutableStateOf(false) }
    val info = accounts.firstOrNull { it.key == current?.key } ?: return
    val client = current?.prefs?.clientId
    Section(info.login, "Settings for this account only", icon = Icons.Default.Person, action = { AccountAvatar(info, 32.dp) }) {
        if (info.needsSignIn || !info.signedIn) {
            StatusLine(false, "Twitch signed this account out. Your other accounts keep mining.")
        }
        SettingRow("Mine this account", if (mining.enabled) "On: it mines whenever mining runs" else "Off: it's skipped", icon = AppIcons.Drop) {
            Switch(checked = mining.enabled, onCheckedChange = { haptics.tick(); vm.setMiningEnabled(info.key, it) })
        }
        SettingRow(
            "Mine before linking accounts",
            "Earn drops for games whose account isn't linked yet; they wait, unclaimed, until you link it",
            icon = AppIcons.Link,
        ) {
            Switch(checked = mining.mineUnlinked, onCheckedChange = { haptics.tick(); vm.setMineUnlinked(it) })
        }
        SettingRow("Watch two channels", "Mine two games at once, like a second browser tab", icon = AppIcons.Gamepad) {
            Switch(checked = mining.twoChannels, onCheckedChange = { haptics.tick(); vm.setTwoChannels(it) })
        }
        if (mining.twoChannels) {
            StatusLine(false, "Experimental: Twitch may not credit both channels every minute, and sometimes credits only one. Check the uptime chart; turn this off if progress slows.")
        }
        val tokenOk = integrity.expiresAt > System.currentTimeMillis()
        SettingRow(
            "Campaign access",
            (if (client == Prefs.WEB_CLIENT_ID) "Twitch web session · " else "Code sign-in · campaign list limited · ") +
                if (tokenOk) "unlocked until ${formatTime(integrity.expiresAt)}" else "renewed when needed",
        )
        Buttons {
            OutlinedButton(onClick = { signIn(info.key) }) { Text("Sign in again") }
            TextButton(onClick = { confirmRemove = true }, enabled = removing == null) {
                Text(if (removing == info.key) "Removing…" else "Remove account", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove ${info.login}?") },
            text = {
                Text("Stops mining on it and deletes its sign-in, settings, claim history and browser data from this phone. Your Twitch account itself isn't touched.")
            },
            confirmButton = {
                TextButton(onClick = { confirmRemove = false; vm.removeAccount(info.key) }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }
}
