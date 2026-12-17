package mihon.domain.extensionstore.model

data class ExtensionStore(
    val indexUrl: String,
    val name: String,
    val badgeLabel: String,
    val signingKey: String,
    val contact: Contact,
    val isLegacy: Boolean,
    val extensionListUrl: String?,
    val iconUrl: String?,
) {
    data class Contact(
        val website: String,
        val discord: String?,
    )

    companion object {
        const val NO_SIGNING_KEY = "NO_SIGNING_KEY"
        private const val LEGACY_NO_FINGERPRINT_PREFIX = "NOFINGERPRINT"

        fun isPlaceholderSigningKey(signingKey: String): Boolean {
            val trimmed = signingKey.trim()
            return trimmed.isEmpty() ||
                trimmed.equals(NO_SIGNING_KEY, ignoreCase = true) ||
                trimmed.startsWith(LEGACY_NO_FINGERPRINT_PREFIX, ignoreCase = true)
        }

        fun normalizeSigningKey(signingKey: String): String = signingKey.trim().lowercase()

        fun signingKeysMatch(first: String, second: String): Boolean =
            normalizeSigningKey(first) == normalizeSigningKey(second)
    }
}

enum class ExtensionStoreInsertResult {
    Inserted,
    AlreadyExists,
    SigningKeyMismatch,
}

sealed interface CreateExtensionStoreResult {
    data class Success(val store: ExtensionStore) : CreateExtensionStoreResult
    data object InvalidUrl : CreateExtensionStoreResult
    data object StoreAlreadyExists : CreateExtensionStoreResult
    data object SigningKeyMismatch : CreateExtensionStoreResult
    data class Error(val cause: Throwable? = null) : CreateExtensionStoreResult
}
