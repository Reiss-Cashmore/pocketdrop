@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dropspike.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dropspike.data.AccountInfo
import dev.dropspike.service.Miner
import dev.dropspike.twitch.WatchedGame
import java.text.DateFormat
import java.util.Date

private val WAKE_CHOICES = listOf(0 to "Off", 30 to "30 min", 60 to "1 h", 120 to "2 h")

/** Game picker orders. Ties fall back to name; unknown dates (an old cached list) go last. */
private enum class PickerSort(val label: String, val comparator: Comparator<WatchedGame>) {
    // Games you can actually earn from first; ones needing an account link last.
    Recommended("Recommended", compareBy { it.needsLink }),
    Name("Name A–Z", Comparator { _, _ -> 0 }),
    EndingSoon("Ending soon", compareBy { if (it.endsAtMs > 0) it.endsAtMs else Long.MAX_VALUE }),
    Newest("Newest", compareByDescending { it.startsAtMs }),
    MostCampaigns("Most campaigns", compareByDescending { it.campaigns }),
}

private const val DAY_MS = 24 * 60 * 60_000L

/** "Ends in 3 days" / "Started today" style hint for a tile under the date-based sorts. */
private fun dateHint(game: WatchedGame, sort: PickerSort): String? {
    val now = System.currentTimeMillis()
    return when (sort) {
        PickerSort.EndingSoon -> game.endsAtMs.takeIf { it in (now + 1)..(now + 365 * DAY_MS) }?.let {
            val days = (it - now) / DAY_MS
            if (days == 0L) "Ends today" else "Ends in $days day${if (days == 1L) "" else "s"}"
        }
        PickerSort.Newest -> game.startsAtMs.takeIf { it in 1..now }?.let {
            val days = (now - it) / DAY_MS
            if (days == 0L) "Started today" else "Started $days day${if (days == 1L) "" else "s"} ago"
        }
        else -> null
    }
}

@Composable
fun GamesScreen(vm: MainViewModel, onManage: () -> Unit) {
    val state by vm.games.collectAsStateWithLifecycle()
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val me = LocalAccount.current.key
    val others = accounts.filter { it.key != me }
    val perms = rememberPermissionState()
    var picking by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.reloadGames() }

    ScreenList {
        item {
            ScreenHeader("Games", "Mined first, top to bottom") {
                AccountChip(vm, allowAll = false, onManage = onManage)
            }
        }
        // The empty state has its own button; otherwise adding games gets a full-width button under the header.
        if (state.watched.isNotEmpty()) {
            item(key = "add-games") {
                FilledTonalButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth().animateItem()) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add games")
                }
            }
        }
        if (state.watched.isEmpty()) {
            item(key = "empty") {
                Section("Watch list", icon = AppIcons.Gamepad, modifier = Modifier.animateItem()) {
                    EmptyState(AppIcons.Gamepad, "No games yet", "Add the games whose drops you want. They're mined even before you've started their campaign.") {
                        FilledTonalButton(onClick = { picking = true }) { Text("Choose games") }
                        if (others.isNotEmpty()) CopyFromButton(others, vm::copyWatchedFrom)
                    }
                }
            }
        } else {
            item(key = "watch-header") {
                Row(Modifier.animateItem().padding(top = 4.dp), verticalAlignment = Alignment.Bottom) {
                    Text("Watch list", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    if (others.isNotEmpty()) CopyFromButton(others, vm::copyWatchedFrom)
                    else Hint("${state.watched.size} game${if (state.watched.size == 1) "" else "s"} · top is mined first")
                }
            }
            itemsIndexed(state.watched, key = { _, g -> "w-" + g.slug }) { i, g ->
                WatchedRow(
                    game = g,
                    position = i + 1,
                    first = i == 0,
                    last = i == state.watched.lastIndex,
                    onUp = { haptics.tick(); vm.moveWatchedUp(g) },
                    onDown = { haptics.tick(); vm.moveWatchedDown(g) },
                    onRemove = { haptics.tick(); vm.toggleWatched(g) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
        item(key = "order") {
            Section("Mining order", icon = AppIcons.Drop, modifier = Modifier.animateItem()) {
                SettingRow(
                    "Only mine these games",
                    "Otherwise drops you already have in progress are mined after them",
                ) {
                    Switch(
                        checked = state.onlyWatched,
                        onCheckedChange = { haptics.tick(); vm.setOnlyWatched(it) },
                        enabled = state.watched.isNotEmpty(),
                    )
                }
            }
        }
        item(key = "checks") {
            Section("Background checks", "Start mining on its own when a game goes live", icon = AppIcons.Schedule) {
                SettingRow(
                    "Auto mine",
                    if (state.autoMine) "Starts mining by itself whenever PocketDrop wakes up: each check, opening the app, a restart or an update"
                    else "Checks only send a notification; you tap to start",
                    icon = AppIcons.Bolt,
                ) {
                    Switch(checked = state.autoMine, onCheckedChange = { haptics.tick(); vm.setAutoMine(it) })
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    WAKE_CHOICES.forEachIndexed { i, (minutes, label) ->
                        SegmentedButton(
                            selected = state.wakeIntervalMin == minutes,
                            onClick = { haptics.tick(); vm.setWakeInterval(minutes) },
                            shape = SegmentedButtonDefaults.itemShape(i, WAKE_CHOICES.size),
                        ) { Text(label) }
                    }
                }
                if (state.wakeIntervalMin == 0 && state.autoMine) {
                    Hint("With checks off, auto mine only runs when you open the app.")
                }
                if (state.wakeIntervalMin > 0) {
                    Hint(
                        if (state.autoMine) "Mining stops by itself after 10 idle minutes and the next check starts it again. Android may run checks late while the phone sleeps."
                        else "Mining stops by itself after 10 idle minutes. Android may run checks late while the phone sleeps.",
                    )
                    SettingRow("Last check", state.lastWakeCheck.ifEmpty { "Not yet" }, icon = AppIcons.Schedule)
                    if (!perms.batteryOk) {
                        SettingRow("Allow background use", "Without it Android only lets checks send a tap-to-start notification") {
                            FilledTonalButton(onClick = perms.requestBattery) { Text("Allow") }
                        }
                    }
                }
            }
        }
    }

    if (picking) GamePicker(state, vm, onDismiss = { picking = false })
}

@Composable
private fun WatchedRow(
    game: WatchedGame,
    position: Int,
    first: Boolean,
    last: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.large, color = scheme.surfaceContainerLow, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(contentAlignment = Alignment.TopStart) {
                GameArt(game, 44.dp, modifier = Modifier.padding(start = 6.dp, top = 6.dp))
                Box(
                    Modifier.size(22.dp).clip(CircleShape).background(if (first) scheme.primary else scheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "$position",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (first) scheme.onPrimary else scheme.onSecondaryContainer,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(game.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val notCounting = Miner.notCountingUntil(LocalAccount.current.prefs, game)
                val allEarned = Miner.allEarnedUntil(LocalAccount.current.prefs, game)
                if (allEarned != null) {
                    Pill("All drops earned", scheme.secondaryContainer, scheme.onSecondaryContainer)
                    Hint("Checking again ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(allEarned))}")
                } else if (notCounting != null) {
                    Box(
                        Modifier.clip(CircleShape).clickable(enabled = game.linkUrl != null) {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(game.linkUrl)))
                        },
                    ) {
                        Pill(
                            "Twitch isn't counting this" + (if (game.linkUrl != null) " · link account" else ""),
                            scheme.errorContainer,
                            scheme.onErrorContainer,
                        )
                    }
                    Hint("Skipped until ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(notCounting))}")
                } else if (game.needsLink) {
                    Box(
                        Modifier.clip(CircleShape).clickable(enabled = game.linkUrl != null) {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(game.linkUrl)))
                        },
                    ) {
                        val mineUnlinked = LocalAccount.current.prefs.mineUnlinked
                        Pill(
                            when {
                                mineUnlinked -> if (game.linkUrl != null) "Link account to claim" else "Needs account link to claim"
                                game.linkUrl != null -> "Link account to earn"
                                else -> "Needs account link"
                            },
                            scheme.errorContainer,
                            scheme.onErrorContainer,
                        )
                    }
                } else if (game.campaigns > 0) {
                    Hint("${game.campaigns} active campaign${if (game.campaigns == 1) "" else "s"}")
                } else if (first) {
                    Hint("Mined first")
                }
            }
            IconButton(onClick = onUp, enabled = !first) { Icon(Icons.Default.KeyboardArrowUp, "Move ${game.name} up") }
            IconButton(onClick = onDown, enabled = !last) { Icon(Icons.Default.KeyboardArrowDown, "Move ${game.name} down") }
            IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove ${game.name}", tint = scheme.onSurfaceVariant) }
        }
    }
}

/** Full-screen, searchable grid of every game with an active campaign. */
@Composable
private fun GamePicker(state: GamesState, vm: MainViewModel, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var onlySelected by remember { mutableStateOf(false) }
    val prefs = LocalAccount.current.prefs
    var sort by remember { mutableStateOf(PickerSort.entries.firstOrNull { it.name == prefs.pickerSort } ?: PickerSort.Recommended) }
    var sortMenu by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    val watched = state.watched.map { it.slug }.toSet()
    // The catalog arrives sorted by name, and sortedWith is stable, so ties stay alphabetical.
    val shown = state.catalog
        .filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
        .filter { !onlySelected || it.slug in watched }
        .sortedBy { it.name.lowercase() }
        .sortedWith(sort.comparator)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Choose games") },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Close") } },
                    actions = {
                        if (state.busy) {
                            CircularProgressIndicator(Modifier.size(20.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                        } else {
                            IconButton(onClick = { vm.refreshGameCatalog() }) { Icon(Icons.Default.Refresh, "Refresh") }
                        }
                        TextButton(onClick = onDismiss) { Text("Done") }
                    },
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().padding(horizontal = 16.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text("Search ${state.catalog.size} games") },
                        leadingIcon = { Icon(Icons.Default.Search, null) },
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.size(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(selected = !onlySelected, onClick = { onlySelected = false }, label = { Text("All ${state.catalog.size}") })
                        FilterChip(selected = onlySelected, onClick = { onlySelected = true }, label = { Text("Selected ${watched.size}") })
                        Spacer(Modifier.weight(1f))
                        Box {
                            TextButton(onClick = { haptics.tick(); sortMenu = true }) {
                                Icon(AppIcons.Sort, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(sort.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                                PickerSort.entries.forEach { s ->
                                    DropdownMenuItem(
                                        text = { Text(s.label) },
                                        onClick = {
                                            haptics.tick()
                                            sort = s
                                            prefs.pickerSort = s.name
                                            sortMenu = false
                                            // A list cached before dates were stored can't sort by them yet.
                                            val dated = s == PickerSort.EndingSoon || s == PickerSort.Newest
                                            if (dated && !state.busy && state.catalog.none { it.endsAtMs > 0 }) vm.refreshGameCatalog()
                                        },
                                        trailingIcon = { if (s == sort) Icon(Icons.Default.Check, "Selected") },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.size(4.dp))
                    when {
                        state.error != null -> StatusLine(false, state.error)
                        state.busy && state.catalog.isEmpty() -> Hint("Loading games with active campaigns…")
                        state.catalogAt > 0 -> Hint("${watched.size} selected · list updated ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(state.catalogAt))}")
                    }
                    if (state.catalog.isEmpty() && !state.busy) {
                        EmptyState(Icons.Default.Search, "No games loaded", "Refresh to load every game with an active drops campaign.") {
                            FilledTonalButton(onClick = { vm.refreshGameCatalog() }) { Text("Refresh") }
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(104.dp),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        items(shown, key = { it.slug }) { g ->
                            GameTile(g, selected = g.slug in watched, detail = dateHint(g, sort), onToggle = { haptics.tick(); vm.toggleWatched(g) }, modifier = Modifier.animateItem())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GameTile(game: WatchedGame, selected: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier, detail: String? = null) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val borderColor by animateColorAsState(if (selected) scheme.primary else Color.Transparent, tween(MotionTokens.SHORT), label = "border")
    val badge by animateFloatAsState(if (selected) 1f else 0f, spring(dampingRatio = 0.5f, stiffness = 600f), label = "badge")
    val artScale by animateFloatAsState(if (selected) 0.94f else 1f, spring(dampingRatio = 0.55f, stiffness = 500f), label = "art")
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onToggle)
            .pressScale(interaction)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            GameArt(
                game,
                96.dp,
                modifier = Modifier
                    .graphicsLayer { scaleX = artScale; scaleY = artScale }
                    .border(BorderStroke(3.dp, borderColor), RoundedCornerShape(16.dp)),
            )
            // Scale-and-fade badge (AnimatedVisibility can't be used here: Box sits inside a Column scope).
            if (badge > 0.01f) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .graphicsLayer { scaleX = badge; scaleY = badge; alpha = badge.coerceIn(0f, 1f) }
                        .padding(6.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(scheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, "Selected", tint = scheme.onPrimary, modifier = Modifier.size(16.dp))
                }
            }
        }
        Text(
            game.name,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        when {
            game.needsLink -> Text("Needs account link", style = MaterialTheme.typography.labelSmall, color = scheme.error, textAlign = TextAlign.Center)
            game.campaigns > 0 -> Text("${game.campaigns} campaign${if (game.campaigns == 1) "" else "s"}", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        detail?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center) }
    }
}

/** Replaces this account's watch list with a copy of another account's (asks first). */
@Composable
private fun CopyFromButton(others: List<AccountInfo>, onCopy: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<AccountInfo?>(null) }
    Box {
        TextButton(onClick = { menu = true }) { Text("Copy from…") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            others.forEach { a ->
                DropdownMenuItem(
                    text = { Text("@${a.login}") },
                    leadingIcon = { AccountAvatar(a, 24.dp) },
                    onClick = { menu = false; confirm = a },
                )
            }
        }
    }
    confirm?.let { a ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Copy @${a.login}'s games?") },
            text = { Text("This replaces this account's watch list with @${a.login}'s, in the same order. Later changes to either list stay separate.") },
            confirmButton = { TextButton(onClick = { onCopy(a.key); confirm = null }) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}
