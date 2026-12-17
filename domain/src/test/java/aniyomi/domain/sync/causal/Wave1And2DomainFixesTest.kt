package aniyomi.domain.sync.causal

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager

class Wave1And2DomainFixesTest {
    @AfterEach
    fun tearDown() {
        ContentSessions.provider = null
    }

    @Test
    fun `NetworkToLocalManga backfills blank favorite title and preserves non-blank favorite title`() =
        runBlocking<Unit> {
            val repo = mockk<MangaRepository>()
            val interactor = NetworkToLocalManga(repo)

            val blankFavorite = Manga.create().copy(id = 1L, source = 10L, url = "/baker", title = "", favorite = true)
            coEvery { repo.getMangaByUrlAndSourceId("/baker", 10L) } returns blankFavorite
            val backfilled = interactor.await(blankFavorite.copy(title = "Baker"))
            backfilled.title shouldBe "Baker"
            backfilled.favorite shouldBe true

            val customFavorite = Manga.create().copy(
                id = 2L,
                source = 10L,
                url = "/custom",
                title = "My Custom Name",
                favorite = true,
            )
            coEvery { repo.getMangaByUrlAndSourceId("/custom", 10L) } returns customFavorite
            val preserved = interactor.await(customFavorite.copy(title = "Source Name"))
            preserved.title shouldBe "My Custom Name"

            val nonFavorite = Manga.create().copy(
                id = 3L,
                source = 10L,
                url = "/browse",
                title = "Old",
                favorite = false,
            )
            coEvery { repo.getMangaByUrlAndSourceId("/browse", 10L) } returns nonFavorite
            interactor.await(nonFavorite.copy(title = "Fresh")).title shouldBe "Fresh"
        }

    @Test
    fun `NetworkToLocalAnime backfills blank favorite title and preserves non-blank favorite title`() =
        runBlocking<Unit> {
            val repo = mockk<AnimeRepository>()
            val sourceManager = mockk<AnimeSourceManager>(relaxed = true)
            val interactor = NetworkToLocalAnime(repo, sourceManager)

            val blankFavorite = Anime.create().copy(id = 1L, source = 10L, url = "/baker", title = "", favorite = true)
            coEvery { repo.getAnimeByUrlAndSourceId("/baker", 10L) } returns blankFavorite
            val backfilled = interactor.await(blankFavorite.copy(title = "Baker"))
            backfilled.title shouldBe "Baker"
            backfilled.favorite shouldBe true

            val customFavorite = Anime.create().copy(
                id = 2L,
                source = 10L,
                url = "/custom",
                title = "My Custom Anime",
                favorite = true,
            )
            coEvery { repo.getAnimeByUrlAndSourceId("/custom", 10L) } returns customFavorite
            val preserved = interactor.await(customFavorite.copy(title = "Source Anime"))
            preserved.title shouldBe "My Custom Anime"

            val nonFavorite = Anime.create().copy(
                id = 3L,
                source = 10L,
                url = "/browse",
                title = "Old",
                favorite = false,
            )
            coEvery { repo.getAnimeByUrlAndSourceId("/browse", 10L) } returns nonFavorite
            interactor.await(nonFavorite.copy(title = "Fresh")).title shouldBe "Fresh"
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `SecondaryContentSession bulk prepare and commit uses inverted category map and conflicted provenance`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey(scope.collectionId, stack, 1L, "/series")
        val itemCount = 120
        val items = (1..itemCount).map { idx -> ItemKey(edition.id, "/ch-$idx") }
        val categoryId = "cat-1"
        val ops = mutableListOf<Operation>()
        var seq = 1L
        fun addOp(payload: Payload) {
            val s = seq++
            val ctx = if (s > 1L) mapOf("phone" to s - 1L) else emptyMap()
            ops += Operation(scope.collectionId, stack, scope.dataEpoch, "phone", s, "op-phone-$s", payload, ctx)
        }
        addOp(DeclareEdition(edition, "Series", "Source"))
        addOp(CreateCategory(categoryId, "Reading"))
        items.forEach { addOp(DeclareItem(it, "Ch ${it.url}")) }

        var currentState = SyncReducer.reduce(ops)
        val repo = object : SyncPersistence {
            override val scope: SyncScope = scope
            override val organizationStack: Stack = stack
            override suspend fun bindEdition(key: EditionKey, localId: Long) = Unit
            override suspend fun bindItem(key: ItemKey, localId: Long) = Unit
            override suspend fun bindCategory(stableId: String, localId: Long) = Unit
            override suspend fun categoryBindings(): Map<String, Long?> = mapOf(categoryId to 10L)
            override suspend fun author(
                payload: Payload,
                basis: Set<String>,
                origin: Origin,
                operationId: String?,
            ): StoredOperation = error("unused")
            override suspend fun sessionOperations(activityId: String): List<StoredOperation> = emptyList()
            override suspend fun authorBatch(
                commands: List<SyncCommand>,
                metadata: LocalContentMetadata?,
            ): List<StoredOperation> {
                val written = commands.map { cmd ->
                    val op = Operation(
                        scope.collectionId,
                        stack,
                        scope.dataEpoch,
                        scope.deviceId,
                        seq++,
                        cmd.operationId,
                        cmd.payload,
                        mapOf(scope.deviceId to seq - 2),
                        cmd.basis,
                    )
                    ops += op
                    StoredOperation.create(op)
                }
                currentState = SyncReducer.reduce(ops)
                return written
            }
            override suspend fun receive(bytes: ByteArray) = Unit
            override suspend fun acknowledge(receipt: DurableReceipt) = Unit
            override suspend fun state(): SyncState = currentState
            override suspend fun outbox(): List<StoredOperation> = emptyList()
            override suspend fun privacyHeld(): List<HeldOperation> = emptyList()
            override suspend fun checkpoints(): Map<String, Long> = mapOf(scope.deviceId to seq - 1)
            override suspend fun preparePrivacyControls(): List<PrivacyControlRequest> = emptyList()
            override suspend fun privacyControls(): List<PrivacyControlRequest> = emptyList()
            override suspend fun privacyReceipts(): List<PrivacyControlReceipt> = emptyList()
            override suspend fun reconcilePrivacy(
                request: PrivacyControlRequest,
                receipt: PrivacyControlReceipt,
            ) = Unit
        }
        val itemsByLocalId = items.withIndex().associate { (i, key) -> (i + 100L) to key }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionLocalId: Long, itemLocalId: Long): ContentSyncTarget {
                return ContentSyncTarget(repo, edition, itemsByLocalId[itemLocalId])
            }
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
        }

        val session = SecondaryContentSession(stack)
        val identities = itemsByLocalId.entries.map { (localId, key) ->
            SecondaryContentIdentity(1L, 1L, "/series", localId, key.url)
        } + SecondaryContentIdentity(1L, 1L, "/series", -1L, null)
        session.observe(identities)
        val mutations = itemsByLocalId.entries.map { (localId, key) ->
            SecondaryContentMutation(
                SecondaryContentIdentity(1L, 1L, "/series", localId, key.url),
                bookmark = true,
            )
        } + SecondaryContentMutation(
            SecondaryContentIdentity(1L, 1L, "/series", -1L, null),
            memberships = setOf(10L),
        )
        val batch = session.prepare(mutations)
        batch.commit() shouldBe true
        batch.permitsEffects shouldBe true
        currentState.organization.memberships(edition.id) shouldBe setOf(categoryId)
        items.all {
            currentState.registers[FieldRef(Field.BOOKMARK, edition.id, it.id)]?.value == Value.BooleanValue(true)
        } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ContentDecision resolveBatch and OrganizationSession resolveConflictBatch enforce domain guards`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val scope = SyncScope("collection", "epoch", "phone")
        val edition = EditionKey(scope.collectionId, stack, 1L, "/series")
        val favField = FieldRef(Field.FAVORITE, edition.id)
        val delField = FieldRef(Field.CATEGORY_DELETED, categoryId = "cat-1")
        val baseOps = listOf(
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "phone",
                1L,
                "e1",
                DeclareEdition(edition, "S", "Src"),
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "phone",
                2L,
                "c1",
                CreateCategory("cat-1", "A"),
                mapOf("phone" to 1L),
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "phone",
                3L,
                "f-local",
                SetFavorite(edition.id, true),
                mapOf("phone" to 2L),
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "tablet",
                1L,
                "f-remote",
                SetFavorite(edition.id, false),
                mapOf("phone" to 2L),
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "phone",
                4L,
                "d-local",
                DeleteCategory("cat-1"),
                mapOf("phone" to 3L),
                setOf("c1"),
            ),
            Operation(
                scope.collectionId,
                stack,
                scope.dataEpoch,
                "tablet",
                2L,
                "d-remote",
                EditCategory("cat-1", "Renamed"),
                mapOf("phone" to 2L, "tablet" to 1L),
                setOf("c1"),
            ),
        )
        val conflictedState = SyncReducer.reduce(baseOps)
        val contentSnapshot = ContentDecisionSnapshot(
            scope = scope,
            edition = edition,
            editionLocalId = 1L,
            item = null,
            itemLocalId = null,
            state = conflictedState,
            context = mapOf("phone" to 4L, "tablet" to 2L),
        )
        val delRegister = conflictedState.organization.registers.getValue(delField)
        val orgPreview = OrganizationConflictPreview(
            scope = scope,
            field = delField,
            candidates = delRegister.candidates.map { it.value },
            conflictId = requireNotNull(delRegister.conflictId),
            basis = delRegister.provenance,
            bindings = mapOf("cat-1" to 10L),
            state = conflictedState,
            context = mapOf("phone" to 4L, "tablet" to 2L),
            categories = listOf(AssociationCategory(10L, "A", 0L, 0L, false, emptySet())),
        )
        val repo = object : SyncPersistence {
            override val scope: SyncScope = scope
            override val organizationStack: Stack = stack
            override suspend fun bindEdition(key: EditionKey, localId: Long) = Unit
            override suspend fun bindItem(key: ItemKey, localId: Long) = Unit
            override suspend fun bindCategory(stableId: String, localId: Long) = Unit
            override suspend fun categoryBindings(): Map<String, Long?> = mapOf("cat-1" to 10L)
            override suspend fun author(
                payload: Payload,
                basis: Set<String>,
                origin: Origin,
                operationId: String?,
            ): StoredOperation = error("unused")
            override suspend fun sessionOperations(activityId: String): List<StoredOperation> = emptyList()
            override suspend fun authorBatch(
                commands: List<SyncCommand>,
                metadata: LocalContentMetadata?,
            ): List<StoredOperation> = error("unused")
            override suspend fun captureContentDecision(
                edition: EditionKey,
                editionLocalId: Long,
                item: ItemKey?,
                itemLocalId: Long?,
                isCurrent: () -> Boolean,
            ): ContentDecisionSnapshot = contentSnapshot
            override suspend fun previewOrganizationConflict(
                field: FieldRef,
                isCurrent: () -> Boolean,
            ): OrganizationConflictPreview = orgPreview
            override suspend fun receive(bytes: ByteArray) = Unit
            override suspend fun acknowledge(receipt: DurableReceipt) = Unit
            override suspend fun state(): SyncState = conflictedState
            override suspend fun outbox(): List<StoredOperation> = emptyList()
            override suspend fun privacyHeld(): List<HeldOperation> = emptyList()
            override suspend fun checkpoints(): Map<String, Long> = mapOf("phone" to 4L, "tablet" to 2L)
            override suspend fun preparePrivacyControls(): List<PrivacyControlRequest> = emptyList()
            override suspend fun privacyControls(): List<PrivacyControlRequest> = emptyList()
            override suspend fun privacyReceipts(): List<PrivacyControlReceipt> = emptyList()
            override suspend fun reconcilePrivacy(
                request: PrivacyControlRequest,
                receipt: PrivacyControlReceipt,
            ) = Unit
        }
        ContentSessions.provider = object : ContentSyncProvider {
            override suspend fun target(stack: Stack, editionLocalId: Long, itemLocalId: Long): ContentSyncTarget =
                ContentSyncTarget(repo, edition)
            override suspend fun organizationTarget(stack: Stack): SyncPersistence = repo
        }

        val decision = ContentDecision.open(stack, 1L, null, false)
        shouldThrow<IllegalArgumentException> { decision.resolveBatch(emptyList()) }
        shouldThrow<IllegalArgumentException> {
            decision.resolveBatch(
                listOf(
                    favField to Value.BooleanValue(true),
                    favField to Value.BooleanValue(false),
                ),
            )
        }

        val orgSession = OrganizationSessions.open(stack, false)
        val preview = orgSession.previewConflict(delField)
        shouldThrow<IllegalArgumentException> {
            orgSession.resolveConflictBatch(preview, emptyList()) { true }
        }
        shouldThrow<IllegalArgumentException> {
            orgSession.resolveConflictBatch(preview, listOf(delField to Value.BooleanValue(true))) { true }
        }
    }
}
