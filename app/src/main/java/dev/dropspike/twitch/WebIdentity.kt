package dev.dropspike.twitch

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.dropspike.data.AccountRegistry
import dev.dropspike.data.DiagLog
import kotlinx.coroutines.sync.Mutex

/**
 * Keeps each account's twitch.tv cookies apart. A WebView normally shares one cookie jar with
 * every other WebView in the app, so signing in a second account would land in the first, and a
 * token mint for one account could carry another's cookies. With WebView profiles (androidx.webkit
 * MULTI_PROFILE) each account signs in and mints in its own profile. Without them, [lock] still
 * keeps mints one at a time, and each mint sets its own account's cookie first.
 */
object WebIdentity {
    /** Every WebView use that touches Twitch cookies (mints) holds this, one account at a time. */
    val lock = Mutex()

    val supported: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
    }

    val mode: String get() = if (supported) "profiles" else "shared cookie jar, one mint at a time"

    /** The profile a new account signs in with, or null when profiles aren't available. */
    fun profileFor(key: String): String? = if (supported) "$PREFIX$key" else null

    /**
     * Puts [view] in [profile] and returns the cookie jar it uses. Call on the main thread straight
     * after creating the WebView, before it loads anything.
     */
    @MainThread
    fun attach(view: WebView, profile: String?): CookieManager {
        if (profile == null || !supported) return CookieManager.getInstance()
        val p = ProfileStore.getInstance().getOrCreateProfile(profile)
        WebViewCompat.setProfile(view, profile)
        return p.cookieManager
    }

    /** The cookie jar of [profile]. Main thread. */
    @MainThread
    fun cookies(profile: String?): CookieManager =
        if (profile == null || !supported) CookieManager.getInstance()
        else ProfileStore.getInstance().getOrCreateProfile(profile).cookieManager

    /** Signs a profile out of Twitch before a fresh sign-in. Main thread. */
    @MainThread
    fun clearCookies(profile: String?) {
        runCatching { cookies(profile).removeAllCookies(null) }
            .onFailure { DiagLog.w("web: clearing cookies of ${profile ?: "shared jar"} failed: ${it.message}") }
    }

    /**
     * Clears and deletes a profile (the default one can only be cleared). Main thread, and no
     * WebView may still be using it. Without profiles this clears the shared jar, which is safe:
     * every mint sets its own account's cookie.
     */
    @MainThread
    fun discard(profile: String?) {
        clearCookies(profile)
        if (profile == null || !supported || profile == AccountRegistry.LEGACY_PROFILE) return
        runCatching { ProfileStore.getInstance().deleteProfile(profile) }
            .onSuccess { DiagLog.i("web: deleted profile $profile") }
            .onFailure { DiagLog.w("web: couldn't delete profile $profile: ${it.message}") }
    }

    /** Deletes account profiles no account uses any more (an abandoned or failed sign-in). Main thread. */
    @MainThread
    fun sweep(inUse: Set<String>) {
        if (!supported) return
        runCatching {
            ProfileStore.getInstance().allProfileNames
                .filter { it.startsWith(PREFIX) && it !in inUse }
                .forEach { discard(it) }
        }
    }

    private const val PREFIX = "acct_"
}
