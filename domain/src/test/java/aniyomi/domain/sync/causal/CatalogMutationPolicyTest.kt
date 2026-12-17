package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class CatalogMutationPolicyTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `legacy catalog retains configured automation and personal inheritance`() {
        val policy = CatalogMutationPolicy.capture()
        policy.permitsAutomaticDownloads shouldBe true
        policy.permitsLegacyPersonalInheritance shouldBe true
        policy.requireStableCatalog(removingItems = true)
    }

    @Test
    fun `installed integration permits local catalog retirement without automatic personal effects`() {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        val policy = CatalogMutationPolicy.capture()
        policy.permitsAutomaticDownloads shouldBe false
        policy.permitsLegacyPersonalInheritance shouldBe false
        policy.requireStableCatalog(removingItems = false)
        policy.requireStableCatalog(removingItems = true)
    }

    @Test
    fun `metadata may continue under a stable installed integration without personal effects`() {
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> error("Catalog must not resolve personal targets") }
        val policy = CatalogMutationPolicy.capture()
        policy.requireStableCatalog(removingItems = false)
        policy.permitsAutomaticDownloads shouldBe false
    }

    @Test
    fun `a provider installed while a source request is suspended invalidates its automation`() {
        val policy = CatalogMutationPolicy.capture()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        policy.permitsAutomaticDownloads shouldBe false
        runCatching { policy.requireStableCatalog(removingItems = false) }.isFailure shouldBe true
    }

    @Test
    fun `provider removal cannot reenable a decision captured before an intervening integration`() {
        val policy = CatalogMutationPolicy.capture()
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        policy.permitsAutomaticDownloads shouldBe false
        runCatching { policy.requireStableCatalog(removingItems = false) }.isFailure shouldBe true
    }
}
