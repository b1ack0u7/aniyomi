package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import tachiyomi.domain.category.model.Category
import java.security.MessageDigest
import java.util.UUID

class CategoryUpdateOrigin private constructor(
    private val stack: Stack,
    categories: List<Category>,
) {
    private val identities = categories.associate { it.id to it.referenceIdentity }
    private val privacy = ContentPrivacyBoundary.generation
    private val provider = ContentSessions.providerGeneration
    private val context = categoryUpdateContext(stack)

    fun isCurrent(): Boolean = !ContentPrivacyBoundary.isChanging &&
        privacy == ContentPrivacyBoundary.generation &&
        provider == ContentSessions.providerGeneration &&
        context != null &&
        context == categoryUpdateContext(stack)

    fun seal(category: Category): CategoryUpdateRequest? {
        if (!isCurrent() || category.id <= 0) return null
        val identity = category.referenceIdentity?.takeIf(String::isNotBlank) ?: return null
        if (identities[category.id] != identity) return null
        return CategoryUpdateRequest(stack, category.id, identity, categoryUpdateProcess, privacy, provider, context!!)
    }

    companion object {
        fun observe(stack: Stack, categories: List<Category>, privateNow: () -> Boolean): CategoryUpdateOrigin =
            CategoryUpdateOrigin(stack, categories)
    }
}

class CategoryUpdateRequest internal constructor(
    val stack: Stack,
    val localId: Long,
    val referenceIdentity: String,
    private val process: String,
    private val privacy: Long,
    private val provider: Long,
    private val context: String,
) {
    fun attachTo(data: Data): Data = Data.Builder().putAll(data)
        .putLong(KEY_CATEGORY, localId)
        .putLong(if (stack == Stack.ANIME) KEY_ANIME_CATEGORY else KEY_CATEGORY, localId)
        .putLong(KEY_LOCAL_ID, localId)
        .putString(KEY_STACK, stack.name)
        .putString(KEY_IDENTITY, referenceIdentity)
        .putString(KEY_PROCESS, process)
        .putLong(KEY_PRIVACY, privacy)
        .putLong(KEY_PROVIDER, provider)
        .putString(KEY_CONTEXT, context)
        .build()

    fun isCurrent(privateMode: Boolean = false): Boolean = !ContentPrivacyBoundary.isChanging &&
        process == categoryUpdateProcess &&
        privacy == ContentPrivacyBoundary.generation &&
        provider == ContentSessions.providerGeneration &&
        context == categoryUpdateContext(stack)

    fun matches(category: Category?): Boolean = category != null &&
        category.id == localId &&
        category.referenceIdentity == referenceIdentity

    companion object {
        private const val KEY_CATEGORY = "category"
        private const val KEY_ANIME_CATEGORY = "animeCategory"
        private const val KEY_LOCAL_ID = "category_reference_local_id"
        private const val KEY_STACK = "category_reference_stack"
        private const val KEY_IDENTITY = "category_reference_identity"
        private const val KEY_PROCESS = "category_reference_process"
        private const val KEY_PRIVACY = "category_reference_privacy"
        private const val KEY_PROVIDER = "category_reference_provider"
        private const val KEY_CONTEXT = "category_reference_context"

        fun readCategoryId(data: Data, stack: Stack): Long {
            val values = data.keyValueMap
            val hasSeal = values.keys.any { it.startsWith("category_reference_") }
            val value = values[if (stack == Stack.ANIME) KEY_ANIME_CATEGORY else KEY_CATEGORY]
            val categoryId = when (value) {
                null -> if (hasSeal) throw CategoryUpdateRequestExpired() else -1L
                is Long -> value
                is Int -> value.toLong()
                else -> throw CategoryUpdateRequestExpired()
            }
            if (categoryId < -1 || hasSeal && categoryId <= 0) throw CategoryUpdateRequestExpired()
            return categoryId
        }

        private fun idValue(data: Data, key: String): Long? = when (val value = data.keyValueMap[key]) {
            is Long -> value
            is Int -> value.toLong()
            else -> null
        }

        fun fromData(data: Data, expectedStack: Stack, categoryId: Long): CategoryUpdateRequest? {
            val effectiveId = runCatching { readCategoryId(data, expectedStack) }.getOrNull() ?: return null
            if (categoryId <= 0 ||
                data.getString(KEY_STACK) != expectedStack.name ||
                idValue(data, KEY_LOCAL_ID) != categoryId ||
                idValue(data, KEY_CATEGORY) != categoryId ||
                effectiveId != categoryId
            ) {
                return null
            }
            val identity = data.getString(KEY_IDENTITY)?.takeIf(String::isNotBlank) ?: return null
            val process = data.getString(KEY_PROCESS)?.takeIf(String::isNotBlank) ?: return null
            val context = data.getString(KEY_CONTEXT)?.takeIf(String::isNotBlank) ?: return null
            val privacy = data.getLong(KEY_PRIVACY, -1)
            val provider = data.getLong(KEY_PROVIDER, -1)
            if (privacy < 0 || provider < 0) return null
            return CategoryUpdateRequest(expectedStack, categoryId, identity, process, privacy, provider, context)
        }
    }
}

class CategoryUpdateRequestExpired : IllegalStateException("Category update request expired")

class CategoryReferencesPending : IllegalStateException("Local category references require review")

private val categoryUpdateProcess = UUID.randomUUID().toString()

private fun categoryUpdateContext(stack: Stack): String? {
    val provider = ContentSessions.provider
    val owner = provider?.historyIntentOwner(stack)
    if (provider != null && owner == null) return null
    val raw = "$stack:${provider != null}:${owner?.length ?: -1}:$owner"
    return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
