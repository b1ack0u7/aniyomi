package eu.kanade.tachiyomi.ui.category.anime

import androidx.compose.runtime.Immutable
import aniyomi.domain.sync.causal.AssociationCategory
import aniyomi.domain.sync.causal.CATEGORY_CONFLICT_FIELDS
import aniyomi.domain.sync.causal.CategoryAssociationPreview
import aniyomi.domain.sync.causal.CategoryDeletionPreview
import aniyomi.domain.sync.causal.CategoryReferencesInUseException
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.OrganizationConflictPreview
import aniyomi.domain.sync.causal.OrganizationSession
import aniyomi.domain.sync.causal.OrganizationSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.Value
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.domain.sync.categoryHasLocalReferences
import eu.kanade.domain.sync.showCategoryReferencesBlocked
import eu.kanade.domain.sync.showStaleViewBlocked
import eu.kanade.presentation.entries.components.classifyOperationProvenance
import eu.kanade.presentation.entries.components.matchesOriginPreference
import eu.kanade.tachiyomi.ui.category.matchesCategoryObservation
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import tachiyomi.domain.category.anime.interactor.CreateAnimeCategoryWithName
import tachiyomi.domain.category.anime.interactor.DeleteAnimeCategory
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.GetVisibleAnimeCategories
import tachiyomi.domain.category.anime.interactor.HideAnimeCategory
import tachiyomi.domain.category.anime.interactor.RenameAnimeCategory
import tachiyomi.domain.category.anime.interactor.ReorderAnimeCategory
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryContextRequiredException
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

class AnimeCategoryScreenModel(
    private val getAllCategories: GetAnimeCategories = Injekt.get(),
    private val getVisibleCategories: GetVisibleAnimeCategories = Injekt.get(),
    private val createCategoryWithName: CreateAnimeCategoryWithName = Injekt.get(),
    private val hideCategory: HideAnimeCategory = Injekt.get(),
    private val deleteCategory: DeleteAnimeCategory = Injekt.get(),
    private val reorderCategory: ReorderAnimeCategory = Injekt.get(),
    private val renameCategory: RenameAnimeCategory = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
    private val mutationGate: SecondaryRouteGate = SecondaryRouteGate(
        privateNow = { false },
    ),
    private val onBlocked: () -> Unit = ::showStaleViewBlocked,
    private val hasCategoryReferences: (Long) -> Boolean = { id ->
        categoryHasLocalReferences(Stack.ANIME, id, libraryPreferences, Injekt.get())
    },
    private val onReferencesBlocked: () -> Unit = ::showCategoryReferencesBlocked,
    private val onDecisionBlocked: () -> Unit = onBlocked,
    private val observedReferences: () -> Map<String, String?> = { LocalCategoryReferences.observed(Stack.ANIME) },
    private val affectedReferences: (Set<Long>) -> List<String> = { LocalCategoryReferences.affected(Stack.ANIME, it) },
    private val refreshReferences: suspend () -> Boolean = { LocalCategoryReferences.refresh(Stack.ANIME) },
) : StateScreenModel<AnimeCategoryScreenState>(AnimeCategoryScreenState.Loading) {

    private val _events: Channel<AnimeCategoryEvent> = Channel()
    val events = _events.receiveAsFlow()

    private val privacyGeneration = ContentPrivacyBoundary.generation
    private val providerGeneration = ContentSessions.providerGeneration
    private val contextWatchers = mutableListOf<Job>()
    private var publicCategories: List<Category> = emptyList()
    private var listSession: OrganizationSession? = null
    private val sessions = mutableListOf<OrganizationSession>()
    private val referenceObservations = mutableMapOf<String, Map<String, String?>>()
    private var dialogSession: Pair<String, OrganizationSession>? = null
    private var resolvingConflict = false
    private var pendingListSessionRefresh = false
    private var listSessionRefreshJob: Job? = null
    private var closed = false
    private var observedCategories = false
    private var observationId = ""
    private val observations = mutableMapOf<String, Pair<List<Category>, OrganizationSession?>>()

    private fun isCurrent(): Boolean {
        if (ContentPrivacyBoundary.isChanging ||
            ContentPrivacyBoundary.generation != privacyGeneration ||
            ContentSessions.providerGeneration != providerGeneration
        ) {
            closed = true
            listSession?.close()
            dialogSession?.second?.close()
        }
        return !closed
    }

    private fun publish() {
        val current = isCurrent()
        if (!observedCategories) return
        val categories = publicCategories
        val conflictCount = if (current) {
            listSession?.snapshotState?.organization?.registers.orEmpty().count { (field, register) ->
                field.kind in CATEGORY_CONFLICT_FIELDS && register.conflictId != null
            }
        } else {
            0
        }
        mutableState.update {
            AnimeCategoryScreenState.Success(
                categories = categories.filterNot {
                    it.isSystemCategory || (it.hidden && libraryPreferences.hideHiddenCategoriesSettings().get())
                }.toImmutableList(),
                dialog = (it as? AnimeCategoryScreenState.Success)?.dialog.takeIf { current },
                observationId = observationId,
                conflictCount = conflictCount,
            )
        }
    }

    init {
        contextWatchers += screenModelScope.launch {
            ContentPrivacyBoundary.changes.collect { publish() }
        }
        contextWatchers += screenModelScope.launch {
            ContentSessions.providerChanges.collect { publish() }
        }
        screenModelScope.launch {
            val allCategories = getAllCategories.subscribe()
            allCategories.collectLatest { categories ->
                observedCategories = true
                if (!resolvingConflict && publicCategories.any { old -> categories.none { it.id == old.id } }) {
                    sessions.forEach(OrganizationSession::close)
                }
                val dialog = (state.value as? AnimeCategoryScreenState.Success)?.dialog
                val dialogId = when (dialog) {
                    is AnimeCategoryDialog.Rename -> dialog.category.id
                    is AnimeCategoryDialog.Delete -> dialog.category.id
                    else -> null
                }
                if (!resolvingConflict && dialogId != null && dialogId > 0 && categories.none { it.id == dialogId }) {
                    dialogSession?.second?.close()
                    dismissDialog()
                }
                publicCategories = categories.filterNot(Category::isSystemCategory)
                val previousSession = listSession
                listSession = null
                observationId = UUID.randomUUID().toString()
                observations[observationId] = publicCategories to null
                publish()
                var observedMismatch = false
                listSession = try {
                    OrganizationSessions.observeCollection(Stack.ANIME, false, ::isCurrent).also {
                        if (!it.matchesCategoryObservation(publicCategories)) {
                            it.close()
                            observedMismatch = true
                            error("Category observation mismatch")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val nextSession = listSession
                if (nextSession != null) {
                    pendingListSessionRefresh = false
                    listSessionRefreshJob?.cancel()
                    listSessionRefreshJob = null
                } else if (resolvingConflict && observedMismatch) {
                    pendingListSessionRefresh = true
                }
                if (previousSession != null) {
                    val contextLost = nextSession == null &&
                        ContentSessions.provider != null &&
                        !(resolvingConflict && observedMismatch)
                    val scopeChanged = nextSession != null && previousSession.scopeIdentity != nextSession.scopeIdentity
                    if (contextLost || scopeChanged) {
                        closed = true
                        sessions.forEach(OrganizationSession::close)
                    } else if (!resolvingConflict &&
                        nextSession != null &&
                        previousSession.snapshotBindings.values.filterNotNull().any { local ->
                            publicCategories.any { it.id == local } &&
                                previousSession.snapshotBindings.filterValues { it == local } !=
                                nextSession.snapshotBindings.filterValues { it == local }
                        }
                    ) {
                        sessions.forEach(OrganizationSession::close)
                        dismissDialog()
                    }
                }
                listSession?.let(sessions::add)
                observationId = UUID.randomUUID().toString()
                observations[observationId] = publicCategories to listSession
                publish()
            }
        }
    }

    private fun session(dialog: AnimeCategoryDialog?): OrganizationSession? {
        if (dialog == null) return listSession
        return dialogSession?.takeIf { it.first == dialog.decisionId }?.second
    }

    private fun mutate(
        dialog: AnimeCategoryDialog? = null,
        localIds: Set<Long> = emptySet(),
        notifyPendingReferences: Boolean = false,
        shared: suspend (OrganizationSession) -> Boolean,
        legacy: suspend (() -> Boolean) -> Unit,
        observedSession: OrganizationSession? = session(dialog),
    ) {
        val observed = observedSession
        if (!isCurrent()) {
            mutationGate.allow()
            return
        }
        if (dialog != null && observed == null) {
            onBlocked()
            return
        }
        val captured = try {
            if (dialog == null) observed?.decision()?.also(sessions::add) else observed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            onBlocked()
            return
        }
        if (captured?.isCurrent == false) {
            onBlocked()
            return
        }
        if (captured == null && ContentSessions.provider != null) {
            onBlocked()
            return
        }
        if (captured == null && !mutationGate.allow()) return
        screenModelScope.launch {
            try {
                if (!isCurrent()) return@launch
                if (captured != null) {
                    if (!captured.isCurrent) {
                        onBlocked()
                        return@launch
                    }
                    if (shared(captured)) {
                        val referencesReady = refreshReferences()
                        if (notifyPendingReferences && !referencesReady) onReferencesBlocked()
                        if (captured.requiresConflictDecision) onDecisionBlocked()
                        return@launch
                    }
                }
                val validator = { isCurrent() && (captured?.isCurrent != false) && mutationGate.allow() }
                if (validator()) {
                    legacy(validator)
                    if (isCurrent()) {
                        val referencesReady = refreshReferences()
                        if (notifyPendingReferences && !referencesReady) onReferencesBlocked()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: CategoryReferencesInUseException) {
                onReferencesBlocked()
            } catch (_: Exception) {
                onBlocked()
            }
        }
    }

    private suspend fun reportCategoryError(error: Throwable) {
        if (error is CategoryContextRequiredException) onBlocked() else _events.send(AnimeCategoryEvent.InternalError)
    }

    fun createCategory(name: String, dialog: AnimeCategoryDialog? = null) = mutate(
        dialog = dialog,
        shared = { it.create(name) },
        legacy = { current ->
            val result = createCategoryWithName.await(name, isCurrent = current)
            if (result is CreateAnimeCategoryWithName.Result.InternalError) {
                reportCategoryError(result.error)
            }
        },
    )

    fun renameCategory(category: Category, name: String, dialog: AnimeCategoryDialog? = null) {
        if (category.isSystemCategory) return
        mutate(
            dialog = dialog,
            localIds = setOf(category.id),
            shared = { it.rename(category.id, name) },
            legacy = { current ->
                val result = renameCategory.await(category, name, current)
                if (result is RenameAnimeCategory.Result.InternalError) {
                    reportCategoryError(result.error)
                }
            },
        )
    }

    fun deleteCategory(categoryId: Long, dialog: AnimeCategoryDialog? = null) {
        if (categoryId == 0L) return
        mutate(
            dialog = dialog,
            localIds = setOf(categoryId),
            notifyPendingReferences = true,
            shared = { session ->
                val preview = (dialog as? AnimeCategoryDialog.Delete)?.preview
                if (!session.hasScope) return@mutate false
                check(preview != null) { "Open a category deletion preview" }
                session.delete(preview) {
                    isCurrent() && referenceObservations[dialog.decisionId] == observedReferences()
                }
            },
            legacy = { current ->
                val preview = (dialog as? AnimeCategoryDialog.Delete)?.legacyPreview
                check(preview != null) { "Open a local category deletion preview" }
                val result = deleteCategory.await(preview) {
                    current() && referenceObservations[dialog.decisionId] == observedReferences()
                }
                if (result is DeleteAnimeCategory.Result.InternalError) {
                    reportCategoryError(result.error)
                }
            },
        )
    }

    fun changeOrder(category: Category, newIndex: Int, observedId: String? = null) {
        if (category.isSystemCategory) return
        val observation = observedId?.let(observations::get)
        if (observedId != null && observation == null) {
            onBlocked()
            return
        }
        val baseRows = observation?.first ?: publicCategories
        val originalRows = baseRows
        val rows = originalRows.filterNot {
            it.hidden && libraryPreferences.hideHiddenCategoriesSettings().get()
        }
        val ids = rows.map { it.id }.toMutableList()
        val oldIndex = ids.indexOf(category.id)
        if (oldIndex != -1 && newIndex in ids.indices) ids.add(newIndex, ids.removeAt(oldIndex))
        val visible = ids.toSet()
        val ordered = ids.iterator()
        val allIds = originalRows.map { if (it.id in visible) ordered.next() else it.id } +
            ids.filter { id -> originalRows.none { it.id == id } }
        mutate(
            localIds = allIds.toSet(),
            shared = { it.reorder(allIds) },
            observedSession = if (observedId == null) listSession else observation?.second,
            legacy = { current ->
                val result = reorderCategory.await(category, newIndex, current)
                if (result is ReorderAnimeCategory.Result.InternalError) {
                    reportCategoryError(result.error)
                }
            },
        )
    }

    fun hideCategory(category: Category, observedId: String? = null) {
        if (category.isSystemCategory || !isCurrent()) return
        val capturedObservation = observedId?.let { observations[it] }
        if (ContentSessions.provider != null && capturedObservation == null) {
            onBlocked()
            return
        }
        val capturedSession = capturedObservation?.second ?: listSession
        if (capturedSession?.isCurrent == false) {
            onBlocked()
            return
        }
        if (listSession == null && ContentSessions.provider != null) {
            onBlocked()
            return
        }
        val captured = capturedSession
        if (captured == null && ContentSessions.provider != null) {
            onBlocked()
            return
        }
        screenModelScope.launch {
            val current = { isCurrent() && captured?.isCurrent != false }
            if (!current()) return@launch
            try {
                if (captured?.toggleHidden(category.id) == true) return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onBlocked()
                return@launch
            }
            val result = hideCategory.await(category, current)
            if (result is HideAnimeCategory.Result.InternalError) {
                reportCategoryError(result.error)
            }
        }
    }

    fun showDialog(dialog: AnimeCategoryDialog, observedId: String? = null) {
        if (!isCurrent()) {
            mutationGate.allow()
            return
        }
        val captured = if (observedId == null) listSession else observations[observedId]?.second
        if (captured == null || !captured.isCurrent) {
            onBlocked()
            return
        }
        val decision = captured.decision()
        sessions += decision
        dialogSession = dialog.decisionId to decision
        referenceObservations[dialog.decisionId] = observedReferences()
        if (dialog !is AnimeCategoryDialog.Delete) {
            mutableState.update {
                when (it) {
                    AnimeCategoryScreenState.Loading -> it
                    is AnimeCategoryScreenState.Success -> it.copy(dialog = dialog)
                }
            }
            return
        }
        screenModelScope.launch {
            try {
                val previewDialog = dialog.copy(
                    preview = if (decision.hasScope) decision.previewDeletion(dialog.category.id) else null,
                    legacyPreview = if (decision.hasScope) null else deleteCategory.preview(dialog.category.id),
                    localReferences = affectedReferences(setOf(dialog.category.id)),
                )
                if (!isCurrent() || dialogSession?.first != dialog.decisionId) return@launch
                mutableState.update {
                    when (it) {
                        AnimeCategoryScreenState.Loading -> it
                        is AnimeCategoryScreenState.Success -> it.copy(dialog = previewDialog)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (dialogSession?.first == dialog.decisionId) {
                    dismissDialog(dialog)
                    onDecisionBlocked()
                }
            }
        }
    }

    private fun categoryConflictSelectionLabel(
        field: FieldRef,
        observed: OrganizationSession,
        names: Map<Long, String>,
    ): String {
        val categoryName = categoryConflictName(field, observed, names)
        if (field.kind != Field.MEMBERSHIP) return categoryName
        val snapshot = observed.snapshotState
        val titleName = field.editionId?.let { editionId ->
            val canonical = snapshot?.editionAliases?.get(editionId) ?: editionId
            snapshot?.editions?.get(canonical)?.firstOrNull()?.value?.name?.takeIf(String::isNotBlank)
        }
        return listOfNotNull(titleName, categoryName.takeIf(String::isNotBlank)).joinToString(" · ")
    }

    private fun categoryConflictName(
        field: FieldRef,
        observed: OrganizationSession,
        names: Map<Long, String>,
    ): String {
        val categoryId = field.categoryId ?: return ""
        val canonical = observed.snapshotState?.organization?.aliases?.get(categoryId) ?: categoryId
        val fromBinding = (observed.snapshotBindings[canonical] ?: observed.snapshotBindings[categoryId])
            ?.let(names::get)
        if (!fromBinding.isNullOrBlank()) return fromBinding
        val fromRegister = observed.snapshotState?.organization?.registers?.get(
            FieldRef(Field.CATEGORY_NAME, categoryId = canonical),
        )?.value as? Value.TextValue
        return fromRegister?.value.orEmpty()
    }

    fun showConflicts(observedId: String, autoPreviewSingle: Boolean = false) {
        val observation = observations[observedId] ?: return onDecisionBlocked()
        val observed = observation.second
        if (!isCurrent() || observed == null || !observed.isCurrent) return onDecisionBlocked()
        val names = observation.first.associate { it.id to it.name }
        val fields = observed.snapshotState?.organization?.registers.orEmpty()
            .filter { (field, register) ->
                field.kind in CATEGORY_CONFLICT_FIELDS && register.conflictId != null
            }
            .keys.map { field ->
                field to categoryConflictSelectionLabel(field, observed, names)
            }
        if (fields.isEmpty()) return
        val conflictsDialog = AnimeCategoryDialog.Conflicts(fields, names)
        showDialog(conflictsDialog, observedId)
        if (autoPreviewSingle && fields.size == 1) {
            previewConflict(conflictsDialog, fields.single().first)
        }
    }

    fun previewConflict(dialog: AnimeCategoryDialog.Conflicts, field: FieldRef) {
        val captured = session(dialog) ?: return onDecisionBlocked()
        screenModelScope.launch {
            try {
                val preview = captured.previewConflict(field)
                if (!isCurrent() || !captured.isCurrent || dialogSession?.first != dialog.decisionId) return@launch
                val label = if (field.kind == Field.MEMBERSHIP) {
                    categoryConflictName(field, captured, dialog.names)
                } else {
                    dialog.fields.firstOrNull { it.first == field }?.second.orEmpty()
                }
                mutableState.update { current ->
                    if (current is AnimeCategoryScreenState.Success && current.dialog == dialog) {
                        current.copy(
                            dialog = AnimeCategoryDialog.ConflictPreview(
                                preview,
                                label,
                                dialog.names,
                                dialog.decisionId,
                                affectedReferences(preview.categories.map { it.localId }.toSet()),
                                resolvedCount = 0,
                                remainingCount = dialog.fields.size,
                            ),
                        )
                    } else {
                        current
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (dialogSession?.first == dialog.decisionId) {
                    dismissDialog()
                    onDecisionBlocked()
                }
            }
        }
    }

    fun confirmConflict(dialog: AnimeCategoryDialog.ConflictPreview, choice: Value) {
        val captured = session(dialog) ?: return onDecisionBlocked()
        if (!isCurrent() || !captured.isCurrent || resolvingConflict) return onDecisionBlocked()
        resolvingConflict = true
        mutableState.update { current ->
            if (current is AnimeCategoryScreenState.Success && current.dialog == dialog) {
                current.copy(dialog = dialog.copy(busy = true))
            } else {
                current
            }
        }
        screenModelScope.launch {
            try {
                captured.resolveConflict(dialog.preview, choice) {
                    isCurrent() && referenceObservations[dialog.decisionId] == observedReferences()
                }
                if (!refreshReferences()) onReferencesBlocked()
                if (captured.requiresConflictDecision) {
                    dismissDialog()
                    onDecisionBlocked()
                    return@launch
                }
                if (!isCurrent()) {
                    dismissDialog()
                    return@launch
                }
                advanceCategoryConflictWizard(resolvedCount = dialog.resolvedCount + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (_: CategoryReferencesInUseException) {
                dismissDialog()
                onReferencesBlocked()
            } catch (_: Exception) {
                dismissDialog()
                onDecisionBlocked()
            } finally {
                resolvingConflict = false
                refreshListSessionIfNeeded()
            }
        }
    }

    private fun chooseConflictValueByOrigin(
        preview: OrganizationConflictPreview,
        field: FieldRef,
        preferLocal: Boolean,
    ): Value? {
        val register = preview.state.organization.registers[field] ?: return null
        if (register.conflictId == null) return null
        val matching = register.candidates.filter { candidate ->
            classifyOperationProvenance(
                provenanceIds = candidate.provenance,
                operationOrigins = preview.operationOrigins,
                localDeviceId = preview.scope.deviceId,
            ).matchesOriginPreference(preferLocal)
        }
        return matching.singleOrNull()?.value
    }

    fun resolveAllConflictsByOrigin(dialog: AnimeCategoryDialog.ConflictPreview, preferLocal: Boolean) {
        val captured = session(dialog) ?: return onDecisionBlocked()
        if (!isCurrent() || !captured.isCurrent || resolvingConflict) return onDecisionBlocked()
        resolvingConflict = true
        mutableState.update { current ->
            if (current is AnimeCategoryScreenState.Success && current.dialog == dialog) {
                current.copy(dialog = dialog.copy(busy = true))
            } else {
                current
            }
        }
        screenModelScope.launch {
            try {
                var activeSession = captured
                var activePreview = dialog.preview
                var activeDialogId = dialog.decisionId
                var activeConsumed = false
                var resolved = dialog.resolvedCount
                val skippedFields = mutableSetOf<FieldRef>()
                var skippedBlockedDelete = false

                val initialFields = activePreview.state.organization.registers.entries
                    .filter { (field, reg) ->
                        field.kind in CATEGORY_CONFLICT_FIELDS && reg.conflictId != null
                    }
                    .map { it.key }
                val nonDeleteBatch = mutableListOf<Pair<FieldRef, Value>>()
                val candidateDeleteFields = mutableListOf<FieldRef>()
                for (field in initialFields) {
                    val chosen = chooseConflictValueByOrigin(activePreview, field, preferLocal) ?: continue
                    if (field.kind == Field.CATEGORY_DELETED && chosen == Value.BooleanValue(true)) {
                        candidateDeleteFields += field
                    } else {
                        nonDeleteBatch += field to chosen
                    }
                }

                // Batch all non-delete category resolutions into a single atomic commit.
                if (nonDeleteBatch.isNotEmpty()) {
                    activeSession.resolveConflictBatch(activePreview, nonDeleteBatch) {
                        isCurrent() && referenceObservations[activeDialogId] == observedReferences()
                    }
                    activeConsumed = true
                    if (!refreshReferences()) onReferencesBlocked()
                    if (activeSession.requiresConflictDecision) {
                        publish()
                        dismissDialog()
                        onDecisionBlocked()
                        return@launch
                    }
                    resolved += nonDeleteBatch.size
                }

                // Resolve CATEGORY_DELETED = true individually with fresh reference verification.
                if (candidateDeleteFields.isNotEmpty()) {
                    while (isCurrent()) {
                        val deleteField: FieldRef
                        if (activeConsumed) {
                            val next = observeNextConflictSession(publishState = false) ?: run {
                                publish()
                                dismissDialog()
                                return@launch
                            }
                            val (fresh, _, remaining) = next
                            val nextDelete = remaining.firstOrNull { field ->
                                field.kind == Field.CATEGORY_DELETED && field !in skippedFields
                            } ?: break
                            val nextDecision = fresh.decision()
                            sessions += nextDecision
                            val nextDialogId = UUID.randomUUID().toString()
                            dialogSession = nextDialogId to nextDecision
                            referenceObservations[nextDialogId] = observedReferences()
                            val nextPreview = nextDecision.previewConflict(nextDelete)
                            if (!isCurrent() || !nextDecision.isCurrent || dialogSession?.first != nextDialogId) {
                                publish()
                                dismissDialog()
                                return@launch
                            }
                            activeSession = nextDecision
                            activePreview = nextPreview
                            activeDialogId = nextDialogId
                            activeConsumed = false
                            deleteField = nextDelete
                        } else {
                            val nextDelete = candidateDeleteFields.firstOrNull { field ->
                                field !in skippedFields &&
                                    activePreview.state.organization.registers[field]?.conflictId != null
                            } ?: break
                            if (nextDelete != activePreview.field) {
                                val nextDecision = activeSession.decision()
                                sessions += nextDecision
                                val nextDialogId = UUID.randomUUID().toString()
                                dialogSession = nextDialogId to nextDecision
                                referenceObservations[nextDialogId] = observedReferences()
                                val nextPreview = nextDecision.previewConflict(nextDelete)
                                if (!isCurrent() || !nextDecision.isCurrent || dialogSession?.first != nextDialogId) {
                                    publish()
                                    dismissDialog()
                                    return@launch
                                }
                                activeSession = nextDecision
                                activePreview = nextPreview
                                activeDialogId = nextDialogId
                            }
                            deleteField = nextDelete
                        }

                        val chosen = chooseConflictValueByOrigin(activePreview, deleteField, preferLocal)
                        val blockedDelete = chosen == Value.BooleanValue(true) &&
                            affectedReferences(activePreview.categories.map { it.localId }.toSet()).isNotEmpty()
                        if (chosen != Value.BooleanValue(true) || blockedDelete) {
                            if (blockedDelete) skippedBlockedDelete = true
                            skippedFields += deleteField
                            continue
                        }

                        activeSession.resolveConflict(activePreview, chosen) {
                            isCurrent() && referenceObservations[activeDialogId] == observedReferences()
                        }
                        activeConsumed = true
                        if (!refreshReferences()) onReferencesBlocked()
                        if (activeSession.requiresConflictDecision) {
                            publish()
                            dismissDialog()
                            onDecisionBlocked()
                            return@launch
                        }
                        resolved += 1
                    }
                }

                if (resolved > dialog.resolvedCount) {
                    val next = observeNextConflictSession(publishState = false) ?: run {
                        publish()
                        dismissDialog()
                        return@launch
                    }
                    val (fresh, names, remaining) = next
                    if (remaining.isEmpty()) {
                        publish()
                        dismissDialog()
                        return@launch
                    }
                    val targetField = remaining.first()
                    val nextDecision = fresh.decision()
                    sessions += nextDecision
                    val nextDialogId = UUID.randomUUID().toString()
                    dialogSession = nextDialogId to nextDecision
                    referenceObservations[nextDialogId] = observedReferences()
                    val nextPreview = nextDecision.previewConflict(targetField)
                    if (!isCurrent() || !nextDecision.isCurrent || dialogSession?.first != nextDialogId) {
                        publish()
                        dismissDialog()
                        return@launch
                    }
                    publish()
                    mutableState.update { current ->
                        if (current is AnimeCategoryScreenState.Success) {
                            current.copy(
                                dialog = AnimeCategoryDialog.ConflictPreview(
                                    preview = nextPreview,
                                    label = categoryConflictName(nextPreview.field, nextDecision, names),
                                    names = names,
                                    decisionId = nextDialogId,
                                    localReferences = affectedReferences(
                                        nextPreview.categories.map { it.localId }.toSet(),
                                    ),
                                    resolvedCount = resolved,
                                    remainingCount = remaining.size,
                                    busy = false,
                                ),
                            )
                        } else {
                            current
                        }
                    }
                    return@launch
                }

                val remainingFields = activePreview.state.organization.registers.entries
                    .filter { (field, reg) ->
                        field.kind in CATEGORY_CONFLICT_FIELDS && reg.conflictId != null
                    }
                    .map { it.key }
                val names = publicCategories.associate { it.id to it.name }
                publish()
                mutableState.update { current ->
                    if (current is AnimeCategoryScreenState.Success) {
                        current.copy(
                            dialog = AnimeCategoryDialog.ConflictPreview(
                                preview = activePreview,
                                label = categoryConflictName(activePreview.field, activeSession, names),
                                names = names,
                                decisionId = activeDialogId,
                                localReferences = affectedReferences(
                                    activePreview.categories.map { it.localId }.toSet(),
                                ),
                                resolvedCount = resolved,
                                remainingCount = remainingFields.size,
                                busy = false,
                            ),
                        )
                    } else {
                        current
                    }
                }
                if (skippedBlockedDelete) onReferencesBlocked() else onDecisionBlocked()
            } catch (e: CancellationException) {
                throw e
            } catch (_: CategoryReferencesInUseException) {
                publish()
                dismissDialog()
                onReferencesBlocked()
            } catch (_: Exception) {
                publish()
                dismissDialog()
                onDecisionBlocked()
            } finally {
                resolvingConflict = false
                refreshListSessionIfNeeded()
            }
        }
    }

    private fun refreshListSessionIfNeeded() {
        if (!pendingListSessionRefresh || resolvingConflict || listSession != null || !isCurrent()) return
        if (listSessionRefreshJob?.isActive == true) return
        listSessionRefreshJob = screenModelScope.launch {
            try {
                if (!pendingListSessionRefresh || resolvingConflict || listSession != null || !isCurrent()) {
                    return@launch
                }
                observeNextConflictSession(publishState = true)
            } finally {
                listSessionRefreshJob = null
            }
        }
    }

    private suspend fun observeNextConflictSession(
        publishState: Boolean = true,
    ): Triple<OrganizationSession, Map<Long, String>, List<FieldRef>>? {
        repeat(OBSERVE_CONFLICT_SESSION_ATTEMPTS) { attempt ->
            val fresh = try {
                OrganizationSessions.observeCollection(Stack.ANIME, false, ::isCurrent)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
            val latestCategories = getAllCategories.await().filterNot(Category::isSystemCategory)
            if (!isCurrent()) {
                fresh.close()
                return null
            }
            if (fresh.matchesCategoryObservation(latestCategories)) {
                sessions += fresh
                publicCategories = latestCategories
                listSession = fresh
                pendingListSessionRefresh = false
                observationId = UUID.randomUUID().toString()
                observations[observationId] = publicCategories to fresh
                val names = publicCategories.associate { it.id to it.name }
                val remaining = fresh.snapshotState?.organization?.registers.orEmpty()
                    .filter { (field, register) ->
                        field.kind in CATEGORY_CONFLICT_FIELDS && register.conflictId != null
                    }
                    .keys.toList()
                if (publishState) {
                    publish()
                }
                return Triple(fresh, names, remaining)
            }
            fresh.close()
            if (attempt + 1 < OBSERVE_CONFLICT_SESSION_ATTEMPTS) {
                yield()
            }
        }
        return null
    }

    private suspend fun advanceCategoryConflictWizard(resolvedCount: Int) {
        val next = observeNextConflictSession()
        if (next == null) {
            dismissDialog()
            return
        }
        val (fresh, names, remaining) = next
        if (remaining.isEmpty()) {
            dismissDialog()
            return
        }
        val nextField = remaining.first()
        val nextDecision = fresh.decision()
        sessions += nextDecision
        val nextDialogId = UUID.randomUUID().toString()
        dialogSession = nextDialogId to nextDecision
        referenceObservations[nextDialogId] = observedReferences()
        val nextPreview = nextDecision.previewConflict(nextField)
        if (!isCurrent() || !nextDecision.isCurrent || dialogSession?.first != nextDialogId) {
            dismissDialog()
            return
        }
        val nextLabel = categoryConflictName(nextField, fresh, names)
        mutableState.update { current ->
            if (current is AnimeCategoryScreenState.Success) {
                current.copy(
                    dialog = AnimeCategoryDialog.ConflictPreview(
                        preview = nextPreview,
                        label = nextLabel,
                        names = names,
                        decisionId = nextDialogId,
                        localReferences = affectedReferences(nextPreview.categories.map { it.localId }.toSet()),
                        resolvedCount = resolvedCount,
                        remainingCount = remaining.size,
                        busy = false,
                    ),
                )
            } else {
                current
            }
        }
    }

    fun previewAssociation(dialog: AnimeCategoryDialog.Associate, localIds: Set<Long>) {
        val captured = session(dialog) ?: return onDecisionBlocked()
        screenModelScope.launch {
            try {
                val preview = captured.previewAssociation(localIds)
                if (!isCurrent() || !captured.isCurrent || dialogSession?.first != dialog.decisionId) return@launch
                mutableState.update { current ->
                    if (current is AnimeCategoryScreenState.Success && current.dialog == dialog) {
                        current.copy(
                            dialog = AnimeCategoryDialog.AssociationPreview(
                                preview,
                                dialog.decisionId,
                                affectedReferences(localIds),
                            ),
                        )
                    } else {
                        current
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (dialogSession?.first == dialog.decisionId) {
                    dismissDialog()
                    onDecisionBlocked()
                }
            }
        }
    }

    fun confirmAssociation(dialog: AnimeCategoryDialog.AssociationPreview) {
        val captured = session(dialog) ?: return onDecisionBlocked()
        if (!isCurrent() || !captured.isCurrent) return onDecisionBlocked()
        dismissDialog()
        screenModelScope.launch {
            try {
                captured.associate(dialog.preview) {
                    isCurrent() && referenceObservations[dialog.decisionId] == observedReferences()
                }
                if (!refreshReferences()) onReferencesBlocked()
                if (captured.requiresConflictDecision) onDecisionBlocked()
            } catch (e: CancellationException) {
                throw e
            } catch (_: CategoryReferencesInUseException) {
                onReferencesBlocked()
            } catch (_: Exception) {
                onDecisionBlocked()
            }
        }
    }

    override fun onDispose() {
        listSessionRefreshJob?.cancel()
        listSessionRefreshJob = null
        contextWatchers.forEach(Job::cancel)
        contextWatchers.clear()
        closed = true
        sessions.forEach(OrganizationSession::close)
        sessions.clear()
        observations.clear()
        mutationGate.close()
        super.onDispose()
    }

    fun dismissDialog(expected: AnimeCategoryDialog? = null) {
        if (expected != null && dialogSession?.first != expected.decisionId) return
        dialogSession = null
        mutableState.update {
            when (it) {
                AnimeCategoryScreenState.Loading -> it
                is AnimeCategoryScreenState.Success -> it.copy(dialog = null)
            }
        }
        refreshListSessionIfNeeded()
    }
}

sealed interface AnimeCategoryDialog {
    val decisionId: String
    data class Create(override val decisionId: String = UUID.randomUUID().toString()) : AnimeCategoryDialog
    data class Associate(override val decisionId: String = UUID.randomUUID().toString()) : AnimeCategoryDialog
    data class Conflicts(
        val fields: List<Pair<FieldRef, String>>,
        val names: Map<Long, String>,
        override val decisionId: String = UUID.randomUUID().toString(),
    ) : AnimeCategoryDialog
    data class ConflictPreview(
        val preview: OrganizationConflictPreview,
        val label: String,
        val names: Map<Long, String>,
        override val decisionId: String,
        val localReferences: List<String> = emptyList(),
        val resolvedCount: Int = 0,
        val remainingCount: Int = 0,
        val busy: Boolean = false,
    ) : AnimeCategoryDialog
    data class AssociationPreview(
        val preview: CategoryAssociationPreview,
        override val decisionId: String,
        val localReferences: List<String> = emptyList(),
    ) : AnimeCategoryDialog
    data class Rename(
        val category: Category,
        override val decisionId: String = UUID.randomUUID().toString(),
    ) : AnimeCategoryDialog
    data class Delete(
        val category: Category,
        override val decisionId: String = UUID.randomUUID().toString(),
        val preview: CategoryDeletionPreview? = null,
        val legacyPreview: AssociationCategory? = null,
        val localReferences: List<String> = emptyList(),
    ) : AnimeCategoryDialog
}

sealed interface AnimeCategoryEvent {
    sealed class LocalizedMessage(val stringRes: StringResource) : AnimeCategoryEvent
    data object InternalError : LocalizedMessage(MR.strings.internal_error)
}

sealed interface AnimeCategoryScreenState {

    @Immutable
    data object Loading : AnimeCategoryScreenState

    @Immutable
    data class Success(
        val categories: ImmutableList<Category>,
        val dialog: AnimeCategoryDialog? = null,
        val observationId: String = "",
        val conflictCount: Int = 0,
    ) : AnimeCategoryScreenState {

        val isEmpty: Boolean
            get() = categories.isEmpty()
    }
}

private const val OBSERVE_CONFLICT_SESSION_ATTEMPTS = 4
