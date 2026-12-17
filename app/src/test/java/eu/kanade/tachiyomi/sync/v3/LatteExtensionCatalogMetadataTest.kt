package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.CloudExtensionSource
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test

class LatteExtensionCatalogMetadataTest {
    private val candidate = CloudExtensionCandidate(
        artifactId = "a".repeat(64),
        packageName = "example.extension",
        versionCode = 4_294_967_300L,
        versionName = "1.6.20",
        name = "Example",
        libVersion = 1.6,
        libVersions = mapOf(Stack.MANGA to 1.6, Stack.ANIME to 12.0),
        lang = "all",
        isNsfw = true,
        isTorrent = true,
        stacks = setOf(Stack.ANIME, Stack.MANGA),
        signatureHashes = setOf("b".repeat(64)),
        sha256 = "a".repeat(64),
        size = 70_001,
        permissionGeneration = "permission-original",
        minSdk = 26,
        abis = setOf("x86_64"),
        sources = listOf(CloudExtensionSource(Long.MIN_VALUE, "Example", "es", "https://example.test")),
    )

    @Test
    fun `wire preserves long versions signed source IDs and torrent classification`() {
        candidate.metadata().candidate(candidate.permissionGeneration) shouldBe candidate
    }

    @Test
    fun `permission comes from fenced response rather than portable metadata`() {
        val encoded = candidate.metadata()
        ("permissionGeneration" in encoded) shouldBe false
        encoded.candidate("permission-new") shouldBe candidate.copy(permissionGeneration = "permission-new")
    }

    @Test
    fun `metadata without optional torrent field remains readable`() {
        JsonObject(candidate.metadata() - "isTorrent").candidate("generation").isTorrent shouldBe false
    }
}
