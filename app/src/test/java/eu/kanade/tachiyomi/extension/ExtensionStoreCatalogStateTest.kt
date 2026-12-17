package eu.kanade.tachiyomi.extension

import io.kotest.matchers.shouldBe
import mihon.domain.extensionstore.model.ExtensionStore
import org.junit.jupiter.api.Test

class ExtensionStoreCatalogStateTest {

    private data class FakeAvailable(
        val pkgName: String,
        val signingKey: String,
        val versionCode: Long,
        val libVersion: Double = 1.6,
        val repoUrl: String,
    )

    private fun newState() = ExtensionStoreCatalogState<FakeAvailable>(
        pkgNameOf = FakeAvailable::pkgName,
        signingKeyOf = FakeAvailable::signingKey,
        versionCodeOf = FakeAvailable::versionCode,
        libVersionOf = FakeAvailable::libVersion,
        repoUrlOf = FakeAvailable::repoUrl,
        withRepoUrl = { item, url -> item.copy(repoUrl = url) },
    )

    private fun store(
        indexUrl: String,
        signingKey: String,
        website: String = "https://store.example",
        isLegacy: Boolean = false,
    ) = ExtensionStore(
        indexUrl = indexUrl,
        name = indexUrl,
        badgeLabel = "STR",
        signingKey = signingKey,
        contact = ExtensionStore.Contact(website = website, discord = null),
        isLegacy = isLegacy,
        extensionListUrl = null,
        iconUrl = null,
    )

    @Test
    fun `total 404 on first fetch never marks installed extensions obsolete`() {
        val state = newState()
        val storeA = store("https://a.example/repo.json", "key-a", isLegacy = true)

        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA),
                succeeded = emptyMap(),
                failed = listOf(storeA),
            ),
        )

        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe false
    }

    @Test
    fun `partial multi-store failure scopes obsolete status to succeeded store and preserves failed`() {
        val state = newState()
        val storeA = store("https://a.example/index.pb", "key-a")
        val storeB = store("https://b.example/index.pb", "key-b")
        val extA1 = FakeAvailable("ext.a1", "key-a", 1, repoUrl = storeA.indexUrl)

        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA, storeB),
                succeeded = mapOf(storeA.indexUrl to StoreListings(storeA, listOf(extA1))),
                failed = listOf(storeB),
            ),
        )

        // Present in succeeded Store A -> not obsolete
        state.computeIsObsolete(
            previousIsObsolete = true,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = state.findMatchingCandidate("ext.a1", setOf("key-a")) != null,
        ) shouldBe false

        // Missing from succeeded Store A (only store matching key-a) -> obsolete
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = state.findMatchingCandidate("ext.a2", setOf("key-a")) != null,
        ) shouldBe true

        // From failed Store B -> preserve previous (false)
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-b"),
            hasMatchingListing = false,
        ) shouldBe false

        // Unknown signer with any store failed -> preserve previous (false)
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-unknown"),
            hasMatchingListing = false,
        ) shouldBe false

        // Recovery: Store B succeeds with empty listing -> now both ext from B and unknown signer are obsolete
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA, storeB),
                succeeded = mapOf(
                    storeA.indexUrl to StoreListings(storeA, listOf(extA1)),
                    storeB.indexUrl to StoreListings(storeB, emptyList()),
                ),
                failed = emptyList(),
            ),
        )

        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-b"),
            hasMatchingListing = false,
        ) shouldBe true
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-unknown"),
            hasMatchingListing = false,
        ) shouldBe true
    }

    @Test
    fun `zero configured stores never marks extensions obsolete`() {
        val state = newState()
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = emptyList(),
                succeeded = emptyMap(),
                failed = emptyList(),
            ),
        )

        state.computeIsObsolete(
            previousIsObsolete = true,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe false
    }

    @Test
    fun `valid HTTP 200 empty list marks removed extension obsolete`() {
        val state = newState()
        val storeA = store("https://a.example/index.pb", "key-a")

        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA),
                succeeded = mapOf(storeA.indexUrl to StoreListings(storeA, emptyList())),
                failed = emptyList(),
            ),
        )

        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe true
    }

    @Test
    fun `cached listings and obsolete state survive subsequent network outage`() {
        val state = newState()
        val storeA = store("https://a.example/index.pb", "key-a")
        val extA1 = FakeAvailable("ext.a1", "key-a", 1, repoUrl = storeA.indexUrl)

        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA),
                succeeded = mapOf(storeA.indexUrl to StoreListings(storeA, listOf(extA1))),
                failed = emptyList(),
            ),
        )

        // Subsequent outage on Store A preserves cached extA1 and preserves previous obsolete state
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA),
                succeeded = emptyMap(),
                failed = listOf(storeA),
            ),
        )

        state.availableCandidates shouldBe listOf(extA1)
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = state.findMatchingCandidate("ext.a1", setOf("key-a")) != null,
        ) shouldBe false
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe false
        state.computeIsObsolete(
            previousIsObsolete = true,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe true
    }

    @Test
    fun `store deletion prunes cached listings immediately and does not resurrect on in-flight fetch`() {
        val state = newState()
        val storeA = store("https://a.example/index.pb", "key-a")
        val storeB = store("https://b.example/index.pb", "key-b")
        val extA = FakeAvailable("ext.a", "key-a", 1, repoUrl = storeA.indexUrl)
        val extB = FakeAvailable("ext.b", "key-b", 1, repoUrl = storeB.indexUrl)

        state.onStoresChanged(listOf(storeA, storeB))
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA, storeB),
                succeeded = mapOf(
                    storeA.indexUrl to StoreListings(storeA, listOf(extA)),
                    storeB.indexUrl to StoreListings(storeB, listOf(extB)),
                ),
                failed = emptyList(),
            ),
        )
        state.availableCandidates.map { it.pkgName }.toSet() shouldBe setOf("ext.a", "ext.b")

        // Delete store B
        state.onStoresChanged(listOf(storeA))
        state.availableCandidates shouldBe listOf(extA)

        // Stale in-flight fetch containing Store B must not resurrect Store B when currentStores = [storeA]
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(storeA, storeB),
                succeeded = mapOf(
                    storeA.indexUrl to StoreListings(storeA, listOf(extA)),
                    storeB.indexUrl to StoreListings(storeB, listOf(extB)),
                ),
                failed = emptyList(),
            ),
            currentStores = listOf(storeA),
        )
        state.availableCandidates shouldBe listOf(extA)

        // Deleting last store clears listings and marks nothing obsolete
        state.onStoresChanged(emptyList())
        state.availableCandidates shouldBe emptyList()
        state.computeIsObsolete(
            previousIsObsolete = true,
            signatureHashes = setOf("key-a"),
            hasMatchingListing = false,
        ) shouldBe false
    }

    @Test
    fun `auto-migration swap carries forward cached listings and verified status without transient obsolete`() {
        val state = newState()
        val legacyStore = store("https://keiyoushi.example/repo.json", "KEY-KEIYOUSHI", isLegacy = true)
        val v2Store = store("https://keiyoushi.example/index.pb", "key-keiyoushi", isLegacy = false)
        val ext = FakeAvailable("ext.keiyoushi", "KEY-KEIYOUSHI", 5, repoUrl = legacyStore.indexUrl)

        state.onStoresChanged(listOf(legacyStore))
        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(legacyStore),
                succeeded = mapOf(legacyStore.indexUrl to StoreListings(legacyStore, listOf(ext))),
                failed = emptyList(),
            ),
        )

        // Swap repo.json -> index.pb (same signing key, case-insensitive)
        state.onStoresChanged(listOf(v2Store))

        val carried = state.findMatchingCandidate("ext.keiyoushi", setOf("key-keiyoushi"))
        carried?.repoUrl shouldBe v2Store.indexUrl
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-keiyoushi"),
            hasMatchingListing = carried != null,
        ) shouldBe false
        // Removed extension stays evaluable because verified status carried over
        state.computeIsObsolete(
            previousIsObsolete = false,
            signatureHashes = setOf("key-keiyoushi"),
            hasMatchingListing = false,
        ) shouldBe true
    }

    @Test
    fun `deduplicates by pkgName and signingKey keeping highest versionCode and libVersion`() {
        val state = newState()
        val primary = store("https://primary.example/index.pb", "key-a")
        val mirror = store("https://mirror.example/index.pb", "KEY-A")
        val other = store("https://other.example/index.pb", "key-b")

        val older = FakeAvailable("ext.shared", "key-a", versionCode = 3, libVersion = 1.4, repoUrl = primary.indexUrl)
        val newerSameLib = FakeAvailable(
            pkgName = "ext.shared",
            signingKey = "KEY-A",
            versionCode = 5,
            libVersion = 1.4,
            repoUrl = mirror.indexUrl,
        )
        val newerHigherLib = FakeAvailable(
            pkgName = "ext.shared",
            signingKey = "key-a",
            versionCode = 5,
            libVersion = 1.6,
            repoUrl = primary.indexUrl,
        )
        val otherSigner = FakeAvailable(
            pkgName = "ext.shared",
            signingKey = "key-b",
            versionCode = 9,
            libVersion = 1.6,
            repoUrl = other.indexUrl,
        )

        state.applyFetchResult(
            ExtensionFetchResult(
                configuredStores = listOf(primary, mirror, other),
                succeeded = mapOf(
                    primary.indexUrl to StoreListings(primary, listOf(older, newerHigherLib)),
                    mirror.indexUrl to StoreListings(mirror, listOf(newerSameLib)),
                    other.indexUrl to StoreListings(other, listOf(otherSigner)),
                ),
                failed = emptyList(),
            ),
        )

        state.availableCandidates.toSet() shouldBe setOf(newerHigherLib, otherSigner)
    }

    @Test
    fun `updateExists enforces matching signing key case-insensitively`() {
        hasSignedExtensionUpdate(
            installedVersionCode = 1,
            installedSignatureHashes = setOf("abcdef"),
            availableVersionCode = 2,
            availableSigningKey = "ABCDEF",
        ) shouldBe true

        hasSignedExtensionUpdate(
            installedVersionCode = 1,
            installedSignatureHashes = setOf("abcdef"),
            availableVersionCode = 99,
            availableSigningKey = "different-key",
        ) shouldBe false

        hasSignedExtensionUpdate(
            installedVersionCode = 1,
            installedSignatureHashes = setOf("abcdef"),
            availableVersionCode = 99,
            availableSigningKey = "",
        ) shouldBe false

        hasSignedExtensionUpdate(
            installedVersionCode = 5,
            installedSignatureHashes = setOf("abcdef"),
            availableVersionCode = 5,
            availableSigningKey = "abcdef",
        ) shouldBe false
    }
}
