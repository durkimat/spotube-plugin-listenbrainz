package org.spotube.brainz

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.spotube.plugin_interfaces.host_apis.PersistedStorageAPI
import org.spotube.plugin_interfaces.plugin_apis.metadata.album.MetadataAlbum
import org.spotube.plugin_interfaces.plugin_apis.metadata.artist.MetadataArtist

enum class Entity(val key: String) { ALBUM("album"), ARTIST("artist") }

/**
 * ListenBrainz has no "saved albums / artists". Like the original plugin, each saved album or
 * artist is stored as one representative recording in a private playlist named
 * "<user> saved albums by Spotube" / "... artists ...", which syncs across devices.
 * A local map (entity id -> recording id) keeps lookups fast and exact.
 */
class Library(
    private val http: BrainzHttp,
    private val session: Session,
    private val storage: PersistedStorageAPI,
    private val catalog: Catalog,
) {
    private val playlistTracksCache = mutableMapOf<String, List<JsonElement>>()
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    fun playlistName(entity: Entity, username: String) = "$username saved ${entity.key}s by Spotube"

    // ---------- public API ----------

    suspend fun savedAlbums(page: Page): List<MetadataAlbum.Detailed> {
        val ids = savedIds(Entity.ALBUM).reversed().drop(page.offset).take(page.limit)
        if (ids.isEmpty()) return emptyList()
        val found = mutableMapOf<String, MetadataAlbum.Detailed>()
        for (chunk in ids.chunked(25)) {
            val res = http.mb("/release-group", mapOf("query" to chunk.joinToString(" OR ") { "rgid:$it" }, "limit" to chunk.size))
            res["release-groups"].arr.forEach { rg -> Mb.releaseGroup(rg).let { found[it.id] = it } }
        }
        return ids.mapNotNull(found::get)
    }

    suspend fun savedArtists(page: Page): List<MetadataArtist.Detailed> {
        val ids = savedIds(Entity.ARTIST).reversed().drop(page.offset).take(page.limit)
        return catalog.listArtists(ids).map { it.detailed() }
    }

    suspend fun count(entity: Entity): Int = savedMap(entity).size

    suspend fun isSaved(entity: Entity, ids: List<String>): List<Boolean> {
        if (session.username == null) return ids.map { false }
        val saved = savedMap(entity).keys
        return ids.map { it in saved }
    }

    suspend fun save(entity: Entity, ids: List<String>) {
        val map = savedMap(entity).toMutableMap()
        val toAdd = ids.filter { it.isMbid() && it !in map }
        if (toAdd.isEmpty()) return
        val playlistId = playlistId(entity)

        val recordings = toAdd.associateWith { id -> representativeRecording(entity, id) }
            .filterValues { it != null }
            .mapValues { it.value!! }
        if (recordings.isEmpty()) throw IllegalStateException("MusicBrainz has no recordings for this ${entity.key} yet.")

        http.lbPost("/playlist/$playlistId/item/add", buildJsonObject {
            putJsonObject("playlist") {
                putJsonArray("track") {
                    recordings.values.forEach { addJsonObject { put("identifier", "https://musicbrainz.org/recording/$it") } }
                }
            }
        })
        playlistTracksCache.remove(playlistId)
        map.putAll(recordings)
        storeMap(entity, map)
    }

    suspend fun remove(entity: Entity, ids: List<String>) {
        val map = savedMap(entity).toMutableMap()
        val recordingIds = ids.mapNotNull(map::get).toSet()
        if (recordingIds.isEmpty()) return
        val playlistId = playlistId(entity)
        val tracks = playlistTracks(playlistId)
        val indexes = tracks.indices.filter { Lb.trackMbid(tracks[it]) in recordingIds }
        deleteIndexes(playlistId, indexes)
        playlistTracksCache.remove(playlistId)
        ids.forEach(map::remove)
        storeMap(entity, map)
    }

    /** Deletes playlist items one by one from the end, so earlier indexes stay valid. */
    suspend fun deleteIndexes(playlistId: String, indexes: List<Int>) {
        for (index in indexes.sortedDescending()) {
            http.lbPost("/playlist/$playlistId/item/delete", buildJsonObject { put("index", index); put("count", 1) })
        }
    }

    suspend fun playlistTracks(playlistId: String, refresh: Boolean = false): List<JsonElement> {
        if (!refresh) playlistTracksCache[playlistId]?.let { return it }
        val tracks = http.lbGet("/playlist/$playlistId", mapOf("fetch_metadata" to true))["playlist"]["track"].arr
        playlistTracksCache[playlistId] = tracks
        return tracks
    }

    fun invalidate(playlistId: String) {
        playlistTracksCache.remove(playlistId)
    }

    // ---------- internals ----------

    private suspend fun savedIds(entity: Entity): List<String> = savedMap(entity).keys.toList()

    /** entity id -> recording id. Rebuilt from the playlist on a device that has no local copy. */
    private suspend fun savedMap(entity: Entity): Map<String, String> {
        val username = session.username ?: return emptyMap()
        storage.getString(mapKey(entity, username))?.let { stored ->
            runCatching { return json.decodeFromString(mapSerializer, stored) }
        }
        val rebuilt = rebuildFromPlaylist(entity)
        storeMap(entity, rebuilt)
        return rebuilt
    }

    private suspend fun rebuildFromPlaylist(entity: Entity): Map<String, String> {
        val tracks = playlistTracks(playlistId(entity), refresh = true)
        val result = linkedMapOf<String, String>()
        when (entity) {
            Entity.ARTIST -> tracks.forEach { t ->
                val recording = Lb.trackMbid(t) ?: return@forEach
                val artist = t["extension"][JSPF_TRACK]["additional_metadata"]["artists"][0]["artist_mbid"].str ?: return@forEach
                result[artist] = recording
            }
            Entity.ALBUM -> {
                val byRelease = tracks.mapNotNull { t ->
                    val recording = Lb.trackMbid(t) ?: return@mapNotNull null
                    val release = t["extension"][JSPF_TRACK]["additional_metadata"]["caa_release_mbid"].str ?: return@mapNotNull null
                    release to recording
                }
                for (chunk in byRelease.chunked(25)) {
                    val res = http.mb("/release-group", mapOf("query" to chunk.joinToString(" OR ") { "reid:${it.first}" }, "limit" to chunk.size))
                    val groups = res["release-groups"].arr
                    for ((release, recording) in chunk) {
                        val rg = groups.firstOrNull { g -> g["releases"].arr.any { it["id"].str == release } }["id"].str ?: continue
                        result[rg] = recording
                    }
                }
            }
        }
        return result
    }

    private suspend fun representativeRecording(entity: Entity, id: String): String? {
        val res = when (entity) {
            Entity.ARTIST -> http.mb("/recording", mapOf("artist" to id, "limit" to 1))
            Entity.ALBUM -> http.mb("/recording", mapOf("query" to "rgid:$id", "limit" to 1))
        }
        return res["recordings"][0]["id"].str
    }

    private suspend fun playlistId(entity: Entity): String {
        val username = session.requireUsername()
        val key = "saved_${entity.key}_playlist_id_$username"
        storage.getString(key)?.takeIf(String::isNotBlank)?.let { return it }

        val name = playlistName(entity, username)
        var existing: String? = null
        var offset = 0
        while (existing == null && offset < 1000) {
            val res = http.lbGet("/user/$username/playlists", mapOf("count" to 100, "offset" to offset))
            val list = res["playlists"].arr
            existing = list.firstOrNull { it["playlist"]["title"].str == name }?.let { it["playlist"]["identifier"].str?.lastPathSegment() }
            if (list.size < 100) break
            offset += 100
        }

        val id = existing ?: http.lbPost("/playlist/create", buildJsonObject {
            putJsonObject("playlist") {
                put("title", name)
                put("annotation", "This playlist contains all ${entity.key}s saved by $username on Spotube. Autogenerated. Do not edit.")
                putJsonObject("extension") {
                    putJsonObject(JSPF_PLAYLIST) {
                        put("public", false)
                        putJsonArray("collaborators") { }
                    }
                }
            }
        })["playlist_mbid"].str ?: throw IllegalStateException("ListenBrainz did not create the ${entity.key}s playlist")

        storage.putString(key, id)
        return id
    }

    private fun mapKey(entity: Entity, username: String) = "saved_${entity.key}_map_$username"

    private suspend fun storeMap(entity: Entity, map: Map<String, String>) {
        val username = session.username ?: return
        storage.putString(mapKey(entity, username), json.encodeToString(mapSerializer, map))
    }
}
