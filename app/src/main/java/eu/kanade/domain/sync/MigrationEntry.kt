package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import java.util.UUID

/** The caller owns the observed handoff; a dialog cannot adopt another row life after an await. */
class MigrationEntry(
    val source: SecondaryContentIdentity,
    val destination: SecondaryContentIdentity,
    val current: () -> Boolean,
    val validate: suspend () -> Boolean,
) {
    val id: String = UUID.randomUUID().toString()
    private var owner: () -> Boolean = current
    val ownerCurrent: () -> Boolean get() = owner

    fun ownedBy(isCurrent: () -> Boolean) = apply { owner = isCurrent }
}
