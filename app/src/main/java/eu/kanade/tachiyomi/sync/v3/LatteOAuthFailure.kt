package eu.kanade.tachiyomi.sync.v3

internal fun latteOAuthFailure(status: Int, error: String?): String = when {
    latteOAuthFailureRetryable(status) -> "connection-temporarily-unavailable"
    error == "invalid_grant" -> "unauthenticated"
    else -> "oauth-configuration-error"
}

internal fun latteOAuthFailureRetryable(status: Int): Boolean =
    status == 408 || status == 429 || status in 500..599
