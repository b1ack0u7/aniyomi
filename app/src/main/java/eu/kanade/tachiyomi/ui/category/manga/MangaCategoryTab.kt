package eu.kanade.tachiyomi.ui.category.manga

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.util.fastMap
import aniyomi.domain.sync.causal.Stack
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.sync.showCategoryDecisionBlocked
import eu.kanade.presentation.category.MangaCategoryScreen
import eu.kanade.presentation.category.components.CategoryAssociationPreviewDialog
import eu.kanade.presentation.category.components.CategoryAssociationSelectionDialog
import eu.kanade.presentation.category.components.CategoryConflictPreviewDialog
import eu.kanade.presentation.category.components.CategoryConflictSelectionDialog
import eu.kanade.presentation.category.components.CategoryCreateDialog
import eu.kanade.presentation.category.components.CategoryDeleteDialog
import eu.kanade.presentation.category.components.CategoryRenameDialog
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.category.CategoryReferenceReviewScreen
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

@Composable
fun Screen.mangaCategoryTab(): TabContent {
    val navigator = LocalNavigator.currentOrThrow
    val screenModel =
        rememberScreenModel { MangaCategoryScreenModel(onDecisionBlocked = ::showCategoryDecisionBlocked) }

    val state by screenModel.state.collectAsState()
    val successState = state as? MangaCategoryScreenState.Success

    val reviewReferencesTitle = stringResource(AYMR.strings.sync_reference_review)
    val associateCategoriesTitle = stringResource(MR.strings.sync_associate_categories)

    val actions = if (successState != null) {
        buildList<AppBar.AppBarAction> {
            if (successState.categories.size >= 2) {
                add(
                    AppBar.OverflowAction(
                        title = associateCategoriesTitle,
                        onClick = {
                            screenModel.showDialog(MangaCategoryDialog.Associate(), successState.observationId)
                        },
                    ),
                )
            }
            add(
                AppBar.OverflowAction(
                    title = reviewReferencesTitle,
                    onClick = { navigator.push(CategoryReferenceReviewScreen(Stack.MANGA)) },
                ),
            )
        }.toImmutableList()
    } else {
        persistentListOf()
    }

    return TabContent(
        titleRes = AYMR.strings.label_manga,
        searchEnabled = false,
        actions = actions,
        content = { contentPadding, _ ->
            if (successState == null) {
                LoadingScreen()
            } else {
                LaunchedEffect(successState.observationId, successState.conflictCount, successState.dialog) {
                    if (successState.conflictCount > 0 &&
                        successState.dialog == null &&
                        CategoriesTab.consumePendingOpenConflicts(Stack.MANGA)
                    ) {
                        screenModel.showConflicts(successState.observationId, autoPreviewSingle = true)
                    }
                }

                MangaCategoryScreen(
                    state = successState,
                    onClickCreate = {
                        screenModel.showDialog(MangaCategoryDialog.Create(), successState.observationId)
                    },
                    onClickConflicts = {
                        screenModel.showConflicts(successState.observationId, autoPreviewSingle = true)
                    },
                    onClickRename = {
                        screenModel.showDialog(MangaCategoryDialog.Rename(it), successState.observationId)
                    },
                    onClickHide = { screenModel.hideCategory(it, successState.observationId) },
                    onClickDelete = {
                        screenModel.showDialog(MangaCategoryDialog.Delete(it), successState.observationId)
                    },
                    onChangeOrder = { category, index ->
                        screenModel.changeOrder(category, index, successState.observationId)
                    },
                )

                when (val dialog = successState.dialog) {
                    null -> {}
                    is MangaCategoryDialog.Conflicts -> {
                        CategoryConflictSelectionDialog(
                            fields = dialog.fields,
                            onDismiss = { screenModel.dismissDialog(dialog) },
                            onPreview = { screenModel.previewConflict(dialog, it) },
                        )
                    }
                    is MangaCategoryDialog.ConflictPreview -> {
                        CategoryConflictPreviewDialog(
                            preview = dialog.preview,
                            localReferences = dialog.localReferences,
                            label = dialog.label,
                            names = dialog.names,
                            resolvedCount = dialog.resolvedCount,
                            remainingCount = dialog.remainingCount,
                            busy = dialog.busy,
                            onResolveAllByOrigin = { preferLocal ->
                                screenModel.resolveAllConflictsByOrigin(dialog, preferLocal)
                            },
                            onDismiss = { screenModel.dismissDialog(dialog) },
                            onConfirm = { screenModel.confirmConflict(dialog, it) },
                        )
                    }
                    is MangaCategoryDialog.Associate -> {
                        CategoryAssociationSelectionDialog(
                            categories = successState.categories,
                            onDismiss = { screenModel.dismissDialog(dialog) },
                            onPreview = { screenModel.previewAssociation(dialog, it) },
                        )
                    }
                    is MangaCategoryDialog.AssociationPreview -> {
                        CategoryAssociationPreviewDialog(
                            preview = dialog.preview,
                            localReferences = dialog.localReferences,
                            onDismiss = { screenModel.dismissDialog(dialog) },
                            onConfirm = { screenModel.confirmAssociation(dialog) },
                        )
                    }
                    is MangaCategoryDialog.Create -> {
                        CategoryCreateDialog(
                            onDismissRequest = { screenModel.dismissDialog(dialog) },
                            onCreate = { screenModel.createCategory(it, dialog) },
                            categories = successState.categories.fastMap { it.name }.toImmutableList(),
                        )
                    }
                    is MangaCategoryDialog.Rename -> {
                        CategoryRenameDialog(
                            onDismissRequest = { screenModel.dismissDialog(dialog) },
                            onRename = { screenModel.renameCategory(dialog.category, it, dialog) },
                            categories = successState.categories.fastMap { it.name }.toImmutableList(),
                            category = dialog.category.name,
                        )
                    }
                    is MangaCategoryDialog.Delete -> {
                        CategoryDeleteDialog(
                            onDismissRequest = { screenModel.dismissDialog(dialog) },
                            onDelete = { screenModel.deleteCategory(dialog.category.id, dialog) },
                            category = dialog.category.name,
                            preview = dialog.preview?.category ?: dialog.legacyPreview,
                            localReferences = dialog.localReferences,
                        )
                    }
                }
            }
        },
        navigateUp = navigator::pop,
    )
}
