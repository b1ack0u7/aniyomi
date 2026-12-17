package eu.kanade.domain.items

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncCommand
import aniyomi.domain.sync.causal.SyncScope

internal class ContentProjectionFixture(
    private val scope: SyncScope,
    private val stack: Stack,
    edition: EditionKey,
    item: ItemKey,
) {
    private val replica = SimulatedReplica(scope.collectionId, stack, scope.dataEpoch, scope.deviceId)
    val state get() = replica.state

    init {
        replica.author(DeclareEdition(edition, "Public title", "Fixture"))
        replica.author(DeclareItem(item, "Public item"))
    }

    fun commit(commands: List<SyncCommand>): List<StoredOperation> = commands.map { command ->
        replica.operations.firstOrNull { it.operation.operationId == command.operationId } ?: run {
            val context = replica.context()
            StoredOperation.create(
                Operation(
                    scope.collectionId,
                    stack,
                    scope.dataEpoch,
                    scope.deviceId,
                    context.getValue(scope.deviceId) + 1,
                    command.operationId,
                    command.payload,
                    context,
                    command.basis,
                ),
            ).also(replica::receive)
        }
    }
}
