package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.AssociateCategories
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.MigrationChoices
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncCommand
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class MigrationCategoryAliasTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit category association remains a usable canonical membership during migration`(stack: Stack) =
        runBlocking<Unit> {
            SyncSqliteFixture(stack).use { f ->
                val (source, _) = f.seed("/source", "/source-child", 31)
                val (destination, _) = f.seed("/target", "/target-child", 32)
                f.execute("UPDATE ${f.titleTable} SET favorite=1 WHERE id=$source")
                f.seedCategory(10, "Merged")
                f.seedCategory(11, "Merged")
                val repository = f.repository()
                repository.bindCategory("category-a", 10)
                repository.bindCategory("category-b", 11)
                repository.author(CreateCategory("category-a", "Merged"))
                repository.author(CreateCategory("category-b", "Merged"))
                f.execute(
                    "INSERT INTO ${f.membershipTable}(${f.titleTable}_id,category_id) VALUES($source,10)",
                )
                val association = repository.previewCategoryAssociation(setOf(10, 11)) { true }
                repository.associateCategoryPreview(
                    association,
                    SyncCommand(
                        AssociateCategories(association.categoryIds, association.basis),
                        association.basis,
                        "controlled-category-association",
                    ),
                ) { true }
                repository.categoryBindings().values.toSet() shouldBe setOf(10L)
                repository.state().organization.categoryConflicts.isEmpty() shouldBe true
                val snapshot = repository.observeMigration(source, destination) { true }
                val plan = repository.planMigration(snapshot, MigrationChoices(false, categories = true)) { true }
                repository.commitMigration(plan) { true }.complete shouldBe true
                f.scalar(
                    "SELECT count(*) FROM ${f.membershipTable} " +
                        "WHERE ${f.titleTable}_id=$destination AND category_id=10",
                ) shouldBe "1"
                f.scalar(
                    "SELECT count(*) FROM ${f.membershipTable} WHERE ${f.titleTable}_id=$source AND category_id=10",
                ) shouldBe "1"
                val edition = EditionKey("collection", stack, 32, "/target")
                repository.state().organization.memberships(edition.id).size shouldBe 1
                repository.state().editionAliases.isEmpty() shouldBe true
            }
        }
}
