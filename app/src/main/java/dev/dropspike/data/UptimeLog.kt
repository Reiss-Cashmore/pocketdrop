package dev.dropspike.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File

/** What one mining minute achieved. */
enum class MinuteStatus {
    /** Twitch's drop progress went up this minute. */
    Credited,

    /** Heartbeat accepted (HTTP 204) but progress hasn't moved yet; Twitch often credits in bursts. */
    Sent,

    /** Something failed: no channel, heartbeat rejected, network error. */
    Failed,

    /** Running, but there was nothing to mine. */
    Idle,
}

/** One account's minute; [account] is the account's local key. */
data class MinuteEntry(val atMs: Long, val status: MinuteStatus, val note: String, val account: String = "")

/**
 * One entry per mining tick and account, persisted as JSON lines so the history survives the
 * service or the app being killed. Keeps the last 24 hours.
 */
object UptimeLog {
    private const val KEEP_MS = 24 * 60 * 60 * 1000L
    private lateinit var file: File
    private val _entries = MutableStateFlow<List<MinuteEntry>>(emptyList())
    val entries: StateFlow<List<MinuteEntry>> = _entries

    fun init(context: Context) {
        file = File(context.filesDir, "uptime.jsonl")
        val cutoff = System.currentTimeMillis() - KEEP_MS
        _entries.value = runCatching {
            file.readLines().mapNotNull { line ->
                runCatching {
                    val j = JSONObject(line)
                    MinuteEntry(j.getLong("t"), MinuteStatus.valueOf(j.getString("s")), j.optString("n"), j.optString("a"))
                }.getOrNull()
            }.filter { it.atMs >= cutoff }
        }.getOrDefault(emptyList())
        // Drop entries older than 24h from disk; record() only appends.
        rewrite(_entries.value)
    }

    @Synchronized
    private fun rewrite(list: List<MinuteEntry>) {
        _entries.value = list
        runCatching { file.writeText(list.joinToString("") { it.toLine() + "\n" }) }
    }

    @Synchronized
    fun record(account: String, status: MinuteStatus, note: String) {
        val entry = MinuteEntry(System.currentTimeMillis(), status, note, account)
        val cutoff = entry.atMs - KEEP_MS
        _entries.value = (_entries.value + entry).filter { it.atMs >= cutoff }
        runCatching { file.appendText(entry.toLine() + "\n") }
    }

    /** Migration: minutes from before multi-account belong to the account that was signed in. */
    @Synchronized
    fun adopt(key: String) {
        if (_entries.value.none { it.account.isEmpty() }) return
        rewrite(_entries.value.map { if (it.account.isEmpty()) it.copy(account = key) else it })
    }

    @Synchronized
    fun removeAccount(key: String) {
        if (_entries.value.any { it.account == key }) rewrite(_entries.value.filterNot { it.account == key })
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
        runCatching { file.delete() }
    }

    private fun MinuteEntry.toLine() =
        JSONObject().put("t", atMs).put("s", status.name).put("n", note).put("a", account).toString()
}
