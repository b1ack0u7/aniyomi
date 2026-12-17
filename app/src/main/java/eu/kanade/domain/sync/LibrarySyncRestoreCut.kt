package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.serialization.Serializable

@Serializable
internal data class LibrarySyncRestoreCut(
    val accountId: String,
    val collectionId: String,
    val stacks: Map<Stack, WriterCut>,
) {
    @Serializable
    data class WriterCut(val epoch: String, val writer: String, val sequence: Long) {
        fun matches(scope: SyncScope) = epoch == scope.dataEpoch && writer == scope.deviceId
    }
}

internal class RestorePublicationInvalidated : IllegalStateException()
