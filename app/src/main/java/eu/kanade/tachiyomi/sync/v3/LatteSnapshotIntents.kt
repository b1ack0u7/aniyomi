package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.v3.ServerScope
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class LatteSnapshotIntents {
    private val requests = ConcurrentHashMap<String, String>()

    fun request(scope: ServerScope, cutRevision: Long): String = requests.computeIfAbsent(key(scope, cutRevision)) {
        UUID.randomUUID().toString()
    }

    fun failed(scope: ServerScope, cutRevision: Long, requestId: String) {
        requests.remove(key(scope, cutRevision), requestId)
    }

    private fun key(scope: ServerScope, cutRevision: Long): String {
        require(cutRevision >= 0)
        return listOf(
            scope.environment, scope.recoveryGeneration, scope.scopeId, scope.epoch, scope.privacyGeneration,
            scope.collectionId, scope.dataEpoch, scope.stack, cutRevision,
        ).joinToString("\u0000")
    }
}
