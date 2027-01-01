package org.spotube.brainz.apis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.spotube.brainz.BrainzHttp
import org.spotube.brainz.Catalog
import org.spotube.brainz.Entity
import org.spotube.brainz.JSPF_PLAYLIST
import org.spotube.brainz.JSPF_TRACK
import org.spotube.brainz.Lb
import org.spotube.brainz.Library
import org.spotube.brainz.Mb
import org.spotube.brainz.Radio
import org.spotube.brainz.Session
import org.spotube.brainz.arr
import org.spotube.brainz.basic
import org.spotube.brainz.get
import org.spotube.brainz.int
import org.spotube.brainz.isMbid
import org.spotube.brainz.literally
import org.spotube.brainz.everyWord
import org.spotube.brainz.Page
import kotlinx.serialization.json.JsonElement
import org.spotube.brainz.page
import org.spotube.brainz.paged
import org.spotube.brainz.single
import org.spotube.brainz.slice
import org.spotube.brainz.str
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseGenre
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseItem
import org.spotube.plugin_interfaces.plugin_apis.metadata.browse.MetadataBrowseSection
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylistAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.search.MetadataSearchAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.search.MetadataSearchResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.search.MetadataSupportedSearchType
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUserAPI

// ============================== Playlists ==============================

class RealMetadataPlaylistAPI(
    private val http: BrainzHttp,
    private val session: Session,
    private val catalog: Catalog,
    private val library: Library,
    private val radio: Radio,
) : MetadataPlaylistAPI {

    override suspend fun getPlaylist(id: String): MetadataPlaylist {
        if (radio.isRadio(id)) return radio.playlist(id)
        val res = http.lbGet("/playlist/$id", mapOf("fetch_metadata" to false))
            ?: throw IllegalStateException("Playlist $id not found")
        return Lb.playlist(res)
    }

    override suspend fun getPlaylistTracks(id: String, pagination: PaginationStrategy?): PaginationResult<MetadataTrack> {
        val page = pagination.page(25)
        val all = if (radio.isRadio(id)) radio.trackIds(id) else library.playlistTracks(id, refresh = page.offset == 0).mapNotNull(Lb::trackMbid)
        val window = all.slice(page)
        val tracks = catalog.recordingsByIds(window.items)
        if (radio.isRadio(id)) radio.rememberCover(id, tracks)
        return PaginationResult(tracks, all.size, window.nextPagination)
    }

    /** The user's own ListenBrainz playlists, minus the hidden "saved albums/artists" ones. */
    override suspend fun savedPlaylists(pagination: PaginationStrategy?): PaginationResult<MetadataPlaylist> {
        val username = session.username ?: return single(emptyList())
        val page = pagination.page(25)
        val res = http.lbGet("/user/$username/playlists", mapOf("count" to page.limit, "offset" to page.offset))
        val raw = res["playlists"].arr
        val hidden = Entity.entries.map { library.playlistName(it, username) }.toSet()
        val items = Lb.playlists(raw).filter { it.title !in hidden }
        return paged(items, page, res["playlist_count"].int, hasMore = raw.size >= page.limit)
    }

    override suspend fun isSavedPlaylists(ids: List<String>): List<Boolean> {
        val username = session.username ?: return ids.map { false }
        return ids.map { id ->
            if (radio.isRadio(id)) return@map false
            runCatching { getPlaylist(id).owner?.id == username }.getOrDefault(false)
        }
    }

    /**
     * ListenBrainz can't "follow" a playlist, so saving copies it into your account
     * (radio playlists are saved as a new playlist with today's tracks).
     */
    override suspend fun savePlaylists(ids: List<String>) {
        session.requireUsername()
        for (id in ids) {
            if (radio.isRadio(id)) {
                val playlist = radio.playlist(id)
                createPlaylist(playlist.title, playlist.description, false, false, "", radio.trackIds(id))
            } else {
                http.lbPost("/playlist/$id/copy")
            }
        }
    }

    override suspend fun removeSavedPlaylists(ids: List<String>) {
        throw UnsupportedOperationException("ListenBrainz can't unfollow playlists. Delete the playlist instead.")
    }

    override suspend fun createPlaylist(
        name: String,
        description: String?,
        isPublic: Boolean,
        isCollaborating: Boolean,
        imageBase64: String,
        trackIds: List<String>,
    ): MetadataPlaylist {
        val username = session.requireUsername()
        val res = http.lbPost("/playlist/create", buildJsonObject {
            putJsonObject("playlist") {
                put("title", name)
                description?.takeIf(String::isNotBlank)?.let { put("annotation", it) }
                putJsonObject("extension") {
                    putJsonObject(JSPF_PLAYLIST) {
                        put("public", isPublic)
                        putJsonArray("collaborators") { }
                    }
                }
                putJsonArray("track") { trackIds.filter { it.isMbid() }.forEach { addJsonObject { jspfTrack(it, username) } } }
            }
        })
        val id = res["playlist_mbid"].str ?: throw IllegalStateException("ListenBrainz did not return the new playlist id")
        return getPlaylist(id)
    }

    override suspend fun updatePlaylist(
        id: String,
        name: String?,
        description: String?,
        isPublic: Boolean?,
        isCollaborating: Boolean?,
        imageBase64: String?,
        trackIds: List<String>?,
    ): MetadataPlaylist {
        if (name != null || description != null || isPublic != null) {
            http.lbPost("/playlist/edit/$id", buildJsonObject {
                putJsonObject("playlist") {
                    name?.let { put("title", it) }
                    description?.let { put("annotation", it) }
                    putJsonObject("extension") {
                        putJsonObject(JSPF_PLAYLIST) { isPublic?.let { put("public", it) } }
                    }
                }
            })
        }
        if (trackIds != null) {
            val current = library.playlistTracks(id, refresh = true).mapNotNull(Lb::trackMbid)
            val toRemove = current.indices.filter { current[it] !in trackIds }
            library.deleteIndexes(id, toRemove)
            val toAdd = trackIds.filter { it.isMbid() && it !in current }
            if (toAdd.isNotEmpty()) addTracksToPlaylist(id, toAdd)
            library.invalidate(id)
        }
        return getPlaylist(id)
    }

    override suspend fun deletePlaylist(id: String) {
        http.lbPost("/playlist/$id/delete")
    }

    override suspend fun addTracksToPlaylist(playlistId: String, trackIds: List<String>) {
        val username = session.requireUsername()
        val mbids = trackIds.filter { it.isMbid() }
        if (mbids.isEmpty()) return
        http.lbPost("/playlist/$playlistId/item/add", buildJsonObject {
            putJsonObject("playlist") {
                putJsonArray("track") { mbids.forEach { addJsonObject { jspfTrack(it, username) } } }
            }
        })
        library.invalidate(playlistId)
    }

    override suspend fun removeTracksFromPlaylist(playlistId: String, trackIds: List<String>) {
        val tracks = library.playlistTracks(playlistId, refresh = true).map(Lb::trackMbid)
        val indexes = tracks.indices.filter { tracks[it] in trackIds }
        if (indexes.isEmpty()) throw IllegalStateException("No tracks found to remove from the playlist.")
        library.deleteIndexes(playlistId, indexes)
        library.invalidate(playlistId)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.jspfTrack(mbid: String, username: String) {
        put("identifier", "https://musicbrainz.org/recording/$mbid")
        putJsonObject("extension") { putJsonObject(JSPF_TRACK) { put("added_by", username) } }
    }
}

// ============================== Search ==============================

private const val PICTURES_MS = 1_500L
private const val PLAYLISTS_MS = 2_500L

class RealMetadataSearchAPI(
    private val http: BrainzHttp,
    private val catalog: Catalog,
) : MetadataSearchAPI {

    override val supportedSearchTypes = listOf(
        MetadataSupportedSearchType.ALL,
        MetadataSupportedSearchType.TRACK,
        MetadataSupportedSearchType.ALBUM,
        MetadataSupportedSearchType.ARTIST,
        MetadataSupportedSearchType.PLAYLIST,
    )

    override suspend fun search(query: String): List<MetadataSearchResult> {
        val first = PaginationStrategy.Offset(0, 8)
        // One section at a time: MusicBrainz rate-limits bursts.
        return buildList {
            addAll(safe { searchTracks(query, first).items })
            addAll(safe { searchAlbums(query, first).items })
            addAll(safe { searchArtists(query, first).items })
            // ListenBrainz can take ten seconds to search playlists: not worth holding the rest for.
            addAll(safe { withTimeoutOrNull(PLAYLISTS_MS) { searchPlaylists(query, first).items }.orEmpty() })
        }
    }

    override suspend fun searchTracks(query: String, pagination: PaginationStrategy?): PaginationResult<MetadataSearchResult.Track> {
        val page = pagination.page(20)
        val res = find("recording", "recording", query, page)
        // Studio recordings first: the others say what they are, such as "live".
        val raw = res["recordings"].arr.sortedBy { !it["disambiguation"].str.isNullOrBlank() }
        return paged(Mb.recordings(raw).map { MetadataSearchResult.Track(it) }, page, res["count"].int, hasMore = raw.size >= page.limit)
    }

    override suspend fun searchAlbums(query: String, pagination: PaginationStrategy?): PaginationResult<MetadataSearchResult.Album> {
        val page = pagination.page(20)
        val res = find("release-group", "releasegroup", query, page)
        val raw = res["release-groups"].arr
        return paged(raw.map { MetadataSearchResult.Album(Mb.releaseGroup(it).basic()) }, page, res["count"].int, hasMore = raw.size >= page.limit)
    }

    override suspend fun searchArtists(query: String, pagination: PaginationStrategy?): PaginationResult<MetadataSearchResult.Artist> {
        val page = pagination.page(20)
        val res = http.mb("/artist", mapOf("query" to literally(query), "limit" to page.limit, "offset" to page.offset))
        val raw = res["artists"].arr
        val plain = raw.map { Mb.artistBasic(it) }
        // Add Wikidata images where we can; keep MusicBrainz's ranking.
        // Pictures are not worth waiting for: retried at a busy server, they once lost the whole search.
        val withImages = runCatching {
            withTimeoutOrNull(PICTURES_MS) { catalog.listArtists(plain.map { it.id }).associateBy { it.id } }
        }.getOrNull().orEmpty()
        val items = plain.map { MetadataSearchResult.Artist(withImages[it.id] ?: it) }
        return paged(items, page, res["count"].int, hasMore = raw.size >= page.limit)
    }

    override suspend fun searchPlaylists(query: String, pagination: PaginationStrategy?): PaginationResult<MetadataSearchResult.Playlist> {
        val page = pagination.page(20)
        val res = http.lbGet("/playlist/search", mapOf("query" to query, "count" to page.limit, "offset" to page.offset))
        val raw = res["playlists"].arr
        return paged(Lb.playlists(raw).map { MetadataSearchResult.Playlist(it) }, page, res["playlist_count"].int, hasMore = raw.size >= page.limit)
    }

    override suspend fun searchUsers(query: String, pagination: PaginationStrategy?): PaginationResult<MetadataSearchResult.User> {
        val res = http.lbGet("/search/users", mapOf("search_term" to query))
        val users = res["users"].arr.mapNotNull { (it[0].str ?: it["user_name"].str) }
        return single(users.map { MetadataSearchResult.User(Lb.user(it)) })
    }

    /** Every word in the name or the artist; failing that (a typing slip, say), MusicBrainz's loose search. */
    private suspend fun find(entity: String, field: String, query: String, page: Page): JsonElement? {
        suspend fun ask(q: String) = http.mb("/$entity", mapOf("query" to q, "limit" to page.limit, "offset" to page.offset))
        val strict = everyWord(query, field)?.let { ask(it) }
        if (strict != null && (strict["count"].int ?: 0) > 0) return strict
        return ask(literally(query))
    }

    private suspend fun <T> safe(block: suspend () -> List<T>): List<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }
}

// ============================== Browse (home screen) ==============================

class RealMetadataBrowseAPI(
    private val http: BrainzHttp,
    private val session: Session,
    private val radio: Radio,
) : MetadataBrowseAPI {

    /** Fresh releases from artists you listen to. */
    override suspend fun featured(): List<MetadataBrowseItem> {
        val username = session.username ?: return emptyList()
        return runCatching {
            http.lbGet("/user/$username/fresh_releases", mapOf("future" to false, "sort" to "release_date"))["payload"]["releases"].arr
                .filter { it["release_group_secondary_type"].str != "Live" }
                .mapNotNull(Lb::freshRelease)
                .sortedByDescending { it.releaseDate ?: "" }
                .take(20)
                .map { MetadataBrowseItem.Album(it.basic()) }
        }.getOrDefault(emptyList())
    }

    override suspend fun genres(): List<MetadataBrowseGenre> =
        if (session.username == null) emptyList() else listOf(MetadataBrowseGenre(FOR_YOU, "For you"))

    override suspend fun list(genreId: String, pagination: PaginationStrategy?): PaginationResult<MetadataBrowseSection> =
        if (genreId == FOR_YOU) single(radio.sections()) else single(emptyList())

    override suspend fun sublist(genreId: String, sectionId: String, pagination: PaginationStrategy?): PaginationResult<MetadataBrowseItem> =
        single(emptyList())

    private companion object {
        const val FOR_YOU = "for-you"
    }
}

// ============================== Users ==============================

class RealMetadataUserAPI : MetadataUserAPI {
    override suspend fun getUser(id: String): MetadataUser = Lb.user(id)
}
