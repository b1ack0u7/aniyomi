package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.MigrationContinuityResult
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.MigrationTransferPair
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.SecondaryContentWitness
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPersistence
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerScope
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LatteMigrationTransferTest {
    private val scope = SyncScope("collection", "data-epoch", "writer")
    private val fence =
        ServerScope("production", "recovery", "scope", "epoch", Stack.MANGA, 3, "collection", "data-epoch")
    private fun manifest(count: Int = 1) = MigrationTransferManifest(
        "migration",
        "data-epoch",
        MigrationLocator(31, "/old"),
        MigrationLocator(32, "/new"),
        true,
        (0 until count).map { MigrationTransferPair("/old-$it", "/new-$it", "a".repeat(64), "b".repeat(64)) },
    )
    private fun header(manifest: MigrationTransferManifest, committed: Boolean = true) = buildJsonObject {
        put("migrationId", manifest.migrationId)
        put("dataEpoch", manifest.dataEpoch)
        put(
            "source",
            buildJsonObject {
                put("sourceId", "31")
                put("url", "/old")
            },
        )
        put(
            "destination",
            buildJsonObject {
                put("sourceId", "32")
                put("url", "/new")
            },
        )
        put("replacesSource", true)
        put("pairCount", manifest.pairs.size)
        put("pageCount", latteMigrationPages(manifest).size)
        if (committed) {
            put("revision", 1)
            put("digest", latteMigrationDigest(manifest, latteMigrationPages(manifest)))
        }
    }
    private fun lifecycleHeader(manifest: MigrationTransferManifest, committed: Boolean = true) = JsonObject(
        header(manifest, committed) + if (committed) {
            mapOf(
                "routeState" to JsonPrimitive("ACTIVE"),
                "commitRevision" to JsonPrimitive(1),
                "statusRevision" to JsonPrimitive(1),
            )
        } else {
            emptyMap()
        },
    )

    private fun pairPage(manifest: MigrationTransferManifest, index: Int) = buildJsonObject {
        val pairs = latteMigrationPages(manifest)[index]
        put("migrationId", manifest.migrationId)
        put("pageIndex", index)
        put("pageHash", latteMigrationPageHash(pairs))
        put(
            "pairs",
            JsonArray(
                pairs.map { pair ->
                    buildJsonObject {
                        put("sourceItemUrl", pair.sourceItemUrl)
                        put("destinationItemUrl", pair.destinationItemUrl)
                        put("sourceBaseline", pair.sourceBaseline)
                        put("destinationBaseline", pair.destinationBaseline)
                    }
                },
            ),
        )
    }

    private class Repository(var pending: MigrationTransferManifest? = null) :
        MigrationTransferPersistence, MigrationPersistence {
        var revision = 0L
        var additionalPending = emptyList<MigrationTransferManifest>()
        val rejections = mutableMapOf<String, String>()
        var retirements = emptyList<ConfirmedMigrationTransfer>()
        var stoppedIds = emptySet<String>()
        var publicationEnabled = true
        override suspend fun isMigrationTransferPublicationEnabled(migrationId: String, isCurrent: () -> Boolean) =
            publicationEnabled && migrationId !in stoppedIds
        var retirementConfirmations = 0
        var completedContexts = 0
        override suspend fun completeMigrationTransferContext(isCurrent: () -> Boolean) {
            check(isCurrent())
            completedContexts++
        }
        override suspend fun pendingMigrationRetirements(limit: Int, isCurrent: () -> Boolean) = retirements.take(limit)
        override suspend fun confirmMigrationRetirement(
            confirmed: ConfirmedMigrationTransfer,
            isCurrent: () -> Boolean,
        ) {
            check(isCurrent())
            confirmed.retired shouldBe true
            retirements = retirements.filterNot { it.manifest.migrationId == confirmed.manifest.migrationId }
            retirementConfirmations++
        }
        var confirmations = 0
        var failConfirmation = false
        var reconciliations = 0
        var imported = emptyList<ConfirmedMigrationTransfer>()
        override suspend fun pendingMigrationTransfers(limit: Int, isCurrent: () -> Boolean) =
            (listOfNotNull(pending) + additionalPending).filterNot {
                it.migrationId in rejections || it.migrationId in stoppedIds
            }.take(limit)
        override suspend fun rejectMigrationTransfer(migrationId: String, code: String, isCurrent: () -> Boolean) {
            check(isCurrent())
            rejections[migrationId] = code
        }
        override suspend fun confirmMigrationTransfer(confirmed: ConfirmedMigrationTransfer, isCurrent: () -> Boolean) {
            check(isCurrent())
            confirmations++
            if (confirmed.manifest.migrationId in stoppedIds) {
                retirements = retirements + confirmed
            }
            if (failConfirmation) {
                failConfirmation = false
                error("Process stopped before SQLite confirmation")
            }
            if (pending == confirmed.manifest) {
                pending = null
            } else {
                additionalPending.contains(confirmed.manifest) shouldBe true
                additionalPending = additionalPending.filterNot { it == confirmed.manifest }
            }
        }
        override suspend fun migrationTransferRevision(isCurrent: () -> Boolean) = revision
        override suspend fun applyMigrationTransfers(
            expectedRevision: Long,
            throughRevision: Long,
            transfers: List<ConfirmedMigrationTransfer>,
            isCurrent: () -> Boolean,
        ) {
            check(isCurrent())
            revision shouldBe expectedRevision
            imported = transfers
            for (transfer in transfers) {
                if (!transfer.retired && (pending == transfer.manifest || transfer.manifest in additionalPending)) {
                    confirmMigrationTransfer(transfer, isCurrent)
                }
            }
            revision = throughRevision
        }
        override suspend fun reconcileMigrationContinuity(isCurrent: () -> Boolean): MigrationContinuityResult {
            check(isCurrent())
            reconciliations++
            return MigrationContinuityResult()
        }
    }

    private fun witnessed(
        base: Repository,
        witness: () -> SecondaryContentWitness?,
        beforeReconcile: () -> Unit = {},
    ): MigrationTransferPersistence {
        val repository = mockk<SyncPersistence>(moreInterfaces = arrayOf(MigrationTransferPersistence::class))
        val transfer = repository as MigrationTransferPersistence
        coEvery { repository.secondaryContentWitness(any()) } answers { witness() }
        coEvery { repository.reconcileMigrationContinuity(any()) } coAnswers {
            beforeReconcile()
            base.reconcileMigrationContinuity(firstArg())
        }
        coEvery { transfer.prepareMigrationTransferContext(any(), any()) } returns Unit
        coEvery { transfer.completeMigrationTransferContext(any()) } returns Unit
        coEvery { transfer.isMigrationTransferPublicationEnabled(any(), any()) } coAnswers {
            base.isMigrationTransferPublicationEnabled(firstArg(), secondArg())
        }
        coEvery { transfer.pendingMigrationTransfers(any(), any()) } coAnswers {
            base.pendingMigrationTransfers(firstArg(), secondArg())
        }
        coEvery { transfer.confirmMigrationTransfer(any(), any()) } coAnswers {
            base.confirmMigrationTransfer(firstArg(), secondArg())
        }
        coEvery { transfer.rejectMigrationTransfer(any(), any(), any()) } coAnswers {
            base.rejectMigrationTransfer(firstArg(), secondArg(), thirdArg())
        }
        coEvery { transfer.migrationTransferRevision(any()) } coAnswers {
            base.migrationTransferRevision(firstArg())
        }
        coEvery { transfer.applyMigrationTransfers(any(), any(), any(), any()) } coAnswers {
            base.applyMigrationTransfers(firstArg(), secondArg(), thirdArg(), arg(3))
        }
        return transfer
    }

    private fun client(
        current: () -> Boolean = { true },
        lifecycle: Boolean = false,
        responseStatus: (String, JsonObject) -> Int = { _, _ -> 200 },
        response: (String, JsonObject) -> JsonObject,
    ): Pair<LatteMigrationTransfer, OkHttpClient> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            body["fence"] shouldBe fence.json()
            val action = request.url.encodedPath.substringAfter("migrations:")
            val value = response(action, body)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(responseStatus(action, body)).message("fixture")
                .body(JsonObject(fence.json() + value).toString().toResponseBody()).build()
        }.build()
        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean) = "token"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        val transport = LatteSyncTransport("https://sync.example.org", tokens, current, client)
        val admission = LatteServerAdmission(transport, "production", "recovery", "issuer", "subject", current)
        return LatteMigrationTransfer(
            transport,
            admission,
            "installation",
            Stack.MANGA,
            scope,
            { lifecycle },
        ) { fence } to client
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `absence of every migration capability preserves its pending intent while Core publishes and receives`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val outgoing = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                1,
                "event-1",
                DeclareEdition(EditionKey("collection", stack, 1, "/title/1"), "Title", "Source"),
            ),
        )
        val fixture = LatteSyncProgressIntegrationTest.Fixture(
            head = 1,
            readOperation = outgoing,
            publication = outgoing,
        )
        val original = manifest().copy(dataEpoch = "causal")
        val migrations = Repository(original)
        val repository = object :
            ServerDeliveryPersistence by fixture.repository,
            MigrationTransferPersistence by migrations {}

        fixture.stream(stack).sync(repository, true, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.confirmed shouldBe 1L
        fixture.revision shouldBe 1L
        fixture.appendCalls shouldBe 1
        fixture.reads.size shouldBe 1
        fixture.ackCalls shouldBe 1
        coVerify(exactly = 1) {
            fixture.repository.applyServerDelivery(
                0,
                1,
                match { records -> records.single().stored == outgoing },
                emptyList(),
                any(),
            )
        }
        fixture.paths.any { "migrations:" in it } shouldBe false
        migrations.pending shouldBe original
        migrations.revision shouldBe 0L
        migrations.confirmations shouldBe 0
        migrations.retirementConfirmations shouldBe 0
        migrations.imported shouldBe emptyList()
        migrations.reconciliations shouldBe 0
        migrations.completedContexts shouldBe 0
    }

    @Test
    fun `lost local confirmation retries exact pages without removing persistent pending intent`() = runBlocking<Unit> {
        val manifest = manifest(130)
        val requests = mutableListOf<Pair<String, JsonObject>>()
        val (transfer, http) = client { action, body ->
            requests += action to body
            when (action) {
                "prepare" -> header(manifest, false)
                "page" -> pairPage(manifest, body.long("pageIndex").toInt())
                "commit" -> header(manifest)
                else -> error("Unexpected request $action")
            }
        }
        try {
            val repository = Repository(manifest).apply { failConfirmation = true }
            shouldThrowAny { transfer.sync(repository, true, 0) { true } }
            repository.pending shouldBe manifest
            transfer.sync(repository, true, 0) { true } shouldBe true
            requests.take(4) shouldBe requests.drop(4)
            repository.confirmations shouldBe 2
            repository.pending shouldBe null
            repository.reconciliations shouldBe 1
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `migration read freezes the opening cut and commits only complete verified pages`() = runBlocking<Unit> {
        val manifest = manifest(130)
        val requests = mutableListOf<String>()
        val (transfer, http) = client { action, body ->
            requests += action
            when (action) {
                "read" -> {
                    body.long("upperRevision") shouldBe 1L
                    buildJsonObject {
                        put("upperRevision", 1)
                        put("throughRevision", 1)
                        put("manifests", JsonArray(listOf(header(manifest))))
                    }
                }
                "get-page" -> pairPage(manifest, body.long("pageIndex").toInt())
                else -> error("Unexpected request $action")
            }
        }
        try {
            val repository = Repository()
            transfer.sync(repository, false, 1) { true } shouldBe true
            requests shouldBe listOf("read", "get-page", "get-page")
            repository.imported.single().manifest shouldBe manifest
            repository.revision shouldBe 1L
            repository.reconciliations shouldBe 0
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `newer migration cut and corrupted page never advance SQLite cursor`() = runBlocking<Unit> {
        for (corruptPage in listOf(false, true)) {
            val manifest = manifest()
            val (transfer, http) = client { action, _ ->
                when (action) {
                    "read" -> buildJsonObject {
                        put("upperRevision", if (corruptPage) 1 else 2)
                        put("throughRevision", 1)
                        put("manifests", JsonArray(listOf(header(manifest))))
                    }
                    "get-page" -> JsonObject(pairPage(manifest, 0) + ("pageHash" to JsonPrimitive("0".repeat(64))))
                    else -> error("Unexpected request")
                }
            }
            try {
                val repository = Repository()
                shouldThrowAny { transfer.sync(repository, false, 1) { true } }
                repository.revision shouldBe 0L
                repository.imported shouldBe emptyList()
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun `same cursor makes no registry request and page partitions respect escaped byte limits`() = runBlocking<Unit> {
        val (transfer, http) = client { _, _ -> error("Caught up registry reached HTTP") }
        try {
            transfer.sync(Repository(), false, 0) { true } shouldBe true
            val long = manifest(128).copy(
                pairs = manifest(128).pairs.map {
                    it.copy(sourceItemUrl = "/" + "\"".repeat(7000) + it.sourceItemUrl)
                },
            )
            val pages = latteMigrationPages(long)
            (pages.size > 1) shouldBe true
            pages.flatten() shouldBe long.pairs
            pages.all { it.size <= 128 } shouldBe true
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `quiet witnessed passes skip reconciliation while catalog journal changes and absent witnesses recheck`() =
        runBlocking<Unit> {
            val (transfer, http) = client { _, _ -> error("Caught up registry reached HTTP") }
            try {
                val base = Repository()
                var witness: SecondaryContentWitness? = SecondaryContentWitness(scope, 1, 1, emptyMap())
                val repository = witnessed(base, { witness })
                repeat(2) { transfer.sync(repository, true, 0) { true } shouldBe true }
                base.reconciliations shouldBe 1
                witness = witness!!.copy(nativeRevision = 2)
                transfer.sync(repository, true, 0) { true } shouldBe true
                base.reconciliations shouldBe 2
                witness = witness!!.copy(syncRevision = 2)
                transfer.sync(repository, true, 0) { true } shouldBe true
                base.reconciliations shouldBe 3
                witness = null
                repeat(2) { transfer.sync(repository, true, 0) { true } shouldBe true }
                base.reconciliations shouldBe 5
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `concurrent catalog changes retain the earlier witness`() = runBlocking<Unit> {
        val (transfer, http) = client { _, _ -> error("Caught up registry reached HTTP") }
        try {
            val base = Repository()
            var witness = SecondaryContentWitness(scope, 1, 1, emptyMap())
            var changed = false
            val repository = witnessed(base, { witness }) {
                if (!changed) {
                    changed = true
                    witness = witness.copy(nativeRevision = 2)
                }
            }
            repeat(3) { transfer.sync(repository, true, 0) { true } shouldBe true }
            base.reconciliations shouldBe 2
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `publication forces reconciliation and a failed forced pass cannot reuse an older successful witness`() =
        runBlocking<Unit> {
            val manifest = manifest()
            val (transfer, http) = client { action, body ->
                when (action) {
                    "prepare" -> header(manifest, false)
                    "page" -> pairPage(manifest, body.long("pageIndex").toInt())
                    "commit" -> header(manifest)
                    else -> error("Unexpected request $action")
                }
            }
            try {
                val base = Repository()
                val witness = SecondaryContentWitness(scope, 1, 1, emptyMap())
                var fail = false
                val repository = witnessed(base, { witness }) {
                    if (fail) {
                        fail = false
                        error("Interrupted reconciliation")
                    }
                }
                transfer.sync(repository, true, 0) { true } shouldBe true
                base.pending = manifest
                fail = true
                shouldThrowAny { transfer.sync(repository, true, 0) { true } }
                base.pending shouldBe null
                repeat(2) { transfer.sync(repository, true, 0) { true } shouldBe true }
                base.reconciliations shouldBe 2
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `new remote metadata forces reconciliation even when native and event witnesses are unchanged`() =
        runBlocking<Unit> {
            val manifest = manifest()
            val (transfer, http) = client { action, _ ->
                when (action) {
                    "read" -> buildJsonObject {
                        put("upperRevision", 1)
                        put("throughRevision", 1)
                        put("manifests", JsonArray(listOf(header(manifest))))
                    }
                    "get-page" -> pairPage(manifest, 0)
                    else -> error("Unexpected request $action")
                }
            }
            try {
                val base = Repository()
                val witness = SecondaryContentWitness(scope, 1, 1, emptyMap())
                val repository = witnessed(base, { witness })
                transfer.sync(repository, true, 0) { true } shouldBe true
                transfer.sync(repository, false, 1) { true } shouldBe true
                base.reconciliations shouldBe 1
                repeat(2) { transfer.sync(repository, true, 1) { true } shouldBe true }
                base.reconciliations shouldBe 2
                base.imported.single().manifest shouldBe manifest
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `server rejected routes remain pending review while other publications and winner delivery continue`() =
        runBlocking<Unit> {
            for (code in listOf("migration-conflict", "migration-cycle")) {
                for (rejectedAction in listOf("prepare", "page", "commit")) {
                    val rejected = manifest().copy(migrationId = "rejected")
                    val next = manifest().copy(migrationId = "next")
                    val winner = manifest().copy(migrationId = "winner")
                    val requests = mutableListOf<Pair<String, String?>>()
                    val (transfer, http) = client(
                        responseStatus = { action, body ->
                            if (action == rejectedAction && body["migrationId"]?.jsonPrimitive?.content == "rejected") {
                                409
                            } else {
                                200
                            }
                        },
                    ) { action, body ->
                        val id = body["migrationId"]?.jsonPrimitive?.content
                        requests += action to id
                        if (id == "rejected" && action == rejectedAction) {
                            buildJsonObject { put("code", code) }
                        } else {
                            val selected = if (id == "rejected") rejected else next
                            when (action) {
                                "prepare" -> header(selected, false)
                                "page" -> pairPage(selected, body.long("pageIndex").toInt())
                                "commit" -> JsonObject(header(selected) + ("revision" to JsonPrimitive(2)))
                                "read" -> {
                                    val upper = body.long("upperRevision")
                                    val delivered = if (upper == 1L) winner else next
                                    val deliveredHeader =
                                        JsonObject(header(delivered) + ("revision" to JsonPrimitive(upper)))
                                    buildJsonObject {
                                        put("upperRevision", upper)
                                        put("throughRevision", upper)
                                        put(
                                            "manifests",
                                            JsonArray(listOf(deliveredHeader)),
                                        )
                                    }
                                }
                                "get-page" -> pairPage(if (id == "winner") winner else next, 0)
                                else -> error("Unexpected migration action")
                            }
                        }
                    }
                    try {
                        val repository = Repository(rejected).apply { additionalPending = listOf(next) }
                        transfer.sync(repository, true, 1) { true } shouldBe false
                        repository.rejections shouldBe mapOf("rejected" to code)
                        repository.pending shouldBe rejected
                        repository.confirmations shouldBe 1
                        repository.imported.single().manifest shouldBe winner
                        val rejectedCalls = requests.count { it.second == "rejected" }
                        transfer.sync(repository, true, 2) { true } shouldBe true
                        requests.count { it.second == "rejected" } shouldBe rejectedCalls
                        repository.imported.single().manifest shouldBe next
                        repository.revision shouldBe 2L
                    } finally {
                        http.dispatcher.executorService.shutdown()
                    }
                }
            }
        }

    @Test
    fun `server failures auth and privacy changes never park a migration publication`() = runBlocking<Unit> {
        for ((status, code) in listOf(
            503 to "migration-conflict",
            403 to "forbidden",
            409 to "privacy-changed",
            409 to "generation-changed",
            409 to "operation-conflict",
            409 to "migration-review-required",
        )) {
            val manifest = manifest()
            val requests = mutableListOf<String>()
            val (transfer, http) = client(responseStatus = { _, _ -> status }) { action, _ ->
                requests += action
                buildJsonObject { put("code", code) }
            }
            try {
                val repository = Repository(manifest)
                shouldThrowAny { transfer.sync(repository, true, 1) { true } }
                repository.pending shouldBe manifest
                repository.rejections shouldBe emptyMap()
                repository.confirmations shouldBe 0
                repository.revision shouldBe 0L
                requests shouldBe listOf("prepare")
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun `authority changes before rejection handling preserve the frozen publication`() = runBlocking<Unit> {
        val manifest = manifest()
        var current = true
        val (transfer, http) = client(
            current = { current },
            responseStatus = { _, _ ->
                current = false
                409
            },
        ) { _, _ -> buildJsonObject { put("code", "migration-conflict") } }
        try {
            val repository = Repository(manifest)
            shouldThrowAny { transfer.sync(repository, true, 0) { current } }
            repository.rejections shouldBe emptyMap()
            repository.pending shouldBe manifest
            repository.revision shouldBe 0L
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `v2 retires the acknowledged original before publishing another migration`() = runBlocking<Unit> {
        val original = manifest()
        val next = original.copy(migrationId = "next")
        val digest = latteMigrationDigest(original, latteMigrationPages(original))
        val actions = mutableListOf<String>()
        val (transfer, http) = client(lifecycle = true) { action, body ->
            actions += action
            when (action) {
                "retire" -> {
                    body.string("expectedDigest") shouldBe digest
                    JsonObject(
                        lifecycleHeader(original) + mapOf(
                            "revision" to JsonPrimitive(2),
                            "routeState" to JsonPrimitive("RETIRED"),
                            "commitRevision" to JsonPrimitive(1),
                            "statusRevision" to JsonPrimitive(2),
                        ),
                    )
                }
                "prepare" -> lifecycleHeader(next, false)
                "page" -> pairPage(next, 0)
                "commit" -> lifecycleHeader(next)
                else -> error("Unexpected migration action $action")
            }
        }
        try {
            val repository = Repository(next).apply {
                retirements = listOf(ConfirmedMigrationTransfer(original, 1, digest))
            }
            transfer.sync(repository, true, 0) { true } shouldBe true
            actions shouldBe listOf("retire", "prepare", "page", "commit")
            repository.retirementConfirmations shouldBe 1
            repository.confirmations shouldBe 1
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `v1 never calls retirement and retains the local retirement intent`() = runBlocking<Unit> {
        val original = manifest()
        val repository = Repository().apply {
            retirements = listOf(ConfirmedMigrationTransfer(original, 1, "d".repeat(64)))
        }
        val (transfer, http) = client { action, _ -> error("Unexpected migration action $action") }
        try {
            transfer.retirePending(repository) { true }
            repository.retirements.size shouldBe 1
            repository.retirementConfirmations shouldBe 0
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `v2 accepts ordered active and retired events for the same immutable migration`() = runBlocking<Unit> {
        val original = manifest()
        val active = JsonObject(
            lifecycleHeader(original) + mapOf(
                "routeState" to JsonPrimitive("ACTIVE"),
                "commitRevision" to JsonPrimitive(1),
                "statusRevision" to JsonPrimitive(1),
            ),
        )
        val retired = JsonObject(
            active + mapOf(
                "revision" to JsonPrimitive(2),
                "routeState" to JsonPrimitive("RETIRED"),
                "statusRevision" to JsonPrimitive(2),
            ),
        )
        val (transfer, http) = client(lifecycle = true) { action, _ ->
            when (action) {
                "read" -> buildJsonObject {
                    put("upperRevision", 2)
                    put("throughRevision", 2)
                    put("manifests", JsonArray(listOf(active, retired)))
                }
                "get-page" -> pairPage(original, 0)
                else -> error("Unexpected migration action $action")
            }
        }
        try {
            val repository = Repository()
            transfer.sync(repository, false, 2) { true } shouldBe true
            repository.imported.map { it.revision } shouldBe listOf(1L, 2L)
            repository.imported.map { it.retired } shouldBe listOf(false, true)
            repository.imported.map { it.commitRevision } shouldBe listOf(1L, 1L)
            repository.completedContexts shouldBe 1
            repository.reconciliations shouldBe 0
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `early complete metadata cut remains observed only until core delivery finishes`() = runBlocking<Unit> {
        val original = manifest()
        val (transfer, http) = client(lifecycle = true) { action, _ ->
            when (action) {
                "read" -> buildJsonObject {
                    put("upperRevision", 1)
                    put("throughRevision", 1)
                    put("manifests", JsonArray(listOf(lifecycleHeader(original))))
                }
                "get-page" -> pairPage(original, 0)
                else -> error("Unexpected migration action $action")
            }
        }
        try {
            val repository = Repository()
            transfer.sync(repository, false, 1, activate = false) { true } shouldBe true
            repository.imported.size shouldBe 1
            repository.completedContexts shouldBe 0
            repository.reconciliations shouldBe 0
            transfer.sync(repository, false, 1) { true } shouldBe true
            repository.completedContexts shouldBe 1
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `stopped unconfirmed draft keeps its null acknowledgement without metadata writes`() = runBlocking<Unit> {
        val original = manifest()
        val repository = Repository(original).apply { stoppedIds = setOf(original.migrationId) }
        val (transfer, http) = client(lifecycle = true) { action, _ -> error("Unexpected migration action $action") }
        try {
            transfer.retirePending(repository) { true }
            transfer.sync(repository, true, 0) { true } shouldBe true
            repository.pending shouldBe original
            repository.confirmations shouldBe 0
            repository.retirementConfirmations shouldBe 0
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `late committed stream entry acknowledges and retires the stopped original`() = runBlocking<Unit> {
        val original = manifest()
        val actions = mutableListOf<String>()
        val (transfer, http) = client(lifecycle = true) { action, _ ->
            actions += action
            when (action) {
                "read" -> buildJsonObject {
                    put("upperRevision", 1)
                    put("throughRevision", 1)
                    put("manifests", JsonArray(listOf(lifecycleHeader(original))))
                }
                "get-page" -> pairPage(original, 0)
                "retire" -> JsonObject(
                    lifecycleHeader(original) + mapOf(
                        "revision" to JsonPrimitive(2),
                        "routeState" to JsonPrimitive("RETIRED"),
                        "commitRevision" to JsonPrimitive(1),
                        "statusRevision" to JsonPrimitive(2),
                    ),
                )
                else -> error("Unexpected migration action $action")
            }
        }
        try {
            val repository = Repository(original).apply { stoppedIds = setOf(original.migrationId) }
            transfer.sync(repository, false, 0, activate = false) { true } shouldBe true
            repository.confirmations shouldBe 0
            actions shouldBe emptyList()
            transfer.sync(repository, false, 1, activate = false) { true } shouldBe true
            repository.confirmations shouldBe 1
            repository.completedContexts shouldBe 0
            transfer.retirePending(repository) { true }
            actions shouldBe listOf("read", "get-page", "retire")
            repository.retirementConfirmations shouldBe 1
            repository.pending shouldBe null
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `a stopped selection makes no prepare request and retains the unacknowledged original`() = runBlocking<Unit> {
        val original = manifest()
        val repository = Repository(original).apply { publicationEnabled = false }
        val (transfer, http) = client { action, _ -> error("Unexpected migration action $action") }
        try {
            transfer.sync(repository, true, 0) { true } shouldBe false
            repository.confirmations shouldBe 0
            repository.pending shouldBe original
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `stop during preparation or page upload prevents later pages and commit`() = runBlocking<Unit> {
        for (stopAt in listOf("prepare", "first-page", "last-page")) {
            val original = manifest(130)
            val repository = Repository(original)
            val actions = mutableListOf<String>()
            val (transfer, http) = client(lifecycle = true) { action, body ->
                actions += action
                when (action) {
                    "prepare" -> {
                        if (stopAt == "prepare") repository.stoppedIds = setOf(original.migrationId)
                        lifecycleHeader(original, false)
                    }
                    "page" -> {
                        val page = body.long("pageIndex").toInt()
                        if (stopAt == "first-page" && page == 0 || stopAt == "last-page" && page == 1) {
                            repository.stoppedIds = setOf(original.migrationId)
                        }
                        pairPage(original, page)
                    }
                    else -> error("Unexpected migration action $action")
                }
            }
            try {
                transfer.sync(repository, true, 0) { true } shouldBe true
                actions shouldBe when (stopAt) {
                    "prepare" -> listOf("prepare")
                    "first-page" -> listOf("prepare", "page")
                    else -> listOf("prepare", "page", "page")
                }
                repository.confirmations shouldBe 0
                repository.retirementConfirmations shouldBe 0
                repository.pending shouldBe original
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun `an already committed prepare response may acknowledge and retire after a local stop`() = runBlocking<Unit> {
        val original = manifest()
        val repository = Repository(original)
        val actions = mutableListOf<String>()
        val (transfer, http) = client(lifecycle = true) { action, _ ->
            actions += action
            when (action) {
                "prepare" -> {
                    repository.stoppedIds = setOf(original.migrationId)
                    lifecycleHeader(original)
                }
                "retire" -> JsonObject(
                    lifecycleHeader(original) + mapOf(
                        "revision" to JsonPrimitive(2),
                        "routeState" to JsonPrimitive("RETIRED"),
                        "statusRevision" to JsonPrimitive(2),
                    ),
                )
                else -> error("Unexpected migration action $action")
            }
        }
        try {
            transfer.sync(repository, true, 0) { true } shouldBe true
            actions shouldBe listOf("prepare", "retire")
            repository.confirmations shouldBe 1
            repository.retirementConfirmations shouldBe 1
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `v2 committed headers missing lifecycle fields never acknowledge or import`() = runBlocking<Unit> {
        for (missing in listOf("routeState", "commitRevision", "statusRevision")) {
            for (delivery in listOf(false, true)) {
                val original = manifest()
                val malformed = JsonObject(lifecycleHeader(original) - missing)
                val (transfer, http) = client(lifecycle = true) { action, _ ->
                    when (action) {
                        "prepare" -> lifecycleHeader(original, false)
                        "page" -> pairPage(original, 0)
                        "commit" -> malformed
                        "read" -> buildJsonObject {
                            put("upperRevision", 1)
                            put("throughRevision", 1)
                            put("manifests", JsonArray(listOf(malformed)))
                        }
                        "get-page" -> pairPage(original, 0)
                        else -> error("Unexpected migration action $action")
                    }
                }
                try {
                    val repository = Repository(if (delivery) null else original)
                    shouldThrowAny { transfer.sync(repository, !delivery, if (delivery) 1 else 0) { true } }
                    repository.confirmations shouldBe 0
                    repository.imported shouldBe emptyList()
                    repository.revision shouldBe 0L
                } finally {
                    http.dispatcher.executorService.shutdown()
                }
            }
        }
    }

    @Test
    fun `zero-pair incognito migration publishes pairCount 0 and pageCount 0 with zero page uploads`() =
        runBlocking<Unit> {
            val emptyManifest = manifest(count = 0)
            val repository = Repository(emptyManifest)
            val actions = mutableListOf<String>()
            val (transfer, http) = client { action, body ->
                actions += action
                when (action) {
                    "prepare" -> {
                        body.long("pairCount") shouldBe 0L
                        body.long("pageCount") shouldBe 0L
                        header(emptyManifest, committed = false)
                    }
                    "commit" -> header(emptyManifest, committed = true)
                    else -> error("Unexpected migration action $action")
                }
            }
            try {
                transfer.sync(repository, publish = true, remoteHead = 0) { true } shouldBe true
                actions shouldBe listOf("prepare", "commit")
                repository.confirmations shouldBe 1
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun `pending-dependency on migrations commit defers without rejecting so DeclareEdition can publish first`() =
        runBlocking<Unit> {
            val emptyManifest = manifest(count = 0)
            val repository = Repository(emptyManifest)
            val (transfer, http) = client(
                responseStatus = { action, _ -> if (action == "commit") 409 else 200 },
            ) { action, _ ->
                when (action) {
                    "prepare" -> header(emptyManifest, committed = false)
                    "commit" -> buildJsonObject { put("code", "pending-dependency") }
                    else -> error("Unexpected migration action $action")
                }
            }
            try {
                transfer.sync(repository, publish = true, remoteHead = 0) { true } shouldBe false
                repository.rejections shouldBe emptyMap()
                repository.confirmations shouldBe 0
            } finally {
                http.dispatcher.executorService.shutdown()
            }
        }
}
