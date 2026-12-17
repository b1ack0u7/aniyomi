package aniyomi.data.sync.causal

import java.security.MessageDigest

internal data class EventFingerprintRow(
    val operationId: String,
    val originalHash: String,
    val status: String,
    val projectionToHash: ByteArray?,
)

internal fun eventFingerprint(rows: List<EventFingerprintRow>): String = rows.sortedBy { it.operationId }.joinToString {
    val hash = it.projectionToHash?.let(::projectionHash) ?: it.originalHash
    "$hash:${it.status}"
}

private fun projectionHash(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val digits = "0123456789abcdef"
    val result = CharArray(digest.size * 2)
    digest.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        result[index * 2] = digits[value ushr 4]
        result[index * 2 + 1] = digits[value and 15]
    }
    return String(result)
}
