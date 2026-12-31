package org.spotube.brainz.apis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import net.swiftzer.semver.SemVer
import org.spotube.brainz.BrainzHttp
import org.spotube.brainz.Credentials
import org.spotube.brainz.LOGIN_MESSAGE_TYPE
import org.spotube.brainz.Session
import org.spotube.brainz.get
import org.spotube.brainz.isMbid
import org.spotube.brainz.arr
import org.spotube.brainz.bool
import org.spotube.brainz.loginPage
import org.spotube.brainz.parseJson
import org.spotube.brainz.str
import org.spotube.plugin_interfaces.host_apis.WebViewAPI
import org.spotube.plugin_interfaces.plugin_apis.core.CoreAPI
import org.spotube.plugin_interfaces.plugin_apis.core.PluginUpdateInfo
import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleAPI
import org.spotube.plugin_interfaces.plugin_apis.scrobble.ScrobbleTrack

class RealCoreAPI(
    private val session: Session,
    private val http: BrainzHttp,
    private val webView: WebViewAPI,
) : CoreAPI {
    override val requiresAuthentication: Boolean = true

    override val loggedInFlow: StateFlow<Boolean> =
        session.credentials.map { it != null }.stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly, session.credentials.value != null)

    /** Offers the newest GitHub release of this repository as an update. */
    override suspend fun checkPluginUpdates(currentVersion: SemVer): PluginUpdateInfo? {
        val endpoint = LATEST_RELEASE_URL ?: return null
        return try {
            val release = http.external(endpoint)
            val tag = release["tag_name"].str?.removePrefix("v")
            val latest = tag?.let { runCatching { SemVer.parse(it) }.getOrNull() }
            val url = release["assets"].arr.firstOrNull { it["name"].str?.endsWith(".smplug") == true }?.get("browser_download_url").str
            if (latest == null || url == null || latest <= currentVersion) null
            else PluginUpdateInfo(latest.toString(), url, release["body"].str ?: "No changelog available")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun supportMarkdownText(currentVersion: SemVer): String = SUPPORT_TEXT

    override suspend fun login() {
        // With a token from the app there is no page to show.
        val token = session.takePending() ?: return loginOnPage()
        session.save(validate(token, Session.DEFAULT_LB_URL, Session.DEFAULT_MB_URL))
    }

    private suspend fun loginOnPage() = coroutineScope {
        val submissions = Channel<String>(Channel.UNLIMITED)
        // Route 1: Spotube's postMessage bridge (when the host manages to inject it).
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            webView.webviewCreatedFlow().first()
            webView.postMessagesFlow().collect { submissions.send(it) }
        }
        // Route 2: poll the page for a parked submission. The bridge isn't injected into plugin
        // HTML pages on some platforms (Linux desktop), which left the login form stuck.
        val poller = launch {
            while (true) {
                delay(700)
                val pending = readPendingSubmission()
                if (pending != null) submissions.send(pending)
            }
        }
        // Kotlin/JS compiles coroutines to generators, and QuickJS miscompiles a suspend call used
        // directly as an argument (`f(yield* g())`) inside try/finally ("unconsistent stack size").
        // So every suspend result below gets its own variable first.
        val seen = mutableSetOf<String>()
        var credentials: Credentials? = null
        try {
            webView.navigateToHTML(loginPage())
            while (credentials == null) {
                val submission = submissions.receive()
                val outcome = attemptLogin(submission, seen)
                credentials = outcome.first
                val message = outcome.second
                if (message != null) {
                    val script = "window.showLoginError(${message.jsString()})"
                    runCatching { webView.evaluateJavaScript(script) }
                }
            }
        } finally {
            listener.cancel()
            poller.cancel()
            submissions.cancel()
            webView.exitWebView()
        }
        session.save(credentials)
    }

    /** Takes (and clears) the form submission the login page parked in `window.__brainzPending`. */
    private suspend fun readPendingSubmission(): String? {
        val script = "(function(){var p=window.__brainzPending||'';window.__brainzPending=null;return p;})()"
        val raw = try {
            webView.evaluateJavaScript(script)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // WebView not ready yet; try again on the next tick.
        }
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null" || text == "\"\"") return null
        // Some platforms hand the result back JSON-encoded (a quoted string), others as is.
        val decoded = if (text.startsWith("\"")) parseJson(text).str else text
        return decoded?.takeIf { it.isNotBlank() }
    }

    /** Validates one form submission: (credentials, null) on success, (null, error) to show, (null, null) to ignore. */
    private suspend fun attemptLogin(raw: String, seen: MutableSet<String>): Pair<Credentials?, String?> {
        val message = parseJson(raw)
        if (message == null || message["type"].str != LOGIN_MESSAGE_TYPE) return null to null
        val nonce = message["nonce"].str
        if (nonce != null && !seen.add(nonce)) return null to null // already handled via the other route
        return try {
            val credentials = validate(message)
            credentials to null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null to (e.message ?: "Login failed")
        }
    }

    private suspend fun validate(message: kotlinx.serialization.json.JsonElement): Credentials {
        val token = message["token"].str?.takeIf(String::isNotBlank) ?: error("Token cannot be empty")
        val lbUrl = message["lbUrl"].str?.takeIf(String::isNotBlank)?.trimEnd('/') ?: Session.DEFAULT_LB_URL
        val mbUrl = message["mbUrl"].str?.takeIf(String::isNotBlank)?.trimEnd('/') ?: Session.DEFAULT_MB_URL
        return validate(token, lbUrl, mbUrl)
    }

    private suspend fun validate(token: String, lbUrl: String, mbUrl: String): Credentials {
        val res = http.external("$lbUrl/validate-token", emptyMap(), headers = mapOf("Authorization" to "Token $token"))
        if (res["valid"].bool != true) error(res["message"].str ?: "Invalid token")
        val username = res["user_name"].str ?: error("ListenBrainz did not return a user name")
        return Credentials(token = token, username = username, lbUrl = lbUrl, mbUrl = mbUrl)
    }

    override suspend fun logout() {
        session.clear()
    }

    private fun String.jsString(): String = buildString {
        append('"')
        for (c in this@jsString) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '<' -> append("\\u003c")
            else -> append(c)
        }
        append('"')
    }

    private companion object {
        val LATEST_RELEASE_URL: String? =
            "https://api.github.com/repos/durkimat/spotube-plugin-listenbrainz/releases/latest"

        val SUPPORT_TEXT = """
            # Support
            ![Metabrainz](https://upload.wikimedia.org/wikipedia/commons/thumb/2/2c/MetaBrainz_Logo_with_text_%282016%29.svg/512px-MetaBrainz_Logo_with_text_%282016%29.svg.png)

            [MusicBrainz](https://musicbrainz.org) and [ListenBrainz](https://listenbrainz.org) are a community-maintained open music database and scrobbling service.

            They are developed by the [MetaBrainz Foundation](https://metabrainz.org/), a non-profit organization, and rely on donations from users like you to keep running.

            # [💝 Donate](https://metabrainz.org/donate)
        """.trimIndent()
    }
}

class RealScrobbleAPI(
    private val session: Session,
    private val http: BrainzHttp,
) : ScrobbleAPI {
    override suspend fun scrobble(track: ScrobbleTrack) {
        session.requireUsername()
        require(track.trackName.isNotBlank()) { "A track title is required to scrobble" }
        require(track.artistName.isNotBlank()) { "An artist name is required to scrobble" }

        http.lbPost("/submit-listens", buildJsonObject {
            put("listen_type", "single")
            putJsonArray("payload") {
                add(buildJsonObject {
                    put("listened_at", track.timestamp)
                    putJsonObject("track_metadata") {
                        put("track_name", track.trackName)
                        put("artist_name", track.artistName)
                        track.albumName?.takeIf(String::isNotBlank)?.let { put("release_name", it) }
                        putJsonObject("additional_info") {
                            put("media_player", "SpottyFly")
                            put("submission_client", "SpottyFly - MusicBrainz ListenBrainz")
                            put("submission_client_version", "1.2.0")
                            put("music_service_name", track.streamingProvider)
                            track.durationMs?.takeIf { it > 0 }?.let { put("duration_ms", it) }
                            // Ids are only MBIDs when this plugin is also the metadata provider.
                            if (track.trackId.isMbid()) put("recording_mbid", track.trackId)
                            if (track.artistId.isMbid()) putJsonArray("artist_mbids") { add(track.artistId) }
                            if (track.albumId.isMbid()) put("release_group_mbid", track.albumId)
                        }
                    }
                })
            }
        })
    }
}
