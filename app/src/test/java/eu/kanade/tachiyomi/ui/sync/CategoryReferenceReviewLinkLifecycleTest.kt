package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import eu.kanade.domain.sync.LocalCategoryReferences
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.CategoryPreferenceWitness

class CategoryReferenceReviewLinkLifecycleTest {
    private val previousContext = CategoryPreferenceWitness.context

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
        CategoryPreferenceWitness.context = { key ->
            Stack.entries.firstOrNull { key in LocalCategoryReferences.keys(it) }?.let { "public-${it.name}" }
        }
    }

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
        CategoryPreferenceWitness.context = previousContext
        Stack.entries.forEach(CategoryReferenceSafety::invalidate)
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an equal but distinct inspection owns a fresh link while the replaced callback stays closed`(stack: Stack) =
        runBlocking<Unit> {
            val original = inspection(stack)
            var displayed: LocalCategoryReferences.Inspection? = original
            val links = CategoryReferenceReviewLinks { displayed }
            val old = requireNotNull(links.observe(original))
            val replacement = original.copy()
            replacement shouldBe original
            (replacement === original) shouldBe false
            displayed = replacement
            val fresh = requireNotNull(links.observe(replacement))
            (fresh === old) shouldBe false
            old.target() shouldBe null
            fresh.target() shouldBe stack
            fresh.target() shouldBe null
            CategoryReferenceSafety.allowed(stack) shouldBe false
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `recomposition with the same instance cannot rearm an already consumed link`(stack: Stack) = runBlocking<Unit> {
        val original = inspection(stack)
        var displayed: LocalCategoryReferences.Inspection? = original
        val links = CategoryReferenceReviewLinks { displayed }
        val first = requireNotNull(links.observe(original))
        first.target() shouldBe stack
        val same = requireNotNull(links.observe(original))
        (same === first) shouldBe true
        same.target() shouldBe null
        displayed = original.copy()
        val refreshed = requireNotNull(links.observe(displayed))
        refreshed.target() shouldBe stack
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a coalesced null then equal result cannot keep the previous link ownership`(stack: Stack) = runBlocking<Unit> {
        val original = inspection(stack)
        var displayed: LocalCategoryReferences.Inspection? = original
        val links = CategoryReferenceReviewLinks { displayed }
        val old = requireNotNull(links.observe(original))
        old.target() shouldBe stack
        displayed = null
        displayed = original.copy()
        val fresh = requireNotNull(links.observe(displayed))
        old.target() shouldBe null
        fresh.target() shouldBe stack
        CategoryReferenceSafety.allowed(stack) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `disposed ownership cannot be revived by observing another equal inspection`(stack: Stack) = runBlocking<Unit> {
        val original = inspection(stack)
        var displayed: LocalCategoryReferences.Inspection? = original
        val links = CategoryReferenceReviewLinks { displayed }
        val old = requireNotNull(links.observe(original))
        links.close()
        displayed = original.copy()
        links.observe(displayed) shouldBe null
        old.target() shouldBe null
        CategoryReferenceReviewLinks { displayed }.observe(displayed)?.target() shouldBe stack
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a link awaiting scope validation cannot navigate after equal instance replacement`(stack: Stack) =
        runBlocking<Unit> {
            val provider = DelayedProvider()
            ContentSessions.provider = provider
            val original = inspection(stack)
            var displayed: LocalCategoryReferences.Inspection? = original
            val links = CategoryReferenceReviewLinks { displayed }
            val old = requireNotNull(links.observe(original))
            val navigation = async { old.target() }
            provider.reached.await()
            displayed = original.copy()
            val fresh = requireNotNull(links.observe(displayed))
            provider.release.complete(Unit)
            navigation.await() shouldBe null
            old.target() shouldBe null
            fresh.target() shouldBe stack
        }

    @Test
    fun `returning to Manga after Anime uses a fresh controller and cannot borrow either disposed callback`() =
        runBlocking<Unit> {
            val manga = inspection(Stack.MANGA)
            var displayedManga: LocalCategoryReferences.Inspection? = manga
            val oldMangaOwner = CategoryReferenceReviewLinks { displayedManga }
            val oldManga = requireNotNull(oldMangaOwner.observe(manga))
            oldManga.target() shouldBe Stack.MANGA
            oldMangaOwner.close()
            val anime = inspection(Stack.ANIME)
            val animeOwner = CategoryReferenceReviewLinks { anime }
            val oldAnime = requireNotNull(animeOwner.observe(anime))
            oldAnime.target() shouldBe Stack.ANIME
            animeOwner.close()
            displayedManga = manga.copy()
            val newMangaOwner = CategoryReferenceReviewLinks { displayedManga }
            val freshManga = requireNotNull(newMangaOwner.observe(displayedManga))
            oldAnime.target() shouldBe null
            oldManga.target() shouldBe null
            freshManga.target() shouldBe Stack.MANGA
            Stack.entries.forEach { CategoryReferenceSafety.allowed(it) shouldBe false }
        }

    private fun inspection(stack: Stack) = LocalCategoryReferences.Inspection(
        stack = stack,
        status = LocalCategoryReferences.InspectionStatus.PENDING,
        context = "public-${stack.name}",
        scope = null,
        token = CategoryReferenceSafety.token(stack),
        providerGeneration = ContentSessions.providerGeneration,
        privacyGeneration = ContentPrivacyBoundary.generation,
    )

    private class DelayedProvider : ContentSyncProvider {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun target(stack: Stack, editionId: Long, itemId: Long): ContentSyncTarget? = null
        override suspend fun organizationTarget(stack: Stack): SyncPersistence? {
            reached.complete(Unit)
            release.await()
            return null
        }
        override fun historyIntentOwner(stack: Stack): String = "owner"
    }
}
