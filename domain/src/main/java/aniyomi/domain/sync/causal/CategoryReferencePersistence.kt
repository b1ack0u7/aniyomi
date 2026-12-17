package aniyomi.domain.sync.causal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local row lifetimes; these values never enter a shared operation or backup. */
data class CategoryReferenceSnapshot(
    val identities: Map<Long, String>,
    val boundaries: List<CategoryReferenceBoundary>,
)

data class CategoryReferenceBoundary(
    val id: Long,
    val localId: Long,
    val previousIdentity: String,
    val reason: String,
)

interface CategoryReferencePersistence {
    suspend fun categoryReferenceSnapshot(): CategoryReferenceSnapshot
    suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>): Unit =
        error("Category reference acknowledgement requires a current context")
    suspend fun acknowledgeCategoryReferences(boundaryIds: Set<Long>, isCurrent: () -> Boolean): Unit =
        error("Guarded category reference acknowledgement is unavailable")
}

/** Closed until the local preference bridge has checked both stores in this process. */
object CategoryReferenceSafety {
    private val allowed = Stack.entries.associateWith { MutableStateFlow(false) }

    private val revisions = Stack.entries.associateWith { MutableStateFlow(0L to 0L) }

    fun changes(stack: Stack): StateFlow<Pair<Long, Long>> = revisions.getValue(stack).asStateFlow()

    fun availabilityChanges(stack: Stack): StateFlow<Boolean> = allowed.getValue(stack).asStateFlow()

    private val generations = Stack.entries.associateWith { java.util.concurrent.atomic.AtomicLong() }

    private val preferenceGenerations = Stack.entries.associateWith { java.util.concurrent.atomic.AtomicLong() }

    fun preferenceGeneration(stack: Stack): Long = preferenceGenerations.getValue(stack).get()

    @Synchronized
    fun token(stack: Stack): Pair<Long, Long> = generation(stack) to preferenceGeneration(stack)

    @Synchronized
    fun invalidatePreferences(stack: Stack) {
        preferenceGenerations.getValue(stack).incrementAndGet()
        allowed.getValue(stack).value = false
        revisions.getValue(stack).value = token(stack)
    }

    fun generation(stack: Stack): Long = generations.getValue(stack).get()

    @Synchronized
    fun invalidate(stack: Stack) {
        generations.getValue(stack).incrementAndGet()
        setAllowed(stack, false)
        revisions.getValue(stack).value = token(stack)
    }

    fun allowed(stack: Stack): Boolean = allowed.getValue(stack).value

    @Synchronized
    fun publishAllowed(
        stack: Stack,
        observedGeneration: Long,
        observedPreferenceGeneration: Long = preferenceGeneration(stack),
    ): Boolean {
        if (generation(stack) != observedGeneration || preferenceGeneration(stack) != observedPreferenceGeneration) {
            return false
        }
        allowed.getValue(stack).value = true
        return true
    }

    @Synchronized
    fun setAllowed(stack: Stack, value: Boolean) {
        allowed.getValue(stack).value = value
    }
}
