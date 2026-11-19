package org.spotube.brainz

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.Thumbnail
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack

/** MusicBrainz lookups shared by several APIs (the original `common/artist.ht` and friends). */
class Catalog(private val http: BrainzHttp) {

    /** Recordings for [mbids], in the same order, via the search index (batched). */
    suspend fun recordingsByIds(mbids: List<String>): List<MetadataTrack> {
        val ids = mbids.filter { it.isMbid() }.distinct()
        if (ids.isEmpty()) return emptyList()
        val found = mutableMapOf<String, MetadataTrack>()
        for (chunk in ids.chunked(25)) {
            val res = http.mb("/recording", mapOf("query" to chunk.joinToString(" OR ") { "rid:$it" }, "limit" to chunk.size))
            Mb.recordings(res["recordings"].arr).forEach { found[it.id] = it }
        }
        return ids.mapNotNull { found[it] }
    }

    /** Wikidata ids -> a 300px Wikimedia Commons thumbnail (empty list when there's no image). */
    suspend fun artistImages(wikiIds: List<String>): Map<String, List<Thumbnail>> {
        val ids = wikiIds.filter(String::isNotBlank).distinct()
        if (ids.isEmpty()) return emptyMap()
        return try {
            val entities = http.external(
                "https://www.wikidata.org/w/api.php",
                mapOf("action" to "wbgetentities", "format" to "json", "props" to "claims", "ids" to ids.joinToString("|")),
            )["entities"]
            val imageNames = ids.associateWith { id ->
                entities[id]["claims"]["P18"][0]["mainsnak"]["datavalue"]["value"].str
            }
            val titles = imageNames.values.filterNotNull().distinct()
            if (titles.isEmpty()) return ids.associateWith { emptyList() }

            val pages = http.external(
                "https://commons.wikimedia.org/w/api.php",
                mapOf(
                    "action" to "query", "format" to "json", "prop" to "imageinfo",
                    "iiprop" to "url|size", "iiurlwidth" to 300, "iiurlheight" to 300,
                    "titles" to titles.joinToString("|") { "File:$it" },
                ),
            )["query"]["pages"].obj?.values.orEmpty()

            val byFileName = pages.mapNotNull { page ->
                val info = page["imageinfo"][0] ?: return@mapNotNull null
                val url = info["thumburl"].str ?: info["url"].str ?: return@mapNotNull null
                val name = page["title"].str?.removePrefix("File:") ?: return@mapNotNull null
                name.normalizedFileName() to Thumbnail(url, info["thumbwidth"].int ?: 300, info["thumbheight"].int ?: 300)
            }.toMap()

            ids.associateWith { id -> listOfNotNull(imageNames[id]?.normalizedFileName()?.let(byFileName::get)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Images are decoration; never fail a page because Wikimedia is slow or down.
            ids.associateWith { emptyList() }
        }
    }

    fun wikidataId(artist: JsonElement?): String? =
        artist["relations"].arr.firstOrNull { it["type"].str == "wikidata" }?.get("url")?.get("resource").str?.lastPathSegment()

    /** Artists by MBID with images where Wikidata has one, preserving the order of [artistIds]. */
    suspend fun listArtists(artistIds: List<String>): List<MetadataArtist.Basic> {
        val ids = artistIds.filter { it.isMbid() }.distinct().take(50)
        if (ids.isEmpty()) return emptyList()

        val artists = mutableMapOf<String, JsonElement>()
        val wikiByArtist = mutableMapOf<String, String>()

        // URL search: every wikidata link that targets one of these artists.
        runCatching {
            val res = http.mb(
                "/url",
                mapOf(
                    "query" to "relationtype:wikidata AND targettype:artist AND (${ids.joinToString(" OR ") { "targetid:$it" }})",
                    "limit" to ids.size,
                ),
            )
            for (url in res["urls"].arr) {
                val artist = url["relation-list"][0]["relations"][0]["artist"] ?: continue
                val id = artist["id"].str ?: continue
                artists[id] = artist
                url["resource"].str?.lastPathSegment()?.let { wikiByArtist[id] = it }
            }
        }.onFailure { if (it is CancellationException) throw it }

        val missing = ids.filter { it !in artists }
        for (chunk in missing.chunked(25)) {
            val res = http.mb("/artist", mapOf("query" to chunk.joinToString(" OR ") { "arid:$it" }, "limit" to chunk.size))
            res["artists"].arr.forEach { a -> a["id"].str?.let { artists[it] = a } }
        }

        val images = artistImages(wikiByArtist.values.toList())
        return ids.mapNotNull { id ->
            val artist = artists[id] ?: return@mapNotNull null
            Mb.artistBasic(artist, wikiByArtist[id]?.let(images::get).orEmpty())
        }
    }

    private fun String.normalizedFileName() = replace('_', ' ').trim()
}
