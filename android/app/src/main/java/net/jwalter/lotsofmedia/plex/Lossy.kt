package net.jwalter.lotsofmedia.plex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Plex and Jellyfin send numbers as strings and strings as numbers; read whatever arrives. */
val LenientJson = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false }

fun JsonObject.str(key: String): String? = when (val v = this[key]) {
    null, is JsonNull -> null
    is JsonPrimitive -> v.content
    else -> null
}

fun JsonObject.int(key: String): Int? = long(key)?.toInt()

fun JsonObject.long(key: String): Long? = when (val v = this[key]) {
    is JsonPrimitive -> v.longOrNull ?: v.doubleOrNull?.toLong() ?: v.content.toLongOrNull()
    else -> null
}

fun JsonObject.dbl(key: String): Double? = when (val v = this[key]) {
    is JsonPrimitive -> v.doubleOrNull ?: v.content.toDoubleOrNull()
    else -> null
}

fun JsonObject.bool(key: String): Boolean? = when (val v = this[key]) {
    is JsonPrimitive -> v.booleanOrNull ?: when (v.content.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> null
    }
    else -> null
}

fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

/** An array of objects; a single object counts as an array of one, anything else as empty. */
fun JsonObject.objects(key: String): List<JsonObject> = when (val v = this[key]) {
    is JsonArray -> v.mapNotNull { it as? JsonObject }
    is JsonObject -> listOf(v)
    else -> emptyList()
}

fun <T> JsonObject.list(key: String, make: (JsonObject) -> T?): List<T> =
    objects(key).mapNotNull { runCatching { make(it) }.getOrNull() }

fun parseObject(text: String): JsonObject? = runCatching { LenientJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
fun parseElement(text: String): JsonElement? = runCatching { LenientJson.parseToJsonElement(text) }.getOrNull()
