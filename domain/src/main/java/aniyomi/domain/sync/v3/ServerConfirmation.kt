package aniyomi.domain.sync.v3

import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncScope
import java.net.URI
import java.security.MessageDigest

/** A fence for one authenticated HTTPS admission. These capabilities are never backup payloads. */
class AuthenticatedServerChannel(
    origin: String,
    val environment: String,
    val recoveryGeneration: String,
    val accountId: String,
    private val current: () -> Boolean,
) {
    init {
        val uri = URI(origin)
        require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null)
        require(uri.rawQuery == null && uri.rawFragment == null && uri.rawPath.orEmpty() in setOf("", "/"))
        listOf(environment, recoveryGeneration, accountId).forEach(::requireToken)
    }

    fun checkCurrent() = check(current()) { "The authenticated server admission expired" }

    fun accept(
        scope: ServerScope,
        expectedScope: ServerScope,
        operation: StoredOperation,
        operationId: String,
        writer: String,
        sequence: Long,
        operationHash: String,
        revision: Long,
        commitId: String,
    ): ServerConfirmation {
        validate(scope, expectedScope)
        require(revision > 0)
        requireToken(commitId)
        val op = operation.operation
        require(scope.matches(op.collectionId, op.dataEpoch, op.stack))
        require(op.operationId == operationId && op.deviceId == writer && op.sequence == sequence)
        require(((op.payload as? RedactedActivity)?.originalHash ?: operation.hash) == operationHash)
        return ServerConfirmation(this, scope, operationId, writer, sequence, operationHash, revision, commitId)
    }

    fun acceptPrivacy(
        scope: ServerScope,
        expectedScope: ServerScope,
        request: PrivacyControlRequest,
        requestDigest: String,
        outcome: PrivacyControlOutcome,
        commitId: String,
    ): ServerPrivacyConfirmation {
        validate(scope, expectedScope)
        requireToken(commitId)
        require(request.accountId == accountId && request.digest == requestDigest)
        val marker = request.marker.operation
        require(scope.matches(marker.collectionId, marker.dataEpoch, marker.stack))
        return ServerPrivacyConfirmation(this, scope, requestDigest, outcome, commitId)
    }

    fun acceptSnapshot(
        scope: ServerScope,
        snapshotId: String,
        manifestHash: String,
        cutRevision: Long,
        eventIds: Set<String>,
        controlDigests: Set<String>,
        operations: List<StoredOperation>,
    ): ServerSnapshotConfirmation {
        validate(scope, scope)
        requireToken(snapshotId)
        require(manifestHash.matches(MANIFEST_HASH_REGEX) && cutRevision >= 0)
        require(eventIds.size.toLong() == cutRevision)
        return ServerSnapshotConfirmation(
            this,
            scope,
            snapshotId,
            manifestHash,
            cutRevision,
            eventIds.toSet(),
            controlDigests.toSet(),
            operations.associate { it.operation.operationId to it.hash }.also { require(it.size == operations.size) },
        )
    }

    private fun validate(scope: ServerScope, expectedScope: ServerScope) {
        checkCurrent()
        require(scope == expectedScope) { "Server response scope changed" }
        require(scope.environment == environment && scope.recoveryGeneration == recoveryGeneration) {
            "Recovery requires reviewed reincorporation"
        }
    }
}

data class ServerScope(
    val environment: String,
    val recoveryGeneration: String,
    val scopeId: String,
    val epoch: String,
    val stack: Stack,
    val privacyGeneration: Long,
    val collectionId: String = scopeId,
    val dataEpoch: String = epoch,
) {
    init {
        listOf(environment, recoveryGeneration, scopeId, epoch, collectionId, dataEpoch).forEach(::requireToken)
        require(privacyGeneration >= 0)
    }

    fun matches(collection: String, dataEpoch: String, operationStack: Stack): Boolean =
        collectionId == collection && this.dataEpoch == dataEpoch && stack == operationStack

    fun requireMatches(local: SyncScope, operationStack: Stack) {
        require(matches(local.collectionId, local.dataEpoch, operationStack)) { "Wrong server scope" }
    }

    val namespace: String get() = "latte-v3-" + hashFields(environment, recoveryGeneration, scopeId)
}

class ServerConfirmation internal constructor(
    private val channel: AuthenticatedServerChannel,
    val scope: ServerScope,
    val operationId: String,
    val writer: String,
    val sequence: Long,
    val operationHash: String,
    val revision: Long,
    val commitId: String,
) {
    fun validate(operation: StoredOperation) {
        channel.checkCurrent()
        val op = operation.operation
        require(scope.matches(op.collectionId, op.dataEpoch, op.stack))
        require(op.operationId == operationId && op.deviceId == writer && op.sequence == sequence)
        require(((op.payload as? RedactedActivity)?.originalHash ?: operation.hash) == operationHash)
    }

    /** Stable storage witness, not a transferable authority proof. */
    fun storageWitness(): ByteArray = listOf(
        "latte-server-confirmation/v3", scope.environment, scope.recoveryGeneration, scope.scopeId,
        scope.epoch, scope.stack.name, operationId, writer, sequence.toString(), operationHash,
        revision.toString(), commitId,
    ).joinToString("\n").encodeToByteArray()
}

class ServerPrivacyConfirmation internal constructor(
    private val channel: AuthenticatedServerChannel,
    val scope: ServerScope,
    val requestDigest: String,
    val outcome: PrivacyControlOutcome,
    val commitId: String,
) {
    val accountId: String get() = channel.accountId

    fun validate(request: PrivacyControlRequest) {
        channel.checkCurrent()
        require(request.accountId == accountId && request.digest == requestDigest)
        val marker = request.marker.operation
        require(scope.matches(marker.collectionId, marker.dataEpoch, marker.stack))
    }

    fun storageReceipt(request: PrivacyControlRequest): PrivacyControlReceipt {
        validate(request)
        return PrivacyControlReceipt(request.digest, accountId, "trusted-server-v3", outcome, storageWitness())
    }

    fun storageWitness(): String = hashFields(
        "latte-server-privacy/v3", scope.environment, scope.recoveryGeneration, scope.scopeId,
        scope.epoch, scope.stack.name, requestDigest, outcome.name, commitId,
    )
}

private val MANIFEST_HASH_REGEX = Regex("[0-9a-f]{64}")
private val SERVER_TOKEN_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

private fun requireToken(value: String) = require(value.matches(SERVER_TOKEN_REGEX))

private fun hashFields(vararg fields: String): String = MessageDigest.getInstance("SHA-256")
    .digest(fields.joinToString("\u0000").encodeToByteArray()).joinToString("") { "%02x".format(it) }

class ServerSnapshotConfirmation internal constructor(
    private val channel: AuthenticatedServerChannel,
    val scope: ServerScope,
    private val snapshotId: String,
    private val manifestHash: String,
    private val cutRevision: Long,
    private val eventIds: Set<String>,
    private val controlDigests: Set<String>,
    private val operationHashes: Map<String, String>,
) {
    fun validate(local: SyncScope, stack: Stack, cut: aniyomi.domain.sync.causal.SyncDeliveryCut) {
        channel.checkCurrent()
        scope.requireMatches(local, stack)
        require(cut.snapshotId == snapshotId && cut.manifestHash == manifestHash)
        require(cut.baseline == cutRevision && eventIds.size.toLong() == cutRevision)
        require(cut.snapshotControls.map { it.request.digest }.toSet() == controlDigests)
        require(
            cut.snapshotControls.all { privacy ->
                val proof = requireNotNull(privacy.serverConfirmation)
                proof.scope.copy(privacyGeneration = scope.privacyGeneration) == scope &&
                    proof.accountId == channel.accountId
            },
        )
        require(cut.snapshot.associate { it.operation.operationId to it.hash } == operationHashes) {
            "Authenticated snapshot bytes changed"
        }
        val technical = cut.snapshotControls.flatMap { listOf(it.request.marker, it.request.barrier) }
            .mapTo(mutableSetOf()) { it.operation.operationId }
        val snapshotIds = cut.snapshot.map { it.operation.operationId }
        require(snapshotIds.size == snapshotIds.toSet().size)
        require(snapshotIds.toSet() == eventIds + technical)
    }
}
