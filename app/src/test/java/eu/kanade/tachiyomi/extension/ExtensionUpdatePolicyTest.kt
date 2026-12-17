package eu.kanade.tachiyomi.extension

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ExtensionUpdatePolicyTest {
    private data class Candidate(
        val signingKey: String,
        val versionCode: Long,
        val libVersion: Double = 1.4,
        val hash: String? = null,
    )

    private fun select(
        candidates: List<Candidate>,
        signatures: Set<String>?,
    ): Candidate? = ExtensionUpdatePolicy.select(
        candidates,
        signatures,
        Candidate::signingKey,
        Candidate::versionCode,
        Candidate::libVersion,
        Candidate::hash,
    )

    @Test
    fun `highest version from a different signing key cannot replace an installed extension`() {
        val compatible = Candidate("trusted", 2)
        select(listOf(Candidate("other", 99), compatible), setOf("trusted")) shouldBe compatible
    }

    @Test
    fun `highest compatible repository wins regardless of repository order`() {
        val expected = Candidate("trusted", 3)
        for (candidates in listOf(
            listOf(Candidate("trusted", 2), expected, Candidate("other", 99)),
            listOf(Candidate("other", 99), expected, Candidate("trusted", 2)),
        )) {
            select(candidates, setOf("trusted")) shouldBe expected
        }
    }

    @Test
    fun `absent matching repository means no update`() {
        select(listOf(Candidate("other", 9)), setOf("trusted")) shouldBe null
        select(listOf(Candidate("other", 9)), emptySet()) shouldBe null
    }

    @Test
    fun `new installations can select the highest version across repositories`() {
        select(listOf(Candidate("one", 1), Candidate("two", 5)), null) shouldBe Candidate("two", 5)
    }

    @Test
    fun `signing history allows a repository signed with an earlier key`() {
        val compatible = Candidate("old", 3)
        select(listOf(compatible), setOf("old", "current")) shouldBe compatible
    }

    @Test
    fun `downloaded APK must match repository signature package and offered version`() {
        fun matches(pkg: String = "expected.pkg", version: Long = 3, signatures: Set<String> = setOf("trusted")) =
            ExtensionUpdatePolicy.matchesDownloadedApk(pkg, version, signatures, "expected.pkg", 3, "trusted")

        matches() shouldBe true
        matches(signatures = setOf("other")) shouldBe false
        matches(signatures = emptySet()) shouldBe false
        matches(pkg = "another.pkg") shouldBe false
        matches(version = 2) shouldBe false
        matches(version = 4) shouldBe false
        ExtensionUpdatePolicy.matchesDownloadedApk("pkg", 1, setOf(""), "pkg", 1, "") shouldBe false
    }

    @Test
    fun `repository and cloud produce a single highest compatible candidate`() {
        val repository = Candidate("trusted", 12)
        val cloud = Candidate("trusted", 11, hash = "cloud11")
        select(listOf(cloud, repository), setOf("trusted")) shouldBe repository
        val newerCloud = cloud.copy(versionCode = 13, hash = "cloud13")
        select(listOf(repository, newerCloud), setOf("trusted")) shouldBe newerCloud
    }

    @Test
    fun `matching cloud and repository versions use the exact shared artifact`() {
        val repository = Candidate("trusted", 12)
        val cloud = repository.copy(hash = "cloud12")
        for (signatures in listOf(null, setOf("trusted"))) {
            select(listOf(cloud, repository), signatures) shouldBe cloud
            select(listOf(repository, cloud), signatures) shouldBe cloud
        }
    }

    @Test
    fun `different cloud hashes for the same version require review regardless of arrival order`() {
        val one = Candidate("trusted", 12, hash = "one")
        val two = one.copy(hash = "two")
        select(listOf(one, two), setOf("trusted")) shouldBe null
        select(listOf(two, one), setOf("trusted")) shouldBe null
    }

    @Test
    fun `a new installation cannot choose between conflicting cloud signers`() {
        val one = Candidate("one", 12, hash = "first")
        val two = Candidate("two", 13, hash = "second")
        select(listOf(one, two), null) shouldBe null
        select(listOf(one, two), setOf("one")) shouldBe one
    }

    @Test
    fun `a disputed cloud version cannot silently fall back to the same repository version`() {
        val repository = Candidate("trusted", 12)
        val one = repository.copy(hash = "one")
        val two = repository.copy(hash = "two")
        select(listOf(repository, one, two), setOf("trusted")) shouldBe null
        select(listOf(two, repository, one), setOf("trusted")) shouldBe null
        val newerRepository = repository.copy(versionCode = 13)
        select(listOf(newerRepository, one, two), setOf("trusted")) shouldBe newerRepository
    }

    @Test
    fun `repository APK matching version and signer must also match the cloud digest when pinned`() {
        fun matches(actual: String?, expected: String?) = ExtensionUpdatePolicy.matchesDownloadedApk(
            "fixture.pkg",
            12,
            setOf("trusted"),
            "fixture.pkg",
            12,
            "trusted",
            actualSha256 = actual,
            expectedSha256 = expected,
        )

        matches("same", "same") shouldBe true
        matches("different", "same") shouldBe false
        matches(null, "same") shouldBe false
        matches(null, null) shouldBe true
    }
}
