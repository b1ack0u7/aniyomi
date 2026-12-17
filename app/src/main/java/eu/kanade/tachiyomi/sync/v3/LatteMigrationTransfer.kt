package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.MigrationTransferPair
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.identityHash
import aniyomi.domain.sync.v3.ServerScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val MIGRATION_CAPABILITY = "migration-continuity-v1"
internal const val MIGRATION_LIFECYCLE_CAPABILITY = "migration-continuity-v2"

internal class LatteMigrationTransfer(
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val stack: Stack,
    private val scope: SyncScope,
    private val supportsRetirement: () -> Boolean = { false },
    private val fence: () -> ServerScope,
) {
    private data class ReconciliationCut(val witness: SecondaryContentWitness, val fence: ServerScope)
    private var reconciledRepository: MigrationTransferPersistence? = null
    private var reconciledCut: ReconciliationCut? = null

    private suspend fun prepareContext(repository: MigrationTransferPersistence, isCurrent: () -> Boolean) {
        val current = fence()
        repository.prepareMigrationTransferContext(
            identityHash(
                "migration-server-context-v1",
                current.environment,
                current.recoveryGeneration,
                current.scopeId,
                current.epoch,
            ),
            isCurrent,
        )
    }

    suspend fun retirePending(repository: MigrationTransferPersistence, isCurrent: () -> Boolean) {
        prepareContext(repository, isCurrent)
        if (!supportsRetirement()) return
        for (confirmed in repository.pendingMigrationRetirements(4, isCurrent)) {
            retire(repository, confirmed, isCurrent)
        }
    }

    private suspend fun retire(
        repository: MigrationTransferPersistence,
        confirmed: ConfirmedMigrationTransfer,
        isCurrent: () -> Boolean,
    ) {
        val retired = execute("retire", isCurrent) {
            put("migrationId", confirmed.manifest.migrationId)
            put("expectedDigest", confirmed.digest)
        }
        checkHeader(retired, confirmed.manifest, latteMigrationPages(confirmed.manifest).size)
        require(retired.string("digest") == confirmed.digest)
        val receipt = retired.confirmed(confirmed.manifest, confirmed.digest)
        require(receipt.retired && receipt.revision == receipt.statusRevision)
        repository.confirmMigrationRetirement(receipt, isCurrent)
        reconciledRepository = null
        reconciledCut = null
    }

    suspend fun sync(
        repository: MigrationTransferPersistence,
        publish: Boolean,
        remoteHead: Long,
        activate: Boolean = true,
        isCurrent: () -> Boolean,
    ): Boolean {
        prepareContext(repository, isCurrent)
        if (publish) {
            retirePending(repository, isCurrent = isCurrent)
            if (supportsRetirement() && repository.pendingMigrationRetirements(1, isCurrent).isNotEmpty()) return false
        }
        var migrationChanged = false
        var rejectedThisPass = false
        var deferredPendingDependency = false
        if (publish) {
            for (manifest in repository.pendingMigrationTransfers(4, isCurrent)) {
                migrationChanged = true
                check(isCurrent())
                val confirmed = try {
                    publish(repository, manifest, isCurrent)
                } catch (error: LatteSyncFailure) {
                    if (error.httpStatus == 409 && error.code == "pending-dependency") {
                        deferredPendingDependency = true
                        continue
                    }
                    if (error.httpStatus != 409 || error.code !in setOf("migration-conflict", "migration-cycle")) {
                        throw error
                    }
                    check(isCurrent())
                    repository.rejectMigrationTransfer(manifest.migrationId, error.code, isCurrent)
                    rejectedThisPass = true
                    continue
                }
                if (confirmed == null) continue
                repository.confirmMigrationTransfer(confirmed, isCurrent)
                retirePending(repository, isCurrent = isCurrent)
            }
        }
        var revision = repository.migrationTransferRevision(isCurrent)
        require(remoteHead >= revision)
        var caughtUp = revision == remoteHead
        if (!caughtUp) {
            val page = execute("read", isCurrent) {
                put("afterRevision", revision)
                put("upperRevision", remoteHead)
                put("limit", 4)
            }
            val upper = page.long("upperRevision")
            require(upper == remoteHead) { "Migration delivery upper cut changed" }
            val through = page.long("throughRevision")
            require(through in revision..upper)
            val transfers = page.getValue("manifests").jsonArray.map { raw ->
                val header = raw.jsonObject
                val id = header.string("migrationId")
                val pairCount = header.long("pairCount").also { require(it in 0..16_384) }.toInt()
                val pageCount = header.long("pageCount").also { require(it in 0..128) }.toInt()
                require((pairCount == 0) == (pageCount == 0))
                val pairs = mutableListOf<MigrationTransferPair>()
                val pages = (0 until pageCount).map { index ->
                    val downloaded = execute("get-page", isCurrent) {
                        put("migrationId", id)
                        put("pageIndex", index)
                    }
                    require(downloaded.string("migrationId") == id && downloaded.long("pageIndex") == index.toLong())
                    val items = downloaded.getValue("pairs").jsonArray.map { it.jsonObject.migrationPair() }
                    require(items.size in 1..128)
                    require(downloaded.string("pageHash") == latteMigrationPageHash(items))
                    pairs += items
                    require(pairs.size <= pairCount)
                    items
                }
                require(pairs.size == pairCount)
                val manifest = MigrationTransferManifest(
                    id,
                    header.string("dataEpoch"),
                    header.getValue("source").jsonObject.locator(),
                    header.getValue("destination").jsonObject.locator(),
                    header.getValue("replacesSource").jsonPrimitive.boolean,
                    pairs,
                )
                require(manifest.dataEpoch == scope.dataEpoch)
                val digest = latteMigrationDigest(manifest, pages)
                require(header.string("digest") == digest)
                header.confirmed(manifest, digest)
            }
            require(transfers.size <= 4)
            repository.applyMigrationTransfers(revision, through, transfers, isCurrent)
            migrationChanged = migrationChanged || transfers.isNotEmpty()
            revision = through
            caughtUp = revision == upper
        }
        if (caughtUp && activate) repository.completeMigrationTransferContext(isCurrent)
        if (migrationChanged) {
            reconciledRepository = null
            reconciledCut = null
        }
        var completedCut: ReconciliationCut? = null
        if (publish && caughtUp && activate) {
            val witness = (repository as? SyncPersistence)?.secondaryContentWitness(isCurrent)
            require(witness == null || witness.scope == scope)
            val cut = witness?.let { ReconciliationCut(it, fence()) }
            if (migrationChanged || cut == null || repository !== reconciledRepository || cut != reconciledCut) {
                reconciledRepository = null
                reconciledCut = null
                (repository as MigrationPersistence).reconcileMigrationContinuity(isCurrent)
                completedCut = cut
            }
        }
        check(isCurrent())
        val result = !rejectedThisPass &&
            !deferredPendingDependency &&
            caughtUp &&
            (!publish || repository.pendingMigrationTransfers(1, isCurrent).isEmpty()) &&
            (!publish || !supportsRetirement() || repository.pendingMigrationRetirements(1, isCurrent).isEmpty())
        check(isCurrent())
        if (completedCut != null) {
            reconciledRepository = repository
            reconciledCut = completedCut
        }
        return result
    }

    private suspend fun publish(
        repository: MigrationTransferPersistence,
        manifest: MigrationTransferManifest,
        isCurrent: () -> Boolean,
    ): ConfirmedMigrationTransfer? {
        if (!repository.isMigrationTransferPublicationEnabled(manifest.migrationId, isCurrent)) return null
        val pages = latteMigrationPages(manifest)
        val prepared = execute("prepare", isCurrent) { header(manifest, pages.size) }
        checkHeader(prepared, manifest, pages.size)
        val digest = latteMigrationDigest(manifest, pages)
        if (prepared["revision"] != null && prepared["revision"] != JsonNull) {
            require(prepared.string("digest") == digest)
            return prepared.confirmed(manifest, digest)
        }
        pages.forEachIndexed { index, pairs ->
            if (!repository.isMigrationTransferPublicationEnabled(manifest.migrationId, isCurrent)) return null
            val uploaded = execute("page", isCurrent) {
                put("migrationId", manifest.migrationId)
                put("pageIndex", index)
                put("pairs", JsonArray(pairs.map(::migrationPairJson)))
            }
            require(uploaded.string("migrationId") == manifest.migrationId)
            require(uploaded.long("pageIndex") == index.toLong())
            require(uploaded.string("pageHash") == latteMigrationPageHash(pairs))
        }
        if (!repository.isMigrationTransferPublicationEnabled(manifest.migrationId, isCurrent)) return null
        val committed = execute("commit", isCurrent) { put("migrationId", manifest.migrationId) }
        checkHeader(committed, manifest, pages.size)
        require(committed.string("digest") == digest)
        return committed.confirmed(manifest, digest)
    }

    private fun JsonObject.confirmed(manifest: MigrationTransferManifest, digest: String): ConfirmedMigrationTransfer {
        if (supportsRetirement()) {
            require(listOf("routeState", "commitRevision", "statusRevision").all { it in this })
        }
        val revision = long("revision")
        val retired = this["routeState"]?.jsonPrimitive?.content?.let {
            require(it in setOf("ACTIVE", "RETIRED"))
            it == "RETIRED"
        } ?: false
        require(!retired || supportsRetirement())
        val committed = this["commitRevision"]?.jsonPrimitive?.content?.toLong() ?: revision
        val status = this["statusRevision"]?.jsonPrimitive?.content?.toLong() ?: revision
        require(committed > 0 && status >= committed && (!retired || status > committed))
        require(
            if (retired) revision == committed || revision == status else revision == committed && status == committed,
        )
        return ConfirmedMigrationTransfer(manifest, revision, digest, retired, committed, status)
    }

    private suspend fun execute(
        action: String,
        isCurrent: () -> Boolean,
        body: JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        check(isCurrent())
        val expected = fence()
        val result = transport.execute(
            "/v3/stacks/${stack.name}/migrations:$action",
            buildJsonObject {
                put("fence", expected.json())
                put("installationId", installationId)
                body()
            },
        )
        check(isCurrent())
        admission.scope(result, expected)
        return result
    }

    private fun checkHeader(value: JsonObject, manifest: MigrationTransferManifest, pageCount: Int) {
        require(value.string("migrationId") == manifest.migrationId && value.string("dataEpoch") == manifest.dataEpoch)
        require(value.getValue("source").jsonObject.locator() == manifest.source)
        require(value.getValue("destination").jsonObject.locator() == manifest.destination)
        require(value.getValue("replacesSource").jsonPrimitive.boolean == manifest.replacesSource)
        require(
            value.long("pairCount") == manifest.pairs.size.toLong() && value.long("pageCount") == pageCount.toLong(),
        )
    }
}

internal fun latteMigrationPages(manifest: MigrationTransferManifest): List<List<MigrationTransferPair>> {
    val pages = mutableListOf<List<MigrationTransferPair>>()
    var page = mutableListOf<MigrationTransferPair>()
    var bytes = 0
    for (pair in manifest.pairs) {
        val size = migrationPairJson(pair).toString().encodeToByteArray().size
        require(size <= 240_000)
        if (page.size == 128 || bytes + size > 240_000) {
            pages += page
            page = mutableListOf()
            bytes = 0
        }
        page += pair
        bytes += size
    }
    if (page.isNotEmpty()) pages += page
    require(manifest.pairs.size <= 16_384 && pages.size <= 128)
    return pages
}

internal fun latteMigrationPageHash(pairs: List<MigrationTransferPair>): String = identityHash(
    *pairs.flatMap {
        listOf(it.sourceItemUrl, it.destinationItemUrl, it.sourceBaseline, it.destinationBaseline)
    }.toTypedArray(),
)

internal fun latteMigrationDigest(
    manifest: MigrationTransferManifest,
    pages: List<List<MigrationTransferPair>>,
): String {
    val header = identityHash(
        MIGRATION_CAPABILITY,
        manifest.migrationId,
        manifest.dataEpoch,
        manifest.source.sourceId.toString(),
        manifest.source.url,
        manifest.destination.sourceId.toString(),
        manifest.destination.url,
        manifest.replacesSource.toString(),
        manifest.pairs.size.toString(),
        pages.size.toString(),
    )
    return identityHash(MIGRATION_CAPABILITY, header, *pages.map(::latteMigrationPageHash).toTypedArray())
}

private fun JsonObjectBuilder.header(manifest: MigrationTransferManifest, pageCount: Int) {
    put("migrationId", manifest.migrationId)
    put("dataEpoch", manifest.dataEpoch)
    put("source", manifest.source.json())
    put("destination", manifest.destination.json())
    put("replacesSource", manifest.replacesSource)
    put("pairCount", manifest.pairs.size)
    put("pageCount", pageCount)
}

private fun MigrationLocator.json() = buildJsonObject {
    put("sourceId", sourceId.toString())
    put("url", url)
}

private fun JsonObject.locator(): MigrationLocator {
    val source = string("sourceId")
    val id = source.toLong()
    require(id != 0L && id.toString() == source)
    return MigrationLocator(id, string("url"))
}

private fun migrationPairJson(pair: MigrationTransferPair) = buildJsonObject {
    put("sourceItemUrl", pair.sourceItemUrl)
    put("destinationItemUrl", pair.destinationItemUrl)
    put("sourceBaseline", pair.sourceBaseline)
    put("destinationBaseline", pair.destinationBaseline)
}

private fun JsonObject.migrationPair() = MigrationTransferPair(
    string("sourceItemUrl"),
    string("destinationItemUrl"),
    string("sourceBaseline"),
    string("destinationBaseline"),
)
