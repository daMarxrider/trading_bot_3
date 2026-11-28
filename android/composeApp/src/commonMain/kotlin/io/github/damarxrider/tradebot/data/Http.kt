// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** GET [url] and parse the body as JSON; network errors, HTTP errors and bad JSON become [MarketDataException]. */
internal suspend fun HttpClient.getJson(source: String, url: Url): JsonElement {
    val response = try {
        get(url)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw MarketDataException("$source: ${e.message ?: e::class.simpleName}", e)
    }
    val text = response.bodyAsText()
    if (!response.status.isSuccess()) {
        throw MarketDataException("$source: HTTP ${response.status.value}${errorDetail(text)}")
    }
    return try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw MarketDataException("$source: unreadable response", e)
    }
}

/** The error message the APIs put in their JSON body (Binance `msg`, Yahoo `description`), if any. */
private fun errorDetail(body: String): String {
    val json = try {
        Json.parseToJsonElement(body)
    } catch (_: SerializationException) {
        return ""
    }
    val msg = json.obj?.str("msg")
        ?: json.obj?.get("chart")?.obj?.get("error")?.obj?.str("description")
        ?: json.obj?.get("finance")?.obj?.get("error")?.obj?.str("description")
    return if (msg.isNullOrBlank()) "" else " ($msg)"
}

internal val JsonElement.obj: JsonObject? get() = this as? JsonObject
internal val JsonElement.arr: JsonArray? get() = this as? JsonArray

internal fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A number that may arrive as a JSON number or, as Binance sends prices, a string; null for JSON null. */
internal fun JsonElement?.num(): Double? = when (this) {
    null, JsonNull -> null
    is JsonPrimitive -> doubleOrNull ?: content.toDoubleOrNull()
    else -> null
}

internal fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
