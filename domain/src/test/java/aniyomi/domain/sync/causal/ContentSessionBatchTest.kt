package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class ContentSessionBatchTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    private class Fixture(val stack: Stack, count: Int = 1) {
        val edition = EditionKey("collection", stack, 1, "/title")
        val items = (1..count).associate { it.toLong() to ItemKey(edition.id, "/item/$it") }
        val scope = SyncScope("collection", "epoch", "phone")
        val root = ProgressCycles.editionRoot("collection", stack, edition.id)
        val registers = linkedMapOf<FieldRef, RegisterState<Value>>()
        var state = SyncReducer.reduce(emptyList())
        var captures = 0
        var stateReads = 0
        var writerSequence = 0L
        var afterCapture: () -> Unit = {}
        val repo = mockk<SyncPersistence>(relaxed = true)
        val calls = mutableListOf<Pair<List<SyncCommand>, LocalContentMetadata?>>()

        init {
            fun put(field: FieldRef, value: Value) {
                registers[field] = RegisterState(listOf(Candidate(value, setOf("observed-${registers.size}"))), null)
            }
            put(FieldRef(Field.FAVORITE, edition.id), Value.BooleanValue(true))
            put(FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category-a"), Value.BooleanValue(true))
            put(FieldRef(Field.MEMBERSHIP, edition.id, categoryId = "category-b"), Value.BooleanValue(false))
            items.values.forEach { item ->
                val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
                put(FieldRef(Field.COMPLETION, edition.id, item.id, cycle = cycle), Value.BooleanValue(false))
                put(FieldRef(Field.BOOKMARK, edition.id, item.id), Value.BooleanValue(false))
                put(
                    FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle),
                    Value.PositionValue(
                        if (stack == Stack.MANGA) Position.Pages(2) else Position.Milliseconds(2000),
                        "observed-branch",
                    ),
                )
                if (stack == Stack.ANIME) put(FieldRef(Field.FILLER, edition.id, item.id), Value.BooleanValue(false))
            }
            registers[FieldRef(Field.CONTINUE, edition.id, cycle = CycleRef(root, "continue"))] = RegisterState(
                listOf(
                    Candidate(Value.NullableIdValue(items.getValue(1L).id), setOf("continue-first")),
                    Candidate(Value.NullableIdValue(null), setOf("continue-second")),
                ),
                "continue-conflict",
            )
            repeat(1000) { put(FieldRef(Field.FAVORITE, "unrelated-$it"), Value.BooleanValue(false)) }
            state = state.copy(registers = registers)
            every { repo.scope } returns scope
            every { repo.historyBarrierGeneration } returns 0
            coEvery { repo.state() } answers {
                stateReads++
                state
            }
            coEvery { repo.reviewedBackupStates(any()) } answers {
                stateReads++
                firstArg<Set<EditionKey>>().associate { it.id to state }
            }
            coEvery { repo.sessionOperations(any()) } returns emptyList()
            coEvery { repo.authorBatch(any(), any()) } answers {
                val commands = firstArg<List<SyncCommand>>()
                calls += commands to secondArg<LocalContentMetadata?>()
                commands.map { command ->
                    val sequence = ++writerSequence
                    StoredOperation.create(
                        Operation(
                            "collection",
                            stack,
                            "epoch",
                            "phone",
                            sequence,
                            command.operationId,
                            command.payload,
                            context = if (sequence == 1L) emptyMap() else mapOf("phone" to sequence - 1L),
                            basis = command.basis,
                        ),
                    )
                }
            }
        }

        fun install() {
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    ContentSyncTarget(repo, edition, items[itemId])
                override suspend fun capture(
                    stack: Stack,
                    editionId: Long,
                    itemIds: List<Long>,
                    isCurrent: () -> Boolean,
                ): ContentSessionBatchTarget {
                    check(isCurrent())
                    captures++
                    val captured = ContentSessionBatchTarget(repo, ContentSessionCapture(scope, edition, items, state))
                    afterCapture()
                    return captured
                }
                override fun historyIntentOwner(stack: Stack) = "owner"
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `thousand children capture once and retain only their consumed basis`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack, 1000)
        f.install()
        val sessions = ContentSessions.openBatch(stack, 1, listOf(-1L) + f.items.keys, false)
        f.captures shouldBe 1
        f.stateReads shouldBe 0
        sessions.size shouldBe 1001
        val secondToken = sessions.getValue(2L)!!.resumeToken()
        sessions.getValue(1L)!!.favorite(false)
        sessions.getValue(2L)!!.resumeToken() shouldBe secondToken
        sessions.forEach { (id, session) ->
            val token = Json.decodeFromString<ContentSessionToken>(requireNotNull(session?.resumeToken()))
            val allowed =
                setOf(
                    Field.FAVORITE,
                    Field.MEMBERSHIP,
                    Field.COMPLETION,
                    Field.BOOKMARK,
                    Field.FILLER,
                    Field.POSITION,
                    Field.CONTINUE,
                )
            token.basis.all {
                it.field.kind in allowed &&
                    it.field.editionId == f.edition.id &&
                    (it.field.itemId == null || it.field.itemId == f.items[id]?.id)
            } shouldBe true
            (token.basis.size <= 8) shouldBe true
            (session.resumeToken()!!.length < 5000) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `scoped basis emits exactly the old full snapshot commands and keeps unseen revisions`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.install()
            val opened = ContentSessions.openBatch(stack, 1, listOf(1L), false).getValue(1L)!!
            val narrow = Json.decodeFromString<ContentSessionToken>(opened.resumeToken()!!)
            val original = narrow.copy(basis = f.registers.map { ContentSessionBasis(it.key, it.value.provenance) })
            val legacy = ContentSessions.open(stack, 1, 1, false, Json.encodeToString(original))
            val batch = ContentSessions.open(stack, 1, 1, false, Json.encodeToString(narrow))
            val field = FieldRef(Field.BOOKMARK, f.edition.id, f.items.getValue(1).id)
            f.state = f.state.copy(
                registers = f.registers + (
                    field to RegisterState(listOf(Candidate(Value.BooleanValue(true), setOf("unseen"))), null)
                    ),
            )
            suspend fun exercise(session: ContentSession) {
                session.favorite(false)
                session.memberships(setOf("category-b"))
                session.bookmark(true)
                if (stack == Stack.ANIME) session.filler(true)
                session.completion(true, resetPosition = true)
                session.checkpoint(if (stack == Stack.MANGA) Position.Pages(4) else Position.Milliseconds(4000))
            }
            exercise(legacy)
            val expected = f.calls.toList()
            f.calls.clear()
            exercise(batch)
            f.calls shouldBe expected
            val bookmark = f.calls.flatMap { it.first }.single { it.payload is SetBookmark }
            ("unseen" in bookmark.basis) shouldBe false
            bookmark.basis shouldBe f.registers.getValue(field).provenance
            val reposition = f.calls.flatMap { it.first }.single { it.payload is Reposition }
            (reposition.payload as Reposition).continuationBasis shouldBe setOf("continue-first", "continue-second")
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `batch barrier index agrees with full snapshot across aliases and wildcard scopes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val f = Fixture(stack, 2)
        val item = f.items.getValue(1)
        f.state = f.state.copy(
            editionAliases = mapOf(f.edition.id to "canonical-edition", "old-edition" to "canonical-edition"),
            itemAliases = mapOf(item.id to "canonical-item", "old-item" to "canonical-item"),
            history = f.state.history.copy(
                barriers = mapOf(
                    "global" to HistoryScope(),
                    "edition" to HistoryScope("old-edition"),
                    "item" to HistoryScope("old-edition", "old-item"),
                    "wildcard-item" to HistoryScope(itemId = "old-item"),
                    "other" to HistoryScope("another-edition"),
                ),
            ),
        )
        f.install()
        val batch = ContentSessions.openBatch(stack, 1, listOf(-1L, 1L, 2L), false)
        batch.forEach { (id, session) ->
            val reference = ContentSession(
                false,
                ContentSyncTarget(f.repo, f.edition, f.items[id]),
                f.state,
                openingHistoryOwner = "owner",
            )
            val expected = Json.decodeFromString<ContentSessionToken>(reference.resumeToken()!!)
            val actual = Json.decodeFromString<ContentSessionToken>(session!!.resumeToken()!!)
            actual.barriers shouldBe expected.barriers
            actual.cycle shouldBe expected.cycle
            actual.lastPosition shouldBe expected.lastPosition
            actual.branch shouldBe expected.branch
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `observed row identity must match the captured target before publishing its basis`(stack: Stack) =
        runBlocking<Unit> {
            val f = Fixture(stack)
            f.install()
            val session = ContentSessions.openBatch(stack, 1, listOf(1L), false).getValue(1L)!!
            val item = f.items.getValue(1L)
            session.matchesObservedItem(stack, f.edition.sourceId, f.edition.url, item.url) shouldBe true
            session.matchesObservedItem(stack, 999, f.edition.url, item.url) shouldBe false
            session.matchesObservedItem(stack, f.edition.sourceId, "/rebound-title", item.url) shouldBe false
            session.matchesObservedItem(stack, f.edition.sourceId, f.edition.url, "/rebound-item") shouldBe false
            ContentSessions.provider = ContentSessions.provider
            session.matchesObservedItem(stack, f.edition.sourceId, f.edition.url, item.url) shouldBe false
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private batch never invokes provider or persistence`(stack: Stack) = runBlocking<Unit> {
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(
                stack: Stack,
                editionId: Long,
                itemId: Long,
            ): ContentSyncTarget = error("target")
            override fun historyIntentOwner(stack: Stack): String = error("owner")
        }
        val sessions = ContentSessions.openBatch(stack, 1, listOf(-1, 1, 2), true)
        sessions.values.all { it!!.isPrivate && !it.hasScope && it.resumeToken() == null } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy transition during capture rejects every session`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.install()
        f.afterCapture = { ContentPrivacyBoundary.change {} }
        assertThrows<IllegalStateException> { ContentSessions.openBatch(stack, 1, listOf(-1, 1), false) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `provider ABA during capture rejects every session`(stack: Stack) = runBlocking<Unit> {
        val f = Fixture(stack)
        f.install()
        f.afterCapture = { ContentSessions.provider = ContentSessions.provider }
        assertThrows<IllegalStateException> { ContentSessions.openBatch(stack, 1, listOf(-1, 1), false) }
    }
}
