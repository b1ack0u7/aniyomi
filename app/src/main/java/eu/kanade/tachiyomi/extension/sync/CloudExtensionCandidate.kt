package eu.kanade.tachiyomi.extension.sync

import aniyomi.domain.sync.causal.Stack

data class CloudExtensionCandidate(
    val artifactId: String,
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val name: String,
    val libVersion: Double,
    val lang: String,
    val isNsfw: Boolean,
    val stacks: Set<Stack>,
    val signatureHashes: Set<String>,
    val sha256: String,
    val size: Long,
    val permissionGeneration: String,
    val minSdk: Int = 26,
    val abis: Set<String> = emptySet(),
    val sources: List<CloudExtensionSource> = emptyList(),
    val isTorrent: Boolean = false,
    val libVersions: Map<Stack, Double> = emptyMap(),
) {
    fun libVersionFor(stack: Stack): Double = libVersions[stack] ?: libVersion
}

data class CloudExtensionSource(val id: Long, val name: String, val lang: String, val baseUrl: String)
