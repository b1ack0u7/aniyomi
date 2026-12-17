package aniyomi.domain.sync.causal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.track.model.TrackingIdentity
import java.security.MessageDigest
import java.util.UUID

data class TrackerIncomingTrack(
    val id: Long,
    val parentId: Long,
    val trackerId: Long,
    val remoteId: Long,
    val libraryId: Long?,
    val title: String,
    val progress: Double,
    val total: Long,
    val status: Long,
    val score: Double,
    val remoteUrl: String,
    val startDate: Long,
    val finishDate: Long,
    val private: Boolean,
) {
    val identity get() = TrackingIdentity(id, parentId, trackerId, remoteId, libraryId, remoteUrl)
}

data class TrackerIncomingChild(
    val identity: SecondaryContentIdentity,
    val name: String,
    val number: Double,
    val completed: Boolean,
    val position: Long,
    val version: Long,
)

data class TrackerIncomingLocal(
    val stack: Stack,
    val title: String,
    val parent: SecondaryContentIdentity,
    val trackerId: Long,
    val track: TrackerIncomingTrack?,
    val trackGeneration: Long?,
    val children: List<TrackerIncomingChild>,
)

data class TrackerIncomingCommit(
    val planId: String,
    val local: TrackerIncomingLocal,
    val remote: TrackerIncomingTrack,
    val snapshot: ContentDecisionSnapshot?,
    val commands: List<SyncCommand>,
    val choices: Map<Long, Boolean>,
) {
    val fingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(
            listOf(
                planId,
                local.copy(
                    parent = local.parent.canonicalTrackerIdentity(),
                    children = local.children.sortedBy { it.identity.itemId }.map {
                        it.copy(identity = it.identity.canonicalTrackerIdentity())
                    },
                ),
                remote,
                snapshot?.scope,
                commands.map { listOf(it.payload, it.basis.sorted(), it.operationId) },
                choices.toSortedMap(),
            ).toString().toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
}

enum class TrackerIncomingResult { APPLIED, ALREADY_APPLIED }

/** A response can only produce a preview for the exact observation captured before its request. */
class TrackerIncomingObservation private constructor(
    val local: TrackerIncomingLocal,
    private val provider: ContentSyncProvider?,
    private val providerGeneration: Long,
    private val privacyGeneration: Long,
    private val target: ContentSyncTarget?,
    private val targets: Map<Long, ContentSyncTarget?>,
    private val snapshot: ContentDecisionSnapshot?,
    private val externalCurrent: () -> Boolean,
) {
    @Volatile
    private var closed = false

    val isCurrent: Boolean get() = !closed &&
        externalCurrent() &&
        provider === ContentSessions.provider &&
        providerGeneration == ContentSessions.providerGeneration &&
        privacyGeneration == ContentPrivacyBoundary.generation &&
        !ContentPrivacyBoundary.isChanging &&
        (target == null || target.repository.scope == snapshot?.scope)

    fun close() {
        closed = true
    }

    suspend fun validate() {
        check(isCurrent) { "Tracker observation expired" }
        require(provider?.target(local.stack, local.parent.editionId, -1L) == target) { "Tracker target changed" }
        for ((id, observed) in targets) {
            require(provider?.target(local.stack, local.parent.editionId, id) == observed) {
                "Tracker child binding changed"
            }
        }
        require(target != null || provider?.organizationTarget(local.stack) == null) {
            "Tracker target requires incorporation"
        }
        if (target == null) local.requireLegacyTrackerBindings()
        check(isCurrent) { "Tracker observation expired" }
    }

    suspend fun preview(remote: TrackerIncomingTrack): TrackerIncomingPlan {
        validate()
        require(remote.parentId == local.parent.editionId && remote.trackerId == local.trackerId)
        require(remote.progress.isFinite() && remote.progress >= 0) { "Invalid tracker progress" }
        local.track?.let {
            require(it.identity.acceptsLibraryResolution(remote.identity)) { "Tracker association changed" }
        }
        return TrackerIncomingPlan(this, remote, target?.repository, snapshot, targets)
    }

    companion object {
        suspend fun open(
            local: TrackerIncomingLocal,
            isCurrent: () -> Boolean,
        ): TrackerIncomingObservation {
            check(isCurrent() && !ContentPrivacyBoundary.isChanging) { "Tracker observation is private or expired" }
            val provider = ContentSessions.provider
            val generation = ContentSessions.providerGeneration
            val privacy = ContentPrivacyBoundary.generation
            fun current() = isCurrent() &&
                provider === ContentSessions.provider &&
                generation == ContentSessions.providerGeneration &&
                privacy == ContentPrivacyBoundary.generation &&
                !ContentPrivacyBoundary.isChanging
            check(current())
            val target = provider?.target(local.stack, local.parent.editionId, -1L)
            require(target != null || provider?.organizationTarget(local.stack) == null) {
                "Tracker target requires incorporation"
            }
            if (target == null) local.requireLegacyTrackerBindings()
            if (target != null) {
                require(target.edition.stack == local.stack && target.item == null)
                require(target.edition.sourceId == local.parent.sourceId && target.edition.url == local.parent.url)
            }
            val targets = local.children.associate { child ->
                val selected = provider?.target(local.stack, local.parent.editionId, child.identity.itemId)
                require((selected == null) == (target == null)) { "Partially incorporated tracker target" }
                selected?.let {
                    require(it.repository === target?.repository && it.edition == requireNotNull(target).edition)
                    require(it.item?.editionId == it.edition.id && it.item?.url == child.identity.itemUrl)
                }
                child.identity.itemId to selected
            }
            val snapshot = target?.repository?.captureContentDecision(
                target.edition,
                local.parent.editionId,
                null,
                null,
                ::current,
            )
            require(snapshot == null || requireNotNull(target).edition.id !in snapshot.state.blockedEditions) {
                "Tracker target requires conflict review"
            }
            check(current())
            return TrackerIncomingObservation(
                local,
                provider,
                generation,
                privacy,
                target,
                targets,
                snapshot,
                isCurrent,
            ).also { it.validate() }
        }
    }
}

class TrackerIncomingPlan internal constructor(
    private val observation: TrackerIncomingObservation,
    val remote: TrackerIncomingTrack,
    private val repository: SyncPersistence?,
    private val snapshot: ContentDecisionSnapshot?,
    private val targets: Map<Long, ContentSyncTarget?>,
) {
    val local get() = observation.local
    val isCurrent get() = observation.isCurrent
    val differences get() = local.children.filter {
        it.number.isFinite() && it.number >= 0 && it.completed != (it.number <= remote.progress)
    }
    private val mutex = Mutex()
    private var commit: TrackerIncomingCommit? = null

    fun close() = observation.close()

    suspend fun confirm(
        selectedIds: Set<Long>,
        legacyCommit: suspend (TrackerIncomingCommit, () -> Boolean) -> TrackerIncomingResult,
    ): TrackerIncomingResult {
        val frozenSelected = selectedIds.toSet()
        return mutex.withLock {
            observation.validate()
            require(frozenSelected.all { id -> differences.any { it.identity.itemId == id } })
            val choices = differences.filter { it.identity.itemId in frozenSelected }.associate {
                it.identity.itemId to (it.number <= remote.progress)
            }
            val prepared = commit?.also {
                require(it.choices == choices) { "Tracker retry changed the decision" }
            } ?: run {
                val commands = choices.mapNotNull { (id, completed) ->
                    val target = targets[id] ?: return@mapNotNull null
                    val state = requireNotNull(snapshot).state
                    val edition = target.edition.id
                    val item = requireNotNull(target.item).id
                    val cycle = state.itemCycles[item] ?: CycleRef(
                        state.editionCycles[edition] ?: ProgressCycles.editionRoot(
                            target.edition.collectionId,
                            local.stack,
                            edition,
                        ),
                        ProgressCycles.itemRoot(
                            state.editionCycles[edition] ?: ProgressCycles.editionRoot(
                                target.edition.collectionId,
                                local.stack,
                                edition,
                            ),
                            item,
                        ),
                    )
                    val field = FieldRef(Field.COMPLETION, edition, item, cycle = cycle)
                    SyncCommand(
                        SetCompletion(edition, item, cycle, completed, false),
                        state.registers[field]?.provenance.orEmpty(),
                        UUID.randomUUID().toString(),
                    )
                }
                TrackerIncomingCommit(UUID.randomUUID().toString(), local, remote, snapshot, commands, choices)
                    .also { commit = it }
            }
            if (repository == null) {
                legacyCommit(prepared, { isCurrent })
            } else {
                repository.commitTrackerIncoming(prepared, { isCurrent })
            }
        }
    }
}

private fun SecondaryContentIdentity.canonicalTrackerIdentity() = copy(
    editionBindings = editionBindings?.toSortedSet(),
    itemBindings = itemBindings?.toSortedSet(),
)

private fun TrackerIncomingLocal.requireLegacyTrackerBindings() {
    require(
        parent.editionBindings?.isEmpty() == true &&
            children.all {
                it.identity.editionBindings?.isEmpty() == true && it.identity.itemBindings?.isEmpty() == true
            },
    ) { "An enrolled or unobserved tracker target cannot use legacy admission" }
}
