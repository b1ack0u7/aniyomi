package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import tachiyomi.domain.entries.anime.model.Anime

/** Private decisions are fields over the current public rows, never a saved database snapshot. */
internal class AnimeSeasonOrganizationOverlay {
    private data class Relation(val identity: SecondaryContentIdentity, val parent: Long?, val number: String?)
    private val openingPrivacy = ContentPrivacyBoundary.generation
    private val openingProvider = ContentSessions.providerGeneration
    private val identities = mutableMapOf<Long, SecondaryContentIdentity>()
    private fun current(): Boolean {
        if (openingPrivacy != ContentPrivacyBoundary.generation ||
            openingProvider != ContentSessions.providerGeneration ||
            ContentPrivacyBoundary.isChanging
        ) {
            close()
        }
        return !closed
    }
    private val relations = mutableMapOf<Long, Relation>()
    private val orders = mutableMapOf<SecondaryContentIdentity, List<SecondaryContentIdentity>>()
    private var flagsIdentity: SecondaryContentIdentity? = null
    private var flagsMask = 0L
    private var flags = 0L
    private var closed = false

    @Synchronized
    fun close() {
        closed = true
        relations.clear()
        identities.clear()
        orders.clear()
        flagsIdentity = null
        flagsMask = 0
        flags = 0
    }

    @Synchronized
    fun relation(child: SecondaryContentIdentity, parent: SecondaryContentIdentity?, number: String?) {
        if (!current()) return
        identities[child.editionId] = child
        parent?.let { identities[it.editionId] = it }
        relations[child.editionId] = Relation(child, parent?.editionId, number)
    }

    @Synchronized
    fun order(parent: SecondaryContentIdentity, children: List<SecondaryContentIdentity>) {
        if (!current()) return
        identities[parent.editionId] = parent
        children.forEach { identities[it.editionId] = it }
        orders[parent] = children.toList()
    }

    @Synchronized
    fun presentation(identity: SecondaryContentIdentity, flag: Long, mask: Long) {
        if (!current()) return
        if (flagsIdentity != null && flagsIdentity != identity) {
            close()
            return
        }
        flagsIdentity = identity
        flags = flags and mask.inv() or (flag and mask)
        flagsMask = flagsMask or mask
    }

    @Synchronized
    fun descriptiveNumber(identity: SecondaryContentIdentity): String? = relations[identity.editionId]
        ?.takeIf { current() && it.identity == identity }?.number

    @Synchronized
    fun apply(anime: Anime): Anime {
        if (!current()) return anime
        val identity = anime.seasonIdentity()
        if (identities[anime.id]?.let { it != identity } == true) {
            close()
            return anime
        }
        if (flagsIdentity?.editionId == anime.id && flagsIdentity != identity) {
            close()
            return anime
        }
        val relation = relations[anime.id]
        if (relation != null && relation.identity != identity) {
            close()
            return anime
        }
        return anime.copy(
            parentId = if (relation != null) relation.parent else anime.parentId,
            seasonNumber = if (relation != null) {
                relation.number?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: -1.0
            } else {
                anime.seasonNumber
            },
            seasonFlags = if (flagsIdentity == identity) {
                anime.seasonFlags and flagsMask.inv() or (flags and flagsMask)
            } else {
                anime.seasonFlags
            },
        )
    }

    @Synchronized
    fun hasRelation(identity: SecondaryContentIdentity): Boolean = current() &&
        relations[identity.editionId]?.identity == identity

    @Synchronized
    fun applyRow(parent: Anime, value: Anime): Anime {
        val anime = apply(value)
        if (!current()) return value
        val index = orders[parent.seasonIdentity()].orEmpty().indexOf(anime.seasonIdentity())
        return if (index >= 0) anime.copy(seasonSourceOrder = index.toLong()) else anime
    }

    @Synchronized
    fun apply(parent: Anime, seasons: List<SeasonAnime>): List<SeasonAnime> {
        if (!current()) return seasons
        return seasons.map { it.copy(anime = applyRow(parent, it.anime)) }
            .filter { it.anime.parentId == parent.id }
    }
}

internal fun Anime.seasonIdentity() = SecondaryContentIdentity(id, source, url)
