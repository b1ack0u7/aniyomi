package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.LocalIncorporationStatus
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.security.MessageDigest
import java.security.MessageDigestSpi
import java.security.Provider
import java.security.Security
import java.util.concurrent.atomic.AtomicInteger

@ResourceLock("java.security.Security.providers")
class LocalIncorporationPreviewWorkTest {
    private class Fixture(val stack: Stack, children: Int, position: (Int) -> Long) {
        val scope = SyncScope("collection", "epoch", "phone")
        val title = IncorporationLocalTitle(
            1,
            42,
            "/title",
            "Title",
            true,
            List(children) { index ->
                IncorporationLocalItem(
                    index.toLong() + 1,
                    "/item/$index",
                    "Child $index",
                    false,
                    false,
                    position(index),
                )
            },
            emptyList(),
        )
        val edition = EditionKey(scope.collectionId, stack, title.source, title.url).id
        val retained = title.copy(items = title.items.map { it.copy(bookmark = true) })
        val plan = IncorporationPlan(
            editions = listOf(edition),
            categories = emptyMap(),
            units = listOf(IncorporationUnit("edition", edition)),
            seasons = emptyList(),
            categoryOrders = emptyList(),
            snapshots = listOf(IncorporationFrozenTitle(retained, emptyMap())),
            categorySnapshots = emptyList(),
            seasonOrders = emptyList(),
        )
        val store = mockk<SyncStore>(relaxed = true)
        val local = mockk<IncorporationStore>(relaxed = true)
        val engine = LocalIncorporationEngine(scope, stack, DurableSyncEngine(scope, stack, {}))
        var titleReads = 0

        init {
            every { store.events() } returns emptyList()
            every { store.bindings() } returns emptyList()
            every { store.categoryBindings() } returns emptyMap()
            every { store.controlRequests() } returns emptyList()
            every { store.controlReceipts() } returns emptyList()
            every { local.revision() } returns 1L
            every { local.titles() } answers {
                titleReads++
                listOf(title)
            }
            every { local.categories() } returns emptyList()
            every { local.jobs() } returns listOf(
                IncorporationStoredJob(
                    "pending-job",
                    Json.encodeToString(plan),
                    "unused",
                    0,
                    1,
                    LocalIncorporationStatus.STALE.name,
                ),
            )
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `plan preflight uses one frozen checkpoint for all payload validations`(stack: Stack) {
        val fixture = Fixture(stack, 50) { it.toLong() }
        every { fixture.store.checkpoints() } returns mapOf("remote" to 70L)
        val preview = fixture.engine.preview(fixture.store, fixture.local, isCurrent = { true })
        fixture.engine.start(fixture.store, fixture.local, preview, isCurrent = { true }).status shouldBe
            LocalIncorporationStatus.RUNNING
        verify(exactly = 1) { fixture.store.checkpoints() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `cached checkpoint preflight still rejects an invalid retained payload before saving jobs`(stack: Stack) {
        val fixture = Fixture(stack, 1) { 0L }
        every { fixture.store.checkpoints() } returns mapOf("remote" to 70L)
        val invalid = fixture.plan.copy(
            snapshots = fixture.plan.snapshots.map { frozen ->
                frozen.copy(title = frozen.title.copy(items = frozen.title.items.map { it.copy(position = -1) }))
            },
        )
        every { fixture.local.jobs() } returns listOf(
            IncorporationStoredJob(
                "invalid-pending",
                Json.encodeToString(invalid),
                "unused",
                0,
                1,
                LocalIncorporationStatus.STALE.name,
            ),
        )
        val preview = fixture.engine.preview(fixture.store, fixture.local, isCurrent = { true })
        runCatching {
            fixture.engine.start(fixture.store, fixture.local, preview, isCurrent = { true })
        }.isFailure shouldBe true
        verify(exactly = 1) { fixture.store.checkpoints() }
        verify(exactly = 0) { fixture.local.saveJob(any()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `pending thousand-child preview reads one title snapshot and does bounded identity work`(stack: Stack) {
        val fixture = Fixture(stack, 1000) { 0L }
        CountingDigest.originalProvider = MessageDigest.getInstance("SHA-256").provider
        CountingDigest.digests.set(0)
        val provider = CountingProvider()
        Security.insertProviderAt(provider, 1) shouldBe 1
        try {
            val preview = fixture.engine.preview(fixture.store, fixture.local, isCurrent = { true })
            fixture.titleReads shouldBe 1
            preview.entries.single().items.size shouldBe 1000
            preview.discrepancies.count {
                it.source == SyncDiscrepancySource.RETAINED_PENDING &&
                    it.subjectName == "Title" &&
                    it.field == Field.BOOKMARK
            } shouldBe 1000
            check(CountingDigest.digests.get() < 100_000) {
                "A thousand-child preview hashed ${CountingDigest.digests.get()} identities; expected linear work"
            }
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `retained continue field compares single selected candidate without duplicate conflicts`(stack: Stack) {
        val fixture = Fixture(stack, 3) { it.toLong() + 1 }
        val preview = fixture.engine.preview(fixture.store, fixture.local, isCurrent = { true })
        preview.discrepancies.filter {
            it.source == SyncDiscrepancySource.RETAINED_PENDING &&
                it.subjectName == "Title" &&
                it.field == Field.CONTINUE
        } shouldBe emptyList()
        val shifted = fixture.plan.copy(
            snapshots = fixture.plan.snapshots.map { frozen ->
                frozen.copy(
                    title = frozen.title.copy(
                        items = frozen.title.items.mapIndexed { index, item ->
                            if (index == 0) item.copy(history = 9_000L) else item
                        },
                    ),
                )
            },
        )
        every { fixture.local.jobs() } returns listOf(
            IncorporationStoredJob(
                "pending-job",
                Json.encodeToString(shifted),
                "unused",
                0,
                1,
                LocalIncorporationStatus.STALE.name,
            ),
        )
        val shiftedPreview = fixture.engine.preview(fixture.store, fixture.local, isCurrent = { true })
        val retained = shiftedPreview.discrepancies.filter {
            it.source == SyncDiscrepancySource.RETAINED_PENDING &&
                it.subjectName == "Title" &&
                it.field == Field.CONTINUE
        }
        retained.size shouldBe 1
        (retained.single().localValue as SyncDisplayValue.ContinueVal).itemStableId shouldBe
            ItemKey(fixture.edition, fixture.title.items.first().url).id
        retained.single().sharedValues.map { (it as SyncDisplayValue.ContinueVal).itemStableId } shouldBe listOf(
            ItemKey(fixture.edition, fixture.title.items.last().url).id,
        )
        fixture.titleReads shouldBe 2
    }

    @Suppress("DEPRECATION")
    class CountingProvider : Provider("LatteIncorporationPreviewSHA", 1.0, "Delegated preview work counter") {
        init {
            put("MessageDigest.SHA-256", CountingDigest::class.java.name)
        }
    }

    class CountingDigest : MessageDigestSpi() {
        private val delegate = MessageDigest.getInstance("SHA-256", originalProvider)
        override fun engineUpdate(input: Byte) = delegate.update(input)
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int) = delegate.update(input, offset, len)
        override fun engineDigest(): ByteArray {
            digests.incrementAndGet()
            return delegate.digest()
        }
        override fun engineReset() = delegate.reset()
        override fun engineGetDigestLength(): Int = 32

        companion object {
            lateinit var originalProvider: Provider
            val digests = AtomicInteger()
        }
    }
}
