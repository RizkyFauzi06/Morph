package com.morph.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.morph.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder

data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String
)

enum class UpdateErrorReason {
    OFFLINE,
    RATE_LIMITED,
    TIMEOUT,
    SERVER,
    NETWORK
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    object UpToDate : UpdateCheckResult()
    data class Error(
        val message: String,
        val reason: UpdateErrorReason = UpdateErrorReason.NETWORK
    ) : UpdateCheckResult()
}

object UpdateChecker {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/RizkyFauzi06/Morph/releases/latest"
    private const val LATEST_RELEASE_WEB =
        "https://github.com/RizkyFauzi06/Morph/releases/latest"
    private const val TIMEOUT_MS = 10_000

    private val checkMutex = Mutex()

    @Volatile
    private var autoCheckedThisSession = false

    private val _availableRelease = MutableStateFlow<ReleaseInfo?>(null)
    val availableRelease: StateFlow<ReleaseInfo?> = _availableRelease.asStateFlow()

    fun dismissUpdate(tagName: String) {
        if (_availableRelease.value?.tagName == tagName) {
            _availableRelease.value = null
        }
    }

    internal fun hasInternetNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true // Don't block if ConnectivityManager is unavailable; let the socket decide
        val networks = buildList {
            cm.activeNetwork?.let(::add)
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { if (it !in this) add(it) }
        }
        return networks.any { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && (
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                )
        }
    }

    suspend fun autoCheckOnce(context: Context) {
        if (autoCheckedThisSession) return
        // A failed check doesn't count, so the next visit to Home tries again
        if (checkForUpdates(context) !is UpdateCheckResult.Error) autoCheckedThisSession = true
    }

    suspend fun checkForUpdates(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
        checkMutex.withLock {
            if (!hasInternetNetwork(context)) {
                return@withContext UpdateCheckResult.Error("Offline", UpdateErrorReason.OFFLINE)
            }

            val currentVersion = BuildConfig.VERSION_NAME
            val apiResult = fetchFromApi(currentVersion)
            if (apiResult !is UpdateCheckResult.Error) {
                return@withContext apiResult
            }

            // Fallback to GitHub web redirect when api.github.com hits its 60/hr IP rate limit
            // (common on shared Wi-Fi) or fails transiently.
            val webResult = fetchFromWebRedirect(currentVersion)
            if (webResult !is UpdateCheckResult.Error) {
                return@withContext webResult
            }

            if (apiResult.reason == UpdateErrorReason.RATE_LIMITED) apiResult else webResult
        }
    }

    private fun fetchFromApi(currentVersion: String): UpdateCheckResult =
        executeRequest(
            urlString = LATEST_RELEASE_API,
            currentVersion = currentVersion,
            configure = { setRequestProperty("Accept", "application/vnd.github+json") }
        ) { connection, code ->
            if (code == HttpURLConnection.HTTP_OK) {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                evaluateRelease(parseApiReleaseResponse(body), currentVersion)
            } else {
                UpdateCheckResult.Error("HTTP $code", UpdateErrorReason.SERVER)
            }
        }

    private fun fetchFromWebRedirect(currentVersion: String): UpdateCheckResult =
        executeRequest(
            urlString = LATEST_RELEASE_WEB,
            currentVersion = currentVersion,
            configure = { instanceFollowRedirects = false }
        ) { connection, code ->
            // Only a redirect to a tag page names the version. Any other answer (a login page, the
            // release list) says nothing about it, so it must not count as "up to date".
            val release = parseReleaseFromRedirectLocation(connection.getHeaderField("Location"))
            if (release != null) {
                evaluateRelease(release, currentVersion)
            } else {
                UpdateCheckResult.Error("HTTP $code", UpdateErrorReason.SERVER)
            }
        }

    private inline fun executeRequest(
        urlString: String,
        currentVersion: String,
        configure: HttpURLConnection.() -> Unit = {},
        onResponse: (HttpURLConnection, Int) -> UpdateCheckResult
    ): UpdateCheckResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("User-Agent", "Morph-Android/${BuildConfig.VERSION_NAME}")
                configure()
            }
            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> evaluateRelease(null, currentVersion)
                HttpURLConnection.HTTP_FORBIDDEN, 429 ->
                    UpdateCheckResult.Error("HTTP $code", UpdateErrorReason.RATE_LIMITED)
                else -> onResponse(connection, code)
            }
        } catch (e: SocketTimeoutException) {
            UpdateCheckResult.Error(e.message ?: "Timeout", UpdateErrorReason.TIMEOUT)
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message ?: "Network error", UpdateErrorReason.NETWORK)
        } finally {
            connection?.disconnect()
        }
    }

    internal fun evaluateRelease(release: ReleaseInfo?, currentVersion: String): UpdateCheckResult {
        if (release != null && isNewerVersion(remoteTag = release.tagName, currentVersion = currentVersion)) {
            _availableRelease.value = release
            return UpdateCheckResult.UpdateAvailable(release)
        }
        _availableRelease.value = null
        return UpdateCheckResult.UpToDate
    }

    internal fun parseApiReleaseResponse(body: String): ReleaseInfo? {
        val json = JSONObject(body)
        if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
            return null
        }
        val tagName = json.optString("tag_name", "").trim()
        val htmlUrl = json.optString("html_url", "").trim()
        if (tagName.isEmpty() || htmlUrl.isEmpty()) {
            return null
        }
        val title = json.optString("name", tagName).trim().ifEmpty { tagName }
        val notes = json.optString("body", "").trim()
        return ReleaseInfo(
            tagName = tagName,
            title = title,
            releaseNotes = notes,
            htmlUrl = htmlUrl
        )
    }

    internal fun parseReleaseFromRedirectLocation(location: String?): ReleaseInfo? {
        val clean = location?.trim()?.substringBefore('?')?.substringBefore('#') ?: return null
        val marker = "/releases/tag/"
        val idx = clean.indexOf(marker)
        if (idx < 0) return null
        val rawTag = clean.substring(idx + marker.length).trim('/')
        if (rawTag.isEmpty()) return null
        val tag = runCatching { URLDecoder.decode(rawTag, "UTF-8") }.getOrDefault(rawTag)
        val htmlUrl = if (clean.startsWith("http://") || clean.startsWith("https://")) {
            clean
        } else {
            "https://github.com/RizkyFauzi06/Morph/releases/tag/$rawTag"
        }
        return ReleaseInfo(
            tagName = tag,
            title = tag,
            releaseNotes = "",
            htmlUrl = htmlUrl
        )
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = remoteTag.removePrefix("v").removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }

        val currentParts = currentVersion.removePrefix("v").removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }

        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }
}
