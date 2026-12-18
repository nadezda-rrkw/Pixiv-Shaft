package ceui.pixiv.utils

import com.google.gson.JsonArray
import com.google.gson.JsonObject

internal fun JsonObject.optObject(name: String): JsonObject? =
    get(name)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonObject.optArray(name: String): JsonArray? =
    get(name)?.takeIf { it.isJsonArray }?.asJsonArray

internal fun JsonArray.optObject(index: Int): JsonObject? =
    if (index in 0 until size()) get(index).takeIf { it.isJsonObject }?.asJsonObject else null

internal fun JsonArray.optArray(index: Int): JsonArray? =
    if (index in 0 until size()) get(index).takeIf { it.isJsonArray }?.asJsonArray else null

/**
 * 缺失或 JSON null 返回 [fallback]；思考型模型流式 chunk 的 content/reasoning_content: null
 * 因此不会拼进 "null" 字符串。
 */
internal fun JsonObject.optString(name: String, fallback: String = ""): String {
    val value = get(name) ?: return fallback
    if (value.isJsonNull) return fallback
    return if (value.isJsonPrimitive) value.asString else value.toString()
}

internal fun JsonArray.optString(index: Int, fallback: String = ""): String {
    if (index !in 0 until size()) return fallback
    val value = get(index)
    if (value.isJsonNull) return fallback
    return if (value.isJsonPrimitive) value.asString else value.toString()
}

internal fun JsonObject.optStringOrNull(name: String): String? {
    val value = get(name) ?: return null
    if (value.isJsonNull) return null
    return if (value.isJsonPrimitive) value.asString else value.toString()
}

internal fun JsonObject.optLong(name: String, fallback: Long): Long {
    val value = get(name) ?: return fallback
    if (value.isJsonNull || !value.isJsonPrimitive) return fallback
    val primitive = value.asJsonPrimitive
    return when {
        primitive.isNumber -> runCatching { primitive.asLong }.getOrDefault(fallback)
        primitive.isString -> primitive.asString.toDoubleOrNull()?.toLong() ?: fallback
        else -> fallback
    }
}

internal fun JsonObject.optInt(name: String, fallback: Int = 0): Int {
    val value = get(name) ?: return fallback
    if (value.isJsonNull || !value.isJsonPrimitive) return fallback
    val primitive = value.asJsonPrimitive
    return when {
        primitive.isNumber -> runCatching { primitive.asInt }.getOrDefault(fallback)
        primitive.isString -> primitive.asString.toDoubleOrNull()?.toInt() ?: fallback
        else -> fallback
    }
}

internal fun JsonObject.optBoolean(name: String, fallback: Boolean): Boolean {
    val value = get(name) ?: return fallback
    if (value.isJsonNull || !value.isJsonPrimitive) return fallback
    val primitive = value.asJsonPrimitive
    return when {
        primitive.isBoolean -> primitive.asBoolean
        primitive.isString -> primitive.asString.equals("true", ignoreCase = true)
        else -> fallback
    }
}
