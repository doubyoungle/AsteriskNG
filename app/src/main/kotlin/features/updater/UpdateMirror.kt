// Copyright 2026, AsteriskNG contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import android.content.Context
import java.net.URI

/**
 * Optional GitHub download acceleration for update manifests and APKs.
 *
 * The canonical release URL stays the source of truth: selection, the copied link and the
 * displayed version keep using github.com. Only the actual requests may be routed through a
 * public mirror that prefixes the original URL. The APK is still verified against the release
 * size and digest and against the installed signing certificate, so a mirror can only relay
 * bytes, not change which build is installed.
 *
 * Mirrors are disabled by default and can be enabled from the About page.
 */
internal object UpdateMirror {
    private const val PreferencesName = "app_updates"
    private const val EnabledKey = "github_mirror_enabled"
    private const val MetadataMirrorCount = 4

    /** Public mirrors that accept `https://<mirror>/https://github.com/...` URLs. */
    internal val Sites = listOf(
        "https://gh-proxy.com",
        "https://gh-proxy.org",
        "https://ghfast.top",
        "https://gh.llkk.cc",
        "https://ghproxy.monkeyray.net",
        "https://github.boki.moe",
        "https://gh.xxooo.cf",
        "https://wget.la",
        "https://fastgit.cc",
        "https://gh.nxnow.top",
    )

    private val canonicalHosts = setOf(
        "api.github.com",
        "github.com",
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com",
    )
    private val mirrorHosts = Sites.mapTo(mutableSetOf()) { requireNotNull(URI(it).host) }

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(EnabledKey, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(EnabledKey, enabled).apply()
    }

    /** Mirrors followed by the canonical URL, or only the canonical URL when disabled. */
    internal fun candidates(url: String, enabled: Boolean): List<String> {
        if (!enabled || !isMirroredReleaseUrl(url)) return listOf(url)
        return Sites.map { "$it/$url" } + url
    }

    /**
     * Manifests are small: trying every mirror once would make a broken setting slow, so only
     * the first few are attempted before the canonical URL.
     */
    fun metadataCandidates(context: Context, url: String): List<String> {
        if (!isEnabled(context) || !isMirroredReleaseUrl(url)) return listOf(url)
        return Sites.take(MetadataMirrorCount).map { "$it/$url" } + url
    }

    fun downloadCandidates(context: Context, url: String): List<String> =
        candidates(url, isEnabled(context))

    internal fun isMirroredReleaseUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host == "github.com" &&
            uri.path?.contains("/releases/") == true
    }

    internal fun isAllowedHost(host: String?): Boolean =
        host != null && (host in canonicalHosts || host in mirrorHosts)

    private fun preferences(context: Context) = context.applicationContext
        .getSharedPreferences(PreferencesName, Context.MODE_PRIVATE)
}
