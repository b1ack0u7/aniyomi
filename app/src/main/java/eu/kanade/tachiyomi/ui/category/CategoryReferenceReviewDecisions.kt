package eu.kanade.tachiyomi.ui.category

import eu.kanade.domain.sync.LocalCategoryReferences
import tachiyomi.core.common.preference.CategoryPreferenceWitness

/** Single-use dialog ownership remains in RAM and is lost on process death. */
class CategoryReferenceReviewDecisions {
    data class Revision(val references: Pair<Long, Long>, val provider: Long, val privacy: Long)
    data class IncludeExcludePair(val includeKey: String, val excludeKey: String)
    class Decision internal constructor(
        val preferenceKey: String,
        val revision: Revision?,
        val secondaryPreferenceKey: String? = null,
    )
    private var active: Decision? = null
    private var reloadGeneration = 0L

    fun open(key: String, revision: Revision? = null): Decision = Decision(key, revision).also { active = it }

    fun openPair(includeKey: String, excludeKey: String, revision: Revision? = null): Decision =
        Decision(includeKey, revision, excludeKey).also { active = it }

    fun invalidateRevision(current: Revision): Boolean {
        val decision = active ?: return false
        return if (decision.revision != current) cancel(decision) else false
    }

    fun cancel(decision: Decision): Boolean {
        if (active !== decision) return false
        active = null
        return true
    }

    fun consume(decision: Decision): Boolean = cancel(decision)

    fun beginReload(): Long {
        active = null
        return ++reloadGeneration
    }

    fun isCurrentReload(generation: Long): Boolean = generation == reloadGeneration

    companion object {
        private val INCLUDE_EXCLUDE_PAIRS = listOf(
            IncludeExcludePair("library_update_categories", "library_update_categories_exclude"),
            IncludeExcludePair("animelib_update_categories", "animelib_update_categories_exclude"),
            IncludeExcludePair("download_new_categories", "download_new_categories_exclude"),
            IncludeExcludePair("download_new_anime_categories", "download_new_anime_categories_exclude"),
        )

        fun includeExcludePairFor(key: String): IncludeExcludePair? =
            INCLUDE_EXCLUDE_PAIRS.firstOrNull { it.includeKey == key || it.excludeKey == key }

        fun isValidPreference(
            review: LocalCategoryReferences.Review,
            preferenceKey: String,
        ): Boolean = LocalCategoryReferences.expectedShape(preferenceKey, review.values[preferenceKey]) &&
            !CategoryPreferenceWitness.hasFailed(setOf(preferenceKey)) &&
            CategoryPreferenceWitness.matches(
                review.values[preferenceKey],
                review.values[CategoryPreferenceWitness.PREFIX + preferenceKey] as? String,
                review.identities,
            )

        fun initialSelection(
            preferenceKey: String,
            value: Any?,
            proof: String?,
            identities: Map<Long, String>,
            availableIds: Set<Long>,
        ): Set<Long> {
            if (!LocalCategoryReferences.expectedShape(preferenceKey, value) ||
                !CategoryPreferenceWitness.matches(value, proof, identities)
            ) {
                return emptySet()
            }
            return CategoryPreferenceWitness.ids(value).intersect(availableIds)
        }

        fun isDisplayCurrent(displayed: Revision?, current: Revision): Boolean =
            displayed != null && displayed == current
    }
}
