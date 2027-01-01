package dev.dropspike.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Settings that belong to the phone, not to a Twitch account: battery and network rules, the
 * background check, appearance, and the account list itself. Stored in the original "dropspike"
 * file; everything account-specific lives in that account's own file (see [Prefs]).
 */
class AppSettings(context: Context) {
    internal val sp: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var kasadaScriptUrl: String
        get() = sp.getString("kasada_url", null) ?: Prefs.DEFAULT_KASADA_URL
        set(v) = sp.edit { putString("kasada_url", v) }

    // Background-session bookkeeping, so a process kill by the OS is visible afterwards.
    var sessionActive: Boolean
        get() = sp.getBoolean("session_active", false)
        set(v) = sp.edit { putBoolean("session_active", v) }

    var sessionStartedAt: Long
        get() = sp.getLong("session_started", 0L)
        set(v) = sp.edit { putLong("session_started", v) }

    var lastTickAt: Long
        get() = sp.getLong("last_tick", 0L)
        set(v) = sp.edit { putLong("last_tick", v) }

    /** Background check interval in minutes; 0 = off. */
    var wakeIntervalMin: Int
        get() = sp.getInt("wake_interval", 0)
        set(v) = sp.edit { putInt("wake_interval", v) }

    /** Only mine while the phone is charging. */
    var onlyCharging: Boolean
        get() = sp.getBoolean("only_charging", false)
        set(v) = sp.edit { putBoolean("only_charging", v) }

    /** Only mine on Wi-Fi (or Ethernet), never mobile data. */
    var onlyWifi: Boolean
        get() = sp.getBoolean("only_wifi", false)
        set(v) = sp.edit { putBoolean("only_wifi", v) }

    /** Show a notification when PocketDrop claims a drop or reward. */
    var notifyClaims: Boolean
        get() = sp.getBoolean("notify_claims", false)
        set(v) = sp.edit { putBoolean("notify_claims", v) }

    /** App theme: "system", "light" or "dark". */
    var themeMode: String
        get() = sp.getString("theme_mode", null) ?: "system"
        set(v) = sp.edit { putString("theme_mode", v) }

    /** Sort order of the game picker (a GamePicker sort name). */
    var pickerSort: String
        get() = sp.getString("picker_sort", null) ?: ""
        set(v) = sp.edit { putString("picker_sort", v) }

    /** Material You wallpaper colours instead of the PocketDrop palette. */
    var dynamicColor: Boolean
        get() = sp.getBoolean("dynamic_color", false)
        set(v) = sp.edit { putBoolean("dynamic_color", v) }

    /** How many accounts mine at the same time; the rest wait in account order. */
    var maxMining: Int
        get() = sp.getInt("max_mining", DEFAULT_MAX_MINING).coerceIn(1, MAX_MINING)
        set(v) = sp.edit { putInt("max_mining", v.coerceIn(1, MAX_MINING)) }

    /** Data layout version: 1 = one account in this file, 2 = per-account files. */
    var schema: Int
        get() = sp.getInt("schema", 1)
        set(v) { sp.edit(commit = true) { putInt("schema", v) } }

    companion object {
        const val FILE = "dropspike"
        const val DEFAULT_MAX_MINING = 4
        const val MAX_MINING = 6
        const val MAX_ACCOUNTS = 8
    }
}
