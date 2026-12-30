package org.spotube.brainz

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/*
 * Null-tolerant accessors for the loosely shaped MusicBrainz / ListenBrainz responses,
 * mirroring the `?.[]` style of the original Hetu script.
 */

val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
operator fun JsonElement?.get(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)

val JsonElement?.obj: JsonObject? get() = this as? JsonObject
val JsonElement?.arr: List<JsonElement> get() = (this as? JsonArray) ?: emptyList()
val JsonElement?.str: String?
    get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
val JsonElement?.long: Long?
    get() = (this as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
val JsonElement?.int: Int? get() = long?.toInt()
val JsonElement?.double: Double? get() = (this as? JsonPrimitive)?.doubleOrNull
val JsonElement?.bool: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull

fun parseJson(text: String?): JsonElement? =
    if (text.isNullOrBlank()) null else runCatching { json.parseToJsonElement(text) }.getOrNull()

private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/** True for MusicBrainz identifiers (MBIDs). Ids from other metadata plugins aren't. */
fun String?.isMbid(): Boolean = this != null && UUID.matches(this)

// Not a regular expression: the plugin engine refused one for this, and a top-level value that
// fails takes everything else in the file with it.
private const val LUCENE_SPECIAL = "+-!(){}[]^\"~*?:\\/&|"

/** MusicBrainz reads a search as a query language; this makes what was typed mean just itself. */
fun literally(query: String): String =
    buildString { query.forEach { if (it in LUCENE_SPECIAL) append('\\'); append(it) } }

/**
 * A query wanting every word of [query] in the [field] or the artist's name. MusicBrainz's own
 * search ranks covers that name the artist in their title above the artist's recording.
 */
fun everyWord(query: String, field: String): String? = query.lowercase().split(' ')
    .filter { word -> word.any { it.isLetterOrDigit() } }
    .takeIf { it.isNotEmpty() }
    ?.joinToString(" AND ") { literally(it).let { word -> "($field:$word OR artist:$word)" } }

/** "https://musicbrainz.org/recording/<mbid>" -> "<mbid>" */
fun String.lastPathSegment(): String = trimEnd('/').substringAfterLast('/')
