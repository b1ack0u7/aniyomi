package aniyomi.domain.sync.causal

import kotlinx.serialization.Serializable

@Serializable
enum class SnapshotPhase { CAPTURED, BUILDING, VERIFIED, REVIEW, ACTIVE, INVALID }

@Serializable
data class SnapshotManifest(
    val snapshotId: String,
    val collectionId: String,
    val dataEpoch: String,
    val stack: Stack,
    val head: Map<String, Long>,
    val operationCount: Int,
    val byteCount: Int,
    val chunkHashes: List<String>,
    val barrierIds: Set<String>,
    val createdAt: Long,
    val expiresAt: Long,
    val version: Int = 1,
    val capabilities: Set<String> = setOf("event-log-v1", "privacy-controls-v1"),
)

data class SnapshotArtifact(val manifest: ByteArray, val chunks: List<ByteArray>)

data class SnapshotAdmission(val authorityId: String, val proof: String)

/** The adapter authenticates the authority and its authorization for this collection and epoch. */
fun interface SnapshotAdmissionVerifier {
    fun verify(manifest: SnapshotManifest, manifestHash: String, admission: SnapshotAdmission): Boolean

    companion object {
        val Reject = SnapshotAdmissionVerifier { _, _, _ -> false }
    }
}

data class SnapshotJob(
    val snapshotId: String,
    val scope: SyncScope,
    val stack: Stack,
    val head: Map<String, Long>,
    val phase: SnapshotPhase,
    val chunkCount: Int,
    val verifiedChunks: Int,
    val generation: Long,
    val digest: String,
    val activationCheckpoint: Map<String, Long>? = null,
    val requiresIncorporation: Boolean = false,
)

data class SnapshotPreview(
    val job: SnapshotJob,
    val checkpoints: Map<String, Long>,
    val reviewToken: String,
    val conflictIds: Set<String>,
    val pendingOperationIds: Set<String>,
)
