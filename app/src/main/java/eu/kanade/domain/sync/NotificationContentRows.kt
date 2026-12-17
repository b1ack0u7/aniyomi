package eu.kanade.domain.sync

import aniyomi.data.sync.causal.validateSecondaryPhysicalObservation
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

object NotificationContentRows {
    suspend fun dispatchCurrent(
        stack: Stack,
        identities: List<SecondaryContentIdentity>,
        isCurrent: () -> Boolean,
    ): Boolean = try {
        when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                if (!isCurrent()) return@await false
                validateSecondaryPhysicalObservation(identities)
                isCurrent()
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                if (!isCurrent()) return@await false
                validateSecondaryPhysicalObservation(identities)
                isCurrent()
            }
        }
    } catch (_: IllegalArgumentException) {
        false
    }

    suspend fun eligible(stack: Stack, identities: List<SecondaryContentIdentity>): Boolean {
        val provider = ContentSessions.provider
        val organization = provider?.organizationTarget(stack)
        val legacy = identities.filter { identity ->
            val target = provider?.target(stack, identity.editionId, identity.itemId)
            if (target == null &&
                (
                    organization != null ||
                        identity.editionBindings.orEmpty().isNotEmpty() ||
                        identity.itemBindings.orEmpty().isNotEmpty()
                    )
            ) {
                return false
            }
            target == null
        }
        if (legacy.isEmpty()) return true
        return when (stack) {
            Stack.MANGA -> Injekt.get<MangaDatabaseHandler>().await(inTransaction = true) {
                legacy.all {
                    syncQueries.legacyHistoryIdentityBlocked(it.sourceId, ItemKey("fingerprint", it.url).urlHash)
                        .executeAsOne() == 0L
                }
            }
            Stack.ANIME -> Injekt.get<AnimeDatabaseHandler>().await(inTransaction = true) {
                legacy.all {
                    syncQueries.legacyHistoryIdentityBlocked(it.sourceId, ItemKey("fingerprint", it.url).urlHash)
                        .executeAsOne() == 0L
                }
            }
        }
    }
}
