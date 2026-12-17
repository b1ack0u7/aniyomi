package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ContentCompletionBatch
import aniyomi.domain.sync.causal.ContentConflictException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.Reposition
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.Value
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.data.items.chapter.ChapterRepositoryImpl
import tachiyomi.data.items.episode.EpisodeRepositoryImpl
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode

class ContentCompletionBatchIntegrationTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @CsvSource("MANGA, none", "MANGA, remote", "MANGA, local", "ANIME, none", "ANIME, remote", "ANIME, local")
    fun `three preopened sessions chain only their batch continuation preserving unseen remote or local intent`(
        stack: Stack,
        interleave: String,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val prepared = prepare(fixture)
            val repository = prepared.repository
            val initial = repository.outbox()
            val remote = SimulatedReplica(repository.scope.collectionId, stack, repository.scope.dataEpoch, "remote")
            initial.forEach(remote::receive)
            val batch = ContentCompletionBatch()
            batch.completion(prepared.sessions[0], false, resetPosition = true) shouldBe true
            val firstBatch = repository.outbox().last { it.operation.payload is Reposition }
            val foreign: StoredOperation? = if (interleave == "remote") {
                val item = prepared.items.first()
                val state = remote.state
                val cycle = state.itemCycles.getValue(item.id)
                val field = FieldRef(Field.POSITION, prepared.edition.id, item.id, cycle = cycle)
                remote.author(
                    Reposition(
                        prepared.edition.id,
                        item.id,
                        cycle,
                        position(stack, 9),
                        "remote-${stack.name.lowercase()}-1",
                        state.registers[prepared.continueField]?.provenance.orEmpty(),
                    ),
                    state.registers[field]?.provenance.orEmpty(),
                ).also { repository.receive(it.bytes()) }
            } else if (interleave == "local") {
                prepared.sessions[0].completion(false, resetPosition = true) shouldBe true
                repository.outbox().last { it.operation.payload is Reposition }
            } else {
                null
            }
            batch.completion(prepared.sessions[1], false, resetPosition = true) shouldBe true
            val secondBatch = repository.outbox().last { it.operation.payload is Reposition }
            batch.completion(prepared.sessions[2], false, resetPosition = true) shouldBe true
            val thirdBatch = repository.outbox().last { it.operation.payload is Reposition }

            val local = repository.outbox()
            val authored = listOf(firstBatch, secondBatch, thirdBatch)
            local.drop(initial.size).count { it.operation.payload is Reposition } shouldBe
                if (interleave == "local") 4 else 3
            for (index in 1..2) {
                val operation = authored[index].operation
                val payload = operation.payload as Reposition
                (authored[index - 1].operation.operationId in payload.continuationBasis) shouldBe true
                if (foreign != null) {
                    (operation.context.getValue(foreign.operation.deviceId) >= foreign.operation.sequence) shouldBe true
                    (foreign.operation.operationId in payload.continuationBasis) shouldBe false
                }
            }
            val state = repository.state()
            state shouldBe SyncReducer.reduce(
                (local + listOfNotNull(foreign)).distinctBy { it.operation.operationId }.map { it.operation },
            )
            val continuation = state.registers.getValue(prepared.continueField)
            if (foreign == null) {
                continuation.conflictId shouldBe null
                continuation.value shouldBe Value.NullableIdValue(prepared.items.last().id)
                continuation.provenance shouldBe setOf(authored.last().operation.operationId)
            } else {
                (continuation.conflictId != null) shouldBe true
                continuation.candidates.size shouldBe 2
                continuation.provenance shouldBe setOf(
                    foreign.operation.operationId,
                    authored.last().operation.operationId,
                )
            }
            state.rejected shouldBe emptyMap()
            val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            fixture.scalar(
                "SELECT COUNT(*) FROM ${fixture.itemTable} WHERE $parentColumn=${prepared.parentId} " +
                    "AND ${fixture.completionColumn}=0",
            ) shouldBe "3"
            if (interleave == "none") {
                fixture.scalar(
                    "SELECT COUNT(*) FROM ${fixture.itemTable} WHERE $parentColumn=${prepared.parentId} " +
                        "AND ${fixture.progressColumn}=0",
                ) shouldBe "3"
            }
        }
    }

    @ParameterizedTest
    @MethodSource("expiredCases")
    fun `a committed batch proof cannot cross an owner privacy provider or closed-session boundary`(
        stack: Stack,
        boundary: String,
    ) = runBlocking<Unit> {
        SyncSqliteFixture(stack).use { fixture ->
            val prepared = prepare(fixture)
            val batch = ContentCompletionBatch()
            batch.completion(prepared.sessions.first(), false, resetPosition = true) shouldBe true
            when (boundary) {
                "owner" -> prepared.owner = "another-owner"
                "privacy" -> ContentPrivacyBoundary.invalidate()
                "provider" -> ContentSessions.provider = ContentSessions.provider
                "closed" -> prepared.sessions.first().close()
            }
            val before = prepared.repository.outbox()
            shouldThrow<ContentConflictException> {
                batch.completion(prepared.sessions[1], false, resetPosition = true)
            }
            prepared.repository.outbox() shouldBe before
            val parentColumn = if (stack == Stack.MANGA) "manga_id" else "anime_id"
            fixture.scalar(
                "SELECT COUNT(*) FROM ${fixture.itemTable} WHERE $parentColumn=${prepared.parentId} " +
                    "AND ${fixture.completionColumn}=0",
            ) shouldBe "1"
        }
    }

    private class Prepared(
        val repository: SyncPersistence,
        val edition: EditionKey,
        val parentId: Long,
        val items: List<ItemKey>,
    ) {
        var owner = "owner"
        lateinit var sessions: List<ContentSession>
        lateinit var continueField: FieldRef
    }

    private suspend fun prepare(fixture: SyncSqliteFixture): Prepared {
        val stack = fixture.stack
        val (parentId, firstId) = fixture.seed(itemUrl = "/child-1")
        val extraIds = if (stack == Stack.MANGA) {
            ChapterRepositoryImpl(requireNotNull(fixture.mangaHandler)).addAllChapters(
                (2..3).map { Chapter.create().copy(mangaId = parentId, url = "/child-$it", name = "Child $it") },
            ).map { it.id }
        } else {
            EpisodeRepositoryImpl(requireNotNull(fixture.animeHandler)).addAllEpisodes(
                (2..3).map { Episode.create().copy(animeId = parentId, url = "/child-$it", name = "Child $it") },
            ).map { it.id }
        }
        val ids = listOf(firstId) + extraIds
        val repository = fixture.repository()
        val edition = EditionKey(repository.scope.collectionId, stack, 1, "/title")
        val items = (1..3).map { ItemKey(edition.id, "/child-$it") }
        repository.author(DeclareEdition(edition, "Title", "Source"))
        repository.bindEdition(edition, parentId)
        for ((index, item) in items.withIndex()) {
            repository.author(DeclareItem(item, "Child ${index + 1}"))
            repository.bindItem(item, ids[index])
            val state = repository.state()
            val cycle = state.itemCycles.getValue(item.id)
            val continuation = FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(cycle.editionCycleId, "continue"))
            repository.author(SetCompletion(edition.id, item.id, cycle, true, true))
            repository.author(
                Advance(
                    edition.id,
                    item.id,
                    cycle,
                    position(stack, 7),
                    ProgressCycles.forwardBranch(cycle),
                    state.registers[continuation]?.provenance.orEmpty(),
                ),
            )
        }
        val prepared = Prepared(repository, edition, parentId, items)
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                ContentSyncTarget(repository, edition, items[ids.indexOf(itemId)])
            override fun historyIntentOwner(stack: Stack) = prepared.owner
        }
        prepared.sessions = ContentSessions.openBatch(stack, parentId, ids, false).values.map { requireNotNull(it) }
        val state = repository.state()
        val cycle = state.itemCycles.getValue(items.first().id)
        prepared.continueField = FieldRef(
            Field.CONTINUE,
            edition.id,
            cycle = CycleRef(cycle.editionCycleId, "continue"),
        )
        state.registers.getValue(prepared.continueField).conflictId shouldBe null
        return prepared
    }

    private fun position(stack: Stack, value: Long): Position =
        if (stack == Stack.MANGA) Position.Pages(value) else Position.Milliseconds(value)

    companion object {
        @JvmStatic
        fun expiredCases() = Stack.entries.flatMap { stack ->
            listOf("owner", "privacy", "provider", "closed").map { Arguments.of(stack, it) }
        }
    }
}
