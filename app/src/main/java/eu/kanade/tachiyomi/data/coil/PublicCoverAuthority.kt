package eu.kanade.tachiyomi.data.coil

import aniyomi.data.sync.causal.getBindingSnapshotsForLocal
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Source
import okio.buffer
import okio.sink
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Cover DTOs may contain RAM favorite edits; only the current public row can authorize promotion. */
internal class PublicCoverAuthority(
    private val privateNow: () -> Boolean,
    private val allowMissingRowCache: Boolean = false,
    private val read: suspend () -> Observation?,
) {
    internal data class Identity(val editionUrl: String, val generation: Long, val bindings: Set<String>)
    internal data class Observation(val identity: Identity, val favorite: Boolean)

    private val privacyGeneration = ContentPrivacyBoundary.generation
    private val providerGeneration = ContentSessions.providerGeneration
    private val originPrivate = privateNow()
    private val mutex = Mutex()
    private var observed: Identity? = null
    private var closed = false

    @Volatile
    private var originClosed = false

    @Volatile
    private var physicalExpired = false

    fun diskWritesAllowed(): Boolean {
        if (originClosed || physicalExpired) return false
        val current = !originPrivate &&
            !privateNow() &&
            privacyGeneration == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging &&
            providerGeneration == ContentSessions.providerGeneration
        if (!current) originClosed = true
        return current
    }

    private fun current() = !closed && diskWritesAllowed()

    suspend fun eligible(): Boolean = mutex.withLock {
        if (!current()) {
            closed = true
            return@withLock false
        }
        try {
            val public = read()
            if (!current() || public == null || observed?.let { it != public.identity } == true) {
                if ((public == null && !allowMissingRowCache) ||
                    observed != null &&
                    (public == null || observed != public.identity)
                ) {
                    physicalExpired = true
                }
                closed = true
                return@withLock false
            }
            if (observed == null) observed = public.identity
            public.favorite
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            closed = true
            if (!allowMissingRowCache || observed != null) physicalExpired = true
            false
        }
    }

    companion object {
        fun manga(id: Long, source: Long, imageUrl: String?, editionUrl: String? = null): PublicCoverAccess {
            val privacy = Injekt.get<GetMangaIncognitoState>()
            val authority = PublicCoverAuthority({ privacy.await(source) }, allowMissingRowCache = id <= 0L) {
                Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                    val row = mangaQueries.getMangaById(id).executeAsOneOrNull() ?: return@await null
                    if (row.source_id != source ||
                        row.remote_cover != imageUrl ||
                        editionUrl?.let { it != row.remote_url } == true
                    ) {
                        return@await null
                    }
                    val generation = syncIncorporationQueries.generation("edition", id).executeAsOneOrNull()
                        ?: return@await null
                    Observation(
                        Identity(
                            row.remote_url,
                            generation,
                            syncQueries.getBindingSnapshotsForLocal("edition", id)
                                .map { it.toString() }.toSet(),
                        ),
                        row.favorite,
                    )
                }
            }
            return PublicCoverAccess(authority::eligible, authority::diskWritesAllowed)
        }

        fun anime(
            id: Long,
            source: Long,
            imageUrl: String?,
            editionUrl: String? = null,
            background: Boolean = false,
        ): PublicCoverAccess {
            val privacy = Injekt.get<GetAnimeIncognitoState>()
            val authority = PublicCoverAuthority({ privacy.await(source) }, allowMissingRowCache = id <= 0L) {
                Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                    val row = animeQueries.getAnimeById(id).executeAsOneOrNull() ?: return@await null
                    val currentImage = if (background) row.remote_background else row.remote_cover
                    if (row.source_id != source ||
                        currentImage != imageUrl ||
                        editionUrl?.let { it != row.remote_url } == true
                    ) {
                        return@await null
                    }
                    val generation = syncIncorporationQueries.generation("edition", id).executeAsOneOrNull()
                        ?: return@await null
                    Observation(
                        Identity(
                            row.remote_url,
                            generation,
                            syncQueries.getBindingSnapshotsForLocal("edition", id)
                                .map { it.toString() }.toSet(),
                        ),
                        row.favorite,
                    )
                }
            }
            return PublicCoverAccess(authority::eligible, authority::diskWritesAllowed)
        }
    }
}

internal class PublicCoverAccess(
    val eligible: suspend () -> Boolean,
    val diskWritesAllowed: () -> Boolean,
)

internal suspend fun writePublicCover(
    input: Source,
    cacheFile: File,
    eligible: suspend () -> Boolean,
): Boolean {
    if (!eligible()) return false
    val bytes = input.buffer().readByteArray()
    if (!eligible()) return false
    cacheFile.parentFile?.mkdirs()
    val temporary = File.createTempFile(".cover-", ".tmp", cacheFile.parentFile)
    try {
        temporary.sink().buffer().use { it.write(bytes) }
        if (!eligible()) return false
        Files.move(
            temporary.toPath(),
            cacheFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        return true
    } finally {
        temporary.delete()
    }
}
