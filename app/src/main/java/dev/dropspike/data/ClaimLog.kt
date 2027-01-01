package dev.dropspike.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File

/** A drop PocketDrop claimed, for the rewards history. [account] is the account's local key. */
data class ClaimEntry(
    val atMs: Long,
    val game: String,
    val gameId: String,
    val campaign: String,
    val drop: String,
    val imageUrl: String?,
    val status: String,
    val account: String = "",
)

/** Every claim PocketDrop made, kept on the device (claims.jsonl, newest last), tagged by account. */
object ClaimLog {
    private lateinit var file: File
    private val _entries = MutableStateFlow<List<ClaimEntry>>(emptyList())
    val entries: StateFlow<List<ClaimEntry>> = _entries

    fun init(context: Context) {
        file = File(context.filesDir, "claims.jsonl")
        _entries.value = runCatching {
            file.takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { line ->
                runCatching {
                    val j = JSONObject(line)
                    ClaimEntry(
                        j.getLong("at"), j.optString("game"), j.optString("gameId"), j.optString("campaign"),
                        j.optString("drop"), j.optString("image").ifEmpty { null }, j.optString("status"), j.optString("account"),
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
        // Older versions logged every accepted claim attempt, so a drop Twitch never delivered could
        // appear dozens of times. Keep the first entry per drop and rewrite the file.
        val unique = _entries.value.distinctBy { listOf(it.account, it.game, it.campaign, it.drop) }
        if (unique.size < _entries.value.size) rewrite(unique)
    }

    private fun toJson(entry: ClaimEntry) = JSONObject()
        .put("at", entry.atMs).put("game", entry.game).put("gameId", entry.gameId).put("campaign", entry.campaign)
        .put("drop", entry.drop).put("image", entry.imageUrl ?: "").put("status", entry.status).put("account", entry.account)

    @Synchronized
    private fun rewrite(list: List<ClaimEntry>) {
        runCatching { file.writeText(list.joinToString("") { toJson(it).toString() + "\n" }) }
        _entries.value = list
    }

    fun forAccount(key: String) = _entries.value.filter { it.account == key }

    /** Adds [entry]; false when this drop was already recorded for the account. */
    @Synchronized
    fun record(entry: ClaimEntry): Boolean {
        if (_entries.value.any { it.account == entry.account && it.game == entry.game && it.campaign == entry.campaign && it.drop == entry.drop }) return false
        runCatching { file.appendText(toJson(entry).toString() + "\n") }
        _entries.value = _entries.value + entry
        return true
    }

    /** Migration: claims from before multi-account belong to the account that was signed in. */
    @Synchronized
    fun adopt(key: String) {
        if (_entries.value.none { it.account.isEmpty() }) return
        rewrite(_entries.value.map { if (it.account.isEmpty()) it.copy(account = key) else it })
    }

    @Synchronized
    fun removeAccount(key: String) {
        if (_entries.value.any { it.account == key }) rewrite(_entries.value.filterNot { it.account == key })
    }
}
