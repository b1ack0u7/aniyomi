package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.EditCategory
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class OrganizationSessionIntegrationTest {
    @AfterEach
    fun reset() {
        ContentSessions.provider = null
    }

    private fun install(repository: SyncPersistence) {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repository
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `empty collection creates once and preserves local presentation on rename and reorder`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                install(repo)
                val create = OrganizationSessions.open(stack, false)
                create.create("Same") shouldBe true
                create.create("Same") shouldBe true
                repo.outbox().size shouldBe 1
                val first = repo.categoryBindings().values.filterNotNull().single()
                f.execute("UPDATE category SET flags=57,hidden=1 WHERE id=$first")
                OrganizationSessions.open(stack, false).rename(first, "Renamed") shouldBe true
                OrganizationSessions.open(stack, false).create("Same") shouldBe true
                val second = repo.categoryBindings().values.filterNotNull().first { it != first }
                OrganizationSessions.open(stack, false).reorder(listOf(second, first)) shouldBe true
                f.scalar("SELECT name || ':' || flags || ':' || hidden || ':' || sort FROM category WHERE id=$first")
                    .shouldBe("Renamed:57:1:1")
                f.scalar("SELECT COUNT(*) FROM ${f.titleTable}") shouldBe "0"
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `dialog retains observed basis and concurrent rename stays conflicting`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val original = repo.author(CreateCategory("category", "Old"))
            val local = repo.categoryBindings().getValue("category")!!
            install(repo)
            val dialog = OrganizationSessions.open(stack, false).decision()
            val tablet = f.repository(SyncScope("collection", "epoch", "tablet"))
            tablet.author(EditCategory("category", "Remote"), setOf(original.operation.operationId))
            dialog.rename(local, "Mine")
            val register = repo.state().organization.registers.getValue(
                FieldRef(Field.CATEGORY_NAME, categoryId = "category"),
            )
            register.value shouldBe null
            dialog.requiresConflictDecision shouldBe true
            repo.outbox().last().operation.basis shouldBe setOf(original.operation.operationId)
            f.scalar("SELECT name FROM category WHERE id=$local") shouldBe "Remote"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy ABA and provider replacement expire forever without fallback`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            install(repo)
            val old = OrganizationSessions.open(stack, false)
            ContentPrivacyBoundary.invalidate()
            ContentPrivacyBoundary.invalidate()
            shouldThrowAny { old.create("Secret") }
            old.permitsLegacyWrites shouldBe false
            val next = OrganizationSessions.open(stack, false)
            ContentSessions.provider = ContentSessions.provider
            shouldThrowAny { next.create("Stale") }
            repo.outbox().size shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private has no provider reads or writes and installed unresolved collection gates`(stack: Stack) =
        runBlocking<Unit> {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? =
                    error("Private target read")
                override suspend fun organizationTarget(stack: Stack): SyncPersistence? =
                    error("Private collection read")
            }
            val private = OrganizationSessions.open(stack, true)
            private.create("Secret") shouldBe true
            private.rename(1, "Secret") shouldBe true
            private.permitsLegacyWrites shouldBe false
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            shouldThrowAny { OrganizationSessions.open(stack, false) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `system unbound and reused category cannot publish`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            repo.author(CreateCategory("category", "Old"))
            val local = repo.categoryBindings().getValue("category")!!
            install(repo)
            val old = OrganizationSessions.open(stack, false)
            shouldThrowAny { old.rename(0, "System") }
            f.execute("DELETE FROM category WHERE id=$local")
            f.seedCategory(local, "Reused")
            shouldThrowAny { old.rename(local, "Stale") }
            shouldThrowAny { OrganizationSessions.open(stack, false).rename(local, "Unbound") }
            f.scalar("SELECT name FROM category WHERE id=$local") shouldBe "Reused"
            repo.outbox().size shouldBe 1
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `local presentation uses current value without publishing or overwriting remote name`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val repo = f.repository()
                repo.author(CreateCategory("category", "Old"))
                val local = repo.categoryBindings().getValue("category")!!
                install(repo)
                val decision = OrganizationSessions.open(stack, false)
                f.execute("UPDATE category SET hidden=1,flags=91,name='Current' WHERE id=$local")
                decision.toggleHidden(local) shouldBe true
                f.scalar("SELECT name || ':' || flags || ':' || hidden FROM category WHERE id=$local")
                    .shouldBe("Current:91:0")
                repo.outbox().size shouldBe 1
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired after projection rolls back event sequence projection and outbox`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            var valid = true
            val repo = f.repository(failpoint = {
                if (it == aniyomi.domain.sync.causal.PersistencePoint.PROJECTION) valid = false
            })
            install(repo)
            val decision = OrganizationSessions.open(stack, false) { valid }
            shouldThrowAny { decision.create("Rolled back") }
            f.scalar("SELECT COUNT(*) FROM category WHERE id>0") shouldBe "0"
            repo.outbox().size shouldBe 0
            f.scalar("SELECT COUNT(*) FROM sync_event") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM sync_scope") shouldBe "0"
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ABA during state read cannot capture a fresh context`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val real = f.repository()
            val wrapped = object : SyncPersistence by real {
                override suspend fun state() = real.state().also {
                    ContentPrivacyBoundary.invalidate()
                    ContentPrivacyBoundary.invalidate()
                }
            }
            install(wrapped)
            shouldThrowAny { OrganizationSessions.open(stack, false) }
            real.outbox().size shouldBe 0
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delete retry keeps titles and progress and authors only once`(stack: Stack) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { f ->
            val repo = f.repository()
            val (title, child) = f.seed()
            f.execute("UPDATE ${f.itemTable} SET ${f.completionColumn}=1 WHERE id=$child")
            repo.author(CreateCategory("category", "Keep title"))
            val local = repo.categoryBindings().getValue("category")!!
            f.execute("INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($title,$local)")
            install(repo)
            val decision = OrganizationSessions.open(stack, false)
            decision.delete(local) shouldBe true
            decision.delete(local) shouldBe true
            repo.outbox().size shouldBe 2
            f.scalar("SELECT COUNT(*) FROM category WHERE id=$local") shouldBe "0"
            f.scalar("SELECT COUNT(*) FROM ${f.titleTable} WHERE id=$title") shouldBe "1"
            f.scalar("SELECT ${f.completionColumn} FROM ${f.itemTable} WHERE id=$child") shouldBe "1"
            f.scalar("SELECT COUNT(*) FROM ${f.membershipTable} WHERE category_id=$local") shouldBe "0"
        }
    }
}
