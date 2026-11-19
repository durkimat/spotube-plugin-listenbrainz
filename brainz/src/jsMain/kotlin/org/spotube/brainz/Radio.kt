package org.spotube.brainz

import kotlinx.serialization.Serializable
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseItem
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseSection
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import kotlin.js.Date

@Serializable
data class RadioDescriptor(
    val prompt: String,
    val mode: String,
    val title: String,
    val annotation: String? = null,
    val imageUrl: String? = null,
)

@Serializable
private data class CachedRadio(val day: String, val mbids: List<String>, val cover: String? = null)

/**
 * ListenBrainz "LB Radio" playlists (top-artist radios, mood playlists) and the
 * "Created for you" playlists, i.e. the original `common/recommendations.ht`.
 *
 * Radio playlists are virtual: the home screen only lists them, and the radio is generated
 * when the playlist is opened, then cached for the rest of the day.
 */
class Radio(
    private val http: BrainzHttp,
    private val session: Session,
    private val storage: PersistedStorageAPI,
    private val catalog: Catalog,
) {
    fun isRadio(playlistId: String) = playlistId.startsWith(PREFIX)

    suspend fun sections(): List<MetadataBrowseSection> {
        val username = session.username ?: return emptyList()
        return listOfNotNull(
            runCatching { topArtistRadios(username) }.getOrNull(),
            moodPlaylists(username),
            runCatching { createdFor(username) }.getOrNull(),
        ).filter { it.items.isNotEmpty() }
    }

    suspend fun playlist(id: String): MetadataPlaylist {
        val d = descriptor(id) ?: throw IllegalStateException("This radio playlist has expired. Refresh the home screen.")
        return MetadataPlaylist(
            id = id,
            title = d.title,
            description = d.annotation,
            thumbnails = (d.imageUrl ?: cached(id)?.cover)?.let { listOf(Thumbnail(it, 500, 500)) }.orEmpty(),
            trackCount = cached(id)?.mbids?.size ?: 0,
            externalUri = "https://listenbrainz.org/explore/lb-radio/?prompt=${encodeURIComponent(d.prompt)}&mode=${d.mode}",
            owner = Lb.user("ListenBrainz"),
        )
    }

    suspend fun trackIds(id: String): List<String> {
        cached(id)?.takeIf { it.day == today() }?.let { return it.mbids }
        val d = descriptor(id) ?: return emptyList()
        val mbids = generate(d.prompt, d.mode)
        storage.putString(TRACKS + id, json.encodeToString(CachedRadio.serializer(), CachedRadio(today(), mbids)))
        return mbids
    }

    /** Once a radio has tracks, its first album cover becomes the playlist image. */
    suspend fun rememberCover(id: String, tracks: List<MetadataTrack>) {
        val cache = cached(id)
        val cover = tracks.firstNotNullOfOrNull { it.thumbnails?.lastOrNull()?.url }
        if (cache != null && cache.cover == null && cover != null) {
            storage.putString(TRACKS + id, json.encodeToString(CachedRadio.serializer(), cache.copy(cover = cover)))
        }
    }

    /** One LB Radio run, returning recording MBIDs. */
    suspend fun generate(prompt: String, mode: String): List<String> =
        http.lbGet("/explore/lb-radio", mapOf("prompt" to prompt, "mode" to mode))["payload"]["jspf"]["playlist"]["track"]
            .arr.mapNotNull(Lb::trackMbid)

    // ---------- sections ----------

    private suspend fun topArtistRadios(username: String): MetadataBrowseSection {
        val artists = http.lbGet("/stats/user/$username/artists", mapOf("count" to 10, "offset" to 0, "range" to "quarter"))["payload"]["artists"].arr
        val items = artists.mapNotNull { a ->
            val mbid = a["artist_mbid"].str ?: a["artist_mbids"][0].str ?: return@mapNotNull null
            val name = a["artist_name"].str ?: "Artist"
            register(RadioDescriptor("artist:($mbid)", "easy", "$name Radio", "A radio playlist based on $name's music"))
        }
        return section("Top Artist Radios", "Radios based on the artists you listened to most this quarter", items)
    }

    private suspend fun moodPlaylists(username: String): MetadataBrowseSection {
        val items = MOODS.map { (tag, title, annotation) ->
            register(
                RadioDescriptor(
                    prompt = "tag:($tag) stats:$username::all_time",
                    mode = "hard",
                    title = title,
                    annotation = annotation,
                ),
            )
        }
        return section("Moods", "Radios that mix a mood with what you already listen to", items)
    }

    private suspend fun createdFor(username: String): MetadataBrowseSection {
        val playlists = http.lbGet("/user/$username/playlists/createdfor", mapOf("count" to 25, "offset" to 0))["playlists"].arr
        val items = playlists.map { Lb.playlist(it) }
        return section("Created for you", "Your ListenBrainz recommendation playlists", items)
    }

    private fun section(title: String, description: String?, playlists: List<MetadataPlaylist>) =
        MetadataBrowseSection(title = title, description = description, items = playlists.map { MetadataBrowseItem.Playlist(it) })

    // ---------- storage ----------

    private suspend fun register(d: RadioDescriptor): MetadataPlaylist {
        val id = PREFIX + d.mode + "-" + (d.prompt.hashCode().toUInt().toString(16))
        storage.putString(DESCRIPTOR + id, json.encodeToString(RadioDescriptor.serializer(), d))
        return playlist(id)
    }

    private suspend fun descriptor(id: String): RadioDescriptor? =
        storage.getString(DESCRIPTOR + id)?.let { runCatching { json.decodeFromString(RadioDescriptor.serializer(), it) }.getOrNull() }

    private suspend fun cached(id: String): CachedRadio? =
        storage.getString(TRACKS + id)?.let { runCatching { json.decodeFromString(CachedRadio.serializer(), it) }.getOrNull() }

    private fun today(): String = Date().toISOString().take(10)

    companion object {
        const val PREFIX = "lb-radio-"
        private const val DESCRIPTOR = "radio_desc_"
        private const val TRACKS = "radio_tracks_"
        /** (ListenBrainz tag, title, description) */
        private val MOODS = listOf(
            Triple("ambient", "Slow Down", "Ambient and downtempo picks around your taste."),
            Triple("energetic", "High Energy", "Fast, loud and energetic."),
            Triple("upbeat", "Good Mood", "Upbeat tracks for a good day."),
            Triple("melancholy", "Rainy Day", "Melancholic songs for quiet moments."),
            Triple("instrumental", "Deep Work", "Instrumentals that stay out of the way."),
            Triple("electronic", "Training Session", "Electronic tracks to keep you moving."),
            Triple("dance", "Dance Floor", "Dance music, close to what you play."),
            Triple("romantic", "Slow Dance", "Romantic songs for two."),
        )
    }
}
