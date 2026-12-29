package com.field360.traker.sync.internal

import com.field360.traker.sync.AuthExpiredPolicy
import com.field360.traker.sync.SyncConfig
import com.field360.traker.sync.SyncTimeouts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The plaintext half of the cold-process config store (SYNC-MODULE.md §3.2b).
 *
 * Hand-written over a `JsonObject` rather than `@Serializable` on [SyncConfig], for two
 * reasons that are the same reason: `extraParams` is `Map<String, Any>`, which no generated
 * serializer can describe, and a blob written by a newer SDK must decode on an older one
 * with its unknown keys dropped rather than the whole config refused (EC-124). A schema the
 * code owns can promise both; a generated one promises neither.
 *
 * Numbers in `extraParams` come back as `Long` or `Double` — the wire cannot tell an `Int`
 * from a `Long`, and the only consumer re-encodes through [jsonParamOrNull], where the two
 * produce the same JSON.
 *
 * Never throws: [decode] answers `null` for anything it cannot read, because its caller is a
 * worker in a background process nobody is watching.
 */
internal object SyncConfigCodec {

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(config: SyncConfig): String? = runCatching {
        buildJsonObject {
            put(KEY_VERSION, VERSION)
            put(KEY_URL, config.url)
            put(KEY_METHOD, config.method)
            put(KEY_HEADERS, JsonObject(config.headers.mapValues { JsonPrimitive(it.value) }))
            put(KEY_AUTO_SYNC, config.autoSync)
            put(KEY_BATCH_SIZE, config.batchSize)
            put(KEY_UNMETERED, config.requiresUnmeteredNetwork)
            put(KEY_GZIP, config.gzipRequestBody)
            put(KEY_CLEARTEXT, config.allowCleartext)
            put(
                KEY_TIMEOUTS,
                buildJsonObject {
                    put(KEY_CONNECT_MS, config.timeouts.connectMs)
                    put(KEY_READ_MS, config.timeouts.readMs)
                    put(KEY_WRITE_MS, config.timeouts.writeMs)
                },
            )
            put(KEY_EXTRA_PARAMS, jsonParamOrNull(config.extraParams) ?: JsonObject(emptyMap()))
            put(KEY_POINT_SESSION_ID, config.includePointSessionId)
            put(KEY_SYNC_LOGS, config.syncLogs)
            put(KEY_PERSIST, config.persistConfig)
            put(KEY_ON_AUTH_EXPIRED, config.onAuthExpired.name)
        }.toString()
    }.getOrNull()

    fun decode(plain: String): SyncConfig? = runCatching {
        val root = json.parseToJsonElement(plain) as? JsonObject ?: return@runCatching null
        // The one required field. Anything else missing takes the constructor default,
        // which is what a blob from an older SDK — one that did not know the key — means.
        val url = root.string(KEY_URL) ?: return@runCatching null
        val timeouts = root[KEY_TIMEOUTS] as? JsonObject
        val defaults = SyncConfig(url = url)

        SyncConfig(
            url = url,
            method = root.string(KEY_METHOD) ?: defaults.method,
            headers = (root[KEY_HEADERS] as? JsonObject)
                ?.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.contentIfString()?.let { name to it } }
                ?.toMap()
                ?: defaults.headers,
            autoSync = root.bool(KEY_AUTO_SYNC) ?: defaults.autoSync,
            batchSize = root.int(KEY_BATCH_SIZE) ?: defaults.batchSize,
            requiresUnmeteredNetwork = root.bool(KEY_UNMETERED) ?: defaults.requiresUnmeteredNetwork,
            gzipRequestBody = root.bool(KEY_GZIP) ?: defaults.gzipRequestBody,
            allowCleartext = root.bool(KEY_CLEARTEXT) ?: defaults.allowCleartext,
            timeouts = SyncTimeouts(
                connectMs = timeouts?.long(KEY_CONNECT_MS) ?: defaults.timeouts.connectMs,
                readMs = timeouts?.long(KEY_READ_MS) ?: defaults.timeouts.readMs,
                writeMs = timeouts?.long(KEY_WRITE_MS) ?: defaults.timeouts.writeMs,
            ),
            extraParams = (root[KEY_EXTRA_PARAMS] as? JsonObject)?.toParamMap() ?: defaults.extraParams,
            includePointSessionId = root.bool(KEY_POINT_SESSION_ID) ?: defaults.includePointSessionId,
            syncLogs = root.bool(KEY_SYNC_LOGS) ?: defaults.syncLogs,
            persistConfig = root.bool(KEY_PERSIST) ?: defaults.persistConfig,
            onAuthExpired = root.string(KEY_ON_AUTH_EXPIRED)
                ?.let { name -> AuthExpiredPolicy.entries.firstOrNull { it.name == name } }
                ?: defaults.onAuthExpired,
        )
    }.getOrNull()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentIfString()
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private fun JsonPrimitive.contentIfString(): String? = if (isString) content else null

    private fun JsonObject.toParamMap(): Map<String, Any> =
        entries.mapNotNull { (key, value) -> value.toParam()?.let { key to it } }.toMap()

    private fun JsonElement.toParam(): Any? = when (this) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            isString -> content
            else -> booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
        }
        is JsonArray -> mapNotNull { it.toParam() }
        is JsonObject -> toParamMap()
    }

    private const val VERSION = 1
    private const val KEY_VERSION = "v"
    private const val KEY_URL = "url"
    private const val KEY_METHOD = "method"
    private const val KEY_HEADERS = "headers"
    private const val KEY_AUTO_SYNC = "autoSync"
    private const val KEY_BATCH_SIZE = "batchSize"
    private const val KEY_UNMETERED = "requiresUnmeteredNetwork"
    private const val KEY_GZIP = "gzipRequestBody"
    private const val KEY_CLEARTEXT = "allowCleartext"
    private const val KEY_TIMEOUTS = "timeouts"
    private const val KEY_CONNECT_MS = "connectMs"
    private const val KEY_READ_MS = "readMs"
    private const val KEY_WRITE_MS = "writeMs"
    private const val KEY_EXTRA_PARAMS = "extraParams"
    private const val KEY_POINT_SESSION_ID = "includePointSessionId"
    private const val KEY_SYNC_LOGS = "syncLogs"
    private const val KEY_PERSIST = "persistConfig"
    private const val KEY_ON_AUTH_EXPIRED = "onAuthExpired"
}
