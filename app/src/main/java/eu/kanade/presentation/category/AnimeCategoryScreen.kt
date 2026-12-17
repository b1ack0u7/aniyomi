package eu.kanade.presentation.category

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.navigator.LocalNavigator
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.presentation.category.components.CategoryFloatingActionButton
import eu.kanade.presentation.category.components.CategoryListItem
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import eu.kanade.tachiyomi.ui.category.anime.AnimeCategoryScreenState
import eu.kanade.tachiyomi.ui.sync.CategoryReferenceReviewLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import tachiyomi.domain.category.model.Category
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

@Composable
fun AnimeCategoryScreen(
    state: AnimeCategoryScreenState.Success,
    onClickCreate: () -> Unit,
    onClickConflicts: () -> Unit,
    onClickRename: (Category) -> Unit,
    onClickHide: (Category) -> Unit,
    onClickDelete: (Category) -> Unit,
    onChangeOrder: (Category, Int) -> Unit,
    pendingReferenceReview: Boolean = false,
    onClickReviewReferences: () -> Unit = DefaultAnimeReviewReferencesAction,
) {
    val lazyListState = rememberLazyListState()
    Scaffold(
        floatingActionButton = {
            CategoryFloatingActionButton(
                lazyListState = lazyListState,
                onCreate = onClickCreate,
            )
        },
    ) { paddingValues ->
        Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
            if (state.conflictCount > 0) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (state.conflictCount == 1) {
                                stringResource(AYMR.strings.sync_category_conflicts_remaining_one)
                            } else {
                                stringResource(
                                    AYMR.strings.sync_category_conflicts_remaining_other,
                                    state.conflictCount,
                                )
                            },
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        Button(onClick = onClickConflicts) {
                            Text(stringResource(AYMR.strings.sync_conflicts_resolve_button))
                        }
                    }
                }
            }
            PendingCategoryReferencesBanner(
                stack = Stack.ANIME,
                pendingReferenceReview = pendingReferenceReview,
                onClickReviewReferences = onClickReviewReferences,
                isDefaultAction = onClickReviewReferences === DefaultAnimeReviewReferencesAction,
            )
            if (state.isEmpty) {
                EmptyScreen(
                    stringRes = MR.strings.information_empty_category,
                    modifier = Modifier.fillMaxSize(),
                )
                return@Column
            }

            CategoryContent(
                categories = state.categories,
                observationId = state.observationId,
                lazyListState = lazyListState,
                paddingValues = PaddingValues(),
                onClickRename = onClickRename,
                onClickHide = onClickHide,
                onClickDelete = onClickDelete,
                onChangeOrder = onChangeOrder,
            )
        }
    }
}

@Composable
private fun CategoryContent(
    categories: List<Category>,
    observationId: String,
    lazyListState: LazyListState,
    paddingValues: PaddingValues,
    onClickRename: (Category) -> Unit,
    onClickHide: (Category) -> Unit,
    onClickDelete: (Category) -> Unit,
    onChangeOrder: (Category, Int) -> Unit,
) {
    val categoriesState = remember { categories.toMutableStateList() }
    var observedReorder by remember { mutableStateOf(onChangeOrder) }
    var observedRename by remember { mutableStateOf(onClickRename) }
    var observedHide by remember { mutableStateOf(onClickHide) }
    var observedDelete by remember { mutableStateOf(onClickDelete) }
    var pendingOrder by remember { mutableStateOf<Pair<Category, Int>?>(null) }
    val reorderableState = rememberReorderableLazyListState(lazyListState, paddingValues) { from, to ->
        val item = categoriesState.removeAt(from.index)
        categoriesState.add(to.index, item)
        pendingOrder = item to to.index
    }

    LaunchedEffect(categories, observationId, reorderableState.isAnyItemDragging) {
        if (!reorderableState.isAnyItemDragging) {
            pendingOrder?.let { (category, index) -> observedReorder(category, index) }
            pendingOrder = null
            categoriesState.clear()
            categoriesState.addAll(categories)
            observedReorder = onChangeOrder
            observedRename = onClickRename
            observedHide = onClickHide
            observedDelete = onClickDelete
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = lazyListState,
        contentPadding = PaddingValues(MaterialTheme.padding.medium),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        items(
            items = categoriesState,
            key = { category -> category.key },
        ) { category ->
            ReorderableItem(reorderableState, category.key) {
                CategoryListItem(
                    modifier = Modifier.animateItem(),
                    category = category,
                    onRename = { observedRename(category) },
                    onHide = { observedHide(category) },
                    onDelete = { observedDelete(category) },
                )
            }
        }
    }
}

private val Category.key inline get() = "category-$id"

private val DefaultAnimeReviewReferencesAction: () -> Unit = {}

@Composable
private fun PendingCategoryReferencesBanner(
    stack: Stack,
    pendingReferenceReview: Boolean,
    onClickReviewReferences: () -> Unit,
    isDefaultAction: Boolean,
) {
    val navigator = LocalNavigator.current
    val references by CategoryReferenceSafety.changes(stack).collectAsState()
    val provider by ContentSessions.providerChanges.collectAsState()
    val privacy by ContentPrivacyBoundary.changes.collectAsState()
    var inspection by remember(stack) {
        mutableStateOf<LocalCategoryReferences.Inspection?>(null, referentialEqualityPolicy())
    }
    val links = remember(stack) { CategoryReferenceReviewLinks { inspection } }
    val scope = rememberCoroutineScope()
    LaunchedEffect(stack, references, provider, privacy) {
        inspection = null
        try {
            inspection = LocalCategoryReferences.inspectReadOnly(stack, privateMode = false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            inspection = null
        }
    }
    val observed = inspection
    val current = observed != null && LocalCategoryReferences.inspectionCurrent(observed)
    val link = links.observe(observed)
    DisposableEffect(links) {
        onDispose { links.close() }
    }
    val isPending = pendingReferenceReview ||
        (observed?.status == LocalCategoryReferences.InspectionStatus.PENDING && current)
    if (!isPending) return
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(MaterialTheme.padding.medium),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(AYMR.strings.sync_reference_review_pending),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    if (!isDefaultAction) {
                        onClickReviewReferences()
                    } else {
                        scope.launch {
                            try {
                                link?.target()?.let { target ->
                                    navigator?.push(CategoryReferenceReviewScreen(target))
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                inspection = null
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(AYMR.strings.sync_reference_review))
            }
        }
    }
}
