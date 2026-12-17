package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.LocalMembershipSnapshot
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class DetailCategoryMembershipContextTest {
    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public dialog and default forks preserve the observed parent context`(stack: Stack) = runBlocking<Unit> {
        val identity = SecondaryContentIdentity(7, 1, "/public")
        val parent = ContentSessions.openEdition(stack, identity.editionId, false)
        val view = detailCategoryMembershipContext(stack, identity, false, parent) { true }
        val writes = mutableListOf<SecondaryContentMutation>()
        val writer = writer(identity, writes)
        view.observe(writer)
        val decision = view.decision()
        val beforeCommit = System.currentTimeMillis()
        decision.commit(setOf(0, 42), writer, favorite = true) shouldBe true
        val afterCommit = System.currentTimeMillis()
        writes.map { it.copy(favoriteAddedAtUtcMs = null, localMembershipSnapshot = null) } shouldBe
            listOf(SecondaryContentMutation(identity, favorite = true, memberships = setOf(42)))
        (requireNotNull(writes.single().favoriteAddedAtUtcMs) in beforeCommit..afterCommit) shouldBe true
        writes.single().localMembershipSnapshot shouldBe
            LocalMembershipSnapshot(identity, false, emptySet(), setOf(42))
        decision.permitsFavoriteEffects shouldBe true
        decision.commit(setOf(0, 42), writer, favorite = true) shouldBe false
        writes.size shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private selection persists durably but never receives a favorite effect permit`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val identity = SecondaryContentIdentity(7, 1, "/public")
        val parent = ContentSessions.openEdition(stack, identity.editionId, false)
        val view = detailCategoryMembershipContext(stack, identity, true, parent) { true }
        val writes = mutableListOf<SecondaryContentMutation>()
        val writer = writer(identity, writes)
        view.observe(writer)
        val decision = view.decision()
        decision.commit(setOf(42), writer, favorite = true) shouldBe true
        writes.size shouldBe 1
        writes.single().favorite shouldBe true
        writes.single().memberships shouldBe setOf(42L)
        decision.permitsFavoriteEffects shouldBe false
        ContentPrivacyBoundary.change { Unit }
        assertThrows<IllegalStateException> { decision.validate() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old public parent cannot manufacture a new context after provider ABA`(stack: Stack) = runBlocking<Unit> {
        val identity = SecondaryContentIdentity(7, 1, "/public")
        val parent = ContentSessions.openEdition(stack, identity.editionId, false)
        ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = null
        val decision = detailCategoryMembershipContext(stack, identity, false, parent) { true }
        assertThrows<IllegalStateException> { decision.observe() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an old private parent cannot manufacture a new context after privacy ABA`(stack: Stack) = runBlocking<Unit> {
        val identity = SecondaryContentIdentity(7, 1, "/public")
        val parent = ContentSessions.openEdition(stack, identity.editionId, false)
        ContentPrivacyBoundary.change { Unit }
        val decision = detailCategoryMembershipContext(stack, identity, true, parent) { true }
        assertThrows<IllegalStateException> { decision.observe() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `source privacy reload rejects a public dialog before a privacy flow emission`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val identity = SecondaryContentIdentity(7, 1, "/public")
        val parent = ContentSessions.openEdition(stack, identity.editionId, false)
        var sourcePrivate = false
        val view =
            detailCategoryMembershipContext(stack, identity, false, parent, privateNow = { sourcePrivate }) { true }
        val writes = mutableListOf<SecondaryContentMutation>()
        val writer = writer(identity, writes)
        view.observe(writer)
        val decision = view.decision()
        sourcePrivate = true
        assertThrows<IllegalStateException> { decision.commit(setOf(42), writer, favorite = true) }
        writes shouldBe emptyList()
        decision.permitsFavoriteEffects shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a source privacy change inside a getter cannot authorize an old public callback`(stack: Stack) =
        runBlocking<Unit> {
            val identity = SecondaryContentIdentity(7, 1, "/public")
            val parent = ContentSessions.openEdition(stack, identity.editionId, false)
            var sourcePrivate = false
            var reloadOnRead = false
            val view = detailCategoryMembershipContext(stack, identity, false, parent, privateNow = {
                val observed = sourcePrivate
                if (reloadOnRead) sourcePrivate = true
                observed
            }) { true }
            val writes = mutableListOf<SecondaryContentMutation>()
            val writer = writer(identity, writes)
            view.observe(writer)
            val decision = view.decision()
            reloadOnRead = true
            assertThrows<IllegalStateException> { decision.commit(setOf(42), writer, favorite = true) }
            writes shouldBe emptyList()
            decision.permitsFavoriteEffects shouldBe false
        }

    private fun writer(
        expectedIdentity: SecondaryContentIdentity,
        writes: MutableList<SecondaryContentMutation>? = null,
    ): SecondaryContentWriter = object : SecondaryContentWriter {
        override suspend fun observeMemberships(
            identity: SecondaryContentIdentity,
            isCurrent: () -> Boolean,
        ): LocalMembershipSnapshot {
            check(isCurrent())
            require(identity == expectedIdentity)
            return LocalMembershipSnapshot(identity, false, emptySet(), setOf(42))
        }

        override suspend fun write(mutations: List<SecondaryContentMutation>, isCurrent: () -> Boolean) {
            check(isCurrent())
            requireNotNull(writes) { "Private decision reached durable writer" }.addAll(mutations)
        }
    }
}
