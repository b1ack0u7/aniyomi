package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.MigrationContinuityAffected
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.migrationContinuityIdentity
import aniyomi.domain.sync.causal.migrationContinuityScope
import tachiyomi.data.Database
import tachiyomi.mi.data.AnimeDatabase

internal fun Database.recordLegacyMigrationIntents(
    itemFields: Map<Long, Set<Field>>,
): MigrationContinuityAffected {
    val personal = itemFields.mapValues { (_, fields) ->
        fields.intersect(setOf(Field.COMPLETION, Field.BOOKMARK, Field.POSITION, Field.FILLER))
    }.filterValues { it.isNotEmpty() }
    if (personal.isEmpty()) return MigrationContinuityAffected()
    val owner = migrationContinuityScope(Stack.MANGA, null)
    if (!syncMigrationQueries.hasContinuityLinks(owner).executeAsOne()) return MigrationContinuityAffected()
    val locators = personal.keys.chunked(256).flatMap {
        syncMigrationQueries.continuityLegacyAffected(it).executeAsList()
    }.groupBy { MigrationLocator(it.source_id, it.title_url, it.item_url) }.mapValues { (_, rows) ->
        rows.flatMap { personal[it.item_id].orEmpty() }.toSet()
    }
    val affected = MigrationContinuityAffected(
        itemIds = locators.keys.mapTo(mutableSetOf()) {
            migrationContinuityIdentity(Stack.MANGA, it, null)
        },
    )
    val rows = MangaMigrationRows(this)
    val participants = rows.affectedContinuity(owner, affected).flatMap { it.pairs }
        .flatMap { listOf(it.source, it.destination) }.toSet()
    val allowed = locators.filterKeys { locator ->
        locator in participants && rows.continuityItem(locator)?.let(rows::legacyContinuityAllowed) == true
    }
    allowed.forEach { (locator, fields) ->
        syncMigrationQueries.recordContinuityIntent(
            locator.sourceId,
            locator.url,
            requireNotNull(locator.itemUrl),
            if (Field.COMPLETION in fields) 1L else 0L,
            if (Field.BOOKMARK in fields) 1L else 0L,
            if (Field.POSITION in fields) 1L else 0L,
            if (Field.FILLER in fields) 1L else 0L,
        )
    }
    return MigrationContinuityAffected(
        itemIds = allowed.keys.mapTo(mutableSetOf()) {
            migrationContinuityIdentity(Stack.MANGA, it, null)
        },
    )
}

internal fun Database.reconcileLegacyMigrationContinuity(affected: MigrationContinuityAffected) {
    if (affected.isEmpty) return
    MigrationContinuityEngine(Stack.MANGA, MangaMigrationRows(this)).reconcile(affected) { true }
}

internal fun AnimeDatabase.recordLegacyMigrationIntents(
    itemFields: Map<Long, Set<Field>>,
): MigrationContinuityAffected {
    val personal = itemFields.mapValues { (_, fields) ->
        fields.intersect(setOf(Field.COMPLETION, Field.BOOKMARK, Field.POSITION, Field.FILLER))
    }.filterValues { it.isNotEmpty() }
    if (personal.isEmpty()) return MigrationContinuityAffected()
    val owner = migrationContinuityScope(Stack.ANIME, null)
    if (!syncMigrationQueries.hasContinuityLinks(owner).executeAsOne()) return MigrationContinuityAffected()
    val locators = personal.keys.chunked(256).flatMap {
        syncMigrationQueries.continuityLegacyAffected(it).executeAsList()
    }.groupBy { MigrationLocator(it.source_id, it.title_url, it.item_url) }.mapValues { (_, rows) ->
        rows.flatMap { personal[it.item_id].orEmpty() }.toSet()
    }
    val affected = MigrationContinuityAffected(
        itemIds = locators.keys.mapTo(mutableSetOf()) {
            migrationContinuityIdentity(Stack.ANIME, it, null)
        },
    )
    val rows = AnimeMigrationRows(this)
    val participants = rows.affectedContinuity(owner, affected).flatMap { it.pairs }
        .flatMap { listOf(it.source, it.destination) }.toSet()
    val allowed = locators.filterKeys { locator ->
        locator in participants && rows.continuityItem(locator)?.let(rows::legacyContinuityAllowed) == true
    }
    allowed.forEach { (locator, fields) ->
        syncMigrationQueries.recordContinuityIntent(
            locator.sourceId,
            locator.url,
            requireNotNull(locator.itemUrl),
            if (Field.COMPLETION in fields) 1L else 0L,
            if (Field.BOOKMARK in fields) 1L else 0L,
            if (Field.POSITION in fields) 1L else 0L,
            if (Field.FILLER in fields) 1L else 0L,
        )
    }
    return MigrationContinuityAffected(
        itemIds = allowed.keys.mapTo(mutableSetOf()) {
            migrationContinuityIdentity(Stack.ANIME, it, null)
        },
    )
}

internal fun AnimeDatabase.reconcileLegacyMigrationContinuity(affected: MigrationContinuityAffected) {
    if (affected.isEmpty) return
    MigrationContinuityEngine(Stack.ANIME, AnimeMigrationRows(this)).reconcile(affected) { true }
}
