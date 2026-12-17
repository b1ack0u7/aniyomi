package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.Origin
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.migrationContinuityScope
import kotlinx.serialization.json.Json

internal data class MigrationTransportRow(
    val payload: String,
    val revision: Long?,
    val digest: String?,
    val rejection: String? = null,
    val retired: Boolean = false,
    val statusRevision: Long = 0,
    val validated: Boolean = true,
)

internal interface MigrationTransportRows {
    fun pendingContinuity(
        scopeIdentity: String,
        limit: Int,
    ): List<aniyomi.domain.sync.causal.MigrationContinuityManifest>
    fun pendingRetirements(scopeIdentity: String, limit: Int): List<MigrationTransportRow>
    fun retireTransport(migrationId: String, scopeIdentity: String, revision: Long)
    fun observeTransport(migrationId: String, scopeIdentity: String, context: String)
    fun validateObserved(scopeIdentity: String, context: String)
    fun context(scopeIdentity: String): String?
    fun resetContext(scopeIdentity: String, context: String)
    fun transport(migrationId: String, scopeIdentity: String): MigrationTransportRow?
    fun saveTransport(migrationId: String, scopeIdentity: String, payload: String)
    fun confirmTransport(migrationId: String, scopeIdentity: String, revision: Long, digest: String)
    fun publicationEnabled(migrationId: String, scopeIdentity: String): Boolean
    fun retryTransport(migrationId: String, scopeIdentity: String)
    fun needsActivation(scopeIdentity: String): Boolean
    fun activateCursor(scopeIdentity: String)
    fun rejectTransport(migrationId: String, scopeIdentity: String, code: String)
    fun cursor(scopeIdentity: String): Long
    fun saveCursor(scopeIdentity: String, revision: Long)
}

internal class MigrationTransferEngine(
    private val stack: Stack,
    private val scope: SyncScope,
    private val rows: MigrationRows,
    private val engine: DurableSyncEngine,
    private val store: SyncStore,
    private val omitProgressForSource: (Long) -> Boolean = { false },
) {
    private val transport = rows as MigrationTransportRows
    private val owner = migrationContinuityScope(stack, scope)
    private fun continuity() = MigrationContinuityEngine(stack, rows, scope, engine, store, omitProgressForSource)
    private fun encode(manifest: MigrationTransferManifest) = Json.encodeToString(manifest)

    fun prepareContext(context: String, isCurrent: () -> Boolean) {
        check(isCurrent())
        require(context.matches(Regex("[0-9a-f]{64}")))
        if (transport.context(owner) != context) transport.resetContext(owner, context)
        check(isCurrent())
    }

    fun completeContext(isCurrent: () -> Boolean) {
        check(isCurrent())
        val context = transport.context(owner) ?: return
        if (!transport.needsActivation(owner)) return
        transport.validateObserved(owner, context)
        continuity().refreshFollowingPauses()
        transport.activateCursor(owner)
        check(isCurrent())
    }

    fun retirements(limit: Int, isCurrent: () -> Boolean): List<ConfirmedMigrationTransfer> {
        check(isCurrent())
        require(limit in 1..32)
        return transport.pendingRetirements(owner, limit).map { row ->
            ConfirmedMigrationTransfer(
                Json.decodeFromString<MigrationTransferManifest>(row.payload),
                requireNotNull(row.revision),
                requireNotNull(row.digest),
            )
        }.also { check(isCurrent()) }
    }

    fun retire(confirmed: ConfirmedMigrationTransfer, isCurrent: () -> Boolean) {
        check(isCurrent())
        require(confirmed.retired && confirmed.statusRevision > confirmed.commitRevision)
        val saved = requireNotNull(transport.transport(confirmed.manifest.migrationId, owner))
        require(saved.payload == encode(confirmed.manifest) && saved.digest == confirmed.digest)
        require(saved.revision != null)
        transport.retireTransport(confirmed.manifest.migrationId, owner, confirmed.statusRevision)
        check(isCurrent())
    }

    fun pending(limit: Int, isCurrent: () -> Boolean): List<MigrationTransferManifest> {
        require(limit in 1..32)
        check(isCurrent())
        val result = mutableListOf<MigrationTransferManifest>()
        val continuity = continuity()
        val pending = transport.pendingContinuity(owner, limit)
        for (manifest in pending) {
            val saved = transport.transport(manifest.migrationId, owner)
            if (saved?.revision != null || saved?.rejection != null) continue
            val frozen = saved?.let { Json.decodeFromString<MigrationTransferManifest>(it.payload) }
                ?: continuity.export(manifest).also {
                    transport.saveTransport(manifest.migrationId, owner, encode(it))
                }
            ensureDeclared(frozen)
            result += frozen
            if (result.size == limit) break
        }
        check(isCurrent())
        return result
    }

    private fun ensureDeclared(manifest: MigrationTransferManifest) {
        for ((role, locator) in listOf("source" to manifest.source, "destination" to manifest.destination)) {
            val key = EditionKey(scope.collectionId, stack, locator.sourceId, locator.url)
            val state = engine.state(store)
            val canonical = state.editionAliases[key.id] ?: key.id
            if (canonical in state.editions) continue
            val checkpoints = store.checkpoints()
            if (store.sequence() != (checkpoints[scope.deviceId] ?: 0L) + 1L) continue
            engine.author(
                store,
                DeclareEdition(key, "", ""),
                emptySet(),
                Origin.IMPORT,
                "${manifest.migrationId}:declare-$role",
            )
        }
    }

    fun confirm(confirmed: ConfirmedMigrationTransfer, isCurrent: () -> Boolean) {
        check(isCurrent())
        val manifest = confirmed.manifest
        require(manifest.dataEpoch == scope.dataEpoch && confirmed.commitRevision > 0)
        require(confirmed.digest.matches(Regex("[0-9a-f]{64}")))
        val saved = requireNotNull(transport.transport(manifest.migrationId, owner))
        require(saved.payload == encode(manifest)) { "Migration confirmation differs from the frozen publication" }
        require(saved.rejection == null) { "A rejected route cannot be confirmed locally" }
        require(saved.digest == null || saved.digest == confirmed.digest)
        if (saved.validated) require(saved.revision == null || saved.revision == confirmed.commitRevision)
        transport.confirmTransport(manifest.migrationId, owner, confirmed.commitRevision, confirmed.digest)
        if (confirmed.retired) retire(confirmed, isCurrent)
        check(isCurrent())
    }

    fun publicationEnabled(migrationId: String, isCurrent: () -> Boolean): Boolean {
        check(isCurrent())
        return transport.publicationEnabled(migrationId, owner).also { check(isCurrent()) }
    }

    fun retry(migrationId: String, isCurrent: () -> Boolean) {
        check(isCurrent())
        val saved = requireNotNull(transport.transport(migrationId, owner))
        require(saved.revision == null && saved.rejection in setOf("migration-conflict", "migration-cycle"))
        transport.retryTransport(migrationId, owner)
        continuity().refreshFollowingPauses()
        check(isCurrent())
    }

    fun reject(migrationId: String, code: String, isCurrent: () -> Boolean) {
        check(isCurrent())
        require(code in setOf("migration-conflict", "migration-cycle"))
        val saved = requireNotNull(transport.transport(migrationId, owner))
        require(saved.revision == null && saved.digest == null)
        require(saved.rejection == null || saved.rejection == code)
        transport.rejectTransport(migrationId, owner, code)
        check(isCurrent())
    }

    fun revision(isCurrent: () -> Boolean): Long {
        check(isCurrent())
        return transport.cursor(owner).also { check(isCurrent()) }
    }

    fun apply(
        expectedRevision: Long,
        throughRevision: Long,
        transfers: List<ConfirmedMigrationTransfer>,
        isCurrent: () -> Boolean,
    ) {
        check(isCurrent())
        require(expectedRevision >= 0 && transport.cursor(owner) == expectedRevision)
        require(throughRevision >= expectedRevision)
        require(
            transfers.map { it.revision } == (1..transfers.size).map { Math.addExact(expectedRevision, it.toLong()) },
        )
        require(throughRevision == (transfers.lastOrNull()?.revision ?: expectedRevision))
        val continuity = continuity()
        for (confirmed in transfers) {
            check(isCurrent())
            val manifest = confirmed.manifest
            require(manifest.dataEpoch == scope.dataEpoch)
            require(confirmed.digest.matches(Regex("[0-9a-f]{64}")))
            require(confirmed.commitRevision > 0 && confirmed.commitRevision <= confirmed.revision)
            require(confirmed.statusRevision == confirmed.revision)
            require(confirmed.retired || confirmed.commitRevision == confirmed.revision)
            val existing = transport.transport(manifest.migrationId, owner)
            if (!confirmed.retired && existing == null) continuity.import(manifest)
            if (confirmed.retired) require(existing != null) { "Retirement requires the immutable original manifest" }
            val saved = transport.transport(manifest.migrationId, owner)
            val payload = encode(manifest)
            if (saved == null) {
                transport.saveTransport(manifest.migrationId, owner, payload)
            } else {
                require(saved.payload == payload) { "Remote migration differs from its frozen publication" }
            }
            if (confirmed.retired) {
                retire(confirmed, isCurrent)
            } else {
                confirm(confirmed, isCurrent)
            }
            transport.context(owner)?.let { transport.observeTransport(manifest.migrationId, owner, it) }
        }
        transport.saveCursor(owner, throughRevision)
        check(isCurrent())
        check(isCurrent())
    }
}
