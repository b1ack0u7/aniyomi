package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.data.sync.causal.AnimeSeasonPresentationWriter
import aniyomi.data.sync.causal.AnimeSeasonPresentationWriter.Observation
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import aniyomi.domain.sync.causal.ContentSyncTarget
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.ObservedAnime
import tachiyomi.domain.items.season.interactor.SeasonPresentation
import tachiyomi.domain.library.service.LibraryPreferences
import java.util.concurrent.atomic.AtomicReference

internal class SeasonDefaultsWorkflow(
    private val writer: AnimeSeasonPresentationWriter,
    private val store: AndroidPreferenceStore,
    private val libraryPreferences: LibraryPreferences,
    private val downloadedOnly: Preference<Boolean>,
    private val isPrivate: (Long) -> Boolean,
    private val sourceLabel: (Long) -> String,
    private val sourceOwnershipGeneration: () -> Long,
) {
    class Origin internal constructor(
        internal val donor: Destination,
        internal val context: Context,
        internal val downloadedMode: AndroidPreferenceStore.Comparison,
    )

    class Draft internal constructor(
        internal val origin: Origin,
        internal val donor: Destination,
        val presentation: SeasonPresentation,
        internal val previous: AndroidPreferenceStore.Comparison,
        internal val values: Map<String, Any>,
    ) {
        val matchesCurrentDefaults: Boolean get() = previous.contains(values)
    }

    class Preview internal constructor(
        val draft: Draft,
        val destinations: List<Destination>,
        val excludedCount: Int,
    )

    class Destination internal constructor(
        internal val row: Observation,
        internal val target: ContentSyncTarget?,
        val source: String = "",
    ) {
        val id get() = row.identity.editionId
        val title get() = row.title

        fun matches(presentation: SeasonPresentation): Boolean = row.flags and presentation.mask == presentation.bits
    }

    internal class Context(
        val provider: ContentSyncProvider?,
        val repository: SyncPersistence?,
        val scope: SyncScope?,
        val isCurrent: () -> Boolean,
    ) {
        suspend fun checkRepository() {
            check(isCurrent() && provider?.organizationTarget(Stack.ANIME) === repository && isCurrent())
        }

        suspend fun target(row: Observation): ContentSyncTarget? {
            check(isCurrent())
            val target = provider?.target(Stack.ANIME, row.identity.editionId, -1)
            check(isCurrent())
            return target
        }

        fun accepts(row: Observation, target: ContentSyncTarget?): Boolean =
            (
                target == null ||
                    target.repository === repository &&
                    target.item == null &&
                    target.edition.stack == Stack.ANIME
                ) &&
                row.matchesTarget(scope, target?.edition)
    }

    suspend fun observeOrigin(displayed: ObservedAnime, isCurrent: () -> Boolean): Origin {
        val shown = displayed.anime
        val lifetime = requireNotNull(displayed.editionGeneration)
        val privacy = ContentPrivacyBoundary.generation
        val generation = ContentSessions.providerGeneration
        val sourceOwnership = sourceOwnershipGeneration()
        val provider = ContentSessions.provider
        val owner = provider?.historyIntentOwner(Stack.ANIME)
        fun current() = isCurrent() &&
            ContentSessions.providerGeneration == generation &&
            ContentSessions.provider === provider &&
            ContentPrivacyBoundary.generation == privacy &&
            !ContentPrivacyBoundary.isChanging &&
            sourceOwnershipGeneration() == sourceOwnership &&
            provider?.historyIntentOwner(Stack.ANIME) == owner
        check(current())
        val repository = provider?.organizationTarget(Stack.ANIME)
        check(provider == null || repository?.organizationStack == Stack.ANIME)
        val scope = repository?.scope
        val context = Context(provider, repository, scope) { current() && repository?.scope == scope }
        val downloadedMode = store.compareKeys(setOf(downloadedOnly.key()))
        val row = writer.observe(shown.id, context.isCurrent)
        check(row.identity.editionGeneration == lifetime)
        check(
            row.matchesRendered(
                shown.id,
                shown.source,
                shown.url,
                shown.title,
                shown.seasonFlags,
                SeasonPresentation.ALL_MASK,
            ),
        )
        val target = context.target(row)
        check(context.accepts(row, target))
        check(context.isCurrent() && store.isCompared(downloadedMode))
        return Origin(Destination(row, target), context, downloadedMode)
    }

    suspend fun begin(origin: Origin, shown: Anime, shownDownloadedOnly: Boolean, isCurrent: () -> Boolean): Draft {
        val context = origin.context
        check(
            isCurrent() &&
                context.isCurrent() &&
                downloadedOnly.get() == shownDownloadedOnly &&
                store.isCompared(origin.downloadedMode),
        )
        val presentation = SeasonPresentation.fromDisplayed(shown.seasonFlags, shownDownloadedOnly)
        val values = libraryPreferences.seasonDefaultValues(presentation.bits, !shownDownloadedOnly)
        val keys = libraryPreferences.seasonDefaultValues(0L, includeDownloadFilter = true).keys + downloadedOnly.key()
        val previous = store.compareKeys(keys)
        check(store.isCompared(origin.downloadedMode))
        val row = writer.observe(shown.id) { isCurrent() && context.isCurrent() }
        check(origin.donor.row.sameLifetime(row))
        check(row.matchesRendered(shown.id, shown.source, shown.url, shown.title, shown.seasonFlags, presentation.mask))
        val target = context.target(row)
        check(target == origin.donor.target && context.accepts(row, target))
        val draft = Draft(origin, Destination(row, target), presentation, previous, values)
        check(current(draft, emptyList(), isCurrent))
        return draft
    }

    suspend fun preview(draft: Draft, isCurrent: () -> Boolean): Preview {
        fun current() = current(draft, emptyList(), isCurrent)
        val context = draft.origin.context
        validateTargets(draft, emptyList(), ::current)
        val candidates = writer.candidates(draft.donor.row, draft.presentation.mask, { true }, ::current)
        val destinations = candidates.eligible.mapNotNull { row ->
            check(current())
            val target = context.target(row)
            if (context.accepts(row, target)) {
                Destination(row, target, sourceLabel(row.identity.sourceId))
            } else {
                null
            }
        }.sortedWith(compareBy(Destination::title, Destination::id))
        check(current(draft, destinations, isCurrent))
        return Preview(draft, destinations, candidates.excluded + candidates.eligible.size - destinations.size)
    }

    suspend fun save(draft: Draft, isCurrent: () -> Boolean): AndroidPreferenceStore.CommitResult {
        fun current() = current(draft, emptyList(), isCurrent)
        validateTargets(draft, emptyList(), ::current)
        return writer.withObservedDonor(draft.donor.row, draft.presentation.mask, ::current) {
            store.commitCompared(draft.previous, draft.values, ::current)
        }
    }

    suspend fun apply(preview: Preview, selected: Set<Long>, isCurrent: () -> Boolean) {
        val destinations = preview.destinations.filter { it.id in selected }
        require(selected.isNotEmpty() && destinations.size == selected.size)
        fun current() = current(preview.draft, destinations, isCurrent)
        validateTargets(preview.draft, destinations, ::current)
        writer.apply(preview.draft.donor.row, destinations.map { it.row }, preview.draft.presentation, ::current)
    }

    private fun current(draft: Draft, destinations: List<Destination>, isCurrent: () -> Boolean): Boolean =
        isCurrent() &&
            draft.origin.context.isCurrent() &&
            store.isCompared(draft.previous) &&
            isCurrent() &&
            draft.origin.context.isCurrent()

    private suspend fun validateTargets(draft: Draft, destinations: List<Destination>, isCurrent: () -> Boolean) {
        check(isCurrent())
        val context = draft.origin.context
        context.checkRepository()
        (listOf(draft.donor) + destinations).distinctBy { it.id }.forEach { destination ->
            check(isCurrent() && context.target(destination.row) == destination.target)
        }
        context.checkRepository()
        check(isCurrent())
    }
}

internal class SeasonDefaultsActionOwner<T : Any> {
    private val owner = AtomicReference<T?>()

    fun claim(dialog: T, isShown: () -> Boolean): Boolean {
        while (true) {
            val previous = owner.get()
            if (previous === dialog || !isShown()) return false
            if (owner.compareAndSet(previous, dialog)) return true
        }
    }

    fun owns(dialog: T): Boolean = owner.get() === dialog

    fun release(dialog: T) {
        owner.compareAndSet(dialog, null)
    }
}
