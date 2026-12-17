package eu.kanade.tachiyomi.extension

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File

class ExtensionSyncRegistryTest {
    private fun candidate() = CloudExtensionCandidate(
        artifactId = "artifact",
        packageName = "fixture.extension",
        versionCode = 12,
        versionName = "12.1",
        name = "Fixture",
        libVersion = 12.0,
        lang = "en",
        isNsfw = false,
        stacks = setOf(Stack.ANIME),
        signatureHashes = setOf("signer"),
        sha256 = "hash",
        size = 1,
        permissionGeneration = "generation",
    )

    @AfterEach
    fun clearRegistry() {
        ExtensionSyncRegistry.clear()
    }

    @Test
    fun `same artifact in a new session cannot reuse the previous install authority`() {
        val item = candidate()
        ExtensionSyncRegistry.replace(listOf(item)) { error("No download expected") }
        val old = ExtensionSyncRegistry.token(item)
        ExtensionSyncRegistry.clear()
        ExtensionSyncRegistry.replace(listOf(item)) { error("No download expected") }

        ExtensionSyncRegistry.isCurrent(item) shouldBe true
        ExtensionSyncRegistry.isCurrent(item, old) shouldBe false
    }

    @Test
    fun `a permission change invalidates the candidate even when its artifact is unchanged`() {
        val item = candidate()
        ExtensionSyncRegistry.replace(listOf(item)) { error("No download expected") }
        val token = ExtensionSyncRegistry.token(item)
        ExtensionSyncRegistry.replace(listOf(item.copy(permissionGeneration = "new"))) { error("No download expected") }

        ExtensionSyncRegistry.isCurrent(item, token) shouldBe false
    }

    @Test
    fun `download crossing account change is rejected and removes its temporary file`() = runTest {
        supervisorScope {
            val item = candidate()
            val file = File.createTempFile("extension-session-test-", ".apk")
            val released = CompletableDeferred<Unit>()
            try {
                ExtensionSyncRegistry.replace(listOf(item)) {
                    released.await()
                    file
                }
                val download = async(start = CoroutineStart.UNDISPATCHED) { ExtensionSyncRegistry.download(item) }
                ExtensionSyncRegistry.clear()
                ExtensionSyncRegistry.replace(listOf(item)) { error("New session must not serve old request") }
                released.complete(Unit)

                (runCatching { download.await() }.exceptionOrNull() is IllegalStateException) shouldBe true
                file.exists() shouldBe false
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `one binary can advertise different extension APIs for anime and manga`() {
        val item = candidate().copy(
            stacks = setOf(Stack.ANIME, Stack.MANGA),
            libVersions = mapOf(Stack.ANIME to 12.0, Stack.MANGA to 1.6),
        )
        item.libVersionFor(Stack.ANIME) shouldBe 12.0
        item.libVersionFor(Stack.MANGA) shouldBe 1.6
    }
}
