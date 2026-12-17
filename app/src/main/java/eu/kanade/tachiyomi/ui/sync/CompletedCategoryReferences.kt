package eu.kanade.tachiyomi.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LocalCategoryReferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.concurrent.atomic.AtomicBoolean

class CategoryReferenceReviewLink(
    private val inspection: LocalCategoryReferences.Inspection,
    private val current: () -> Boolean,
) {
    private val available = AtomicBoolean(true)
    private val alive = AtomicBoolean(true)

    fun close() {
        alive.set(false)
        available.set(false)
    }

    suspend fun target(): Stack? {
        if (!available.compareAndSet(true, false) || !alive.get() || !current()) return null
        if (!LocalCategoryReferences.canReview(inspection)) return null
        return inspection.stack.takeIf {
            alive.get() && current() && LocalCategoryReferences.inspectionCurrent(inspection)
        }
    }
}

class CategoryReferenceReviewLinks(private val current: () -> LocalCategoryReferences.Inspection?) {
    private var observed: LocalCategoryReferences.Inspection? = null
    private var link: CategoryReferenceReviewLink? = null
    private var closed = false

    fun observe(inspection: LocalCategoryReferences.Inspection?): CategoryReferenceReviewLink? {
        if (closed) return null
        if (observed === inspection) return link
        link?.close()
        observed = inspection
        link = inspection?.let { captured ->
            CategoryReferenceReviewLink(captured) { !closed && observed === captured && current() === captured }
        }
        return link
    }

    fun close() {
        closed = true
        link?.close()
        observed = null
        link = null
    }
}

@Composable
fun CompletedCategoryReferences(
    stack: Stack,
    complete: Boolean,
    busy: Boolean,
    privateMode: Boolean,
    onReview: (Stack) -> Unit,
) {
    if (!complete || busy) return
    val references by CategoryReferenceSafety.changes(stack).collectAsState()
    val provider by ContentSessions.providerChanges.collectAsState()
    val privacy by ContentPrivacyBoundary.changes.collectAsState()
    var inspection by remember(stack) {
        mutableStateOf<LocalCategoryReferences.Inspection?>(null, referentialEqualityPolicy())
    }
    val links = remember(stack) { CategoryReferenceReviewLinks { inspection } }
    val scope = rememberCoroutineScope()
    LaunchedEffect(stack, references, provider, privacy, privateMode) {
        inspection = null
        try {
            inspection = LocalCategoryReferences.inspectReadOnly(stack, privateMode)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            inspection = null
        }
    }
    val observed = inspection
    val status = observed?.status ?: LocalCategoryReferences.InspectionStatus.UNAVAILABLE
    val current = observed != null && LocalCategoryReferences.inspectionCurrent(observed)
    val link = links.observe(observed)
    DisposableEffect(links) {
        onDispose { links.close() }
    }
    val isPending = status == LocalCategoryReferences.InspectionStatus.PENDING && current
    val isValid = status == LocalCategoryReferences.InspectionStatus.VALID && current
    val containerColor = if (isPending) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val icon = when {
        isPending -> Icons.Outlined.Warning
        isValid -> Icons.Outlined.CheckCircle
        else -> Icons.Outlined.Info
    }
    val iconTint = when {
        isPending -> MaterialTheme.colorScheme.onSecondaryContainer
        isValid -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                )
                Text(
                    text = stringResource(
                        when {
                            isPending -> AYMR.strings.sync_reference_review_pending
                            isValid -> AYMR.strings.sync_reference_review_ready
                            else -> AYMR.strings.sync_reference_status_unavailable
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (isPending && !privateMode) {
                TextButton(onClick = {
                    scope.launch {
                        try {
                            link?.target()?.let(onReview)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            inspection = null
                        }
                    }
                }) {
                    Text(stringResource(AYMR.strings.sync_reference_review))
                }
            }
        }
    }
}
