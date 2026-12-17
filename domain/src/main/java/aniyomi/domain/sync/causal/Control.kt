package aniyomi.domain.sync.causal

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Separate, versioned control encoding. It never contains the retained original activity bytes. */
class PrivacyControlRequest private constructor(
    val accountId: String,
    val marker: StoredOperation,
    val barrier: StoredOperation,
) {
    val controlVersion: Int get() = 1
    val digest: String get() = sha256(bytes())
    val requestId: String get() = digest

    fun bytes(): ByteArray = controlEncode("aniyomi-sync/privacy-request", controlVersion) {
        text(accountId)
        blob(marker.bytes())
        blob(barrier.bytes())
    }

    companion object {
        fun create(accountId: String, marker: StoredOperation, barrier: StoredOperation): PrivacyControlRequest {
            controlToken(accountId)
            val operation = marker.operation
            val redacted = operation.payload as? RedactedActivity
                ?: throw IllegalArgumentException("Control requires a redacted activity")
            val clear = barrier.operation
            require(clear.payload is ClearHistory) { "Control requires a privacy barrier" }
            require(
                operation.collectionId == clear.collectionId &&
                    operation.stack == clear.stack &&
                    operation.dataEpoch == clear.dataEpoch,
            ) { "Control scope mismatch" }
            require(operation.origin != Origin.INCOGNITO && clear.origin != Origin.INCOGNITO)
            require(operation.operationId != clear.operationId && operation.dot != clear.dot)
            require(redacted.originalOperationId == operation.operationId && redacted.originalDot == operation.dot)
            require(redacted.validation != null && redacted.editionId != null && redacted.itemId != null)
            require(!redacted.invalidActivity) { "Cannot reconcile quarantined activity" }
            require(clear.operationId !in redacted.validation.observedBarriers) { "Barrier did not suppress activity" }
            require(redacted.importSourceId == null || clear.operationId !in operation.basis) {
                "Import may explicitly recover history through this barrier"
            }
            return PrivacyControlRequest(
                accountId,
                StoredOperation.decode(marker.bytes()),
                StoredOperation.decode(barrier.bytes()),
            )
        }

        fun decode(bytes: ByteArray): PrivacyControlRequest = controlDecode(bytes, "aniyomi-sync/privacy-request") {
            create(text(), StoredOperation.decode(blob()), StoredOperation.decode(blob()))
        }
    }
}

enum class PrivacyControlOutcome { CANCELLED, SUPPRESSED }

/** CANCELLED never claims a commit of the original payload; SUPPRESSED records an earlier commit. */
data class PrivacyControlReceipt(
    val requestDigest: String,
    val accountId: String,
    val authorityId: String,
    val outcome: PrivacyControlOutcome,
    val proof: String,
    val controlVersion: Int = 1,
) {
    init {
        require(controlVersion == 1)
        require(requestDigest.matches(CONTROL_DIGEST_REGEX))
        controlToken(accountId)
        controlToken(authorityId)
        require(proof.length <= 4096 && proof.all { it.code in 33..126 }) { "Invalid proof encoding" }
    }

    fun validateAgainst(request: PrivacyControlRequest) {
        require(request.digest == requestDigest && request.accountId == accountId) { "Wrong control receipt" }
    }

    fun signedBytes(): ByteArray = controlEncode("aniyomi-sync/privacy-receipt", controlVersion) {
        text(requestDigest)
        text(accountId)
        text(authorityId)
        text(outcome.name)
    }

    fun bytes(): ByteArray = controlEncode("aniyomi-sync/privacy-proof", controlVersion) {
        blob(signedBytes())
        text(proof)
    }

    companion object {
        fun decode(bytes: ByteArray): PrivacyControlReceipt = controlDecode(bytes, "aniyomi-sync/privacy-proof") {
            val unsigned = blob()
            val proof = text()
            controlDecode(unsigned, "aniyomi-sync/privacy-receipt") {
                PrivacyControlReceipt(text(), text(), text(), PrivacyControlOutcome.valueOf(text()), proof)
            }
        }
    }
}

/** A trusted adapter must check authority identity, authenticity and account membership. */
fun interface PrivacyReceiptVerifier {
    fun verify(request: PrivacyControlRequest, receipt: PrivacyControlReceipt): Boolean

    companion object {
        val Reject = PrivacyReceiptVerifier { _, _ -> false }
    }
}

/** Checks the barrier target using already validated alias state, without granting authentication. */
fun PrivacyControlRequest.validateSuppression(state: SyncState) {
    val marker = marker.operation.payload as RedactedActivity
    val scope = (barrier.operation.payload as ClearHistory).scope
    fun edition(id: String?) = id?.let { state.editionAliases[it] ?: it }
    fun item(id: String?) = id?.let { state.itemAliases[it] ?: it }
    require(scope.editionId == null || edition(scope.editionId) == edition(marker.editionId))
    require(scope.itemId == null || item(scope.itemId) == item(marker.itemId))
}

private val CONTROL_DIGEST_REGEX = Regex("[0-9a-f]{64}")
private val CONTROL_TOKEN_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

private fun controlToken(value: String) {
    require(value.matches(CONTROL_TOKEN_REGEX))
}

private class ControlWriter(private val output: DataOutputStream) {
    fun blob(bytes: ByteArray) {
        require(bytes.size <= 131072)
        output.writeInt(bytes.size)
        output.write(bytes)
    }
    fun text(value: String) = blob(value.toByteArray(Charsets.UTF_8))
}

private class ControlReader(private val input: DataInputStream) {
    fun blob(): ByteArray {
        val length = input.readInt()
        require(length in 0..131072 && length <= input.available()) { "Invalid control length" }
        return ByteArray(length).also(input::readFully)
    }
    fun text(): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(blob())).toString()
}

private fun controlEncode(label: String, version: Int, block: ControlWriter.() -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        val writer = ControlWriter(output)
        writer.text(label)
        output.writeInt(version)
        writer.block()
    }
    return bytes.toByteArray()
}

private fun <T> controlDecode(bytes: ByteArray, label: String, block: ControlReader.() -> T): T {
    require(bytes.size <= 262144) { "Control too large" }
    try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ControlReader(input)
            require(reader.text() == label && input.readInt() == 1) { "Unsupported privacy control" }
            val result = reader.block()
            require(input.available() == 0) { "Trailing control bytes" }
            return result
        }
    } catch (error: Exception) {
        throw IllegalArgumentException("Invalid privacy control", error)
    }
}
