package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.SetSeasonParent
import aniyomi.domain.sync.causal.SimulatedReplica
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class SeasonPrivateScopeTest {
    @AfterEach
    fun resetProvider() {
        ContentSessions.provider = null
    }

    @Test
    fun `private season callback cannot survive an observed collection switch under the same provider`() =
        runBlocking<Unit> {
            val parent = Anime.create().copy(id = 41, source = 1, url = "/parent", title = "Parent")
            val child = Anime.create().copy(id = 42, source = 1, url = "/child", parentId = 41)
            fun collection(name: String): Pair<SyncPersistence, Map<Long, EditionKey>> {
                val keys = mapOf(
                    parent.id to EditionKey(name, Stack.ANIME, 1, parent.url),
                    child.id to EditionKey(name, Stack.ANIME, 1, child.url),
                )
                val replica = SimulatedReplica(name, Stack.ANIME, "epoch", "device").apply {
                    keys.values.forEach { author(DeclareEdition(it, "Public", "")) }
                    author(SetSeasonParent(keys.getValue(child.id).id, keys.getValue(parent.id).id))
                }
                val repository = mockk<SyncPersistence>()
                every { repository.scope } returns SyncScope(name, "epoch", "device")
                every { repository.organizationStack } returns Stack.ANIME
                coEvery { repository.state() } answers { replica.state }
                coEvery { repository.categoryBindings() } returns emptyMap()
                return repository to keys
            }
            val first = collection("collection-a")
            val second = collection("collection-b")
            var selected = first
            ContentSessions.provider = object : ContentSyncProvider {
                override suspend fun target(stack: Stack, editionId: Long, itemId: Long) =
                    selected.second[editionId]?.let { ContentSyncTarget(selected.first, it) }
                override suspend fun organizationTarget(stack: Stack) = selected.first
            }
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val model = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, AnimeScreenModel::class.java) as AnimeScreenModel
            fun set(name: String, value: Any?) {
                AnimeScreenModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(model, value)
            }
            set("getIncognitoState", mockk<GetAnimeIncognitoState>())
            set("privateSessionOrigin", true)
            set("seasonViewPrivacyGeneration", ContentPrivacyBoundary.generation)
            set("seasonViewProviderGeneration", ContentSessions.providerGeneration)
            set("observedSeasonParent", parent.seasonIdentity())
            set("seasonOrganizationOverlay", AnimeSeasonOrganizationOverlay())
            val method = AnimeScreenModel::class.java.declaredMethods.single {
                it.name == "captureSeasonDecision"
            }.apply { isAccessible = true }
            suspend fun capture() = suspendCoroutineUninterceptedOrReturn<SeasonOrganizationDecision?> { continuation ->
                method.invoke(model, parent, listOf(child), null, continuation)
            }
            val oldDecision = capture()
            selected = second
            capture()
            (oldDecision == null || !oldDecision.session.isCurrent) shouldBe true
        }
}
