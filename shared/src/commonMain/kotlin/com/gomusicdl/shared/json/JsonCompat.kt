package com.gomusicdl.shared.json

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Multiplatform drop-in replacement for `org.json.JSONObject` and `org.json.JSONArray`,
 * backed by `kotlinx.serialization.json` while preserving `org.json` lenient coercion semantics.
 */
class JSONObject internal constructor(
    internal val map: LinkedHashMap<String, Any?>,
) {
    constructor() : this(LinkedHashMap())

    constructor(rawJson: String) : this(parseObjectMap(rawJson))

    fun length(): Int = map.size

    fun has(key: String): Boolean = map.containsKey(key)

    fun isNull(key: String): Boolean {
        if (!map.containsKey(key)) return true
        val v = map[key]
        return v == null || v === NULL
    }

    fun keys(): Iterator<String> = map.keys.toList().iterator()

    fun keySet(): Set<String> = map.keys

    fun opt(key: String): Any? = map[key]

    fun optString(key: String, fallback: String = ""): String {
        val v = map[key]
        if (v == null || v === NULL) return fallback
        return coerceToString(v, fallback)
    }

    fun getString(key: String): String {
        if (isNull(key)) throw IllegalArgumentException("JSONObject[\"$key\"] not found or null")
        return optString(key)
    }

    fun optInt(key: String, fallback: Int = 0): Int = coerceToInt(map[key], fallback)

    fun getInt(key: String): Int {
        val v = map[key]
        if (v == null || v === NULL) throw IllegalArgumentException("JSONObject[\"$key\"] not an Int")
        return coerceToInt(v, Int.MIN_VALUE).also {
            if (it == Int.MIN_VALUE && coerceToString(v, "") != Int.MIN_VALUE.toString()) {
                throw IllegalArgumentException("JSONObject[\"$key\"] is not an Int")
            }
        }
    }

    fun optLong(key: String, fallback: Long = 0L): Long = coerceToLong(map[key], fallback)

    fun getLong(key: String): Long {
        val v = map[key]
        if (v == null || v === NULL) throw IllegalArgumentException("JSONObject[\"$key\"] not a Long")
        return coerceToLong(v, Long.MIN_VALUE).also {
            if (it == Long.MIN_VALUE && coerceToString(v, "") != Long.MIN_VALUE.toString()) {
                throw IllegalArgumentException("JSONObject[\"$key\"] is not a Long")
            }
        }
    }

    fun optDouble(key: String, fallback: Double = Double.NaN): Double = coerceToDouble(map[key], fallback)

    fun optBoolean(key: String, fallback: Boolean = false): Boolean = coerceToBoolean(map[key], fallback)

    fun optJSONObject(key: String): JSONObject? = map[key] as? JSONObject

    fun getJSONObject(key: String): JSONObject =
        optJSONObject(key) ?: throw IllegalArgumentException("JSONObject[\"$key\"] is not a JSONObject")

    fun optJSONArray(key: String): JSONArray? = map[key] as? JSONArray

    fun getJSONArray(key: String): JSONArray =
        optJSONArray(key) ?: throw IllegalArgumentException("JSONObject[\"$key\"] is not a JSONArray")

    fun put(key: String, value: Any?): JSONObject {
        if (value == null) {
            map.remove(key)
        } else {
            map[key] = normalizePutValue(value)
        }
        return this
    }

    internal fun toJsonElement(): JsonObject =
        JsonObject(map.mapValues { (_, v) -> valueToJsonElement(v) })

    override fun toString(): String = compactJson.encodeToString(JsonObject.serializer(), toJsonElement())

    @OptIn(ExperimentalSerializationApi::class)
    fun toString(indentSpaces: Int): String {
        if (indentSpaces <= 0) return toString()
        val pretty = Json {
            prettyPrint = true
            prettyPrintIndent = " ".repeat(indentSpaces)
        }
        return pretty.encodeToString(JsonObject.serializer(), toJsonElement())
    }

    companion object {
        internal val NULL: Any = object {
            override fun toString(): String = "null"
        }
    }
}

class JSONArray internal constructor(
    internal val list: MutableList<Any?>,
) {
    constructor() : this(mutableListOf())

    constructor(rawJson: String) : this(parseArrayList(rawJson))

    constructor(collection: Collection<*>) : this(
        collection.mapTo(mutableListOf()) { item ->
            if (item == null) JSONObject.NULL else normalizePutValue(item)
        }
    )

    fun length(): Int = list.size

    fun put(value: Any?): JSONArray {
        list.add(if (value == null) JSONObject.NULL else normalizePutValue(value))
        return this
    }

    fun opt(index: Int): Any? = list.getOrNull(index)

    fun optString(index: Int, fallback: String = ""): String {
        val v = list.getOrNull(index)
        if (v == null || v === JSONObject.NULL) return fallback
        return coerceToString(v, fallback)
    }

    fun getString(index: Int): String {
        val v = list.getOrNull(index)
        if (v == null || v === JSONObject.NULL) throw IllegalArgumentException("JSONArray[$index] not found")
        return optString(index)
    }

    fun optInt(index: Int, fallback: Int = 0): Int = coerceToInt(list.getOrNull(index), fallback)

    fun getInt(index: Int): Int {
        val v = list.getOrNull(index)
        if (v == null || v === JSONObject.NULL) throw IllegalArgumentException("JSONArray[$index] not an Int")
        return coerceToInt(v, 0)
    }

    fun optLong(index: Int, fallback: Long = 0L): Long = coerceToLong(list.getOrNull(index), fallback)

    fun getLong(index: Int): Long {
        val v = list.getOrNull(index)
        if (v == null || v === JSONObject.NULL) throw IllegalArgumentException("JSONArray[$index] not a Long")
        return coerceToLong(v, 0L)
    }

    fun optDouble(index: Int, fallback: Double = Double.NaN): Double = coerceToDouble(list.getOrNull(index), fallback)

    fun optBoolean(index: Int, fallback: Boolean = false): Boolean = coerceToBoolean(list.getOrNull(index), fallback)

    fun optJSONObject(index: Int): JSONObject? = list.getOrNull(index) as? JSONObject

    fun getJSONObject(index: Int): JSONObject =
        optJSONObject(index) ?: throw IllegalArgumentException("JSONArray[$index] is not a JSONObject")

    fun optJSONArray(index: Int): JSONArray? = list.getOrNull(index) as? JSONArray

    fun getJSONArray(index: Int): JSONArray =
        optJSONArray(index) ?: throw IllegalArgumentException("JSONArray[$index] is not a JSONArray")

    internal fun toJsonElement(): JsonArray =
        JsonArray(list.map { valueToJsonElement(it) })

    override fun toString(): String = compactJson.encodeToString(JsonArray.serializer(), toJsonElement())

    @OptIn(ExperimentalSerializationApi::class)
    fun toString(indentSpaces: Int): String {
        if (indentSpaces <= 0) return toString()
        val pretty = Json {
            prettyPrint = true
            prettyPrintIndent = " ".repeat(indentSpaces)
        }
        return pretty.encodeToString(JsonArray.serializer(), toJsonElement())
    }
}

private val lenientParserJson = Json {
    isLenient = true
    ignoreUnknownKeys = true
}

private val compactJson = Json {
    prettyPrint = false
}

private fun parseObjectMap(rawJson: String): LinkedHashMap<String, Any?> {
    val trimmed = rawJson.trim().removePrefix("\uFEFF")
    val elem = lenientParserJson.parseToJsonElement(trimmed)
    if (elem !is JsonObject) {
        throw IllegalArgumentException("Expected JSON object but got ${elem::class.simpleName}")
    }
    return jsonObjectToMap(elem)
}

private fun parseArrayList(rawJson: String): MutableList<Any?> {
    val trimmed = rawJson.trim().removePrefix("\uFEFF")
    val elem = lenientParserJson.parseToJsonElement(trimmed)
    if (elem !is JsonArray) {
        throw IllegalArgumentException("Expected JSON array but got ${elem::class.simpleName}")
    }
    return jsonArrayToList(elem)
}

private fun jsonObjectToMap(obj: JsonObject): LinkedHashMap<String, Any?> {
    val out = LinkedHashMap<String, Any?>(obj.size)
    for ((k, v) in obj) {
        out[k] = jsonElementToValue(v)
    }
    return out
}

private fun jsonArrayToList(arr: JsonArray): MutableList<Any?> {
    val out = ArrayList<Any?>(arr.size)
    for (v in arr) {
        out.add(jsonElementToValue(v))
    }
    return out
}

private fun jsonElementToValue(elem: JsonElement): Any {
    return when (elem) {
        is JsonNull -> JSONObject.NULL
        is JsonObject -> JSONObject(jsonObjectToMap(elem))
        is JsonArray -> JSONArray(jsonArrayToList(elem))
        is JsonPrimitive -> {
            when {
                elem.isString -> elem.content
                elem.booleanOrNull != null -> elem.booleanOrNull!!
                elem.longOrNull != null -> elem.longOrNull!!
                elem.doubleOrNull != null -> elem.doubleOrNull!!
                else -> elem.content
            }
        }
    }
}

private fun normalizePutValue(value: Any): Any {
    return when (value) {
        JSONObject.NULL, is JSONObject, is JSONArray, is String, is Boolean,
        is Int, is Long, is Float, is Double, is Short, is Byte -> value
        is Map<*, *> -> {
            val m = LinkedHashMap<String, Any?>()
            for ((k, v) in value) {
                if (k != null) {
                    m[k.toString()] = if (v == null) JSONObject.NULL else normalizePutValue(v)
                }
            }
            JSONObject(m)
        }
        is Collection<*> -> JSONArray(value)
        is Array<*> -> JSONArray(value.toList())
        else -> value.toString()
    }
}

private fun valueToJsonElement(value: Any?): JsonElement {
    return when (value) {
        null, JSONObject.NULL -> JsonNull
        is JSONObject -> value.toJsonElement()
        is JSONArray -> value.toJsonElement()
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Short -> JsonPrimitive(value.toInt())
        is Byte -> JsonPrimitive(value.toInt())
        is Float -> if (value.isFinite()) JsonPrimitive(value) else JsonNull
        is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonNull
        is Number -> JsonPrimitive(value.toDouble())
        else -> JsonPrimitive(value.toString())
    }
}

private fun coerceToString(v: Any?, fallback: String): String {
    if (v == null || v === JSONObject.NULL) return fallback
    return when (v) {
        is String -> v
        is Long, is Int, is Short, is Byte, is Boolean -> v.toString()
        is Double -> {
            if (v.isFinite() && v == v.toLong().toDouble() && v >= Long.MIN_VALUE.toDouble() && v <= Long.MAX_VALUE.toDouble()) {
                v.toLong().toString()
            } else {
                v.toString()
            }
        }
        is Float -> {
            if (v.isFinite() && v == v.toLong().toFloat()) v.toLong().toString() else v.toString()
        }
        else -> v.toString()
    }
}

private fun coerceToInt(v: Any?, fallback: Int): Int {
    if (v == null || v === JSONObject.NULL) return fallback
    return when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Number -> v.toInt()
        is String -> {
            val t = v.trim()
            t.toIntOrNull() ?: t.toLongOrNull()?.toInt() ?: t.toDoubleOrNull()?.toInt() ?: fallback
        }
        else -> fallback
    }
}

private fun coerceToLong(v: Any?, fallback: Long): Long {
    if (v == null || v === JSONObject.NULL) return fallback
    return when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        is String -> {
            val t = v.trim()
            t.toLongOrNull() ?: t.toDoubleOrNull()?.toLong() ?: fallback
        }
        else -> fallback
    }
}

private fun coerceToDouble(v: Any?, fallback: Double): Double {
    if (v == null || v === JSONObject.NULL) return fallback
    return when (v) {
        is Double -> v
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull() ?: fallback
        else -> fallback
    }
}

private fun coerceToBoolean(v: Any?, fallback: Boolean): Boolean {
    if (v == null || v === JSONObject.NULL) return fallback
    return when (v) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> when (v.trim().lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> fallback
        }
        else -> fallback
    }
}
