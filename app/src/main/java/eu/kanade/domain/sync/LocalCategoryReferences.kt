package eu.kanade.domain.sync

import aniyomi.data.sync.causal.AnimeCategoryReferenceRepository
import aniyomi.data.sync.causal.MangaCategoryReferenceRepository
import aniyomi.domain.sync.causal.CategoryReferencePersistence
import aniyomi.domain.sync.causal.CategoryReferenceSafety
import aniyomi.domain.sync.causal.CategoryReferenceSnapshot
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** SQL records the boundary; preferences retain their values until an explicit local settings decision. */
object LocalCategoryReferences {
    private val locks = Stack.entries.associateWith { Mutex() }
    private val snapshots = java.util.concurrent.ConcurrentHashMap<Stack, CategoryReferenceSnapshot>()
    private val generations = java.util.concurrent.ConcurrentHashMap<Stack, Long>()
    private val repositories: Map<Stack, CategoryReferencePersistence> by lazy {
        mapOf(
            Stack.MANGA to MangaCategoryReferenceRepository(Injekt.get()),
            Stack.ANIME to AnimeCategoryReferenceRepository(Injekt.get()),
        )
    }

    fun keys(stack: Stack): Set<String> = when (stack) {
        Stack.MANGA -> LibraryPreferences.mangaCategoryPreferenceKeys + DownloadPreferences.mangaCategoryPreferenceKeys
        Stack.ANIME -> LibraryPreferences.animeCategoryPreferenceKeys + DownloadPreferences.animeCategoryPreferenceKeys
    }

    fun install() {
        CategoryPreferenceWitness.onWrite = { key ->
            Stack.entries.firstOrNull { key in keys(it) }?.let { CategoryReferenceSafety.invalidatePreferences(it) }
        }
        CategoryPreferenceWitness.context = { key ->
            Stack.entries.firstOrNull { key in keys(it) }?.let { stack ->
                contextFor(stack, privateMode = false)
            }
        }
        CategoryPreferenceWitness.identities = { key ->
            Stack.entries.firstOrNull { key in keys(it) }?.let { stack ->
                snapshots[stack]?.identities.takeIf { generations[stack] == CategoryReferenceSafety.generation(stack) }
                    .orEmpty()
            }
        }
    }

    internal fun contextFor(stack: Stack, privateMode: Boolean = false): String? {
        if (ContentPrivacyBoundary.isChanging) return null
        val provider = ContentSessions.provider
        val owner = provider?.historyIntentOwner(stack)
        if (provider != null && owner == null) return null
        return "${ContentPrivacyBoundary.generation}:${ContentSessions.providerGeneration}:$stack:$owner"
    }

    private fun contextKey(stack: Stack): String = when (stack) {
        Stack.MANGA -> LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY
        Stack.ANIME -> LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
    }

    private fun currentContext(stack: Stack): String? = CategoryPreferenceWitness.context?.invoke(contextKey(stack))

    suspend fun refresh(stack: Stack): Boolean = try {
        refresh(
            stack,
            repositories.getValue(stack),
            Injekt.get(),
            ContentPrivacyBoundary.isChanging,
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        CategoryReferenceSafety.invalidate(stack)
        logcat(LogPriority.WARN) {
            "Local category review pending: $stack/${error.javaClass.simpleName}"
        }
        false
    }

    internal suspend fun refresh(
        stack: Stack,
        repository: CategoryReferencePersistence,
        store: PreferenceStore,
        privateMode: Boolean = false,
    ): Boolean = locks.getValue(stack).withLock {
        CategoryReferenceSafety.setAllowed(stack, false)
        if (ContentPrivacyBoundary.isChanging) {
            return@withLock false
        }
        val contextProvider = CategoryPreferenceWitness.context
        val openingContext = contextProvider?.invoke(contextKey(stack))
        if (contextProvider != null && openingContext == null) return@withLock false
        fun currentContext() = CategoryPreferenceWitness.context === contextProvider &&
            contextProvider?.invoke(contextKey(stack)) == openingContext
        val preferenceGeneration = CategoryReferenceSafety.preferenceGeneration(stack)
        val generation = CategoryReferenceSafety.generation(stack)
        val snapshot = repository.categoryReferenceSnapshot()
        if (!currentContext() || generation != CategoryReferenceSafety.generation(stack)) return@withLock false
        snapshots[stack] = snapshot.copy(identities = CategoryPreferenceWitness.freeze(snapshot.identities))
        generations[stack] = generation
        val values = copyValues(store.getAll())
        val safe = !CategoryPreferenceWitness.hasFailed(keys(stack)) &&
            keys(stack).all { key ->
                expectedShape(key, values[key]) &&
                    CategoryPreferenceWitness.matches(
                        values[key],
                        values[CategoryPreferenceWitness.PREFIX + key] as? String,
                        snapshot.identities,
                    )
            }
        if (!safe) return@withLock false
        if (!currentContext()) return@withLock false
        if (snapshot.boundaries.isNotEmpty()) {
            fun currentBoundary() = currentContext() &&
                CategoryReferenceSafety.generation(stack) == generation &&
                CategoryReferenceSafety.preferenceGeneration(stack) == preferenceGeneration &&
                !CategoryPreferenceWitness.hasFailed(keys(stack))
            if (values != store.getAll() || !currentBoundary()) return@withLock false
            try {
                repository.acknowledgeCategoryReferences(snapshot.boundaries.map { it.id }.toSet(), ::currentBoundary)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!currentBoundary()) return@withLock false
                throw error
            }
            val afterAckGeneration = CategoryReferenceSafety.generation(stack)
            val afterAck = repository.categoryReferenceSnapshot()
            if (afterAck.identities != snapshot.identities || afterAck.boundaries.isNotEmpty()) return@withLock false
            snapshots[stack] = afterAck.copy(identities = CategoryPreferenceWitness.freeze(afterAck.identities))
            generations[stack] = afterAckGeneration
        }
        synchronized(CategoryPreferenceWitness.lock) {
            if (!currentContext() ||
                values != store.getAll() ||
                CategoryPreferenceWitness.hasFailed(keys(stack))
            ) {
                false
            } else {
                CategoryReferenceSafety.publishAllowed(stack, generations.getValue(stack), preferenceGeneration)
            }
        }
    }

    enum class InspectionStatus { VALID, PENDING, UNAVAILABLE }

    data class Inspection(
        val stack: Stack,
        val status: InspectionStatus,
        val context: String?,
        val scope: SyncScope?,
        val token: Pair<Long, Long>,
        val providerGeneration: Long,
        val privacyGeneration: Long,
    )

    suspend fun inspectReadOnly(stack: Stack, privateMode: Boolean = false): Inspection = inspectReadOnly(
        stack,
        repositories.getValue(stack),
        Injekt.get(),
        privateMode = false,
    )

    internal suspend fun inspectReadOnly(
        stack: Stack,
        repository: CategoryReferencePersistence,
        store: PreferenceStore,
        privateMode: Boolean = false,
    ): Inspection {
        val token = CategoryReferenceSafety.token(stack)
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val context = currentContext(stack)
        fun unavailable() = Inspection(
            stack,
            InspectionStatus.UNAVAILABLE,
            context,
            null,
            token,
            providerGeneration,
            privacyGeneration,
        )
        if (context == null || ContentPrivacyBoundary.isChanging) return unavailable()
        val scope = ContentSessions.provider?.organizationTarget(stack)?.scope
        val snapshot = repository.categoryReferenceSnapshot()
        val valid = synchronized(CategoryPreferenceWitness.lock) {
            val values = copyValues(store.getAll())
            !CategoryPreferenceWitness.hasFailed(keys(stack)) &&
                keys(stack).all { key ->
                    expectedShape(key, values[key]) &&
                        CategoryPreferenceWitness.matches(
                            values[key],
                            values[CategoryPreferenceWitness.PREFIX + key] as? String,
                            snapshot.identities,
                        )
                }
        }
        val inspection = Inspection(
            stack,
            if (valid) InspectionStatus.VALID else InspectionStatus.PENDING,
            context,
            scope,
            token,
            providerGeneration,
            privacyGeneration,
        )
        if (!inspectionCurrent(inspection) || scope != ContentSessions.provider?.organizationTarget(stack)?.scope) {
            return unavailable()
        }
        return inspection.takeIf(::inspectionCurrent) ?: unavailable()
    }

    fun inspectionCurrent(inspection: Inspection): Boolean =
        inspection.status != InspectionStatus.UNAVAILABLE &&
            inspection.context != null &&
            inspection.context == currentContext(inspection.stack) &&
            inspection.token == CategoryReferenceSafety.token(inspection.stack) &&
            inspection.providerGeneration == ContentSessions.providerGeneration &&
            inspection.privacyGeneration == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging

    suspend fun canReview(inspection: Inspection): Boolean {
        if (inspection.status != InspectionStatus.PENDING || !inspectionCurrent(inspection)) return false
        val scope = ContentSessions.provider?.organizationTarget(inspection.stack)?.scope
        return inspection.scope == scope && inspectionCurrent(inspection)
    }

    internal fun expectedShape(key: String, value: Any?): Boolean = value == null ||
        when (key) {
            LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY,
            LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY,
            -> value is Int
            else -> value is Set<*> && value.all { it is String }
        }

    data class Review(
        val stack: Stack,
        val identities: Map<Long, String>,
        val observations: Map<String, String?>,
        val values: Map<String, Any?>,
        val categories: List<Category>,
        val context: String,
        val scope: SyncScope?,
        val token: Pair<Long, Long>,
        val providerGeneration: Long,
        val privacyGeneration: Long,
    )

    private suspend fun categories(stack: Stack) = when (stack) {
        Stack.MANGA -> Injekt.get<GetMangaCategories>().await()
        Stack.ANIME -> Injekt.get<GetAnimeCategories>().await()
    }

    suspend fun openReview(stack: Stack): Review {
        val context = requireNotNull(currentContext(stack)) { "Public settings required" }
        refresh(stack)
        val token = CategoryReferenceSafety.token(stack)
        val providerGeneration = ContentSessions.providerGeneration
        val privacyGeneration = ContentPrivacyBoundary.generation
        val scope = ContentSessions.provider?.organizationTarget(stack)?.scope
        val rows = categories(stack)
        val snapshot = repositories.getValue(stack).categoryReferenceSnapshot()
        check(snapshot.identities == snapshots[stack]?.identities)
        check(context == currentContext(stack))
        check(scope == ContentSessions.provider?.organizationTarget(stack)?.scope)
        val values = copyValues(Injekt.get<PreferenceStore>().getAll())
        val observations = keys(stack).associateWith { key ->
            canonicalObservation(values[key], values[CategoryPreferenceWitness.PREFIX + key])
        }
        check(token == CategoryReferenceSafety.token(stack)) { "Category references changed" }
        return Review(
            stack,
            snapshot.identities,
            observations,
            values,
            rows,
            context,
            scope,
            token,
            providerGeneration,
            privacyGeneration,
        )
    }

    suspend fun confirmReview(review: Review, key: String, ids: Set<Long>): Boolean {
        require(key in keys(review.stack))
        check(review.context == currentContext(review.stack)) { "Settings context changed" }
        check(review.scope == ContentSessions.provider?.organizationTarget(review.stack)?.scope) {
            "Collection changed"
        }
        check(categories(review.stack) == review.categories) { "Category rows changed" }
        refresh(review.stack)
        check(snapshots[review.stack]?.identities == review.identities) { "Category identities changed" }
        check(review.scope == ContentSessions.provider?.organizationTarget(review.stack)?.scope) {
            "Collection changed"
        }
        synchronized(CategoryPreferenceWitness.lock) {
            check(observed(review.stack)[key] == review.observations[key]) { "Setting changed" }
            check(review.context == currentContext(review.stack)) { "Settings context changed" }
            val store = Injekt.get<PreferenceStore>()
            CategoryPreferenceWitness.withObservation(review.identities, review.context) {
                if (key == LibraryPreferences.DEFAULT_MANGA_CATEGORY_PREF_KEY ||
                    key == LibraryPreferences.DEFAULT_ANIME_CATEGORY_PREF_KEY
                ) {
                    require(ids.size <= 1)
                    val id = ids.singleOrNull() ?: -1
                    require(id in -1..Int.MAX_VALUE.toLong())
                    store.getInt(key, -1).set(id.toInt())
                } else {
                    store.getStringSet(key).set(ids.map(Long::toString).toSet())
                }
            }
        }
        return refresh(review.stack)
    }

    fun observed(stack: Stack): Map<String, String?> {
        val all = Injekt.get<PreferenceStore>().getAll()
        return keys(stack).associateWith { key ->
            canonicalObservation(all[key], all[CategoryPreferenceWitness.PREFIX + key])
        }
    }

    private fun copyValues(values: Map<String, *>): Map<String, Any?> = values.mapValues { (_, value) ->
        if (value is Set<*>) value.toSet() else value
    }

    internal fun canonicalObservation(value: Any?, proof: Any?): String =
        canonicalValue(value) + canonicalValue(proof)

    private fun canonicalValue(value: Any?): String = when (value) {
        null -> "null;"
        is Int -> "int:$value;"
        is Long -> "long:$value;"
        is Float -> "float:${value.toRawBits()};"
        is Boolean -> "boolean:$value;"
        is String -> "string:${value.length}:$value"
        is Set<*> -> "set:${value.size}:" + value.map(::canonicalValue).sorted().joinToString("")
        else -> error("Unsupported category preference type")
    }

    fun affected(stack: Stack, ids: Set<Long>): List<String> {
        val all = Injekt.get<PreferenceStore>().getAll()
        return keys(stack).filter { key ->
            runCatching { CategoryPreferenceWitness.ids(all[key]).any { it in ids } }.getOrDefault(true)
        }
    }
}
