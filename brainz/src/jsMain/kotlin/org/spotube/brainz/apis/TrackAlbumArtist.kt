package org.spotube.brainz.apis

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.spotube.brainz.BrainzHttp
import org.spotube.brainz.Catalog
import org.spotube.brainz.Entity
import org.spotube.brainz.Library
import org.spotube.brainz.Mb
import org.spotube.brainz.Radio
import org.spotube.brainz.Session
import org.spotube.brainz.arr
import org.spotube.brainz.double
import org.spotube.brainz.get
import org.spotube.brainz.int
import org.spotube.brainz.isMbid
import org.spotube.brainz.obj
import org.spotube.brainz.page
import org.spotube.brainz.paged
import org.spotube.brainz.single
import org.spotube.brainz.str
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbumAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtistAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtistOverview
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrackAPI

// ============================== Tracks ==============================

class RealMetadataTrackAPI(
    private val http: BrainzHttp,
    private val session: Session,
    private val catalog: Catalog,
    private val radio: Radio,
) : MetadataTrackAPI {

    override suspend fun getTrack(id: String): MetadataTrack {
        val rec = http.mb("/recording/$id", mapOf("inc" to "artist-credits+releases+release-groups+isrcs"))
            ?: throw IllegalStateException("Recording $id not found")
        return Mb.recording(rec) ?: throw IllegalStateException("Recording $id not found")
    }

    /** Loved recordings (feedback score 1) on ListenBrainz. */
    override suspend fun savedTracks(pagination: PaginationStrategy?): PaginationResult<MetadataTrack> {
        val username = session.username ?: return single(emptyList())
        val page = pagination.page(25)
        val res = http.lbGet(
            "/feedback/user/$username/get-feedback",
            mapOf("score" to 1, "count" to page.limit, "offset" to page.offset),
        )
        val feedback = res["feedback"].arr
        val tracks = catalog.recordingsByIds(feedback.mapNotNull { it["recording_mbid"].str })
        return paged(tracks, page, res["total_count"].int, hasMore = feedback.size >= page.limit)
    }

    override suspend fun isSavedTracks(ids: List<String>): List<Boolean> {
        val username = session.username ?: return ids.map { false }
        val mbids = ids.filter { it.isMbid() }
        if (mbids.isEmpty()) return ids.map { false }
        val res = http.lbGet(
            "/feedback/user/$username/get-feedback-for-recordings",
            mapOf("recording_mbids" to mbids.joinToString(",")),
        )
        val loved = res["feedback"].arr.filter { it["score"].int == 1 }.mapNotNull { it["recording_mbid"].str }.toSet()
        return ids.map { it in loved }
    }

    override suspend fun saveTracks(ids: List<String>) = feedback(ids, 1)

    override suspend fun removeSavedTracks(ids: List<String>) = feedback(ids, 0)

    private suspend fun feedback(ids: List<String>, score: Int) {
        session.requireUsername()
        for (id in ids.filter { it.isMbid() }) {
            http.lbPost("/feedback/recording-feedback", buildJsonObject { put("recording_mbid", id); put("score", score) })
        }
    }

    /** LB Radio seeded with the seed tracks' artists and tags (the original `track.radio`). */
    override suspend fun recommendationsBasedOnTracks(seedTrackIds: List<String>, limit: Int): List<MetadataTrack> {
        if (session.username == null) return emptyList()
        val seed = seedTrackIds.firstOrNull { it.isMbid() } ?: return emptyList()
        val rec = http.mb("/recording/$seed", mapOf("inc" to "artist-credits+tags"))
        val artists = rec["artist-credit"].arr.mapNotNull { it["artist"]["id"].str }.distinct().take(3)
        val tags = rec["tags"].arr.sortedByDescending { it["count"].int ?: 0 }.mapNotNull { it["name"].str }.take(3)

        var prompt = artists.joinToString(" ") { "artist:($it)" }
        if (tags.isNotEmpty()) prompt += " tag:(${tags.joinToString(",")}):2:easy"
        if (prompt.isBlank()) return emptyList()

        val mbids = radio.generate(prompt.trim(), "easy").filter { it !in seedTrackIds }.take(limit.coerceAtLeast(1))
        return catalog.recordingsByIds(mbids)
    }
}

// ============================== Albums ==============================

class RealMetadataAlbumAPI(
    private val http: BrainzHttp,
    private val session: Session,
    private val library: Library,
) : MetadataAlbumAPI {

    override suspend fun getAlbum(id: String): MetadataAlbum.Detailed {
        val rg = http.mb("/release-group/$id", mapOf("inc" to "artist-credits+genres"))
            ?: throw IllegalStateException("Album $id not found")
        val release = officialRelease(id)
        return Mb.releaseGroup(rg, trackCount = release.trackCount())
    }

    override suspend fun getTrackAlbum(track: MetadataTrack): MetadataAlbum.Detailed {
        val albumId = track.album?.id?.takeIf { it.isMbid() }
            ?: http.mb("/recording/${track.id}", mapOf("inc" to "releases+release-groups"))["releases"]
                .arr.let(Mb::officialRelease)["release-group"]["id"].str
            ?: throw IllegalStateException("No album found for ${track.title}")
        return getAlbum(albumId)
    }

    /** Tracks of the album's official release, in disc / track order. */
    override suspend fun getAlbumTracks(id: String, pagination: PaginationStrategy?): PaginationResult<MetadataTrack> {
        val release = officialRelease(id) ?: return single(emptyList())
        val releaseId = release["id"].str ?: return single(emptyList())
        val full = http.mb("/release/$releaseId", mapOf("inc" to "recordings+artist-credits+isrcs+release-groups"))
        val rg = full["release-group"] ?: http.mb("/release-group/$id", mapOf("inc" to "artist-credits"))
        val album = Mb.releaseGroup(rg ?: full!!, trackCount = full.trackCount())

        val tracks = full["media"].arr.flatMapIndexed { discIndex, medium ->
            medium["tracks"].arr.mapNotNull { t ->
                val recording = t["recording"] ?: return@mapNotNull null
                Mb.recording(
                    recording,
                    album = album,
                    trackNumber = t["position"].int,
                    discNumber = medium["position"].int ?: (discIndex + 1),
                )?.let { track ->
                    // A track's credit can differ from its recording's; fall back to the album artists.
                    if (track.artists.isEmpty()) track.copy(artists = album.artists) else track
                }
            }
        }
        return single(tracks)
    }

    override suspend fun savedAlbums(pagination: PaginationStrategy?): PaginationResult<MetadataAlbum.Detailed> {
        if (session.username == null) return single(emptyList())
        val page = pagination.page(20)
        val items = library.savedAlbums(page)
        return paged(items, page, library.count(Entity.ALBUM))
    }

    override suspend fun isSavedAlbums(ids: List<String>) = library.isSaved(Entity.ALBUM, ids)

    override suspend fun saveAlbums(ids: List<String>) = library.save(Entity.ALBUM, ids)

    override suspend fun removeSavedAlbums(ids: List<String>) = library.remove(Entity.ALBUM, ids)

    private suspend fun officialRelease(releaseGroupId: String): JsonElement? {
        val releases = http.mb("/release", mapOf("release-group" to releaseGroupId, "inc" to "media+artist-credits", "limit" to 100))["releases"].arr
        return Mb.officialRelease(releases)
    }

    private fun JsonElement?.trackCount(): Int = this["media"].arr.sumOf { it["track-count"].int ?: it["tracks"].arr.size }
}

// ============================== Artists ==============================

class RealMetadataArtistAPI(
    private val http: BrainzHttp,
    private val session: Session,
    private val catalog: Catalog,
    private val library: Library,
) : MetadataArtistAPI {

    override suspend fun getArtist(id: String): MetadataArtist.Detailed {
        val artist = http.mb("/artist/$id", mapOf("inc" to "url-rels+genres"))
            ?: throw IllegalStateException("Artist $id not found")
        val wiki = catalog.wikidataId(artist)
        val images = wiki?.let { catalog.artistImages(listOf(it))[it] }.orEmpty()
        return Mb.artistDetailed(artist, images)
    }

    override suspend fun artistOverview(id: String): MetadataArtistOverview {
        // Sequential on purpose: MusicBrainz allows about one request per second.
        val artist = getArtist(id)
        val top = runCatching { getArtistTop10Tracks(id) }.getOrDefault(emptyList())
        val albums = runCatching { getArtistAlbums(id, null) }.getOrDefault(single(emptyList()))
        val related = runCatching { relatedArtists(id, null) }.getOrDefault(single(emptyList()))
        return MetadataArtistOverview(artist, top, albums, related, featuredPlaylists(id, null))
    }

    /** Best-rated recordings across a few of the artist's releases (the original `topTracks`). */
    override suspend fun getArtistTop10Tracks(id: String): List<MetadataTrack> {
        val res = http.mb(
            "/release",
            mapOf("artist" to id, "limit" to 5, "offset" to 0, "inc" to "artist-credits+recordings+ratings+isrcs+release-groups"),
        )
        val recordings = res["releases"].arr.flatMap { release ->
            val album = Mb.release(release)
            release["media"].arr.flatMap { medium ->
                medium["tracks"].arr.mapNotNull { t ->
                    val rec = t["recording"] ?: return@mapNotNull null
                    val rating = rec["rating"]["value"].double ?: 0.0
                    val votes = rec["rating"]["votes-count"].int ?: 0
                    val track = Mb.recording(rec, album = album) ?: return@mapNotNull null
                    Triple(track, rating, votes)
                }
            }
        }
        return recordings
            .distinctBy { it.first.title.lowercase() }
            .sortedWith(compareByDescending<Triple<MetadataTrack, Double, Int>> { it.second }.thenByDescending { it.third })
            .map { it.first }
            .take(10)
    }

    /** Similar artists from ListenBrainz's artist radio. */
    override suspend fun relatedArtists(id: String, pagination: PaginationStrategy?): PaginationResult<MetadataArtist.Basic> {
        val page = pagination.page(20)
        val res = http.lbGet(
            "/lb-radio/artist/$id",
            mapOf(
                "mode" to "medium",
                "max_similar_artists" to page.limit,
                "max_recordings_per_artist" to 1,
                "pop_begin" to 20,
                "pop_end" to 100,
            ),
        )
        val ids = res.obj?.keys?.filter { it.isMbid() && it != id }.orEmpty()
            .ifEmpty { res.arr.mapNotNull { it["similar_artist_mbid"].str ?: it["artist_mbid"].str } }
        return single(catalog.listArtists(ids))
    }

    override suspend fun featuredPlaylists(id: String, pagination: PaginationStrategy?): PaginationResult<MetadataPlaylist> =
        single(emptyList())

    /** The artist's release groups (albums, singles, EPs ...), newest first. */
    override suspend fun getArtistAlbums(id: String, pagination: PaginationStrategy?): PaginationResult<MetadataAlbum.Detailed> {
        val page = pagination.page(25)
        val res = http.mb(
            "/release-group",
            mapOf("artist" to id, "limit" to page.limit, "offset" to page.offset, "inc" to "artist-credits"),
        )
        val groups = res["release-groups"].arr
        val items = groups.map { Mb.releaseGroup(it) }.sortedByDescending { it.releaseDate ?: "" }
        val total = res["release-group-count"].int
        return paged(items, page, total, hasMore = page.offset + groups.size < (total ?: 0))
    }

    override suspend fun savedArtists(pagination: PaginationStrategy?): PaginationResult<MetadataArtist.Detailed> {
        if (session.username == null) return single(emptyList())
        val page = pagination.page(20)
        return paged(library.savedArtists(page), page, library.count(Entity.ARTIST))
    }

    override suspend fun isSavedArtists(ids: List<String>) = library.isSaved(Entity.ARTIST, ids)

    override suspend fun saveArtists(ids: List<String>) = library.save(Entity.ARTIST, ids)

    override suspend fun removeSavedArtists(ids: List<String>) = library.remove(Entity.ARTIST, ids)
}
