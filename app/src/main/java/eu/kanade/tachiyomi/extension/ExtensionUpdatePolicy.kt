package eu.kanade.tachiyomi.extension

internal object ExtensionUpdatePolicy {
    fun <T> select(
        candidates: List<T>,
        installedSignatures: Set<String>?,
        signingKey: (T) -> String,
        versionCode: (T) -> Long,
        libVersion: (T) -> Double,
        artifactHash: (T) -> String? = { null },
    ): T? {
        val disputed = candidates.filter { artifactHash(it) != null }
            .groupBy { versionCode(it) to signingKey(it) }
            .filterValues { versions -> versions.map(artifactHash).distinct().size > 1 }.keys
        val ambiguousCloudSigner = installedSignatures == null &&
            candidates.filter { artifactHash(it) != null }.map(signingKey).distinct().size > 1
        val eligible = candidates
            .filter { installedSignatures == null || signingKey(it) in installedSignatures }
            .filter { !ambiguousCloudSigner || artifactHash(it) == null }
        val highestVersion = eligible.maxOfOrNull(versionCode)
        if (eligible.any { versionCode(it) == highestVersion && (versionCode(it) to signingKey(it)) in disputed }) {
            return null
        }
        return eligible.filter { (versionCode(it) to signingKey(it)) !in disputed }
            .maxWithOrNull(compareBy(versionCode).thenBy(libVersion).thenBy { artifactHash(it) != null })
    }

    fun matchesDownloadedApk(
        actualPackageName: String,
        actualVersionCode: Long,
        actualSignatures: Set<String>,
        expectedPackageName: String,
        expectedVersionCode: Long,
        repositorySigningKey: String,
        actualSha256: String? = null,
        expectedSha256: String? = null,
    ): Boolean = repositorySigningKey.isNotBlank() &&
        actualPackageName == expectedPackageName &&
        actualVersionCode == expectedVersionCode &&
        repositorySigningKey in actualSignatures &&
        (expectedSha256 == null || actualSha256 == expectedSha256)
}
