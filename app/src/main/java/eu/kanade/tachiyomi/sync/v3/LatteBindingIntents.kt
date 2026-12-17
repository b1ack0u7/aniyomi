package eu.kanade.tachiyomi.sync.v3

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object LatteBindingIntents {
    fun beginOAuth(record: MutableMap<String, JsonElement>) {
        record.remove("bindingIntent")
    }

    fun select(
        pending: JsonObject?,
        fence: JsonObject,
        installationId: String,
        mode: String,
        expectedBindingVersion: Long,
        newRequestId: () -> String,
    ): JsonObject {
        if (
            pending != null &&
            pending["fence"] == fence &&
            pending["installationId"] == JsonPrimitive(installationId)
        ) {
            return pending
        }
        return buildJsonObject {
            put("requestId", newRequestId())
            put("fence", fence)
            put("installationId", installationId)
            put("mode", mode)
            put("expectedBindingVersion", expectedBindingVersion)
        }
    }
}
