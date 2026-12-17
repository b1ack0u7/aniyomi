package eu.kanade.tachiyomi.ui.sync

import android.app.Application
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.HistoryDeletionDecision
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID

internal const val HISTORY_CLEAR_JOURNAL_FILE = "sync-history-clear-v1.json"

data class HistoryClearScreenState(
    val busy: Boolean = false,
    val failed: Boolean = false,
    val preview: Map<Stack, HistoryDeletionDecision>? = null,
    val intents: List<HistoryClearIntent> = emptyList(),
    val confirmedParts: Set<Pair<String, Stack>> = emptySet(),
    val availableStacks: Set<Stack> = emptySet(),
    val review: HistoryClearReview? = null,
) {
    val hasConfirmedIntents: Boolean
        get() = intents.any { intent ->
            intent.parts.isNotEmpty() &&
                intent.parts.all { (stack, part) ->
                    part.state == HistoryClearLocalState.LOCAL_COMMITTED &&
                        (intent.id to stack) in confirmedParts
                }
        }
}

class HistoryClearReview internal constructor(
    val intentId: String,
    val stack: Stack,
    internal val current: () -> Boolean,
    internal val original: HistoryClearPart,
    internal val refreshed: HistoryClearPart,
)

class HistoryClearScreenModel(
    private val preferences: BasePreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val journal: HistoryClearJournal = HistoryClearJournal(
        File(Injekt.get<Application>().noBackupFilesDir, HISTORY_CLEAR_JOURNAL_FILE),
    ),
) : StateScreenModel<HistoryClearScreenState>(HistoryClearScreenState()) {
    private var alive = true

    init {
        refresh()
    }

    override fun onDispose() {
        alive = false
        super.onDispose()
    }

    private fun readIntents(): List<HistoryClearIntent> = journal.read().map { persisted ->
        val known = state.value.intents.singleOrNull { it.id == persisted.id }
        persisted.copy(
            parts = persisted.parts.mapValues { (stack, part) ->
                val previous = known?.parts?.get(stack)
                if (previous?.state == HistoryClearLocalState.LOCAL_COMMITTED &&
                    previous.copy(state = part.state) == part
                ) {
                    part.copy(state = HistoryClearLocalState.LOCAL_COMMITTED)
                } else {
                    part
                }
            },
        )
    }

    private fun execute(action: suspend () -> Unit) {
        var started = false
        mutableState.update { current ->
            started = !current.busy
            if (started) current.copy(busy = true, failed = false) else current
        }
        if (!started) return
        screenModelScope.launch(dispatcher) {
            try {
                coordinatorMutex.withLock { action() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.update { it.copy(failed = true, preview = null, review = null) }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun confirmedPartsFor(intents: List<HistoryClearIntent>): Set<Pair<String, Stack>> {
        val provider = ContentSessions.provider ?: return emptySet()
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val confirmed = mutableSetOf<Pair<String, Stack>>()
        for (intent in intents) {
            for ((stack, part) in intent.parts) {
                if (part.state != HistoryClearLocalState.LOCAL_COMMITTED) continue
                val isConfirmed = try {
                    val repository = provider.organizationTarget(stack)
                    val current = {
                        alive &&
                            !ContentPrivacyBoundary.isChanging &&
                            ContentPrivacyBoundary.generation == privacy &&
                            ContentSessions.provider === provider &&
                            ContentSessions.providerGeneration == generation &&
                            provider.historyIntentOwner(stack) == part.owner &&
                            repository != null &&
                            repository.scope == part.preview.scope &&
                            repository.organizationStack == stack
                    }
                    if (!current() || repository == null) {
                        false
                    } else {
                        val committed = repository.committedHistoryClear(part.preview, part.operationId, current)
                        val pendingOutbox = repository.outbox().any { it.operation.operationId == part.operationId }
                        val pendingHeld = repository.privacyHeld().isNotEmpty()
                        val controls = repository.privacyControls()
                            .filter { it.barrier.operation.operationId == part.operationId }
                        val receiptDigests = repository.privacyReceipts()
                            .mapTo(mutableSetOf()) { it.requestDigest }
                        committed != null &&
                            !pendingOutbox &&
                            !pendingHeld &&
                            controls.all { it.digest in receiptDigests } &&
                            current()
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    false
                }
                if (isConfirmed) confirmed.add(intent.id to stack)
            }
        }
        return confirmed
    }

    private suspend fun availableStacksNow(): Set<Stack> {
        if (ContentPrivacyBoundary.isChanging) return emptySet()
        val provider = ContentSessions.provider ?: return emptySet()
        return buildSet {
            for (stack in Stack.entries) {
                val owner = provider.historyIntentOwner(stack)
                val repository = try {
                    provider.organizationTarget(stack)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (repository != null && repository.organizationStack == stack && !owner.isNullOrBlank()) {
                    add(stack)
                }
            }
        }
    }

    fun refresh() = execute {
        val intents = readIntents()
        val confirmedParts = confirmedPartsFor(intents)
        val availableStacks = availableStacksNow()
        mutableState.update {
            it.copy(
                intents = intents,
                confirmedParts = confirmedParts,
                availableStacks = availableStacks,
                preview = null,
                review = null,
            )
        }
    }

    fun preview() = execute {
        check(!ContentPrivacyBoundary.isChanging && alive)
        val decisions = buildMap {
            for (stack in Stack.entries) {
                val decision = HistoryDeletionDecision.capture(stack)
                if (decision.durable && !decision.owner.isNullOrBlank()) {
                    put(stack, decision)
                }
            }
        }
        check(decisions.isNotEmpty() && alive) { "At least one stack requires an incorporated scope" }
        mutableState.update { it.copy(preview = decisions, review = null) }
    }

    fun pruneConfirmed() = execute {
        val intents = readIntents()
        val confirmedParts = confirmedPartsFor(intents)
        val remaining = intents.filterNot { intent ->
            intent.parts.isNotEmpty() &&
                intent.parts.all { (stack, part) ->
                    part.state == HistoryClearLocalState.LOCAL_COMMITTED &&
                        (intent.id to stack) in confirmedParts
                }
        }
        if (remaining.size != intents.size) {
            journal.write(remaining)
        }
        val remainingIds = remaining.mapTo(mutableSetOf()) { it.id }
        val remainingConfirmed = confirmedParts.filterTo(mutableSetOf()) { (id, _) -> id in remainingIds }
        val availableStacks = availableStacksNow()
        mutableState.update {
            it.copy(
                intents = remaining,
                confirmedParts = remainingConfirmed,
                availableStacks = availableStacks,
                preview = null,
                review = null,
            )
        }
    }

    fun dismissPreview(expected: Map<Stack, HistoryDeletionDecision>) {
        mutableState.update { if (!it.busy && it.preview === expected) it.copy(preview = null) else it }
    }

    fun dismissReview(expected: HistoryClearReview) {
        mutableState.update { if (!it.busy && it.review === expected) it.copy(review = null) else it }
    }

    fun confirm(decisions: Map<Stack, HistoryDeletionDecision>) {
        if (state.value.preview !== decisions) return
        execute {
            if (state.value.preview !== decisions || !alive) return@execute
            check(decisions.all { (_, decision) -> decision.isCurrent() })
            val intent = HistoryClearIntent(
                UUID.randomUUID().toString(),
                decisions.mapValues { (_, decision) ->
                    HistoryClearPart(
                        requireNotNull(decision.preview),
                        decision.operationId,
                        requireNotNull(decision.owner),
                    )
                },
            )
            journal.write(readIntents() + intent)
            mutableState.update { it.copy(preview = null, intents = readIntents()) }
            for ((stack, decision) in decisions) {
                var localCommitted = false
                try {
                    check(alive)
                    check(decision.confirm { false })
                    localCommitted = true
                    persistPart(intent.id, stack, HistoryClearLocalState.LOCAL_COMMITTED)
                } catch (error: Exception) {
                    if (localCommitted) {
                        rememberLocalCommit(intent.id, stack, intent.parts.getValue(stack))
                        throw error
                    }
                    if (error is CancellationException) throw error
                    persistPart(intent.id, stack, HistoryClearLocalState.REVIEW_REQUIRED)
                }
            }
            val latest = readIntents()
            val confirmedParts = confirmedPartsFor(latest)
            val availableStacks = availableStacksNow()
            mutableState.update {
                it.copy(
                    intents = latest,
                    confirmedParts = confirmedParts,
                    availableStacks = availableStacks,
                )
            }
        }
    }

    fun review(intentId: String, stack: Stack) = execute {
        val part = readIntents().single { it.id == intentId }.parts.getValue(stack)
        check(part.state != HistoryClearLocalState.LOCAL_COMMITTED)
        val provider = requireNotNull(ContentSessions.provider)
        val generation = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        val repository = requireNotNull(provider.organizationTarget(stack))
        val current = {
            alive &&
                !ContentPrivacyBoundary.isChanging &&
                ContentPrivacyBoundary.generation == privacy &&
                ContentSessions.provider === provider &&
                ContentSessions.providerGeneration == generation &&
                provider.historyIntentOwner(stack) == part.owner &&
                repository.scope == part.preview.scope &&
                repository.organizationStack == stack
        }
        check(current())
        val committed = repository.committedHistoryClear(part.preview, part.operationId, current)
        val chosenBindings = if (part.preview.target.editionId == null) {
            emptyList()
        } else {
            listOfNotNull(
                part.preview.bindings.firstOrNull { it.kind == "edition" && it.localId != null },
                part.preview.bindings.firstOrNull {
                    part.preview.target.itemId != null && it.kind == "item" && it.localId != null
                },
            )
        }
        val fresh = if (committed != null) {
            part.preview
        } else {
            repository.previewHistoryClear(
                chosenBindings.firstOrNull { it.kind == "edition" }?.localId,
                chosenBindings.firstOrNull { it.kind == "item" }?.localId,
                current,
            )
        }
        check(current() && fresh.scope == part.preview.scope && fresh.target == part.preview.target)
        check(committed != null || chosenBindings.all { it in fresh.bindings }) { "History identity changed" }
        val review = HistoryClearReview(intentId, stack, current, part, part.copy(preview = fresh))
        mutableState.update { it.copy(review = review, preview = null) }
    }

    /** A displayed review is consumed once and never grants permission for another provider incarnation. */
    fun resume(review: HistoryClearReview) {
        if (state.value.review !== review) return
        val reviewed = review.current
        val original = review.original
        val refreshed = review.refreshed
        val intentId = review.intentId
        val stack = review.stack
        execute {
            if (state.value.review !== review) return@execute
            mutableState.update { it.copy(review = null) }
            check(reviewed())
            val intent = readIntents().single { it.id == intentId }
            val stored = intent.parts.getValue(stack)
            if (stored.state == HistoryClearLocalState.LOCAL_COMMITTED) return@execute
            check(stored == original) { "Pending history review changed" }
            val part = refreshed
            journal.write(
                readIntents().map {
                    if (it.id != intentId) it else it.copy(parts = it.parts + (stack to part))
                },
            )
            val provider = requireNotNull(ContentSessions.provider)
            val repository = requireNotNull(provider.organizationTarget(stack))
            var localCommitted = false
            try {
                check(reviewed())
                repository.clearHistory(part.preview, part.operationId, reviewed)
                localCommitted = true
                persistPart(intentId, stack, HistoryClearLocalState.LOCAL_COMMITTED)
            } catch (error: Exception) {
                if (localCommitted) {
                    rememberLocalCommit(intentId, stack, part)
                    throw error
                }
                if (error is CancellationException) throw error
                persistPart(intentId, stack, HistoryClearLocalState.REVIEW_REQUIRED)
            }
        }
    }

    private fun rememberLocalCommit(id: String, stack: Stack, part: HistoryClearPart) {
        mutableState.update { state ->
            state.copy(
                intents = state.intents.map { intent ->
                    if (intent.id != id) {
                        intent
                    } else {
                        intent.copy(
                            parts = intent.parts + (stack to part.copy(state = HistoryClearLocalState.LOCAL_COMMITTED)),
                        )
                    }
                },
            )
        }
    }

    private fun persistPart(id: String, stack: Stack, status: HistoryClearLocalState) {
        val intents = readIntents()
        if (intents.single { it.id == id }.parts.getValue(stack).state == HistoryClearLocalState.LOCAL_COMMITTED &&
            status != HistoryClearLocalState.LOCAL_COMMITTED
        ) {
            mutableState.update { it.copy(intents = intents) }
            return
        }
        val updated = intents.map { intent ->
            if (intent.id != id) {
                intent
            } else {
                intent.copy(
                    parts = intent.parts + (stack to intent.parts.getValue(stack).copy(state = status)),
                )
            }
        }
        journal.write(updated)
        mutableState.update { it.copy(intents = updated) }
    }

    companion object {
        private val coordinatorMutex = Mutex()
    }
}
