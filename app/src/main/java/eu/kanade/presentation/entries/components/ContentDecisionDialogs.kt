package eu.kanade.presentation.entries.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.Candidate
import aniyomi.domain.sync.causal.ConflictOperationOrigin
import aniyomi.domain.sync.causal.ContentDecision
import aniyomi.domain.sync.causal.ContentDecisionSnapshot
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.FieldRef
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncState
import aniyomi.domain.sync.causal.Value
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.sync.ContentContinuation
import eu.kanade.domain.sync.PrivateResetDecision
import eu.kanade.presentation.components.DialogChoiceContent
import eu.kanade.presentation.components.DialogChoiceRow
import eu.kanade.presentation.components.ResponsiveDialogProperties
import eu.kanade.presentation.components.formatPositionMilliseconds
import eu.kanade.presentation.components.responsiveDialogBodyMaxHeight
import eu.kanade.presentation.components.responsiveDialogModifier
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class ContentDecisionChoice(val id: Long, val name: String, val url: String)

internal data class ConflictedScopeOption(
    val item: ContentDecisionChoice?,
    val conflictCount: Int,
    val fields: List<Field>,
)

internal enum class ConflictProvenanceKind {
    THIS_DEVICE,
    OTHER_DEVICE,
    THIS_DEVICE_IMPORT,
    OTHER_DEVICE_IMPORT,
    BOTH_DEVICES,
    IMPORT,
    MULTIPLE_UPDATES,
    SYNCED_HISTORY,
}

internal fun ConflictProvenanceKind.matchesOriginPreference(preferLocal: Boolean): Boolean = if (preferLocal) {
    this == ConflictProvenanceKind.THIS_DEVICE || this == ConflictProvenanceKind.THIS_DEVICE_IMPORT
} else {
    this == ConflictProvenanceKind.OTHER_DEVICE || this == ConflictProvenanceKind.OTHER_DEVICE_IMPORT
}

internal val ORGANIZATION_CONFLICT_FIELDS = setOf(
    Field.FAVORITE,
    Field.MEMBERSHIP,
)

internal val CONTENT_DECISION_FIELDS = setOf(
    Field.FAVORITE,
    Field.COMPLETION,
    Field.BOOKMARK,
    Field.FILLER,
    Field.POSITION,
    Field.CONTINUE,
    Field.MEMBERSHIP,
)

private val FIELD_DISPLAY_ORDER = listOf(
    Field.FAVORITE,
    Field.MEMBERSHIP,
    Field.CONTINUE,
    Field.COMPLETION,
    Field.POSITION,
    Field.BOOKMARK,
    Field.FILLER,
)

internal fun discoverConflictedScopes(
    state: SyncState,
    editionId: String,
    choices: List<ContentDecisionChoice>,
    allowedFields: Set<Field> = CONTENT_DECISION_FIELDS,
): List<ConflictedScopeOption> {
    val canonicalEdition = state.editionAliases[editionId] ?: editionId
    val byItem = LinkedHashMap<String?, MutableList<FieldRef>>()
    for ((field, register) in state.registers) {
        if (register.conflictId == null ||
            field.editionId != canonicalEdition ||
            field.kind !in allowedFields
        ) {
            continue
        }
        byItem.getOrPut(field.itemId) { mutableListOf() }.add(field)
    }
    if (byItem.isEmpty()) return emptyList()
    val result = mutableListOf<ConflictedScopeOption>()
    byItem[null]?.let { titleFields ->
        result += ConflictedScopeOption(
            item = null,
            conflictCount = titleFields.size,
            fields = titleFields.map { it.kind }.distinct().sortedBy { FIELD_DISPLAY_ORDER.indexOf(it) },
        )
    }
    for (choice in choices) {
        val rawItemId = ItemKey(editionId, choice.url).id
        val canonicalItemId = state.itemAliases[rawItemId] ?: rawItemId
        val itemFields = byItem[canonicalItemId] ?: continue
        result += ConflictedScopeOption(
            item = choice,
            conflictCount = itemFields.size,
            fields = itemFields.map { it.kind }.distinct().sortedBy { FIELD_DISPLAY_ORDER.indexOf(it) },
        )
    }
    return result
}

internal fun classifyOperationProvenance(
    provenanceIds: Collection<String>,
    operationOrigins: Map<String, ConflictOperationOrigin>,
    localDeviceId: String,
): ConflictProvenanceKind {
    val origins = provenanceIds.mapNotNull(operationOrigins::get)
    if (origins.isEmpty()) {
        return if (provenanceIds.size > 1) {
            ConflictProvenanceKind.MULTIPLE_UPDATES
        } else {
            ConflictProvenanceKind.SYNCED_HISTORY
        }
    }
    val allImport = origins.all { it.origin == Origin.IMPORT }
    val hasLocal = origins.any { it.deviceId == localDeviceId }
    val hasRemote = origins.any { it.deviceId.isNotBlank() && it.deviceId != localDeviceId }
    return when {
        hasLocal && hasRemote -> ConflictProvenanceKind.BOTH_DEVICES
        allImport && hasLocal -> ConflictProvenanceKind.THIS_DEVICE_IMPORT
        allImport && hasRemote -> ConflictProvenanceKind.OTHER_DEVICE_IMPORT
        allImport -> ConflictProvenanceKind.IMPORT
        hasLocal -> ConflictProvenanceKind.THIS_DEVICE
        hasRemote -> ConflictProvenanceKind.OTHER_DEVICE
        provenanceIds.size > 1 -> ConflictProvenanceKind.MULTIPLE_UPDATES
        else -> ConflictProvenanceKind.SYNCED_HISTORY
    }
}

internal fun classifyCandidateProvenance(
    candidate: Candidate<Value>,
    allCandidates: List<Candidate<Value>>,
    snapshot: ContentDecisionSnapshot,
): ConflictProvenanceKind {
    if (snapshot.operationOrigins.isNotEmpty()) {
        val classified = classifyOperationProvenance(
            provenanceIds = candidate.provenance,
            operationOrigins = snapshot.operationOrigins,
            localDeviceId = snapshot.scope.deviceId,
        )
        if (classified != ConflictProvenanceKind.SYNCED_HISTORY &&
            classified != ConflictProvenanceKind.MULTIPLE_UPDATES
        ) {
            return classified
        }
    }
    val pending = snapshot.state.pendingOperationIds
    val hasPendingLocal = candidate.provenance.any { it in pending }
    val hasNonPending = candidate.provenance.any { it !in pending }
    val otherHasPendingLocal = allCandidates.any { it !== candidate && it.provenance.any { id -> id in pending } }
    val hasOtherDevicesInContext = snapshot.context.keys.any { it != snapshot.scope.deviceId }
    return when {
        hasPendingLocal && !hasNonPending -> ConflictProvenanceKind.THIS_DEVICE
        hasPendingLocal && hasNonPending -> ConflictProvenanceKind.BOTH_DEVICES
        !hasPendingLocal && !hasOtherDevicesInContext -> ConflictProvenanceKind.IMPORT
        !hasPendingLocal && otherHasPendingLocal -> ConflictProvenanceKind.OTHER_DEVICE
        candidate.provenance.size > 1 -> ConflictProvenanceKind.MULTIPLE_UPDATES
        else -> ConflictProvenanceKind.SYNCED_HISTORY
    }
}

internal fun collectResolvableByOrigin(
    snapshot: ContentDecisionSnapshot,
    choices: List<ContentDecisionChoice>,
    preferLocal: Boolean,
    allowedFields: Set<Field> = CONTENT_DECISION_FIELDS,
    privateMode: Boolean = false,
): List<Pair<FieldRef, Value>> {
    val editionId = snapshot.edition.id
    val canonicalEdition = snapshot.state.editionAliases[editionId] ?: editionId
    val scopes = discoverConflictedScopes(snapshot.state, editionId, choices, allowedFields)
        .let { found -> if (privateMode) found.filter { it.item == null } else found }
    val reachableItems = LinkedHashSet<String?>()
    scopes.forEach { scope ->
        val rawItemId = scope.item?.let { ItemKey(editionId, it.url).id }
        reachableItems += rawItemId?.let { snapshot.state.itemAliases[it] ?: it }
    }
    if (!privateMode) {
        snapshot.item?.id?.let { reachableItems += snapshot.state.itemAliases[it] ?: it }
    }
    val continuationNames = continuationLabels(snapshot)
    val resolutions = LinkedHashMap<FieldRef, Value>()
    for (canonicalItem in reachableItems) {
        val scopeFields = snapshot.state.registers.entries
            .filter { (field, register) ->
                field.editionId == canonicalEdition &&
                    field.itemId == canonicalItem &&
                    register.conflictId != null &&
                    field.kind in allowedFields
            }
            .sortedBy { FIELD_DISPLAY_ORDER.indexOf(it.key.kind) }
        for ((field, register) in scopeFields) {
            if (field in resolutions) continue
            val values = register.candidates.map { it.value }
            if (hasIndistinguishableValues(values, continuationNames)) continue
            val matching = register.candidates.filter { candidate ->
                isCandidateSelectable(candidate.value, continuationNames) &&
                    classifyCandidateProvenance(candidate, register.candidates, snapshot)
                        .matchesOriginPreference(preferLocal)
            }
            if (matching.size == 1) {
                resolutions[field] = matching.single().value
            }
        }
    }
    return resolutions.entries.map { it.key to it.value }
}

internal fun countResolvableByOrigin(
    snapshot: ContentDecisionSnapshot,
    choices: List<ContentDecisionChoice>,
    preferLocal: Boolean,
    allowedFields: Set<Field> = CONTENT_DECISION_FIELDS,
    privateMode: Boolean = false,
): Int = collectResolvableByOrigin(snapshot, choices, preferLocal, allowedFields, privateMode).size

class ContentDecisionControls internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    internal val stack: Stack,
    private val editionId: Long,
    private val privateNow: () -> Boolean = { false },
    private val openPrivateReset: (
        suspend (
            Long?,
            Long,
            String,
            String?,
            () -> Boolean,
        ) -> PrivateResetDecision
    )? = null,
    private val visibleContent: (() -> ContentDecisionPresentation?)? = null,
    private val readDraft: () -> String? = { null },
    private val writeDraft: (String?) -> Unit = {},
    private val readyNow: () -> Boolean = { true },
    private val observeDraft: suspend (ContentDecisionPresentation, () -> Boolean) -> ContentDecisionObservation =
        { visible, guard -> observeContentDecision(stack, editionId, visible, guard) },
    private val openDecision: suspend (
        Stack,
        Long,
        Long?,
        Boolean,
        () -> Boolean,
    ) -> ContentDecision = { s, e, i, p, g -> ContentDecision.open(s, e, i, p, g) },
    private val current: () -> Boolean,
) {
    internal var mode by mutableStateOf<Mode?>(null)
    private var selectedItemState by mutableStateOf<Long?>(null)
    internal var selectedItem: Long?
        get() = selectedItemState
        set(value) {
            selectedItemState = value
            saveDraft()
        }
    internal var decision by mutableStateOf<ContentDecision?>(null)
    internal var privateDecision by mutableStateOf<PrivateResetDecision?>(null)
    internal var conflictedScopes by mutableStateOf<List<ConflictedScopeOption>?>(null)
    internal var hasHiddenProgressConflicts by mutableStateOf(false)
    internal var probingConflicts by mutableStateOf(false)
    internal val isPrivateMode: Boolean get() = privateNow()
    internal val allowedResolveFields: Set<Field>
        get() = if (privateNow()) ORGANIZATION_CONFLICT_FIELDS else CONTENT_DECISION_FIELDS
    internal var probeError by mutableStateOf<StringResource?>(null)
    internal var resolvedCount by mutableStateOf(0)
    internal var bulkResolving by mutableStateOf(false)
    internal var skippedFields by mutableStateOf<Set<FieldRef>>(emptySet())
    private var selectedFieldState by mutableStateOf<FieldRef?>(null)
    internal var selectedField: FieldRef?
        get() = selectedFieldState
        set(value) {
            selectedFieldState = value
            saveDraft()
        }
    private var selectedValueState by mutableStateOf<Value?>(null)
    internal var selectedValue: Value?
        get() = selectedValueState
        set(value) {
            selectedValueState = value
            saveDraft()
        }
    private var busyState by mutableStateOf(false)
    private var refreshPending = false
    internal var busy: Boolean
        get() = busyState
        set(value) {
            busyState = value
            if (!value && refreshPending && alive && draftsEnabled) {
                refreshPending = false
                scope.launch { resumePresentation(readyNow()) }
            }
        }
    internal var title by mutableStateOf("")
    internal var items by mutableStateOf<List<ContentDecisionChoice>>(emptyList())
    private var sourceId = 0L
    private var editionUrl = ""
    private var observation: ContentDecisionObservation? = null
    private var pendingRestore = readDraft()
    private var presentationReady by mutableStateOf(readyNow())
    private val draftsEnabled: Boolean get() = visibleContent != null
    internal val canProceed: Boolean
        get() = !busy &&
            !probingConflicts &&
            presentationReady &&
            readyNow() &&
            (!draftsEnabled || privateNow() || observation != null)
    internal val canChooseScope: Boolean
        get() = !busy && !probingConflicts && (!draftsEnabled || privateNow() || observation != null)
    private var providerGeneration = ContentSessions.providerGeneration
    private val privacyGeneration = ContentPrivacyBoundary.generation

    @Volatile
    private var alive = true

    @Volatile
    private var validContext = true

    @Volatile
    private var dialogGeneration = 0L

    internal enum class Mode { RESOLVE, RESET }

    fun resolve(title: String, sourceId: Long, url: String, items: List<ContentDecisionChoice>) =
        begin(Mode.RESOLVE, title, sourceId, url, items)

    fun reset(title: String, sourceId: Long, url: String, items: List<ContentDecisionChoice>) =
        begin(Mode.RESET, title, sourceId, url, items)

    private fun begin(value: Mode, title: String, sourceId: Long, url: String, items: List<ContentDecisionChoice>) {
        if (!alive || busy) return
        dismiss()
        this.title = title
        this.sourceId = sourceId
        editionUrl = url
        this.items = items.toList()
        mode = value
        if (draftsEnabled && !privateNow()) {
            scope.launch { resumePresentation(readyNow()) }
        } else if (value == Mode.RESOLVE && ContentSessions.provider != null) {
            scope.launch { probeConflictedScopes() }
        }
    }

    internal fun dismiss() = clear(preserveDraft = false)

    private fun clear(preserveDraft: Boolean) {
        dialogGeneration++
        decision?.close()
        privateDecision?.close()
        decision = null
        privateDecision = null
        conflictedScopes = null
        hasHiddenProgressConflicts = false
        probingConflicts = false
        probeError = null
        resolvedCount = 0
        bulkResolving = false
        skippedFields = emptySet()
        selectedItemState = null
        selectedFieldState = null
        selectedValueState = null
        observation = null
        title = ""
        items = emptyList()
        mode = null
        if (!preserveDraft) {
            pendingRestore = null
            writeDraft(null)
        }
    }

    internal fun dispose(changingConfiguration: Boolean = false) {
        val preserve = changingConfiguration && fencesCurrent() && !privateNow()
        alive = false
        clear(preserve)
    }

    internal fun invalidateIfNeeded() {
        if (!alive) return
        if (!fencesCurrent() ||
            readyNow() &&
            (!current() || decision?.isCurrent == false || privateDecision?.isCurrent == false)
        ) {
            dismiss()
        }
    }

    private fun saveDraft() {
        if (!alive || !draftsEnabled || pendingRestore != null) return
        if (privateNow()) {
            writeDraft(null)
            return
        }
        val selected = selectedItem?.let { id -> items.singleOrNull { it.id == id }?.url ?: return }
        val draft = observation?.draft(
            mode?.name ?: return,
            selected,
            decision?.preview,
            selectedField,
            selectedValue,
            resolvedCount,
        )
        writeDraft(draft?.encode())
    }

    internal suspend fun resumePresentation(ready: Boolean) {
        presentationReady = ready
        if (!alive || !ready || !readyNow() || !draftsEnabled) return
        if (busy) {
            refreshPending = true
            return
        }
        if (!fencesCurrent() || privateNow()) {
            dismiss()
            return
        }
        val encoded = pendingRestore
        val draft = ContentDecisionDraft.decode(encoded)
        if (encoded != null && draft == null) {
            dismiss()
            return
        }
        val needsProbe = draft == null &&
            mode == Mode.RESOLVE &&
            decision == null &&
            conflictedScopes == null &&
            !probingConflicts
        if (draft == null && (mode == null || decision != null || (observation != null && !needsProbe))) return
        val visible = visibleContent?.invoke() ?: return
        if (!current()) return
        if (draft != null && (draft.sourceId != visible.sourceId || draft.editionUrl != visible.url)) {
            dismiss()
            return
        }
        val itemUrl = draft?.itemUrl ?: selectedItem?.let { id -> items.singleOrNull { it.id == id }?.url }
        val item = itemUrl?.let { url -> visible.items.singleOrNull { it.url == url } }
        if (itemUrl != null && item == null) {
            dismiss()
            return
        }
        val generation = dialogGeneration
        fun eligible() = alive && fencesCurrent() && current() && readyNow() && generation == dialogGeneration
        busy = true
        var captured: ContentDecision? = null
        try {
            val actual = observation ?: observeDraft(visible, ::eligible)
            if (!eligible()) return
            if (draft != null && !actual.matches(draft)) {
                dismiss()
                return
            }
            if (draft?.opened == true) {
                captured = openDecision(stack, editionId, item?.id, false, ::eligible)
                if (!eligible()) return
                if (!matchesVisibleContent(captured.preview, visible.sourceId, visible.url, item) ||
                    !actual.withDecision(captured.preview).matches(draft) ||
                    !draft.matchesReview(captured.preview)
                ) {
                    dismiss()
                    return
                }
            }
            title = visible.title
            sourceId = visible.sourceId
            editionUrl = visible.url
            items = visible.items.toList()
            observation = actual
            mode = draft?.mode?.let(Mode::valueOf) ?: mode
            resolvedCount = draft?.resolvedCount ?: resolvedCount
            selectedItemState = item?.id
            decision = captured
            captured = null
            selectedFieldState = draft?.field
            selectedValueState = draft?.value
            pendingRestore = null
            saveDraft()
            if (mode == Mode.RESOLVE &&
                decision == null &&
                conflictedScopes == null &&
                probeError == null &&
                eligible()
            ) {
                probeConflictedScopesInFlight(generation)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            if (mode == Mode.RESOLVE &&
                decision == null &&
                conflictedScopes == null &&
                generation == dialogGeneration
            ) {
                logcat(LogPriority.WARN, e) {
                    "Failed to probe content conflicts while resuming (stack=$stack, editionId=$editionId)"
                }
                probeError = AYMR.strings.sync_content_probe_failed
            }
        } finally {
            captured?.close()
            busy = false
        }
    }

    internal fun retryProbe() {
        if (!alive || busy || probingConflicts || mode != Mode.RESOLVE) return
        probeError = null
        conflictedScopes = null
        hasHiddenProgressConflicts = false
        if (draftsEnabled && !privateNow()) {
            scope.launch { resumePresentation(readyNow()) }
        } else {
            scope.launch { probeConflictedScopes() }
        }
    }

    private suspend fun probeConflictedScopes() {
        if (!alive || !readyNow() || !valid() || probingConflicts || mode != Mode.RESOLVE) return
        val generation = dialogGeneration
        try {
            probeConflictedScopesInFlight(generation)
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            if (ContentSessions.provider != null) {
                logcat(LogPriority.WARN, e) {
                    "Failed to probe content conflicts (stack=$stack, editionId=$editionId)"
                }
            }
            if (generation == dialogGeneration) {
                probeError = AYMR.strings.sync_content_probe_failed
            }
        }
    }

    private suspend fun probeConflictedScopesInFlight(generation: Long) {
        fun probeCurrent() = valid() && generation == dialogGeneration
        if (!probeCurrent()) return
        probingConflicts = true
        probeError = null
        var probe: ContentDecision? = null
        var openedItem: ContentDecision? = null
        try {
            probe = openDecision(stack, editionId, null, false, ::probeCurrent)
            if (!probeCurrent()) return
            if (draftsEnabled && !matchesVisibleContent(probe.preview, sourceId, editionUrl, null)) {
                error("Visible content identity changed")
            }
            val allScopes = discoverConflictedScopes(probe.preview.state, probe.preview.edition.id, items)
            val fieldsAllowed = allowedResolveFields
            hasHiddenProgressConflicts = privateNow() && allScopes.any { option ->
                option.item != null || option.fields.any { it !in ORGANIZATION_CONFLICT_FIELDS }
            }
            val scopes = if (privateNow()) {
                discoverConflictedScopes(probe.preview.state, probe.preview.edition.id, items, fieldsAllowed)
                    .filter { it.item == null }
            } else {
                allScopes
            }
            conflictedScopes = scopes
            if (scopes.size == 1 && decision == null) {
                val single = scopes.single()
                if (single.item == null) {
                    selectedItemState = null
                    decision = probe
                    observation = observation?.withDecision(probe.preview)
                    probe = null
                    saveDraft()
                } else {
                    probe.close()
                    probe = null
                    selectedItemState = single.item.id
                    openedItem = openDecision(stack, editionId, single.item.id, false, ::probeCurrent)
                    if (!probeCurrent() || decision != null) return
                    if (draftsEnabled &&
                        !matchesVisibleContent(openedItem.preview, sourceId, editionUrl, single.item)
                    ) {
                        error("Visible content identity changed")
                    }
                    decision = openedItem
                    observation = observation?.withDecision(openedItem.preview)
                    openedItem = null
                    saveDraft()
                }
            } else if (scopes.isNotEmpty() && selectedItemState == null) {
                selectedItemState = scopes.first().item?.id
            }
        } finally {
            probe?.close()
            openedItem?.close()
            probingConflicts = false
        }
    }

    internal fun open() {
        if (!alive || !readyNow() || draftsEnabled && !privateNow() && observation == null) {
            logcat(LogPriority.WARN) {
                "Content decision open rejected (alive=$alive, ready=${readyNow()}, " +
                    "drafts=$draftsEnabled, private=${privateNow()}, hasObservation=${observation != null})"
            }
            return unavailable()
        }
        if (busy || probingConflicts) {
            logcat(LogPriority.WARN) { "Content decision open rejected while busy" }
            return unavailable()
        }
        if (!valid()) {
            logcat(LogPriority.WARN) {
                "Content decision open invalidated (alive=$alive, fences=${fencesCurrent()}, current=${current()})"
            }
            dismiss()
            return unavailable()
        }
        val item = selectedItem
        val expectedItem = item?.let { id -> items.singleOrNull { it.id == id } }
        if (item != null && expectedItem == null) {
            logcat(LogPriority.WARN) { "Content decision open missing selected item=$item" }
            return unavailable()
        }
        val currentDecision = decision
        if (currentDecision != null &&
            currentDecision.isCurrent &&
            (
                (item == null && currentDecision.preview.item == null) ||
                    (item != null && expectedItem != null && currentDecision.preview.item?.url == expectedItem.url)
                )
        ) {
            return
        }
        val expectedSource = sourceId
        val expectedEditionUrl = editionUrl
        val generation = dialogGeneration
        fun currentDialog() = valid() && generation == dialogGeneration && selectedItem == item
        busy = true
        scope.launch {
            try {
                if (privateNow() && mode == Mode.RESET) {
                    val captured = requireNotNull(openPrivateReset).invoke(
                        item,
                        expectedSource,
                        expectedEditionUrl,
                        expectedItem?.url,
                        ::currentDialog,
                    )
                    if (!currentDialog()) {
                        captured.close()
                        return@launch
                    }
                    privateDecision = captured
                    return@launch
                }
                if (privateNow() && mode == Mode.RESOLVE && item != null) {
                    dismiss()
                    context.toast(context.stringResource(AYMR.strings.sync_content_progress_conflict_incognito_notice))
                    return@launch
                }
                val captured = openDecision(stack, editionId, item, false, ::currentDialog)
                if (!currentDialog()) {
                    captured.close()
                    return@launch
                }
                if (!matchesVisibleContent(captured.preview, expectedSource, expectedEditionUrl, expectedItem)) {
                    captured.close()
                    error("Visible content identity changed")
                }
                decision?.close()
                decision = captured
                observation = observation?.withDecision(captured.preview)
                saveDraft()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) {
                    "Failed to open content decision (stack=$stack, editionId=$editionId, mode=$mode, item=$item)"
                }
                if (generation == dialogGeneration) {
                    dismiss()
                    unavailable()
                }
            } finally {
                busy = false
            }
        }
    }

    internal fun confirm() {
        if (!alive || !readyNow()) {
            logcat(LogPriority.WARN) {
                "Content decision confirm rejected (alive=$alive, ready=${readyNow()}, mode=$mode)"
            }
            return unavailable()
        }
        privateDecision?.let { captured ->
            if (busy) {
                logcat(LogPriority.WARN) { "Private content decision confirm rejected while busy" }
                return unavailable()
            }
            if (!valid() || mode != Mode.RESET) {
                logcat(LogPriority.WARN) {
                    "Private content decision confirm invalidated (alive=$alive, fences=${fencesCurrent()}, " +
                        "current=${current()}, mode=$mode)"
                }
                dismiss()
                return unavailable()
            }
            val generation = dialogGeneration
            busy = true
            scope.launch {
                try {
                    captured.confirm()
                    if (generation == dialogGeneration) dismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) {
                        "Failed to confirm private content decision (stack=$stack, editionId=$editionId, mode=$mode)"
                    }
                    if (generation == dialogGeneration) {
                        dismiss()
                        unavailable()
                    }
                } finally {
                    busy = false
                }
            }
            return
        }
        val captured = decision ?: return
        if (busy) {
            logcat(LogPriority.WARN) { "Content decision confirm rejected while busy" }
            return unavailable()
        }
        if (!valid()) {
            logcat(LogPriority.WARN) {
                "Content decision confirm invalidated (alive=$alive, fences=${fencesCurrent()}, current=${current()})"
            }
            dismiss()
            return unavailable()
        }
        val field = selectedField
        val value = selectedValue
        val chosenMode = mode
        if (chosenMode == Mode.RESOLVE && (field == null || value == null)) return
        if (chosenMode == Mode.RESOLVE && field != null && field.kind !in allowedResolveFields) return
        if (chosenMode == Mode.RESOLVE && field != null && value != null) {
            val alternatives = captured.preview.state.registers[field]?.candidates.orEmpty().map { it.value }
            val labels = continuationLabels(captured.preview)
            if (!isCandidateSelectable(value, labels) || hasIndistinguishableValues(alternatives, labels)) return
        }
        val expectedSource = sourceId
        val expectedEditionUrl = editionUrl
        val generation = dialogGeneration
        busy = true
        scope.launch {
            var nextCaptured: ContentDecision? = null
            try {
                val result = when (chosenMode) {
                    Mode.RESET -> captured.reset()
                    Mode.RESOLVE -> captured.resolve(requireNotNull(field), requireNotNull(value))
                    null -> return@launch
                }
                if (generation != dialogGeneration) return@launch
                if (chosenMode == Mode.RESET) {
                    dismiss()
                    return@launch
                }

                val fieldsAllowed = allowedResolveFields
                val allRemainingScopes = discoverConflictedScopes(result, captured.preview.edition.id, items)
                val hiddenProgress = privateNow() && allRemainingScopes.any { option ->
                    option.item != null || option.fields.any { it !in ORGANIZATION_CONFLICT_FIELDS }
                }
                val remainingScopes = if (privateNow()) {
                    discoverConflictedScopes(result, captured.preview.edition.id, items, fieldsAllowed)
                        .filter { it.item == null }
                } else {
                    allRemainingScopes
                }
                if (remainingScopes.isEmpty()) {
                    dismiss()
                    return@launch
                }
                val currentScope = remainingScopes.firstOrNull { it.item?.id == selectedItem }
                    ?: remainingScopes.first()
                val nextItem = currentScope.item?.id
                val nextExpectedItem = currentScope.item

                fun currentStep() = valid() && generation == dialogGeneration
                if (!currentStep()) {
                    dismiss()
                    return@launch
                }
                nextCaptured = openDecision(stack, editionId, nextItem, false, ::currentStep)
                if (!currentStep()) return@launch
                if (draftsEnabled &&
                    !matchesVisibleContent(nextCaptured.preview, expectedSource, expectedEditionUrl, nextExpectedItem)
                ) {
                    error("Visible content identity changed")
                }
                val nextObservation = if (draftsEnabled) {
                    val visible = visibleContent?.invoke()
                    if (visible != null) {
                        observeDraft(visible, ::currentStep).withDecision(nextCaptured.preview)
                    } else {
                        observation
                    }
                } else {
                    observation?.withDecision(nextCaptured.preview)
                }
                if (!currentStep()) return@launch
                val opened = nextCaptured
                nextCaptured = null
                Snapshot.withMutableSnapshot {
                    hasHiddenProgressConflicts = hiddenProgress
                    resolvedCount += 1
                    conflictedScopes = remainingScopes
                    selectedItemState = nextItem
                    selectedFieldState = null
                    selectedValueState = null
                    skippedFields = emptySet()
                    observation = nextObservation
                    decision = opened
                }
                saveDraft()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) {
                    "Failed to confirm content decision " +
                        "(stack=$stack, editionId=$editionId, mode=$chosenMode, field=$field)"
                }
                if (generation == dialogGeneration) {
                    dismiss()
                    unavailable()
                }
            } finally {
                nextCaptured?.close()
                busy = false
            }
        }
    }

    internal fun switchScope() {
        if (!alive || busy || mode != Mode.RESOLVE) return
        val active = decision ?: return
        val scopes = conflictedScopes ?: discoverConflictedScopes(
            active.preview.state,
            active.preview.edition.id,
            items,
            allowedResolveFields,
        ).let { found -> if (privateNow()) found.filter { it.item == null } else found }
        if (scopes.size <= 1) return
        conflictedScopes = scopes
        active.close()
        decision = null
        selectedFieldState = null
        selectedValueState = null
        skippedFields = emptySet()
        saveDraft()
    }

    internal fun resolveAllByOrigin(preferLocal: Boolean) {
        if (!alive || !readyNow() || busy || mode != Mode.RESOLVE || !valid()) return
        val currentCaptured = decision ?: return
        val expectedSource = sourceId
        val expectedEditionUrl = editionUrl
        val generation = dialogGeneration
        busy = true
        bulkResolving = true
        scope.launch {
            var pendingClose: ContentDecision? = null
            try {
                val snapshot = currentCaptured.preview
                val editionStableId = snapshot.edition.id
                val fieldsAllowed = allowedResolveFields
                val privateMode = privateNow()
                val resolutions = collectResolvableByOrigin(
                    snapshot = snapshot,
                    choices = items,
                    preferLocal = preferLocal,
                    allowedFields = fieldsAllowed,
                    privateMode = privateMode,
                )
                if (resolutions.isEmpty()) {
                    val allScopes = discoverConflictedScopes(snapshot.state, editionStableId, items)
                    val hiddenProgress = privateMode && allScopes.any { option ->
                        option.item != null || option.fields.any { it !in ORGANIZATION_CONFLICT_FIELDS }
                    }
                    val visibleScopes = if (privateMode) {
                        discoverConflictedScopes(snapshot.state, editionStableId, items, fieldsAllowed)
                            .filter { it.item == null }
                    } else {
                        allScopes
                    }
                    Snapshot.withMutableSnapshot {
                        hasHiddenProgressConflicts = hiddenProgress
                        conflictedScopes = visibleScopes
                    }
                    return@launch
                }

                val nextState = currentCaptured.resolveBatch(resolutions)
                if (generation != dialogGeneration) return@launch

                val allRemainingScopes = discoverConflictedScopes(nextState, editionStableId, items)
                val postPrivateMode = privateNow()
                val postAllowedFields = allowedResolveFields
                val hiddenProgress = postPrivateMode && allRemainingScopes.any { option ->
                    option.item != null || option.fields.any { it !in ORGANIZATION_CONFLICT_FIELDS }
                }
                val remainingScopes = if (postPrivateMode) {
                    discoverConflictedScopes(nextState, editionStableId, items, postAllowedFields)
                        .filter { it.item == null }
                } else {
                    allRemainingScopes
                }
                if (remainingScopes.isEmpty()) {
                    dismiss()
                    return@launch
                }

                val currentScopeItemId = snapshot.itemLocalId
                val nextScope = remainingScopes.firstOrNull { it.item?.id == currentScopeItemId }
                    ?: remainingScopes.first()
                val nextItem = nextScope.item?.id
                fun stepCurrent() = valid() && generation == dialogGeneration
                if (!stepCurrent()) {
                    if (generation == dialogGeneration) dismiss()
                    return@launch
                }
                val reopened = openDecision(stack, editionId, nextItem, false, ::stepCurrent)
                pendingClose = reopened
                if (!stepCurrent()) {
                    return@launch
                }
                if (draftsEnabled &&
                    !matchesVisibleContent(reopened.preview, expectedSource, expectedEditionUrl, nextScope.item)
                ) {
                    error("Visible content identity changed")
                }
                val nextObservation = if (draftsEnabled) {
                    val visible = visibleContent?.invoke()
                    if (visible != null) {
                        observeDraft(visible, ::stepCurrent).withDecision(reopened.preview)
                    } else {
                        observation
                    }
                } else {
                    observation?.withDecision(reopened.preview)
                }
                if (!stepCurrent()) {
                    return@launch
                }
                pendingClose = null
                Snapshot.withMutableSnapshot {
                    hasHiddenProgressConflicts = hiddenProgress
                    resolvedCount += resolutions.size
                    conflictedScopes = remainingScopes
                    selectedItemState = nextItem
                    selectedFieldState = null
                    selectedValueState = null
                    skippedFields = emptySet()
                    observation = nextObservation
                    decision = reopened
                }
                saveDraft()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) {
                    "Failed bulk conflict resolution (stack=$stack, editionId=$editionId, preferLocal=$preferLocal)"
                }
                if (generation == dialogGeneration) {
                    dismiss()
                    unavailable()
                }
            } finally {
                pendingClose?.close()
                bulkResolving = false
                busy = false
            }
        }
    }

    private fun fencesCurrent(): Boolean {
        if (ContentSessions.providerGeneration != providerGeneration &&
            draftsEnabled &&
            pendingRestore != null &&
            mode == null &&
            decision == null &&
            privateDecision == null &&
            ContentPrivacyBoundary.generation == privacyGeneration &&
            !ContentPrivacyBoundary.isChanging &&
            !privateNow()
        ) {
            providerGeneration = ContentSessions.providerGeneration
        }
        if (ContentSessions.providerGeneration != providerGeneration ||
            ContentPrivacyBoundary.generation != privacyGeneration ||
            ContentPrivacyBoundary.isChanging
        ) {
            validContext = false
        }
        return validContext
    }

    private fun valid(): Boolean = alive && fencesCurrent() && current()

    private fun unavailable() {
        if (alive) context.toast(context.stringResource(AYMR.strings.sync_content_unavailable))
    }
}

internal fun matchesVisibleContent(
    snapshot: ContentDecisionSnapshot,
    sourceId: Long,
    editionUrl: String,
    item: ContentDecisionChoice?,
): Boolean = snapshot.edition.sourceId == sourceId &&
    snapshot.edition.url == editionUrl &&
    snapshot.item?.url == item?.url &&
    snapshot.itemLocalId == item?.id

private fun Context.activityChangingConfiguration(): Boolean {
    var selected = this
    while (selected is ContextWrapper) {
        if (selected is Activity) return selected.isChangingConfigurations
        val base = selected.baseContext
        if (base === selected) break
        selected = base
    }
    return false
}

@Composable
fun rememberContentDecisionControls(
    stack: Stack,
    editionId: Long,
    current: () -> Boolean,
    privateNow: () -> Boolean = { false },
    openPrivateReset: (suspend (Long?, Long, String, String?, () -> Boolean) -> PrivateResetDecision)? = null,
    visibleContent: (() -> ContentDecisionPresentation?)? = null,
    readiness: StateFlow<Boolean>? = null,
): ContentDecisionControls {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentCallback by rememberUpdatedState(current)
    val privateCallback by rememberUpdatedState(privateNow)
    val privateResetCallback by rememberUpdatedState(openPrivateReset)
    val visibleCallback by rememberUpdatedState(visibleContent)
    val currentReadiness by rememberUpdatedState(readiness)
    var draft by rememberSaveable(stack, editionId) { mutableStateOf<String?>(null) }
    val controls = remember(stack, editionId, scope) {
        ContentDecisionControls(
            context,
            scope,
            stack,
            editionId,
            privateNow = { privateCallback() },
            openPrivateReset = { item, source, url, childUrl, guard ->
                requireNotNull(privateResetCallback).invoke(item, source, url, childUrl, guard)
            },
            visibleContent = visibleContent?.let { { visibleCallback?.invoke() } },
            readDraft = { draft },
            writeDraft = { draft = it },
            readyNow = { currentReadiness?.value ?: true },
        ) { currentCallback() }
    }
    DisposableEffect(controls) { onDispose { controls.dispose(context.activityChangingConfiguration()) } }
    LaunchedEffect(controls) {
        launch { ContentPrivacyBoundary.changes.collect { controls.invalidateIfNeeded() } }
        launch { ContentSessions.providerChanges.collect { controls.invalidateIfNeeded() } }
    }
    LaunchedEffect(controls, readiness) {
        combine(readiness ?: flowOf(true), ContentContinuation.changes(stack)) { ready, _ -> ready }
            .collect { controls.resumePresentation(it) }
    }
    return controls
}

@Composable
fun SyncConflictBanner(
    onResolveClicked: () -> Unit,
    modifier: Modifier = Modifier,
    isIncognito: Boolean = false,
) {
    Surface(
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Warning,
                    contentDescription = null,
                )
                Text(
                    text = stringResource(AYMR.strings.content_session_conflict_requires_resolution),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (isIncognito) {
                Text(
                    text = stringResource(AYMR.strings.sync_content_progress_conflict_incognito_notice),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(
                modifier = Modifier.align(Alignment.End),
                onClick = onResolveClicked,
            ) {
                Text(text = stringResource(AYMR.strings.sync_content_resolve))
            }
        }
    }
}

@Composable
fun ContentDecisionDialogs(controls: ContentDecisionControls) {
    val mode = controls.mode ?: return
    val decision = controls.decision
    if (decision == null && controls.privateDecision == null) {
        if (mode == ContentDecisionControls.Mode.RESOLVE) {
            val scopes = controls.conflictedScopes
            AlertDialog(
                onDismissRequest = controls::dismiss,
                modifier = responsiveDialogModifier(),
                properties = ResponsiveDialogProperties,
                title = { Text(stringResource(AYMR.strings.sync_content_resolve)) },
                text = {
                    when {
                        controls.probingConflicts -> {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(stringResource(AYMR.strings.sync_content_checking))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        controls.probeError != null -> {
                            Text(
                                text = stringResource(controls.probeError ?: AYMR.strings.sync_content_probe_failed),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        scopes == null -> {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(stringResource(AYMR.strings.sync_content_checking))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        scopes.isEmpty() -> {
                            Text(
                                stringResource(
                                    if (controls.hasHiddenProgressConflicts) {
                                        AYMR.strings.sync_content_progress_conflict_incognito_notice
                                    } else {
                                        AYMR.strings.sync_content_no_conflicts_title
                                    },
                                ),
                            )
                        }
                        else -> {
                            DialogChoiceContent {
                                if (controls.hasHiddenProgressConflicts) {
                                    Text(
                                        stringResource(AYMR.strings.sync_content_progress_conflict_incognito_notice),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    stringResource(AYMR.strings.sync_content_scope_filtered_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                scopes.forEach { option ->
                                    val fieldNames = option.fields
                                        .map { fieldLabel(it, controls.stack) }
                                        .joinToString(", ")
                                    val badge = if (option.conflictCount == 1) {
                                        stringResource(AYMR.strings.sync_content_scope_badge_one, fieldNames)
                                    } else {
                                        stringResource(
                                            AYMR.strings.sync_content_scope_badge_other,
                                            option.conflictCount,
                                            fieldNames,
                                        )
                                    }
                                    val scopeName = option.item?.name
                                        ?: stringResource(AYMR.strings.sync_content_title_scope)
                                    val selected = controls.selectedItem == option.item?.id
                                    ScopeChoiceRow(
                                        title = scopeName,
                                        subtitle = badge,
                                        selected = selected,
                                        enabled = controls.canChooseScope,
                                        onClick = { if (!controls.busy) controls.selectedItem = option.item?.id },
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    val scopesReady = scopes != null && scopes.isNotEmpty() && !controls.probingConflicts
                    when {
                        controls.probeError != null -> {
                            TextButton(
                                enabled = !controls.busy && !controls.probingConflicts,
                                onClick = controls::retryProbe,
                            ) {
                                Text(stringResource(MR.strings.action_retry))
                            }
                        }
                        scopes != null && scopes.isEmpty() -> {
                            TextButton(onClick = controls::dismiss) {
                                Text(stringResource(MR.strings.action_close))
                            }
                        }
                        else -> {
                            TextButton(
                                enabled = controls.canProceed && scopesReady,
                                onClick = controls::open,
                            ) {
                                Text(stringResource(AYMR.strings.sync_content_next))
                            }
                        }
                    }
                },
                dismissButton = {
                    if (controls.probeError != null || scopes == null || scopes.isNotEmpty()) {
                        TextButton(onClick = controls::dismiss) { Text(stringResource(MR.strings.action_cancel)) }
                    }
                },
            )
            return
        }
        var resetQuery by rememberSaveable(mode, controls.title) { mutableStateOf("") }
        val filteredResetItems = remember(controls.items, resetQuery) {
            val trimmed = resetQuery.trim()
            if (trimmed.isEmpty()) {
                controls.items
            } else {
                controls.items.filter { it.name.contains(trimmed, ignoreCase = true) }
            }
        }
        AlertDialog(
            onDismissRequest = controls::dismiss,
            modifier = responsiveDialogModifier(),
            properties = ResponsiveDialogProperties,
            title = { Text(stringResource(AYMR.strings.sync_content_reset)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = responsiveDialogBodyMaxHeight(480.dp)),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (controls.canProceed) {
                                controls.selectedItem = null
                                controls.open()
                            }
                        },
                        enabled = controls.canProceed,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(AYMR.strings.sync_content_reset_entire_title_fast))
                    }
                    if (controls.items.isNotEmpty()) {
                        OutlinedTextField(
                            value = resetQuery,
                            onValueChange = { resetQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text(stringResource(AYMR.strings.sync_content_reset_search_items)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = null,
                                )
                            },
                            trailingIcon = if (resetQuery.isNotEmpty()) {
                                {
                                    IconButton(onClick = { resetQuery = "" }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = stringResource(MR.strings.action_cancel),
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }
                    Text(
                        stringResource(AYMR.strings.sync_content_select_scope),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (resetQuery.isBlank()) {
                            item(key = "reset-scope-title") {
                                DialogChoiceRow(
                                    stringResource(AYMR.strings.sync_content_title_scope),
                                    controls.selectedItem == null,
                                    enabled = controls.canChooseScope,
                                ) {
                                    if (!controls.busy) controls.selectedItem = null
                                }
                            }
                        }
                        items(filteredResetItems, key = { it.id }) { item ->
                            DialogChoiceRow(
                                item.name,
                                controls.selectedItem == item.id,
                                enabled = controls.canChooseScope,
                            ) {
                                if (!controls.busy) controls.selectedItem = item.id
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = controls.canProceed, onClick = controls::open) {
                    Text(stringResource(AYMR.strings.sync_content_next))
                }
            },
            dismissButton = {
                TextButton(onClick = controls::dismiss) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
        return
    }
    if (mode == ContentDecisionControls.Mode.RESET) {
        val itemName = controls.selectedItem?.let { id ->
            controls.items.firstOrNull { it.id == id }?.name
                ?: stringResource(AYMR.strings.sync_content_item_unavailable)
        }
        val privateCycle = controls.privateDecision != null
        val showInternalPlayerNotice = if (controls.stack == Stack.ANIME && privateCycle) {
            remember { Injekt.get<PlayerPreferences>() }.alwaysUseExternalPlayer().get()
        } else {
            false
        }
        ContentResetDialog(
            stack = controls.stack,
            editionTitle = controls.title,
            itemName = itemName,
            privateCycle = privateCycle,
            enabled = controls.canProceed,
            showInternalPlayerNotice = showInternalPlayerNotice,
            onConfirm = controls::confirm,
            onDismiss = controls::dismiss,
        )
        return
    }
    val snapshot = requireNotNull(decision).preview
    val edition = snapshot.state.editionAliases[snapshot.edition.id] ?: snapshot.edition.id
    val item = snapshot.item?.id?.let { snapshot.state.itemAliases[it] ?: it }
    val allowedFields = controls.allowedResolveFields
    val fields = snapshot.state.registers.filter { (field, register) ->
        field.editionId == edition &&
            field.itemId == item &&
            register.conflictId != null &&
            field.kind in allowedFields
    }
    val continuationNames = remember(snapshot) { continuationLabels(snapshot) }
    val indistinguishableFields = fields.filterValues { register ->
        hasIndistinguishableValues(register.candidates.map { it.value }, continuationNames)
    }.keys
    val unselectableFields = fields.filterValues { register ->
        !hasAnySelectableCandidate(register.candidates.map { it.value }, continuationNames)
    }.keys
    val partialMissingFields = fields.filterValues { register ->
        hasMissingContinuation(register.candidates.map { it.value }, continuationNames)
    }.keys
    val orderedFields = fields.entries
        .sortedWith(
            compareBy(
                { it.key in indistinguishableFields || it.key in unselectableFields },
                { FIELD_DISPLAY_ORDER.indexOf(it.key.kind) },
            ),
        )
    val activeEntry = orderedFields.firstOrNull { it.key == controls.selectedField }
        ?: orderedFields.firstOrNull { it.key !in controls.skippedFields }
        ?: orderedFields.firstOrNull()

    if (activeEntry == null) {
        ContentConflictDialog(
            editionTitle = controls.title,
            itemName = controls.selectedItem?.let { id -> controls.items.firstOrNull { it.id == id }?.name },
            notice = stringResource(AYMR.strings.sync_content_no_conflicts),
            sections = emptyList(),
            canConfirm = false,
            onChoose = { _, _ -> },
            onConfirm = {},
            onDismiss = controls::dismiss,
        )
        return
    }

    val (activeField, activeRegister) = activeEntry
    val totalConflictsInEdition = remember(
        snapshot.state,
        snapshot.edition.id,
        controls.items,
        orderedFields.size,
        allowedFields,
    ) {
        discoverConflictedScopes(snapshot.state, snapshot.edition.id, controls.items, allowedFields)
            .let { found -> if (controls.isPrivateMode) found.filter { it.item == null } else found }
            .sumOf { it.conflictCount }
            .coerceAtLeast(orderedFields.size)
    }
    val stepIndex = controls.resolvedCount + 1
    val totalSteps = controls.resolvedCount + totalConflictsInEdition
    val membershipCategoryName = activeField.categoryId?.let { categoryId ->
        val canonicalCategory = snapshot.state.organization.aliases[categoryId] ?: categoryId
        val nameValue = snapshot.state.organization.registers[
            FieldRef(Field.CATEGORY_NAME, categoryId = canonicalCategory),
        ]?.value as? Value.TextValue
        nameValue?.value?.takeIf(String::isNotBlank)
    }
    val fieldTitle = fieldLabel(activeField.kind, controls.stack, membershipCategoryName)
    val stepHeader = stringResource(AYMR.strings.sync_content_step_header, stepIndex, totalSteps, fieldTitle)
    val progressLabel = if (controls.resolvedCount > 0) {
        stringResource(AYMR.strings.sync_content_step_progress, controls.resolvedCount, totalConflictsInEdition)
    } else {
        null
    }
    val isIndistinguishable = activeField in indistinguishableFields
    val isAllMissing = activeField in unselectableFields
    val hasPartialMissing = activeField in partialMissingFields && !isAllMissing
    val sectionEnabled = !controls.busy && !isIndistinguishable && !isAllMissing
    val candidateValues = activeRegister.candidates.map { it.value }
    val showSubSecond = needsSubSecondPrecision(candidateValues)

    val choiceDetails = activeRegister.candidates.map { candidate ->
        val provenanceKind = classifyCandidateProvenance(candidate, activeRegister.candidates, snapshot)
        val selectable = isCandidateSelectable(candidate.value, continuationNames)
        ContentConflictChoiceDetail(
            valueLabel = richValueLabel(
                field = activeField.kind,
                value = candidate.value,
                stack = controls.stack,
                continuationNames = continuationNames,
                showSubSecond = showSubSecond,
            ),
            provenanceLabel = provenanceLabel(provenanceKind, candidate.provenance.size),
            consequence = consequenceLabel(
                field = activeField.kind,
                value = candidate.value,
                stack = controls.stack,
                continuationNames = continuationNames,
                showSubSecond = showSubSecond,
                categoryName = membershipCategoryName,
            ),
            enabled = selectable,
        )
    }
    val section = ContentConflictSection(
        label = fieldTitle,
        notices = buildList {
            if (isIndistinguishable) add(stringResource(AYMR.strings.sync_content_indistinguishable))
            if (isAllMissing) {
                add(stringResource(AYMR.strings.sync_content_missing_items))
            } else if (hasPartialMissing) {
                add(stringResource(AYMR.strings.sync_content_missing_items_partial))
            }
        },
        choices = choiceDetails.map { it.valueLabel },
        selectedIndex = activeRegister.candidates.indexOfFirst {
            controls.selectedField == activeField && controls.selectedValue == it.value
        }.takeIf { it >= 0 },
        enabled = sectionEnabled,
        choiceDetails = choiceDetails,
    )
    val conflictKey =
        "${activeField.kind.name}:${activeField.editionId}:${activeField.itemId}:" +
            "${activeField.categoryId}:${activeRegister.conflictId}"
    val canSkip = orderedFields.size > 1 && !controls.busy
    val availableScopes = remember(
        controls.conflictedScopes,
        snapshot.state,
        snapshot.edition.id,
        controls.items,
        allowedFields,
        controls.isPrivateMode,
    ) {
        controls.conflictedScopes ?: discoverConflictedScopes(
            snapshot.state,
            snapshot.edition.id,
            controls.items,
            allowedFields,
        ).let { found -> if (controls.isPrivateMode) found.filter { it.item == null } else found }
    }
    val localResolvableCount = remember(
        snapshot,
        controls.items,
        totalConflictsInEdition,
        allowedFields,
        controls.isPrivateMode,
    ) {
        if (totalConflictsInEdition > 1 && snapshot.operationOrigins.isNotEmpty()) {
            countResolvableByOrigin(
                snapshot,
                controls.items,
                preferLocal = true,
                allowedFields = allowedFields,
                privateMode = controls.isPrivateMode,
            )
        } else {
            0
        }
    }
    val remoteResolvableCount = remember(
        snapshot,
        controls.items,
        totalConflictsInEdition,
        allowedFields,
        controls.isPrivateMode,
    ) {
        if (totalConflictsInEdition > 1 && snapshot.operationOrigins.isNotEmpty()) {
            countResolvableByOrigin(
                snapshot,
                controls.items,
                preferLocal = false,
                allowedFields = allowedFields,
                privateMode = controls.isPrivateMode,
            )
        } else {
            0
        }
    }
    val hasBulkOption = localResolvableCount > 0 || remoteResolvableCount > 0
    var pendingBulkPreferLocal by remember(mode, snapshot.edition.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(controls.busy) {
        if (controls.busy) pendingBulkPreferLocal = null
    }
    val dialogNotice = buildString {
        append(
            if (totalConflictsInEdition <= 1) {
                stringResource(AYMR.strings.sync_content_conflict_notice_single)
            } else {
                stringResource(AYMR.strings.sync_content_conflict_notice)
            },
        )
        if (controls.hasHiddenProgressConflicts) {
            append("\n")
            append(stringResource(AYMR.strings.sync_content_progress_conflict_incognito_notice))
        }
    }

    ContentConflictDialog(
        editionTitle = controls.title,
        itemName = controls.selectedItem?.let { id -> controls.items.firstOrNull { it.id == id }?.name },
        notice = dialogNotice,
        sections = listOf(section),
        canConfirm = controls.canProceed &&
            sectionEnabled &&
            controls.selectedField == activeField &&
            controls.selectedValue != null &&
            isCandidateSelectable(requireNotNull(controls.selectedValue), continuationNames),
        onChoose = { _, choice ->
            val candidate = activeRegister.candidates.getOrNull(choice) ?: return@ContentConflictDialog
            if (!controls.busy && sectionEnabled && isCandidateSelectable(candidate.value, continuationNames)) {
                controls.selectedField = activeField
                controls.selectedValue = candidate.value
            }
        },
        onConfirm = controls::confirm,
        onDismiss = controls::dismiss,
        stepHeader = stepHeader,
        progressLabel = progressLabel,
        confirmLabel = stringResource(AYMR.strings.sync_content_apply_choice),
        skipLabel = if (canSkip) stringResource(AYMR.strings.backup_sync_skip) else null,
        onSkip = if (canSkip) {
            {
                controls.selectedField = null
                controls.selectedValue = null
                val nextSkipped = controls.skippedFields + activeField
                controls.skippedFields = if (orderedFields.all { it.key in nextSkipped }) {
                    emptySet()
                } else {
                    nextSkipped
                }
            }
        } else {
            null
        },
        conflictKey = conflictKey,
        bulkHint = if (hasBulkOption) stringResource(AYMR.strings.sync_content_bulk_hint) else null,
        onKeepThisDeviceAll = if (localResolvableCount > 0) {
            { pendingBulkPreferLocal = true }
        } else {
            null
        },
        onUseOtherDeviceAll = if (remoteResolvableCount > 0) {
            { pendingBulkPreferLocal = false }
        } else {
            null
        },
        bulkEnabled = controls.canProceed && !controls.busy,
        switchItemLabel = if (availableScopes.size > 1) {
            stringResource(AYMR.strings.sync_content_switch_item)
        } else {
            null
        },
        onSwitchItem = if (availableScopes.size > 1) controls::switchScope else null,
        isBusy = controls.busy || controls.bulkResolving,
    )
    pendingBulkPreferLocal?.let { preferLocal ->
        val resolvableCount = if (preferLocal) localResolvableCount else remoteResolvableCount
        val originLabel = stringResource(
            if (preferLocal) {
                AYMR.strings.sync_provenance_this_device
            } else {
                AYMR.strings.sync_provenance_other_device
            },
        )
        AlertDialog(
            onDismissRequest = { pendingBulkPreferLocal = null },
            modifier = responsiveDialogModifier(),
            properties = ResponsiveDialogProperties,
            title = { Text(stringResource(AYMR.strings.sync_content_bulk_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        AYMR.strings.sync_content_bulk_confirm_body,
                        resolvableCount,
                        originLabel,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = controls.canProceed && !controls.busy && resolvableCount > 0,
                    onClick = {
                        pendingBulkPreferLocal = null
                        controls.resolveAllByOrigin(preferLocal = preferLocal)
                    },
                ) {
                    Text(
                        stringResource(
                            if (preferLocal) {
                                AYMR.strings.sync_content_bulk_keep_device
                            } else {
                                AYMR.strings.sync_content_bulk_use_remote
                            },
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingBulkPreferLocal = null }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ScopeChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                .heightIn(min = 52.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                )
            }
        }
    }
}

@Composable
internal fun ContentResetDialog(
    stack: Stack,
    editionTitle: String,
    itemName: String?,
    privateCycle: Boolean,
    enabled: Boolean = true,
    showInternalPlayerNotice: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = if (privateCycle) AYMR.strings.sync_private_reset_title else AYMR.strings.sync_content_reset
    val action = if (privateCycle) AYMR.strings.sync_private_reset_title else AYMR.strings.sync_content_reset_action
    val wholeTitle = if (stack == Stack.ANIME) {
        AYMR.strings.sync_content_reset_anime_scope
    } else {
        AYMR.strings.sync_content_reset_manga_scope
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = responsiveDialogModifier(),
        properties = ResponsiveDialogProperties,
        title = { Text(stringResource(title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = responsiveDialogBodyMaxHeight(480.dp))
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(editionTitle, style = MaterialTheme.typography.titleMedium)
                    Text(itemName ?: stringResource(wholeTitle))
                }
                if (privateCycle) {
                    Text(stringResource(AYMR.strings.sync_private_reset_notice))
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(AYMR.strings.sync_content_reset_changes),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(stringResource(AYMR.strings.sync_content_reset_progress))
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(AYMR.strings.sync_content_reset_keeps),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(stringResource(AYMR.strings.sync_content_reset_kept_data))
                }
                if (privateCycle && stack == Stack.ANIME) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(AYMR.strings.sync_private_reset_playback),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (showInternalPlayerNotice) {
                            Text(stringResource(AYMR.strings.sync_private_reset_internal_player))
                        }
                        Text(stringResource(AYMR.strings.sync_private_reset_native_notice))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = enabled) { Text(stringResource(action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

internal fun continuationLabels(snapshot: ContentDecisionSnapshot): Map<String, String> =
    snapshot.continuationItems.mapNotNull { (id, items) ->
        val names = items.map { it.name }.distinct().sorted()
        if (names.isEmpty() || names.any(String::isBlank)) null else id to names.joinToString(", ")
    }.toMap()

internal fun isCandidateSelectable(value: Value, continuationLabels: Map<String, String>): Boolean =
    value !is Value.NullableIdValue || value.id == null || value.id in continuationLabels

internal fun hasAnySelectableCandidate(values: List<Value>, continuationLabels: Map<String, String>): Boolean =
    values.any { isCandidateSelectable(it, continuationLabels) }

internal fun hasMissingContinuation(values: List<Value>, labels: Map<String, String>): Boolean =
    values.filterIsInstance<Value.NullableIdValue>().any { it.id != null && it.id !in labels }

internal fun needsSubSecondPrecision(values: List<Value>): Boolean {
    val positions = values.mapNotNull { (it as? Value.PositionValue)?.position as? Position.Milliseconds }
    if (positions.size < 2) return false
    val distinctMillis = positions.map { it.positionMs }.distinct()
    val distinctSeconds = positions.map { it.positionMs / 1000L }.distinct()
    return distinctMillis.size > distinctSeconds.size
}

internal fun hasIndistinguishableValues(
    values: List<Value>,
    continuationLabels: Map<String, String> = emptyMap(),
): Boolean {
    val displayed = values.map { value ->
        when (value) {
            is Value.PositionValue -> when (val position = value.position) {
                is Position.Pages -> "page" to position.pageIndex
                is Position.Milliseconds -> "time" to position.positionMs
            }
            is Value.NullableIdValue -> "item" to value.id?.let(continuationLabels::get)
            else -> value
        }
    }
    return displayed.distinct().size != displayed.size
}

@Composable
private fun fieldLabel(field: Field, stack: Stack, categoryName: String? = null): String = when (field) {
    Field.FAVORITE -> stringResource(AYMR.strings.sync_content_favorite)
    Field.COMPLETION -> stringResource(
        if (stack == Stack.ANIME) AYMR.strings.sync_content_watched_status else AYMR.strings.sync_content_read_status,
    )
    Field.BOOKMARK -> stringResource(AYMR.strings.sync_content_bookmark)
    Field.FILLER -> stringResource(AYMR.strings.sync_content_filler)
    Field.CONTINUE -> stringResource(AYMR.strings.sync_content_continue)
    Field.MEMBERSHIP -> if (categoryName != null) {
        stringResource(AYMR.strings.sync_content_membership_category, categoryName)
    } else {
        stringResource(AYMR.strings.sync_content_membership)
    }
    else -> stringResource(AYMR.strings.sync_content_position)
}

@Composable
internal fun conflictProvenanceLabel(kind: ConflictProvenanceKind, updateCount: Int): String = when (kind) {
    ConflictProvenanceKind.THIS_DEVICE -> stringResource(AYMR.strings.sync_provenance_this_device)
    ConflictProvenanceKind.OTHER_DEVICE -> stringResource(AYMR.strings.sync_provenance_other_device)
    ConflictProvenanceKind.THIS_DEVICE_IMPORT -> stringResource(AYMR.strings.sync_provenance_this_device_import)
    ConflictProvenanceKind.OTHER_DEVICE_IMPORT -> stringResource(AYMR.strings.sync_provenance_other_device_import)
    ConflictProvenanceKind.BOTH_DEVICES -> stringResource(AYMR.strings.sync_provenance_both_devices)
    ConflictProvenanceKind.IMPORT -> stringResource(AYMR.strings.sync_provenance_import)
    ConflictProvenanceKind.MULTIPLE_UPDATES ->
        stringResource(AYMR.strings.sync_provenance_multiple_updates, updateCount)
    ConflictProvenanceKind.SYNCED_HISTORY -> stringResource(AYMR.strings.sync_provenance_synced_history)
}

@Composable
private fun provenanceLabel(kind: ConflictProvenanceKind, updateCount: Int): String =
    conflictProvenanceLabel(kind, updateCount)

@Composable
private fun richValueLabel(
    field: Field,
    value: Value,
    stack: Stack,
    continuationNames: Map<String, String>,
    showSubSecond: Boolean = false,
): String = when (value) {
    is Value.BooleanValue -> when (field) {
        Field.COMPLETION -> stringResource(
            when (stack) {
                Stack.ANIME -> if (value.value) AYMR.strings.sync_value_watched else AYMR.strings.sync_value_unwatched
                Stack.MANGA -> if (value.value) AYMR.strings.sync_value_read else AYMR.strings.sync_value_unread
            },
        )
        Field.BOOKMARK -> stringResource(
            if (value.value) AYMR.strings.sync_value_bookmarked else AYMR.strings.sync_value_not_bookmarked,
        )
        Field.FILLER -> stringResource(
            if (value.value) AYMR.strings.sync_value_filler else AYMR.strings.sync_value_canon,
        )
        Field.FAVORITE -> stringResource(
            if (value.value) AYMR.strings.sync_value_in_library else AYMR.strings.sync_value_not_in_library,
        )
        Field.MEMBERSHIP -> stringResource(
            if (value.value) AYMR.strings.sync_value_in_category else AYMR.strings.sync_value_not_in_category,
        )
        else -> stringResource(if (value.value) AYMR.strings.sync_content_yes else AYMR.strings.sync_content_no)
    }
    is Value.PositionValue -> when (val position = value.position) {
        is Position.Pages -> stringResource(AYMR.strings.sync_content_page, position.pageIndex + 1)
        is Position.Milliseconds -> formatPositionMilliseconds(position.positionMs, showSubSecond = showSubSecond)
    }
    is Value.NullableIdValue -> value.id?.let { continuationNames[it] }
        ?: stringResource(
            if (value.id == null) {
                AYMR.strings.sync_content_continue_none
            } else {
                AYMR.strings.sync_content_item_unavailable
            },
        )
    else -> ""
}

@Composable
private fun consequenceLabel(
    field: Field,
    value: Value,
    stack: Stack,
    continuationNames: Map<String, String>,
    showSubSecond: Boolean = false,
    categoryName: String? = null,
): String? = when (field) {
    Field.COMPLETION -> (value as? Value.BooleanValue)?.let {
        stringResource(
            when (stack) {
                Stack.ANIME -> if (it.value) {
                    AYMR.strings.sync_consequence_watched_true
                } else {
                    AYMR.strings.sync_consequence_watched_false
                }
                Stack.MANGA -> if (it.value) {
                    AYMR.strings.sync_consequence_read_true
                } else {
                    AYMR.strings.sync_consequence_read_false
                }
            },
        )
    }
    Field.BOOKMARK -> (value as? Value.BooleanValue)?.let {
        stringResource(
            if (it.value) {
                AYMR.strings.sync_consequence_bookmark_true
            } else {
                AYMR.strings.sync_consequence_bookmark_false
            },
        )
    }
    Field.FILLER -> (value as? Value.BooleanValue)?.let {
        stringResource(
            if (it.value) {
                AYMR.strings.sync_consequence_filler_true
            } else {
                AYMR.strings.sync_consequence_filler_false
            },
        )
    }
    Field.FAVORITE -> (value as? Value.BooleanValue)?.let {
        stringResource(
            if (it.value) {
                AYMR.strings.sync_consequence_favorite_true
            } else {
                AYMR.strings.sync_consequence_favorite_false
            },
        )
    }
    Field.MEMBERSHIP -> (value as? Value.BooleanValue)?.let {
        val label = categoryName ?: stringResource(AYMR.strings.sync_content_membership)
        stringResource(
            if (it.value) {
                AYMR.strings.sync_consequence_membership_true
            } else {
                AYMR.strings.sync_consequence_membership_false
            },
            label,
        )
    }
    Field.POSITION -> (value as? Value.PositionValue)?.let { pos ->
        when (val p = pos.position) {
            is Position.Pages -> stringResource(AYMR.strings.sync_consequence_position_page, p.pageIndex + 1)
            is Position.Milliseconds -> stringResource(
                AYMR.strings.sync_consequence_position_time,
                formatPositionMilliseconds(p.positionMs, showSubSecond = showSubSecond),
            )
        }
    }
    Field.CONTINUE -> (value as? Value.NullableIdValue)?.let { cont ->
        val name = cont.id?.let { continuationNames[it] }
        if (name != null) {
            stringResource(AYMR.strings.sync_consequence_continue_item, name)
        } else if (cont.id == null) {
            stringResource(AYMR.strings.sync_consequence_continue_none)
        } else {
            null
        }
    }
    else -> null
}
