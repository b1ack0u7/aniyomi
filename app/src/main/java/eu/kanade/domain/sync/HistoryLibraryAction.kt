package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.SecondaryContentBatch
import aniyomi.domain.sync.causal.SecondaryContentMutation
import aniyomi.domain.sync.causal.Stack
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.domain.category.model.Category

/** One observed history confirmation owns both favorite and membership changes, including retries. */
class HistoryLibraryAction(
    val context: SecondaryContentContext,
    val selection: SecondaryContentContext.Selection,
    val stack: Stack,
    val categories: List<Category>,
    val categoryLifetimes: Map<Long, String>,
    val memberships: Set<Long>,
    val favorite: Boolean,
    val references: CategoryReferenceUse?,
    val defaultCategory: Int,
) {
    private val mutex = Mutex()
    private var batch: SecondaryContentBatch? = null
    private var chosen: Set<Long>? = null
    private var committed = false

    @Volatile
    private var closed = false

    @Volatile
    private var defaultCurrent: (() -> Boolean)? = null

    fun cancel() {
        closed = true
    }

    fun decision() = HistoryLibraryAction(
        context, selection, stack, categories, categoryLifetimes, memberships, favorite, references, defaultCategory,
    )

    val isPrivate get() = selection.isPrivate
    val identity get() = selection.identities.single()
    val isCurrent: Boolean
        get() {
            if (closed || !context.current(selection)) return false
            if (defaultCurrent?.invoke() == false) {
                closed = true
                return false
            }
            return true
        }
    val allowsLegacyEffects get() = committed && batch?.isLegacy == true && isCurrent

    suspend fun validate(currentCategories: List<Category>): Boolean = isCurrent &&
        categories == currentCategories &&
        categoryLifetimes == SecondaryContentRows.categoryLifetimes(stack) &&
        isCurrent &&
        context.validate(selection) { isCurrent } &&
        isCurrent

    suspend fun confirm(
        included: Set<Long>,
        currentCategories: List<Category>,
        usingDefault: Boolean = false,
        currentDefault: Int = defaultCategory,
        currentDefaultNow: () -> Int = { currentDefault },
    ): Boolean = mutex.withLock {
        if (usingDefault && defaultCurrent == null) {
            defaultCurrent = { references?.isCurrent() == true && currentDefaultNow() == defaultCategory }
        }
        fun decisionCurrent() = isCurrent &&
            (!usingDefault || references?.isCurrent() == true && currentDefaultNow() == defaultCategory)
        if (!validate(currentCategories) || !decisionCurrent()) return@withLock false
        if (usingDefault && (references?.isCurrent() != true || currentDefault != defaultCategory)) {
            return@withLock false
        }
        if (included.any { it != 0L && categories.none { category -> category.id == it } }) return@withLock false
        if (chosen != null && chosen != included) return@withLock false
        if (committed) return@withLock false
        chosen = included.toSet()
        val mutation = SecondaryContentMutation(
            identity,
            favorite = true,
            memberships = included,
            observedCategoryLifetimes = categoryLifetimes,
            observedCategories = categories,
            observedMemberships = memberships.filter { it != 0L }.toSet(),
            favoriteAddedAtUtcMs = if (!favorite) System.currentTimeMillis() else null,
        )
        val prepared = batch ?: context.prepare(selection, listOf(mutation), ::decisionCurrent)?.also { batch = it }
            ?: return@withLock false
        val result = context.commit(prepared) && prepared.permitsEffects(identity)
        committed = result
        result
    }
}
