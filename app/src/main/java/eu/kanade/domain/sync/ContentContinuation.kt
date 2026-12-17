package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.ContentCaptureReadiness
import aniyomi.domain.sync.causal.ContentContinuationSnapshot
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSession
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.Value
import aniyomi.domain.sync.causal.identityHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

internal sealed interface ContentContinuationSelection {
    val available: Boolean?
        get() = when (this) {
            Legacy -> null
            Unavailable, Blocked -> false
            is Target -> true
        }

    val hasConflict: Boolean
        get() = this is Blocked

    data object Legacy : ContentContinuationSelection
    data object Unavailable : ContentContinuationSelection
    data object Blocked : ContentContinuationSelection
    data class Target(val localId: Long, val url: String, val observation: String) : ContentContinuationSelection
}

@Serializable
internal data class ContentContinuationObservation(
    val scope: SyncScope,
    val edition: EditionKey,
    val item: ItemKey,
    val cycle: CycleRef,
    val basis: Set<String>,
    val positionBasis: Set<String>,
    val ownerHash: String,
    val editionGeneration: Long,
    val itemGeneration: Long,
)

internal object ContentContinuation {
    const val EXTRA = "sync_content_continuation"
    const val READER_APPLIED = "reader_applied_sync_continuation"
    const val PLAYER_APPLIED = "player_applied_sync_continuation"

    private val observationGeneration = AtomicLong()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun changes(stack: Stack): Flow<Long> = ContentSessions.providerChanges.flatMapLatest {
        val provider = ContentSessions.provider
        val generation = ContentSessions.providerGeneration
        (provider?.continuationChanges(stack)?.map { Unit } ?: emptyFlow())
            .onStart { emit(Unit) }
            .filter { ContentSessions.provider === provider && ContentSessions.providerGeneration == generation }
    }.map { observationGeneration.incrementAndGet() }.conflate()

    internal fun activeItem(
        original: Long,
        observation: String?,
        applied: String?,
        savedItem: Long?,
        hasSavedSession: (Long) -> Boolean,
    ): Long? = if (observation == null || applied != observation) {
        original
    } else {
        savedItem?.takeIf { it >= 0 && hasSavedSession(it) }
    }

    internal fun missingProvider(initialProvider: Boolean, state: LibrarySyncState?): ContentContinuationSelection {
        val guarded = state?.let {
            it.enabled || it.profileReadFailed || it.switchingProfile || it.differentProfileOwner || it.capturingOffline
        } == true
        return if (initialProvider || guarded) {
            ContentContinuationSelection.Unavailable
        } else {
            ContentContinuationSelection.Legacy
        }
    }

    private data class Capture(val snapshot: ContentContinuationSnapshot, val current: () -> Boolean)

    private suspend fun capture(stack: Stack, editionId: Long, current: () -> Boolean): Capture {
        val provider = requireNotNull(ContentSessions.provider)
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val owner = requireNotNull(provider.historyIntentOwner(stack))
        fun eligible() = current() &&
            ContentSessions.provider === provider &&
            ContentSessions.providerGeneration == generation &&
            ContentPrivacyBoundary.generation == privacy &&
            !ContentPrivacyBoundary.isChanging &&
            provider.historyIntentOwner(stack) == owner
        check(eligible())
        val snapshot = requireNotNull(provider.captureContinuation(stack, editionId, ::eligible))
        require(
            snapshot.editionLocalId == editionId &&
                snapshot.edition.stack == stack &&
                snapshot.edition.collectionId == snapshot.scope.collectionId,
        )
        check(eligible())
        return Capture(snapshot.copy(owner = owner), ::eligible)
    }

    internal suspend fun observe(
        stack: Stack,
        editionId: Long,
        current: () -> Boolean,
    ): ContentContinuationSnapshot {
        val capture = capture(stack, editionId, current)
        check(capture.current())
        return capture.snapshot
    }

    suspend fun select(
        stack: Stack,
        editionId: Long,
        private: Boolean,
        current: () -> Boolean,
    ): ContentContinuationSelection {
        if (!current()) return ContentContinuationSelection.Unavailable
        if (private) return ContentContinuationSelection.Legacy
        return try {
            val initial = ContentSessions.provider
            (initial as? ContentCaptureReadiness)?.awaitCaptureReady()
            if (!current()) return ContentContinuationSelection.Unavailable
            val provider = ContentSessions.provider
                ?: return missingProvider(initial != null, LibrarySyncPlatform.runtime()?.state?.value)
            val generation = ContentSessions.providerGeneration
            if (provider.permitsLocalContent(stack, editionId, -1L)) {
                return if (current() &&
                    ContentSessions.provider === provider &&
                    ContentSessions.providerGeneration == generation &&
                    !ContentPrivacyBoundary.isChanging
                ) {
                    ContentContinuationSelection.Legacy
                } else {
                    ContentContinuationSelection.Unavailable
                }
            }
            val capture = capture(stack, editionId, current)
            if (capture.current()) select(capture.snapshot) else ContentContinuationSelection.Unavailable
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ContentContinuationSelection.Unavailable
        }
    }

    internal fun select(snapshot: ContentContinuationSnapshot): ContentContinuationSelection {
        val state = snapshot.state
        val owner = snapshot.owner ?: return ContentContinuationSelection.Unavailable
        if (snapshot.edition.sourceId == 0L) return ContentContinuationSelection.Unavailable
        val edition = state.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
        if (edition in state.blockedEditions) return ContentContinuationSelection.Blocked
        val editionCycle = state.editionCycles[edition] ?: return if (snapshot.catalogUnadmitted) {
            ContentContinuationSelection.Legacy
        } else {
            ContentContinuationSelection.Unavailable
        }
        val field = FieldRef(Field.CONTINUE, edition, cycle = CycleRef(editionCycle, "continue"))
        val register = state.registers[field] ?: return ContentContinuationSelection.Legacy
        if (register.conflictId != null) return ContentContinuationSelection.Blocked
        val candidate = register.candidates.singleOrNull() ?: return ContentContinuationSelection.Unavailable
        val value = candidate.value as? Value.NullableIdValue ?: return ContentContinuationSelection.Unavailable
        val itemId = value.id ?: return ContentContinuationSelection.Legacy
        val item = snapshot.continuationItems[itemId]?.singleOrNull()
            ?: return ContentContinuationSelection.Unavailable
        val cycle = state.itemCycles[itemId] ?: return ContentContinuationSelection.Unavailable
        val itemEdition = state.editionAliases[item.key.editionId] ?: item.key.editionId
        val canonicalItem = state.itemAliases[item.key.id] ?: item.key.id
        if (cycle.editionCycleId != editionCycle || itemEdition != edition || canonicalItem != itemId) {
            return ContentContinuationSelection.Unavailable
        }
        val positionField = FieldRef(Field.POSITION, edition, itemId, cycle = cycle)
        val positionBasis = state.registers[positionField]?.provenance
            ?: return ContentContinuationSelection.Unavailable
        val observation = ContentContinuationObservation(
            snapshot.scope, snapshot.edition, item.key, cycle, register.provenance, positionBasis,
            identityHash("aniyomi/continuation-owner", owner), snapshot.editionGeneration, item.generation,
        )
        if (position(snapshot, observation) == null) return ContentContinuationSelection.Unavailable
        return ContentContinuationSelection.Target(item.localId, item.key.url, Json.encodeToString(observation))
    }

    suspend fun validate(
        encoded: String,
        stack: Stack,
        editionId: Long,
        itemId: Long,
        private: Boolean,
        session: ContentSession,
        current: () -> Boolean,
    ): Position {
        check(!private && current()) { "Continuation context expired" }
        val expected = Json.decodeFromString<ContentContinuationObservation>(encoded)
        require(expected.edition.stack == stack)
        val capture = capture(stack, editionId, current)
        val position = requireNotNull(validate(capture.snapshot, expected, itemId))
        check(
            session.matchesContinuationObservation(
                expected.scope,
                expected.edition,
                expected.item,
                expected.cycle,
                expected.basis,
                expected.positionBasis,
                capture.snapshot.owner,
            ),
        ) { "Continuation changed before its session opened" }
        return position.also { check(capture.current()) { "Continuation context expired" } }
    }

    suspend fun restore(
        encoded: String,
        stack: Stack,
        editionId: Long,
        itemId: Long,
        session: ContentSession,
        current: () -> Boolean,
    ): Position {
        val original = Json.decodeFromString<ContentContinuationObservation>(encoded)
        require(original.edition.stack == stack)
        val capture = capture(stack, editionId, current)
        val snapshot = capture.snapshot
        val selected = select(snapshot) as? ContentContinuationSelection.Target
            ?: error("Continuation is unavailable")
        val actual = Json.decodeFromString<ContentContinuationObservation>(selected.observation)
        check(selected.localId == itemId && actual.scope == original.scope && actual.edition == original.edition)
        check(actual.ownerHash == original.ownerHash && actual.editionGeneration == original.editionGeneration)
        if (actual.item == original.item) check(actual.itemGeneration == original.itemGeneration)
        check(
            session.ownsRestoredContinuation(
                actual.scope,
                actual.edition,
                actual.item,
                actual.cycle,
                actual.basis,
                actual.positionBasis,
                snapshot.owner,
            ),
        )
        return requireNotNull(position(snapshot, actual)).also {
            check(capture.current()) { "Continuation context expired" }
        }
    }

    internal fun validate(
        snapshot: ContentContinuationSnapshot,
        expected: ContentContinuationObservation,
        itemId: Long,
    ): Position? {
        val selected = select(snapshot) as? ContentContinuationSelection.Target ?: return null
        val actual = Json.decodeFromString<ContentContinuationObservation>(selected.observation)
        if (actual != expected || selected.localId != itemId) return null
        return position(snapshot, expected)
    }

    private fun position(
        snapshot: ContentContinuationSnapshot,
        observation: ContentContinuationObservation,
    ): Position? {
        val edition = snapshot.state.editionAliases[observation.item.editionId] ?: observation.item.editionId
        val item = snapshot.state.itemAliases[observation.item.id] ?: observation.item.id
        val field = FieldRef(Field.POSITION, edition, item, cycle = observation.cycle)
        val register = snapshot.state.registers[field] ?: return null
        if (register.conflictId != null) return null
        val position = (register.candidates.singleOrNull()?.value as? Value.PositionValue)?.position ?: return null
        return position.takeIf {
            when (it) {
                is Position.Pages -> snapshot.edition.stack == Stack.MANGA && it.pageIndex in 0..Int.MAX_VALUE.toLong()
                is Position.Milliseconds -> snapshot.edition.stack == Stack.ANIME && it.positionMs >= 0
            }
        }
    }
}
