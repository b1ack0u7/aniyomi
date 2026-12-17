package eu.kanade.tachiyomi.data.coil

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class PublicCoverAuthorityTest {
    private val identity = PublicCoverAuthority.Identity("/public-edition", 7, setOf("observed-binding"))

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @Test
    fun `a projected favorite cannot authorize promotion while the public row is not favorite`() = runTest {
        val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(identity, false) }
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe true
    }

    @Test
    fun `a legitimate public favorite update is visible without replacing the observed identity`() = runTest {
        var favorite = false
        val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(identity, favorite) }
        authority.eligible() shouldBe false
        favorite = true
        authority.eligible() shouldBe true
        favorite = false
        authority.eligible() shouldBe false
    }

    @Test
    fun `public browse keeps ordinary cache permission without an enrolled local row`() = runTest {
        val authority = PublicCoverAuthority({ false }, allowMissingRowCache = true) { null }
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe true
    }

    @Test
    fun `a known local request cannot cache after its row or requested image no longer matches`() = runTest {
        val authority = PublicCoverAuthority({ false }) { null }
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
    }

    @Test
    fun `a private factory origin remains read only after privacy ends`() = runTest {
        var private = true
        var reads = 0
        val authority = PublicCoverAuthority({ private }) {
            reads++
            PublicCoverAuthority.Observation(identity, true)
        }
        private = false
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
        reads shouldBe 0
    }

    @Test
    fun `a replaced physical row cannot restore an older request by returning to its original identity`() = runTest {
        var current = identity
        val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(current, true) }
        authority.eligible() shouldBe true
        current = identity.copy(generation = 8)
        authority.eligible() shouldBe false
        current = identity
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
    }

    @Test
    fun `binding changes expire a request before cache promotion`() = runTest {
        var current = identity
        val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(current, true) }
        authority.eligible() shouldBe true
        current = identity.copy(bindings = setOf("replacement-binding"))
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
    }

    @Test
    fun `a privacy transition while the public row is loading rejects both cache writes`() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val authority = PublicCoverAuthority({ false }) {
            started.complete(Unit)
            resume.await()
            PublicCoverAuthority.Observation(identity, true)
        }
        val pending = async { authority.eligible() }
        started.await()
        ContentPrivacyBoundary.change {}
        resume.complete(Unit)
        pending.await() shouldBe false
        authority.diskWritesAllowed() shouldBe false
    }

    @Test
    fun `provider ABA cannot revive the old cache request`() = runTest {
        val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(identity, true) }
        authority.eligible() shouldBe true
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
    }
}
