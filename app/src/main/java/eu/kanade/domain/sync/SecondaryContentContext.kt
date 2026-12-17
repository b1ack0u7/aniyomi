package eu.kanade.domain.sync

import aniyomi.data.sync.causal.AnimeSecondaryContentWriter
import aniyomi.data.sync.causal.MangaSecondaryContentWriter
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.SecondaryContentSession
import aniyomi.domain.sync.causal.SecondaryContentWriter
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** List decisions retain their rendered origin; private fields exist only in this view's RAM. */
class SecondaryContentContext(
    private val stack: Stack,
    private val scope: CoroutineScope,
    private val privateNow: (Long?) -> Boolean,
    private val privateChanges: (Long?) -> Flow<Boolean>,
    onBlocked: (() -> Unit)? = null,
    private val legacyWriter: () -> SecondaryContentWriter = {
        when (stack) {
            Stack.MANGA -> MangaSecondaryContentWriter(Injekt.get())
            Stack.ANIME -> AnimeSecondaryContentWriter(Injekt.get())
        }
    },
    private val deferContent: Boolean = false,
) {
    class Selection internal constructor(
        internal val owner: Any,
        val identities: List<SecondaryContentIdentity>,
        val isPrivate: Boolean,
    )

    private val blocked = onBlocked ?: ::showSecondaryRouteBlocked
    private val decisions = Mutex()

    @Volatile
    private var session = SecondaryContentSession(stack)

    @Volatile
    private var owner = Any()

    @Volatile
    private var generation = ContentSessions.providerGeneration

    @Volatile
    private var privacyGeneration = ContentPrivacyBoundary.generation

    @Volatile
    private var provider = ContentSessions.provider

    @Volatile
    private var initialPrivate = privateNow(null)

    @Volatile
    var usesDeferredLibraryContent = deferContent && !initialPrivate
        private set
    private val sourcePrivacy = ConcurrentHashMap<Long, Boolean>()
    private val identities = ConcurrentHashMap<Pair<Long, Long>, SecondaryContentIdentity>()
    private val membershipLifetimes = ConcurrentHashMap<Long, String>()
    private val progressSessions = ConcurrentHashMap<Long, PrivateProgressSession>()
    private val progressWatchers = ConcurrentHashMap<Long, Job>()
    private val progressItemIdentities = ConcurrentHashMap<Pair<Long, Long>, SecondaryContentIdentity>()
    private val edits = ConcurrentHashMap<SecondaryContentIdentity, SecondaryContentMutation>()
    private val watchers = CopyOnWriteArrayList<Job>()

    @Volatile
    private var closed = false

    @Volatile
    private var disposed = false
    private val revisions = MutableStateFlow(0L)
    val updates = revisions.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            privateChanges(null).collect { observeContextChange() }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ContentPrivacyBoundary.changes.collect { observeContextChange() }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ContentSessions.providerChanges.collect { observeContextChange() }
        }
    }

    private fun observeContextChange() {
        if (disposed) return
        pruneExpiredProgressSessions()
        val current = active()
        if (!current && !ContentPrivacyBoundary.isChanging) revisions.update { it + 1 }
    }

    private fun pruneExpiredProgressSessions(forceAll: Boolean = false) {
        if (!forceAll && ContentPrivacyBoundary.isChanging) return
        val expired = synchronized(this) {
            val toClose = mutableListOf<PrivateProgressSession>()
            val jobs = mutableListOf<Job>()
            val expiredEditions = progressSessions.entries
                .filter { (_, session) ->
                    forceAll ||
                        disposed ||
                        generation != ContentSessions.providerGeneration ||
                        provider !== ContentSessions.provider ||
                        !privateNow(session.sourceId)
                }
                .map { it.key }
            expiredEditions.forEach { editionId ->
                progressSessions.remove(editionId)?.let { toClose += it }
                progressWatchers.remove(editionId)?.let { jobs += it }
                progressItemIdentities.keys.removeAll { it.first == editionId }
            }
            toClose to jobs
        }
        expired.second.forEach { it.cancel() }
        expired.first.forEach { it.close() }
    }

    private fun matchesCurrent(): Boolean = !closed &&
        !disposed &&
        !ContentPrivacyBoundary.isChanging &&
        generation == ContentSessions.providerGeneration &&
        provider === ContentSessions.provider &&
        privacyGeneration == ContentPrivacyBoundary.generation &&
        initialPrivate == privateNow(null) &&
        session.isCurrent &&
        sourcePrivacy.all { (source, origin) -> origin == privateNow(source) }

    private fun active(): Boolean {
        val valid = matchesCurrent()
        if (!valid) invalidate()
        return valid
    }

    private fun invalidate(expectedOwner: Any? = null) {
        val expired = synchronized(this) {
            if (closed || expectedOwner != null && expectedOwner !== owner) return
            closed = true
            session.close()
            edits.clear()
            membershipLifetimes.clear()
            identities.clear()
            val preserveActiveProgress = expectedOwner == null &&
                !disposed &&
                generation == ContentSessions.providerGeneration &&
                provider === ContentSessions.provider
            val progress = mutableListOf<PrivateProgressSession>()
            val jobs = watchers.toList().toMutableList()
            watchers.clear()
            if (preserveActiveProgress) {
                if (!ContentPrivacyBoundary.isChanging) {
                    val expiredEditions = progressSessions.entries
                        .filter { (_, session) -> !privateNow(session.sourceId) }
                        .map { it.key }
                    expiredEditions.forEach { editionId ->
                        progressSessions.remove(editionId)?.let { progress += it }
                        progressWatchers.remove(editionId)?.let { jobs += it }
                        progressItemIdentities.keys.removeAll { it.first == editionId }
                    }
                }
            } else {
                progress += progressSessions.values
                jobs += progressWatchers.values
                progressSessions.clear()
                progressWatchers.clear()
                progressItemIdentities.clear()
            }
            progress to jobs
        }
        expired.second.forEach { it.cancel() }
        expired.first.forEach { it.close() }
        revisions.update { it + 1 }
    }

    @Synchronized
    private fun renew() {
        session = SecondaryContentSession(stack)
        owner = Any()
        generation = ContentSessions.providerGeneration
        privacyGeneration = ContentPrivacyBoundary.generation
        provider = ContentSessions.provider
        initialPrivate = privateNow(null)
        usesDeferredLibraryContent = deferContent && !initialPrivate
        sourcePrivacy.clear()
        closed = false
    }

    suspend fun observe(values: List<SecondaryContentIdentity>): Boolean = decisions.withLock {
        observeLocked(values)
    }

    suspend fun observeFor(
        selection: Selection,
        values: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean = { true },
    ): Boolean = decisions.withLock {
        if (!isCurrent() || !current(selection)) return@withLock false
        observeLocked(values, allowRenew = false, isCurrent = isCurrent) && current(selection)
    }

    private suspend fun observeLocked(
        values: List<SecondaryContentIdentity>,
        allowRenew: Boolean = true,
        isCurrent: () -> Boolean = { true },
    ): Boolean {
        if (!isCurrent() || disposed || ContentPrivacyBoundary.isChanging) return false
        if (!active()) {
            if (!allowRenew) return false
            renew()
        }
        if (usesDeferredLibraryContent && values.any { privateNow(it.sourceId) }) {
            if (identities.isNotEmpty()) {
                if (!allowRenew) return false
                invalidate()
                renew()
            }
            usesDeferredLibraryContent = false
        }
        val observedOwner = owner
        val published = AtomicBoolean(false)
        val sourceChanged = AtomicBoolean(false)
        val stagedWatchers = mutableListOf<Job>()
        val origins = mutableMapOf<Long, Boolean>()
        fun valid() = isCurrent() &&
            owner === observedOwner &&
            !sourceChanged.get() &&
            matchesCurrent() &&
            origins.all { (source, initial) -> privateNow(source) == initial }
        return try {
            values.forEach { identity ->
                val key = identity.editionId to identity.itemId
                require(identities[key]?.let { it == identity } != false) { "Secondary identity changed" }
                if (!sourcePrivacy.containsKey(identity.sourceId) && identity.sourceId !in origins) {
                    val initial = privateNow(identity.sourceId)
                    origins[identity.sourceId] = initial
                    stagedWatchers += scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        privateChanges(identity.sourceId).collect {
                            if (it != initial) {
                                sourceChanged.set(true)
                                if (published.get()) invalidate(observedOwner)
                            }
                        }
                    }
                }
            }
            session.observe(
                values,
                ::valid,
                deferContent = usesDeferredLibraryContent,
                captureSnapshots = { id ->
                    id.itemId == -1L || !(sourcePrivacy[id.sourceId] ?: origins[id.sourceId] ?: privateNow(id.sourceId))
                },
            ) {
                check(!usesDeferredLibraryContent || origins.values.none { it })
                check(valid()) { "Secondary observation expired" }
                values.forEach {
                    identities[it.editionId to it.itemId] = it
                    if (it.itemId != -1L && progressSessions.containsKey(it.editionId)) {
                        progressItemIdentities[it.editionId to it.itemId] = it
                    }
                }
                sourcePrivacy.putAll(origins)
                watchers.addAll(stagedWatchers)
                published.set(true)
            }
            active()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (isCurrent()) invalidate(observedOwner)
            false
        } finally {
            if (!published.get()) stagedWatchers.forEach { it.cancel() }
        }
    }

    fun capture(values: List<SecondaryContentIdentity>, reportBlocked: Boolean = true): Selection? {
        if (!active() || values.isEmpty() || values.any { identities[it.editionId to it.itemId] != it }) {
            if (reportBlocked) blocked()
            return null
        }
        val origins = values.map { sourcePrivacy[it.sourceId] == true }.distinct()
        if (origins.size != 1) {
            if (reportBlocked) blocked()
            return null
        }
        return Selection(owner, values.toList(), origins.single())
    }

    fun combineSelections(values: List<Selection?>, reportBlocked: Boolean = true): Selection? {
        if (values.isEmpty() || values.any { it == null || !current(it) }) {
            if (reportBlocked) blocked()
            return null
        }
        return capture(values.filterNotNull().flatMap { it.identities }.distinct(), reportBlocked = reportBlocked)
    }

    fun current(selection: Selection): Boolean = active() &&
        selection.owner === owner &&
        selection.identities.all { identities[it.editionId to it.itemId] == it }

    suspend fun validate(selection: Selection, isCurrent: () -> Boolean = { true }): Boolean {
        val observedOwner = selection.owner
        if (!isCurrent() || observedOwner !== owner) return false
        val observedSession = session
        return try {
            val valid = isCurrent() &&
                current(selection) &&
                observedSession.validate(selection.identities, isCurrent) &&
                isCurrent() &&
                SecondaryContentRows.current(stack, selection.identities) &&
                isCurrent() &&
                current(selection)
            if (!isCurrent()) return false
            val memberships = membershipLifetimes.toMap()
            val categoriesValid = memberships.isEmpty() ||
                SecondaryContentRows.categoryLifetimes(stack).let { current ->
                    memberships.all { (id, proof) -> current[id] == proof }
                }
            if (isCurrent() && (!valid || !categoriesValid)) invalidate(observedOwner)
            isCurrent() && observedOwner === owner && valid && categoriesValid
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (isCurrent()) invalidate(observedOwner)
            false
        }
    }

    fun observeCategories(current: Map<Long, String>): Boolean {
        if (membershipLifetimes.any { (id, generation) -> current[id] != generation }) {
            invalidate()
            return false
        }
        return true
    }

    fun hasPrivateItemChanges(editionId: Long): Boolean =
        !disposed && progressSessions[editionId]?.let { it.isCurrent && it.hasChanges } == true

    fun progress(selection: Selection, identity: SecondaryContentIdentity): PrivateProgressSession? {
        if (!selection.isPrivate ||
            !current(selection) ||
            selection.identities.none {
                it.editionId == identity.editionId &&
                    it.sourceId == identity.sourceId &&
                    it.url == identity.url
            }
        ) {
            return null
        }
        val origin = Selection(
            selection.owner,
            selection.identities.filter { it.editionId == identity.editionId },
            selection.isPrivate,
        )
        val sessionProvider = provider
        val sessionProviderGeneration = generation
        progressSessions[identity.editionId]?.let { existing ->
            if (existing.isClosed ||
                !existing.isCurrent ||
                existing.sourceId != identity.sourceId ||
                existing.titleUrl != identity.url
            ) {
                val removedWatcher = synchronized(this) {
                    if (progressSessions.remove(identity.editionId, existing)) {
                        progressItemIdentities.keys.removeAll { it.first == identity.editionId }
                        progressWatchers.remove(identity.editionId)
                    } else {
                        null
                    }
                }
                removedWatcher?.cancel()
                existing.close()
            }
        }
        return progressSessions.computeIfAbsent(identity.editionId) {
            PrivateProgressSession(
                stack,
                identity.editionId,
                identity.sourceId,
                identity.url,
                privateNow = {
                    !disposed &&
                        ContentSessions.provider === sessionProvider &&
                        ContentSessions.providerGeneration == sessionProviderGeneration &&
                        privateNow(identity.sourceId)
                },
                selectedItemValidator = { item ->
                    val known = identities[identity.editionId to item.id]
                        ?: progressItemIdentities[identity.editionId to item.id]
                    val sessionAlive = !disposed &&
                        ContentSessions.provider === sessionProvider &&
                        ContentSessions.providerGeneration == sessionProviderGeneration &&
                        privateNow(identity.sourceId)
                    val identityValid = sessionAlive &&
                        item.parentId == identity.editionId &&
                        known != null &&
                        known.sourceId == identity.sourceId &&
                        known.url == identity.url &&
                        known.itemUrl == item.url
                    val valid = identityValid && if (current(origin)) {
                        capture((origin.identities + requireNotNull(known)).distinct())?.let { selected ->
                            selected.owner === origin.owner && validate(selected) && current(origin)
                        } == true
                    } else {
                        SecondaryContentRows.current(stack, (origin.identities + requireNotNull(known)).distinct()) &&
                            !disposed &&
                            ContentSessions.provider === sessionProvider &&
                            ContentSessions.providerGeneration == sessionProviderGeneration &&
                            privateNow(identity.sourceId)
                    }
                    if (!valid && !ContentPrivacyBoundary.isChanging) invalidate(origin.owner)
                    valid
                },
            ).also { progress ->
                val watcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    progress.updates.drop(1).collect { revisions.update { it + 1 } }
                }
                val keep = synchronized(this) {
                    if (closed || origin.owner !== owner) {
                        false
                    } else {
                        progressWatchers.put(identity.editionId, watcher)?.cancel()
                        true
                    }
                }
                if (!keep) watcher.cancel()
            }
        }.also { progress ->
            identities.values.filter { it.editionId == identity.editionId && it.itemId != -1L }.forEach {
                progressItemIdentities[it.editionId to it.itemId] = it
                progress.observe(PrivateProgressSession.Item(it.itemId, it.editionId, requireNotNull(it.itemUrl)))
            }
        }
    }

    suspend fun mutatePrivate(
        selection: Selection,
        mutations: List<SecondaryContentMutation>,
        categoryLifetimes: Map<Long, String>? = null,
        decisionCurrent: () -> Boolean = { true },
    ): Boolean = try {
        decisions.withLock { mutatePrivateLocked(selection, mutations, categoryLifetimes, decisionCurrent) }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        if (decisionCurrent()) {
            invalidate(selection.owner)
            blocked()
        }
        false
    }

    private suspend fun mutatePrivateLocked(
        selection: Selection,
        mutations: List<SecondaryContentMutation>,
        categoryLifetimes: Map<Long, String>?,
        decisionCurrent: () -> Boolean,
    ): Boolean {
        if (!decisionCurrent()) return false
        if (mutations.groupBy { it.identity }.values.any { it.distinct().size != 1 } ||
            mutations.any {
                val item = it.identity.itemId != -1L
                !item ||
                    it.favorite != null ||
                    it.memberships != null ||
                    (it.filler != null && stack != Stack.ANIME)
            }
        ) {
            return false
        }
        if (!selection.isPrivate || !validate(selection, decisionCurrent)) return false
        val membershipIds = mutations.mapNotNull { it.memberships }.flatten().filter { it != 0L }.toSet()
        val physicalMemberships = mutations.any { it.memberships != null && it.identity.editionGeneration != null }
        if (physicalMemberships) {
            if (categoryLifetimes == null ||
                SecondaryContentRows.categoryLifetimes(stack) != categoryLifetimes ||
                membershipIds.any { it !in categoryLifetimes }
            ) {
                if (decisionCurrent()) invalidate(selection.owner)
                return false
            }
        }
        val selectedIdentities = selection.identities.toHashSet()
        val parents = selection.identities.filter { it.itemId == -1L }
            .map { Triple(it.editionId, it.sourceId, it.url) }.toSet()
        if (mutations.any {
                (
                    it.identity !in selectedIdentities &&
                        Triple(it.identity.editionId, it.identity.sourceId, it.identity.url) !in parents
                    ) ||
                    identities[it.identity.editionId to it.identity.itemId] != it.identity
            }
        ) {
            return false
        }
        if (!session.validate(mutations.map { it.identity }, decisionCurrent) ||
            !SecondaryContentRows.current(stack, mutations.map { it.identity }) ||
            !current(selection) ||
            !decisionCurrent()
        ) {
            return false
        }
        if (mutations.any { it.observedCategoryLifetimes != null } &&
            !SecondaryContentRows.historyObservationsCurrent(stack, mutations)
        ) {
            return false
        }
        if (!decisionCurrent()) return false
        val distinctMutations = mutations.distinct()
        val progressGroups = LinkedHashMap<Triple<Long, Long, String>, MutableList<SecondaryContentMutation>>()
        for (mutation in distinctMutations) {
            if (mutation.completion != null || mutation.bookmark != null || mutation.filler != null) {
                val key = Triple(mutation.identity.editionId, mutation.identity.sourceId, mutation.identity.url)
                progressGroups.getOrPut(key) { mutableListOf() }.add(mutation)
            }
        }
        if (progressGroups.isNotEmpty()) {
            val resolved = ArrayList<Pair<PrivateProgressSession, List<PrivateProgressSession.BatchItemMutation>>>(
                progressGroups.size,
            )
            for ((key, group) in progressGroups) {
                val sourceId = key.second
                if (ContentPrivacyBoundary.isChanging ||
                    ContentPrivacyBoundary.generation != privacyGeneration ||
                    !privateNow(sourceId) ||
                    !decisionCurrent()
                ) {
                    return false
                }
                val progressSession = progress(selection, group.first().identity) ?: return false
                if (progressSession.isClosed || !progressSession.isCurrent) return false
                val batchItems = group.map { mutation ->
                    PrivateProgressSession.BatchItemMutation(
                        itemId = mutation.identity.itemId,
                        completion = mutation.completion,
                        bookmark = mutation.bookmark,
                        filler = mutation.filler,
                    )
                }
                resolved += progressSession to batchItems
            }
            for ((progressSession, batchItems) in resolved) {
                val sourceId = progressSession.sourceId
                val applied = progressSession.applyBatch(batchItems) {
                    !closed &&
                        !disposed &&
                        !ContentPrivacyBoundary.isChanging &&
                        ContentPrivacyBoundary.generation == privacyGeneration &&
                        generation == ContentSessions.providerGeneration &&
                        provider === ContentSessions.provider &&
                        selection.owner === owner &&
                        privateNow(sourceId) &&
                        decisionCurrent()
                }
                if (!applied) return false
            }
        }
        synchronized(this) {
            if (!current(selection) || !decisionCurrent()) return false
            if (physicalMemberships) {
                membershipIds.forEach { membershipLifetimes[it] = requireNotNull(categoryLifetimes?.get(it)) }
            }
            distinctMutations.forEach { mutation ->
                val old = edits[mutation.identity]
                edits[mutation.identity] = mutation.copy(
                    completion = null,
                    bookmark = null,
                    filler = null,
                    favorite = mutation.favorite ?: old?.favorite,
                    memberships = mutation.memberships?.toSet() ?: old?.memberships,
                )
            }
            revisions.update { it + 1 }
        }
        return true
    }

    internal fun invalidateLibraryObservation() {
        invalidate(owner)
    }

    fun privateFavoriteIdentities(): List<SecondaryContentIdentity> =
        if (!active()) emptyList() else edits.values.filter { it.favorite == true }.map { it.identity }

    fun projectProgress(
        identity: SecondaryContentIdentity,
        publicPosition: Long,
        publicCompleted: Boolean,
    ): PrivateProgressSession.Progress? {
        if (!active() ||
            identities[identity.editionId to identity.itemId] != identity ||
            identity.itemId == -1L
        ) {
            return null
        }
        return progressSessions[identity.editionId]?.project(
            PrivateProgressSession.Item(identity.itemId, identity.editionId, requireNotNull(identity.itemUrl)),
            publicPosition,
            publicCompleted,
        )
    }

    fun project(identity: SecondaryContentIdentity): SecondaryContentMutation? {
        if (!active() || identities[identity.editionId to identity.itemId] != identity) return null
        val edit = edits[identity]
        val completion = if (identity.itemId == -1L) {
            null
        } else {
            progressSessions[identity.editionId]?.completionOverride(
                PrivateProgressSession.Item(identity.itemId, identity.editionId, requireNotNull(identity.itemUrl)),
            )
        }
        val marks = progressSessions[identity.editionId]?.marks(identity.itemId)
        return if (completion == null && marks == null) {
            edit
        } else {
            (edit ?: SecondaryContentMutation(identity)).copy(
                completion = completion,
                bookmark = marks?.bookmark,
                filler = marks?.filler,
            )
        }
    }

    fun allow(values: List<SecondaryContentIdentity> = emptyList()): Boolean =
        allowMutations(values, organizationOnly = false)

    private fun allowMutations(
        values: List<SecondaryContentIdentity>,
        organizationOnly: Boolean,
    ): Boolean {
        val allowed = active() &&
            (organizationOnly || !initialPrivate) &&
            values.all {
                identities[it.editionId to it.itemId] == it &&
                    (organizationOnly || sourcePrivacy[it.sourceId] == false)
            }
        if (!allowed) blocked()
        return allowed
    }

    private fun isOrganizationOnly(mutations: List<SecondaryContentMutation>): Boolean = mutations.isNotEmpty() &&
        mutations.all {
            it.identity.itemId == -1L &&
                it.completion == null &&
                it.bookmark == null &&
                it.filler == null
        }

    suspend fun prepare(mutations: List<SecondaryContentMutation>): SecondaryContentBatch? {
        val selection = capture(mutations.map { it.identity }) ?: return null
        return prepare(selection, mutations)
    }

    suspend fun prepare(
        selection: Selection,
        mutations: List<SecondaryContentMutation>,
        decisionCurrent: () -> Boolean = { true },
    ): SecondaryContentBatch? {
        val expectedOwner = selection.owner
        if (!current(selection) || !decisionCurrent()) return null
        val organizationOnly = isOrganizationOnly(mutations)
        if (selection.isPrivate && !organizationOnly) {
            blocked()
            return null
        }
        val observedSession = session
        return try {
            val selectedIdentities = selection.identities.toHashSet()
            val parents = selection.identities.filter { it.itemId == -1L }
                .map { Triple(it.editionId, it.sourceId, it.url) }.toSet()
            if (mutations.any {
                    it.identity !in selectedIdentities &&
                        Triple(it.identity.editionId, it.identity.sourceId, it.identity.url) !in parents
                }
            ) {
                return null
            }
            if (validate(selection, decisionCurrent) &&
                decisionCurrent() &&
                (organizationOnly || !selection.isPrivate) &&
                allowMutations(mutations.map { it.identity }, organizationOnly)
            ) {
                observedSession.prepare(mutations) {
                    current(selection) &&
                        decisionCurrent() &&
                        allowMutations(mutations.map { it.identity }, organizationOnly)
                }
            } else {
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (decisionCurrent()) {
                invalidate(expectedOwner)
                blocked()
            }
            null
        }
    }

    suspend fun commit(batch: SecondaryContentBatch): Boolean = batch.commit {
        legacyWriter().write(batch.mutations) { batch.isCurrentContext }
    }

    fun reject(selection: Selection? = null, reportBlocked: Boolean = true) {
        invalidate(selection?.owner)
        if (reportBlocked) blocked()
    }

    suspend fun mutate(
        selection: Selection? = null,
        isCurrent: () -> Boolean = { true },
        block: suspend () -> Unit,
    ) {
        val expectedOwner = selection?.owner ?: owner
        if (!isCurrent() || selection != null && !current(selection)) return
        try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (isCurrent()) {
                invalidate(expectedOwner)
                blocked()
            }
        }
    }

    fun close() {
        disposed = true
        invalidate()
        pruneExpiredProgressSessions(forceAll = true)
    }
}
