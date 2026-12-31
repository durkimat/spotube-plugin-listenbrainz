package org.spotube.brainz

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI

@Serializable
data class Credentials(
    val token: String,
    val username: String,
    val lbUrl: String = Session.DEFAULT_LB_URL,
    val mbUrl: String = Session.DEFAULT_MB_URL,
)

/** The logged-in ListenBrainz account (if any), persisted in plugin storage. */
class Session(private val storage: PersistedStorageAPI) {
    private val _credentials = MutableStateFlow<Credentials?>(null)
    val credentials: StateFlow<Credentials?> = _credentials.asStateFlow()

    val username: String? get() = _credentials.value?.username
    val lbUrl: String get() = _credentials.value?.lbUrl ?: DEFAULT_LB_URL
    val mbUrl: String get() = _credentials.value?.mbUrl ?: DEFAULT_MB_URL

    fun requireUsername(): String =
        username ?: throw IllegalStateException("Log in to ListenBrainz first (Settings > Plugins).")

    suspend fun restore() {
        val stored = storage.getString(KEY) ?: return
        _credentials.value = runCatching { json.decodeFromString(Credentials.serializer(), stored) }.getOrNull()
    }

    /** A token the app has left for [KEY], typed on its own sign-in panel. Read once. */
    suspend fun takePending(): String? {
        val token = storage.getString(PENDING) ?: return null
        storage.remove(PENDING)
        return token.trim().takeIf { it.isNotEmpty() }
    }

    suspend fun save(credentials: Credentials) {
        storage.putString(KEY, json.encodeToString(Credentials.serializer(), credentials))
        _credentials.value = credentials
    }

    suspend fun clear() {
        storage.remove(KEY)
        _credentials.value = null
    }

    companion object {
        const val KEY = "lb_creds"
        const val PENDING = "lb_pending"
        const val DEFAULT_MB_URL = "https://musicbrainz.org/ws/2"
        const val DEFAULT_LB_URL = "https://api.listenbrainz.org/1"
    }
}
