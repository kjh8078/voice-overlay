package io.github.kjh8078.voiceoverlay

import android.content.Context
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Automatic update check against GitHub Releases.
 *
 * This is the ONLY network use in the app, and the reason INTERNET is
 * declared. It sends a plain HTTPS GET with no body and no user data
 * (no voice, no transcript, no identifiers beyond the standard
 * IP/User-Agent any HTTPS request carries) to the public GitHub API,
 * reads the latest release tag, and compares it with the installed
 * version. Downloading/installing is never automatic: the user is
 * sent to the release page and installs manually.
 */
object UpdateChecker {

    const val RELEASES_URL = "https://github.com/kjh8078/voice-overlay/releases/latest"
    private const val API_URL =
        "https://api.github.com/repos/kjh8078/voice-overlay/releases/latest"

    /** Check at most once a day on automatic runs. */
    const val AUTO_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    data class Result(val latestTag: String, val releaseUrl: String, val isNewer: Boolean)

    fun currentVersionName(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
    } catch (_: Exception) {
        "0.0.0"
    }

    /** Blocking network call; call from a background thread. Null on any failure. */
    fun checkLatest(currentVersion: String): Result? {
        var connection: HttpsURLConnection? = null
        return try {
            connection = (URL(API_URL).openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "VoiceOverlay/$currentVersion (update-check)")
            }
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isBlank()) return null
            // v0.5.4 (N7): only follow https release URLs from the API.
            val rawUrl = json.optString("html_url").trim()
            val url = if (rawUrl.startsWith("https://")) rawUrl else RELEASES_URL
            Result(tag, url, compareVersions(tag, currentVersion) > 0)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Compares "v0.5.0" / "0.5.0" style versions. >0 if [a] is newer than [b]. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val diff = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }
}
