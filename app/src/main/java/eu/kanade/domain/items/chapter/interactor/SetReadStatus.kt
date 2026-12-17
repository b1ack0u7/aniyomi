package eu.kanade.domain.items.chapter.interactor

import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentWriter
import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class SetReadStatus(
    private val downloadPreferences: DownloadPreferences,
    private val deleteDownload: DeleteChapterDownload,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val secondaryWriter: () -> SecondaryContentWriter = { MangaSecondaryContentWriter(Injekt.get()) },
    private val getIncognitoState: (Long?) -> Boolean = { Injekt.get<GetMangaIncognitoState>().await(it) },
) {

    private val mapper = { chapter: Chapter, read: Boolean ->
        ChapterUpdate(
            read = read,
            lastPageRead = if (!read) 0 else null,
            id = chapter.id,
        )
    }

    suspend fun await(
        read: Boolean,
        vararg chapters: Chapter,
        privateSession: Boolean? = null,
        decision: SecondaryContentBatch? = null,
        publicSession: ContentSession? = null,
    ): Result = awaitCaptured(
        read,
        chapters,
        privateSession,
        decision,
        publicSession,
        Invocation(),
    )

    private data class Invocation(
        val privacyGeneration: Long = ContentPrivacyBoundary.generation,
        val providerGeneration: Long = ContentSessions.providerGeneration,
    )

    private suspend fun awaitCaptured(
        read: Boolean,
        chapters: Array<out Chapter>,
        privateSession: Boolean?,
        decision: SecondaryContentBatch?,
        publicSession: ContentSession?,
        invocation: Invocation,
    ): Result = withNonCancellableContext {
        val privacyGeneration = invocation.privacyGeneration
        val providerGeneration = invocation.providerGeneration
        val chaptersToUpdate = chapters.distinctBy { it.id }.filter {
            if (read) !it.read else it.read || it.lastPageRead > 0
        }
        if (chaptersToUpdate.isEmpty()) return@withNonCancellableContext Result.NoChapters
        try {
            if (decision == null) {
                val private = privateSession == true ||
                    chaptersToUpdate.any {
                        val parent = mangaRepository.getMangaById(it.mangaId)
                        getIncognitoState(parent.source)
                    }
                if (private) return@withNonCancellableContext Result.Success
                require(publicSession?.permitsLegacyWrites ?: (ContentSessions.provider == null)) {
                    "A secondary sync decision must be captured by its view"
                }
                check(
                    privacyGeneration == ContentPrivacyBoundary.generation &&
                        !ContentPrivacyBoundary.isChanging &&
                        providerGeneration == ContentSessions.providerGeneration,
                ) { "Uncaptured completion context changed" }
                chapterRepository.updateAllChapters(chaptersToUpdate.map { mapper(it, read) })
            } else {
                require(decision.identities.map { it.itemId }.toSet() == chaptersToUpdate.map { it.id }.toSet())
                require(
                    decision.mutations.all {
                        it.completion == read &&
                            it.bookmark == null &&
                            it.filler == null &&
                            it.favorite == null &&
                            it.memberships == null
                    },
                )
                chaptersToUpdate.forEach { item ->
                    val identity = decision.identities.single { it.itemId == item.id }
                    val parent = mangaRepository.getMangaById(item.mangaId)
                    val current = requireNotNull(chapterRepository.getChapterById(item.id))
                    require(
                        identity.editionId == parent.id &&
                            identity.sourceId == parent.source &&
                            identity.url == parent.url &&
                            identity.itemUrl == current.url &&
                            current.mangaId == parent.id,
                    ) { "Secondary identity changed" }
                }
                if (!decision.commit {
                        secondaryWriter().write(decision.mutations) { decision.isCurrentContext }
                    }
                ) {
                    return@withNonCancellableContext Result.Success
                }
            }
            deleteCompletedPublic(
                read,
                chaptersToUpdate.filter { item ->
                    decision == null ||
                        decision.permitsEffects(
                            decision.identities.single { it.itemId == item.id },
                        )
                },
                permitsEffects = {
                    decision?.isCurrentContext ?: publicSession?.permitsLegacyWrites ?: (
                        privacyGeneration == ContentPrivacyBoundary.generation &&
                            !ContentPrivacyBoundary.isChanging &&
                            ContentSessions.provider == null &&
                            providerGeneration == ContentSessions.providerGeneration
                        )
                },
                expected = decision?.identities.orEmpty(),
            )
            Result.Success
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.InternalError(e)
        }
    }

    suspend fun onCommitted(read: Boolean, session: ContentSession, vararg chapters: Chapter) =
        withNonCancellableContext {
            if (session.permitsEffects(Field.COMPLETION, read)) {
                deleteCompletedPublic(
                    read,
                    chapters.filterNot {
                        it.read
                    },
                    { session.permitsEffects(Field.COMPLETION, read) },
                )
            }
        }

    private suspend fun deleteCompletedPublic(
        read: Boolean,
        chapters: List<Chapter>,
        permitsEffects: () -> Boolean = { true },
        expected: List<SecondaryContentIdentity> = emptyList(),
    ) {
        if (chapters.isEmpty() || !read || !permitsEffects()) return
        if (!downloadPreferences.removeAfterMarkedAsRead().get()) return
        chapters.groupBy { it.mangaId }.forEach { (parentId, items) ->
            val parent = mangaRepository.getMangaById(parentId)
            if (!permitsEffects()) return
            if (expected.filter { it.editionId == parentId }.any {
                    it.sourceId != parent.source || it.url != parent.url
                }
            ) {
                return
            }
            val currentItems = items.mapNotNull { item ->
                val current = chapterRepository.getChapterById(item.id)
                if (!permitsEffects()) return
                current?.takeIf {
                    it.id == item.id && it.mangaId == parentId && it.url == item.url && it.read
                }
            }
            if (!permitsEffects()) return
            if (currentItems.isNotEmpty()) {
                deleteDownload.awaitAll(parent, *currentItems.toTypedArray())
            }
        }
    }

    suspend fun await(mangaId: Long, read: Boolean): Result {
        val invocation = Invocation()
        return withNonCancellableContext {
            val children = chapterRepository.getChapterByMangaId(mangaId).toTypedArray()
            awaitCaptured(read, children, null, null, null, invocation)
        }
    }

    suspend fun await(manga: Manga, read: Boolean) =
        await(manga.id, read)

    sealed interface Result {
        data object Success : Result
        data object NoChapters : Result
        data class InternalError(val error: Throwable) : Result
    }
}
