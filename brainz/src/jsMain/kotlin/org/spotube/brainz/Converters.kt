package org.spotube.brainz

import kotlinx.serialization.json.JsonElement
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbumType
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser

const val JSPF_PLAYLIST = "https://musicbrainz.org/doc/jspf#playlist"
const val JSPF_TRACK = "https://musicbrainz.org/doc/jspf#track"

// ---------- pagination ----------

data class Page(val offset: Int, val limit: Int)

fun PaginationStrategy?.page(defaultLimit: Int = 20): Page = when (this) {
    is PaginationStrategy.Offset -> Page(offset.coerceAtLeast(0), limit.takeIf { it > 0 } ?: defaultLimit)
    is PaginationStrategy.Page -> Page((page.coerceAtLeast(0)) * pageSize, pageSize.takeIf { it > 0 } ?: defaultLimit)
    else -> Page(0, defaultLimit)
}

fun <T> paged(items: List<T>, page: Page, total: Int?, hasMore: Boolean = items.size >= page.limit): PaginationResult<T> =
    PaginationResult(
        items = items,
        totalCount = total ?: (page.offset + items.size),
        nextPagination = if (hasMore) PaginationStrategy.Offset(page.offset + page.limit, page.limit) else null,
    )

fun <T> single(items: List<T>): PaginationResult<T> = PaginationResult(items, items.size, null)

fun <T> List<T>.slice(page: Page): PaginationResult<T> =
    paged(drop(page.offset).take(page.limit), page, size, hasMore = size > page.offset + page.limit)

// ---------- MusicBrainz ----------

object Mb {
    fun coverArt(releaseGroupId: String) = listOf(
        Thumbnail("https://coverartarchive.org/release-group/$releaseGroupId/front-250.jpg", 250, 250),
        Thumbnail("https://coverartarchive.org/release-group/$releaseGroupId/front-500.jpg", 500, 500),
    )

    fun albumType(primaryType: String?): MetadataAlbumType = when (primaryType?.lowercase()) {
        "single", "ep" -> MetadataAlbumType.Single
        "compilation" -> MetadataAlbumType.Collection
        else -> MetadataAlbumType.Album
    }

    fun artistCredits(credits: JsonElement?): List<MetadataArtist.Basic> = credits.arr.mapNotNull { credit ->
        val artist = credit["artist"]
        val id = artist["id"].str ?: return@mapNotNull null
        MetadataArtist.Basic(
            id = id,
            name = artist["name"].str ?: credit["name"].str ?: "Unknown artist",
            thumbnails = emptyList(),
            externalUri = "https://musicbrainz.org/artist/$id",
        )
    }

    fun thumbnails(images: JsonElement?): List<Thumbnail> = images.arr.mapNotNull {
        Thumbnail(it["url"].str ?: return@mapNotNull null, it["width"].int ?: 300, it["height"].int ?: 300)
    }

    fun artistBasic(artist: JsonElement, images: List<Thumbnail> = emptyList()): MetadataArtist.Basic {
        val id = artist["id"].str.orEmpty()
        return MetadataArtist.Basic(id, artist["name"].str ?: "Unknown artist", images, "https://musicbrainz.org/artist/$id")
    }

    fun artistDetailed(artist: JsonElement, images: List<Thumbnail> = emptyList()): MetadataArtist.Detailed {
        val id = artist["id"].str.orEmpty()
        val genres = (artist["genres"].arr.ifEmpty { artist["tags"].arr })
            .sortedByDescending { it["count"].int ?: 0 }
            .mapNotNull { it["name"].str }
            .take(5)
        val about = listOfNotNull(
            artist["type"].str,
            artist["area"]["name"].str,
            artist["life-span"]["begin"].str?.let { "since $it" },
            artist["disambiguation"].str?.takeIf(String::isNotBlank),
        ).joinToString(" · ").ifBlank { null }
        return MetadataArtist.Detailed(
            genres = genres,
            biography = about,
            followersCount = null,
            id = id,
            name = artist["name"].str ?: "Unknown artist",
            thumbnails = images,
            externalUri = "https://musicbrainz.org/artist/$id",
        )
    }

    /** A release group as an album. */
    fun releaseGroup(rg: JsonElement, trackCount: Int = 0): MetadataAlbum.Detailed {
        val id = rg["id"].str.orEmpty()
        return MetadataAlbum.Detailed(
            releaseDate = rg["first-release-date"].str?.takeIf(String::isNotBlank),
            genres = rg["genres"].arr.mapNotNull { it["name"].str }.take(5),
            trackCount = trackCount,
            id = id,
            title = rg["title"].str ?: "Unknown album",
            description = rg["disambiguation"].str?.takeIf(String::isNotBlank),
            thumbnails = coverArt(id),
            albumType = albumType(rg["primary-type"].str),
            artists = artistCredits(rg["artist-credit"]),
            externalUri = "https://musicbrainz.org/release-group/$id",
        )
    }

    /** A release, presented as its release group (so saving / opening works on the group). */
    fun release(release: JsonElement): MetadataAlbum.Detailed? {
        val rg = release["release-group"] ?: return null
        val id = rg["id"].str ?: return null
        val credits = release["artist-credit"].takeIf { it.arr.isNotEmpty() } ?: rg["artist-credit"]
        return MetadataAlbum.Detailed(
            releaseDate = release["date"].str?.takeIf(String::isNotBlank) ?: rg["first-release-date"].str,
            genres = emptyList(),
            trackCount = release["track-count"].int ?: release["media"].arr.sumOf { it["track-count"].int ?: 0 },
            id = id,
            title = rg["title"].str ?: release["title"].str ?: "Unknown album",
            description = null,
            thumbnails = coverArt(id),
            albumType = albumType(rg["primary-type"].str),
            artists = artistCredits(credits),
            externalUri = "https://musicbrainz.org/release-group/$id",
        )
    }

    /** Prefer an official, non-"Various Artists" US release, like the original plugin. */
    fun officialRelease(releases: List<JsonElement>): JsonElement? =
        releases.firstOrNull { r ->
            r["status"].str == "Official" && r["country"].str == "US" &&
                r["artist-credit"].arr.none { it["artist"]["name"].str == "Various Artists" }
        } ?: releases.firstOrNull { it["status"].str == "Official" } ?: releases.firstOrNull()

    fun recording(
        rec: JsonElement,
        album: MetadataAlbum.Detailed? = null,
        trackNumber: Int? = null,
        discNumber: Int? = null,
    ): MetadataTrack? {
        val id = rec["id"].str ?: return null
        val artists = artistCredits(rec["artist-credit"])
        val resolvedAlbum = album ?: officialRelease(rec["releases"].arr)?.let(::release)
        return MetadataTrack(
            id = id,
            title = rec["title"].str ?: "Unknown track",
            durationMs = rec["length"].long ?: 0L,
            trackNumber = trackNumber,
            discNumber = discNumber,
            artists = artists,
            album = resolvedAlbum,
            thumbnails = resolvedAlbum?.thumbnails,
            explicit = rec["disambiguation"].str?.lowercase() == "explicit",
            popularity = null,
            isrcCode = rec["isrcs"].arr.firstOrNull().str,
            externalUri = "https://musicbrainz.org/recording/$id",
        )
    }

    /** Recordings from a search / lookup, dropping ones Spotube can't show (no artist). */
    fun recordings(recs: List<JsonElement>): List<MetadataTrack> =
        recs.filter { it["artist-credit"].arr.isNotEmpty() }.mapNotNull { recording(it) }
}

// ---------- ListenBrainz ----------

object Lb {
    fun user(username: String) = MetadataUser(
        id = username,
        username = username,
        displayName = username,
        thumbnails = emptyList(),
        externalUri = "https://listenbrainz.org/user/$username",
    )

    /** A JSPF playlist (`{"playlist": {...}}` or the inner object) as a Spotube playlist. */
    fun playlist(wrapper: JsonElement, idOverride: String? = null, trackCount: Int? = null): MetadataPlaylist {
        val p = wrapper["playlist"] ?: wrapper
        val identifier = p["identifier"].str.orEmpty()
        val creator = p["creator"].str ?: p["extension"][JSPF_PLAYLIST]["creator"].str
        return MetadataPlaylist(
            id = idOverride ?: identifier.lastPathSegment(),
            title = p["title"].str ?: "Untitled playlist",
            description = p["annotation"].str?.stripHtml()?.takeIf(String::isNotBlank),
            thumbnails = Mb.thumbnails(p["images"]),
            trackCount = trackCount ?: p["track"].arr.size,
            externalUri = identifier.takeIf { it.startsWith("http") },
            owner = creator?.let(::user),
        )
    }

    fun playlists(list: List<JsonElement>): List<MetadataPlaylist> =
        list.sortedByDescending { (it["playlist"] ?: it)["date"].str ?: "" }.map { playlist(it) }

    fun trackMbid(jspfTrack: JsonElement): String? =
        (jspfTrack["identifier"].arr.firstOrNull().str ?: jspfTrack["identifier"].str)?.lastPathSegment()

    private val ARTIST_SPLIT =
        Regex("""\s*(?:\sx\s|\sX\s|&|\sand\s|\svs\.?\s|\swith\s|\sfeat\.?\s|\sfeaturing\s|\sft\.?\s|\spresents\s|/|;|×|\+|,)\s*""")

    /** `/user/<name>/fresh_releases` entries as albums. */
    fun freshRelease(r: JsonElement): MetadataAlbum.Detailed? {
        val id = r["release_group_mbid"].str ?: return null
        val mbids = r["artist_mbids"].arr.mapNotNull { it.str }
        val creditName = r["artist_credit_name"].str.orEmpty()
        val names = creditName.split(ARTIST_SPLIT).filter(String::isNotBlank)
        val artists = mbids.mapIndexed { i, mbid ->
            MetadataArtist.Basic(
                id = mbid,
                name = names.getOrNull(i) ?: if (mbids.size == 1) creditName else "Unknown artist",
                thumbnails = emptyList(),
                externalUri = "https://musicbrainz.org/artist/$mbid",
            )
        }
        return MetadataAlbum.Detailed(
            releaseDate = r["release_date"].str,
            genres = emptyList(),
            trackCount = 0,
            id = id,
            title = r["release_name"].str ?: "Unknown album",
            description = null,
            thumbnails = Mb.coverArt(id),
            albumType = Mb.albumType(r["release_group_primary_type"].str),
            artists = artists,
            externalUri = "https://musicbrainz.org/release-group/$id",
        )
    }
}

fun MetadataAlbum.Detailed.basic() = MetadataAlbum.Basic(id, title, description, thumbnails, albumType, artists, externalUri)

fun MetadataArtist.Detailed.basic() = MetadataArtist.Basic(id, name, thumbnails, externalUri)

fun MetadataArtist.Basic.detailed() = MetadataArtist.Detailed(emptyList(), null, null, id, name, thumbnails, externalUri)

private val TAG = Regex("<[^>]*>")
private fun String.stripHtml() = replace(TAG, "").replace("&amp;", "&").replace("&nbsp;", " ").trim()
