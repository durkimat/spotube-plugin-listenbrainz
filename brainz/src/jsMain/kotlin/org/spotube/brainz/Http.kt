package org.spotube.brainz

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import org.spotube.plugin_interfaces.host_apis.HttpClientAPI
import org.spotube.plugin_interfaces.host_apis.HttpMethod

external fun encodeURIComponent(value: String): String

class BrainzHttpException(val statusCode: Int, message: String) : Exception(message)

/**
 * Thin JSON client over Spotube's host HTTP API. Relative paths go to the configured
 * MusicBrainz (`mb`) or ListenBrainz (`lb`) base URL; absolute URLs are used as is.
 */
class BrainzHttp(private val http: HttpClientAPI, private val session: Session) {

    suspend fun mb(path: String, query: Map<String, Any?> = emptyMap()): JsonElement? =
        request(HttpMethod.Get, resolve(session.mbUrl, path, query + ("fmt" to "json")), null, auth = false)

    suspend fun lbGet(path: String, query: Map<String, Any?> = emptyMap()): JsonElement? =
        request(HttpMethod.Get, resolve(session.lbUrl, path, query), null, auth = true)

    suspend fun lbPost(path: String, body: JsonElement? = null): JsonElement? =
        request(HttpMethod.Post, resolve(session.lbUrl, path, emptyMap()), body?.toString() ?: "", auth = true)

    /** GET on an absolute URL (Wikidata, Wikimedia Commons, GitHub ...). */
    suspend fun external(
        url: String,
        query: Map<String, Any?> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
    ): JsonElement? = request(HttpMethod.Get, resolve("", url, query), null, auth = false, extraHeaders = headers)

    private suspend fun request(
        method: HttpMethod,
        url: String,
        body: String?,
        auth: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonElement? {
        val headers = buildMap {
            // MusicBrainz and Wikimedia ask every client to identify itself.
            put("User-Agent", USER_AGENT)
            put("Accept", "application/json")
            if (body != null) put("Content-Type", "application/json")
            val token = session.credentials.value?.token
            if (auth && token != null) put("Authorization", "Token $token")
            putAll(extraHeaders)
        }

        var attempt = 0
        while (true) {
            val res = http.request(method, url, headers, body)
            // MusicBrainz answers 503 when its 1 request/second rate limit is exceeded;
            // ListenBrainz uses 429. Back off and retry a few times.
            if ((res.statusCode == 503 || res.statusCode == 429) && attempt < 4) {
                attempt++
                delay(1_100L * attempt)
                continue
            }
            if (res.statusCode !in 200..299) {
                val detail = parseJson(res.body).let { it["error"].str ?: it["message"].str } ?: res.body?.take(200)
                throw BrainzHttpException(res.statusCode, "HTTP ${res.statusCode} from ${url.substringBefore('?')}: $detail")
            }
            return parseJson(res.body)
        }
    }

    private fun resolve(base: String, path: String, query: Map<String, Any?>): String {
        val url = if (path.startsWith("http://") || path.startsWith("https://")) path else base.trimEnd('/') + path
        val qs = query.entries
            .filter { it.value != null }
            .joinToString("&") { (k, v) -> "${encodeURIComponent(k)}=${encodeURIComponent(v.toString())}" }
        return if (qs.isEmpty()) url else "$url${if ('?' in url) '&' else '?'}$qs"
    }

    companion object {
        const val USER_AGENT =
            "SpotubePluginBrainz/1.0.0 ( https://github.com/MrNuggles/spotube6-plugin-listenbrainz )"
    }
}
