package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.ConfirmedMigrationTransfer
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.MigrationContinuityResult
import aniyomi.domain.sync.causal.MigrationLocator
import aniyomi.domain.sync.causal.MigrationPersistence
import aniyomi.domain.sync.causal.MigrationTransferManifest
import aniyomi.domain.sync.causal.MigrationTransferPair
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerPrivacyConfirmation
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import eu.kanade.domain.sync.LibrarySyncProgressUpdate
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.Base64

class LattePrivacyPublicationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a committed activity can publish its pending clear before reconciling redaction`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = Fixture(stack)
            fixture.sync().caughtUp shouldBe true
            fixture.routes shouldBe listOf("control", "append-clear", "control", "read", "ack")
            fixture.confirmed shouldBe true
            fixture.reconciled shouldBe true
            fixture.revision shouldBe 2L
            coVerify(exactly = 1) {
                fixture.repository.confirmServerPublications(
                    match { it.size == 1 && it.single().first.operation.operationId == "clear" },
                    any(),
                )
            }
            coVerify(exactly = 1) { fixture.repository.reconcileServerPrivacy(any(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a missing clear never permits a later operation to bypass its dependency`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = Fixture(stack, barrierAvailable = false)
            val error = runCatching { fixture.sync() }.exceptionOrNull() as LatteSyncFailure
            error.code shouldBe "pending-dependency"
            fixture.routes shouldBe listOf("control")
            fixture.confirmed shouldBe false
            fixture.reconciled shouldBe false
            coVerify(exactly = 0) { fixture.repository.confirmServerPublications(any(), any()) }
            coVerify(exactly = 0) { fixture.repository.reconcileServerPrivacy(any(), any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `reconciling privacy controls reports PREPARING CHANGES progress instead of stalled PUBLISHING`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = Fixture(stack)
            val updates = mutableListOf<LibrarySyncProgressUpdate>()
            fixture.sync(updates::add).caughtUp shouldBe true
            val privacyDone = updates.filter {
                it.phase == LibrarySyncPhase.PREPARING && it.unit == LibrarySyncProgressUnit.CHANGES && it.advanced
            }
            privacyDone.size shouldBe 1
            privacyDone.single().processed shouldBe 1L
            privacyDone.single().total shouldBe 1L
            privacyDone.single().pendingChanges shouldBe 0L
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy-changed during delivery ack refreshes fence and returns nonterminal pass without throwing`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = Fixture(stack, ackPrivacyChangedOnce = true)
        val first = fixture.sync()
        first.caughtUp shouldBe false
        first.appliedRevision shouldBe 2L
        fixture.routes shouldBe listOf("control", "append-clear", "control", "read", "ack-privacy-changed")
        fixture.privacyGeneration shouldBe 2
        val second = fixture.sync()
        second.caughtUp shouldBe true
        second.appliedRevision shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `operation-conflict on privacy reconcile yields to delivery and clears superseded pending control`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = Fixture(stack, conflictWithResolvingDelivery = true)
        val first = fixture.sync()
        first.caughtUp shouldBe false
        first.appliedRevision shouldBe 2L
        fixture.reconciled shouldBe true
        fixture.routes shouldBe listOf("control", "append-clear", "control-conflict", "read", "ack")
        val second = fixture.sync()
        second.caughtUp shouldBe true
        second.appliedRevision shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `operation-conflict without a resolving server control fails without looping`(stack: Stack) =
        runBlocking<Unit> {
            val fixture = Fixture(stack, conflictWithoutResolution = true)
            val error = runCatching { fixture.sync() }.exceptionOrNull() as LatteSyncFailure
            error.code shouldBe "operation-conflict"
            error.httpStatus shouldBe 409
            fixture.reconciled shouldBe false
            fixture.routes shouldBe listOf("control", "append-clear", "control-conflict", "read", "ack")
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `offline suppressed activity unblocks bookmark and clear ahead of already-uploaded history controls`(
        stack: Stack,
    ) = runBlocking<Unit> {
        for (knownConfirmed in listOf(10L, null)) {
            val accountId = sha256("https://issuer.fixture.invalid\u0000owner".encodeToByteArray())
            val edition = EditionKey("collection", stack, 1, "/title")
            val item = ItemKey(edition.id, "/item")
            val cycle = CycleRef("edition-cycle", "item-cycle")
            fun activityAndMarker(seq: Long, id: String): Pair<StoredOperation, StoredOperation> {
                val orig = StoredOperation.create(
                    Operation(
                        "collection",
                        stack,
                        "causal",
                        "phone",
                        seq,
                        id,
                        RecordActivity("session-$seq", item, cycle, 123, 0, emptySet(), "Title", "Item"),
                        context = if (seq > 1L) mapOf("phone" to seq - 1L) else emptyMap(),
                    ),
                )
                val marker = StoredOperation.create(
                    orig.operation.copy(
                        payload = RedactedActivity(
                            id,
                            orig.hash,
                            orig.operation.dot,
                            "session-$seq",
                            editionId = edition.id,
                            itemId = item.id,
                            itemUrlHash = item.urlHash,
                            validation = ActivityValidation(cycle, 0, emptySet()),
                        ),
                    ),
                )
                return orig to marker
            }

            val (_, oldMarker1) = activityAndMarker(1L, "old-activity-1")
            val (_, oldMarker2) = activityAndMarker(2L, "old-activity-2")
            val (_, offlineMarker) = activityAndMarker(11L, "offline-activity")
            val bookmark = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "causal",
                    "phone",
                    12L,
                    "offline-bookmark",
                    SetBookmark(edition.id, item.id, true),
                    context = mapOf("phone" to 11L),
                ),
            )
            val clearBarrier = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "causal",
                    "phone",
                    13L,
                    "offline-clear",
                    ClearHistory(HistoryScope()),
                    context = mapOf("phone" to 12L),
                ),
            )
            val oldControl1 = PrivacyControlRequest.create(accountId, oldMarker1, clearBarrier)
            val oldControl2 = PrivacyControlRequest.create(accountId, oldMarker2, clearBarrier)
            val offlineControl = PrivacyControlRequest.create(accountId, offlineMarker, clearBarrier)

            val reconciledDigests = mutableSetOf<String>()
            var offlineCancelled = false
            var barrierUploaded = false
            var bookmarkUploaded = false
            var revision = 10L
            var privacyGeneration = 0
            val privacyCalls = mutableListOf<Pair<String, Int>>()

            fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
                put("environment", "fixture")
                put("recoveryGeneration", "generation")
                block()
            }
            fun scopeObj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
                put("scopeId", "scope")
                put("epoch", "http")
                put("privacyGeneration", privacyGeneration)
                block()
            }

            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
                var code = 200
                val response = when {
                    request.url.encodedPath == "/v3/session" -> envelope {
                        put("issuer", "https://issuer.fixture.invalid")
                        put("subject", "owner")
                        put("capabilities", JsonArray(emptyList()))
                    }
                    request.url.encodedPath.endsWith("/open") -> scopeObj {
                        put("collectionId", "collection")
                        put("dataEpoch", "causal")
                        put("head", revision)
                        put("floor", 0)
                        put("writer", "phone")
                        put("bootstrap", "events")
                    }
                    request.url.encodedPath.endsWith("privacy:reconcile") -> {
                        val digest = requireNotNull(body).string("requestDigest")
                        when {
                            digest == offlineControl.digest -> {
                                offlineCancelled = true
                                privacyCalls += "offline" to 200
                                scopeObj {
                                    put("requestDigest", digest)
                                    put("outcome", "CANCELLED")
                                    put("commitId", "cancel-commit")
                                }
                            }
                            !barrierUploaded -> {
                                code = 409
                                privacyCalls += "old-409" to 409
                                envelope { put("code", "pending-dependency") }
                            }
                            else -> {
                                privacyGeneration = 1
                                privacyCalls += "old-suppressed" to 200
                                scopeObj {
                                    put("requestDigest", digest)
                                    put("outcome", "SUPPRESSED")
                                    put("commitId", "suppress-$digest")
                                }
                            }
                        }
                    }
                    request.url.encodedPath.endsWith("events:append") -> {
                        offlineCancelled shouldBe true
                        bookmarkUploaded = true
                        barrierUploaded = true
                        revision = 12L
                        scopeObj {
                            put("acceptedCount", 2)
                            put(
                                "confirmations",
                                JsonArray(
                                    listOf(
                                        scopeObj {
                                            put("operationId", bookmark.operation.operationId)
                                            put("writer", "phone")
                                            put("sequence", 12L)
                                            put("operationHash", bookmark.hash)
                                            put("revision", 11L)
                                            put("commitId", "bm-commit")
                                        },
                                        scopeObj {
                                            put("operationId", clearBarrier.operation.operationId)
                                            put("writer", "phone")
                                            put("sequence", 13L)
                                            put("operationHash", clearBarrier.hash)
                                            put("revision", 12L)
                                            put("commitId", "clear-commit")
                                        },
                                    ),
                                ),
                            )
                        }
                    }
                    request.url.encodedPath.endsWith("events:read") -> scopeObj {
                        put("deliveryId", "delivery")
                        put("upperRevision", revision)
                        put("throughRevision", revision)
                        put("privacyComplete", true)
                        put("privacy", JsonArray(emptyList()))
                        put("events", JsonArray(emptyList()))
                    }
                    request.url.encodedPath.endsWith("/acks") -> envelope {
                        put("requestId", requireNotNull(body).string("requestId"))
                    }
                    else -> error("Unexpected fixture route ${request.url.encodedPath}")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()

            val repository = mockk<ServerDeliveryPersistence>()
            every { repository.scope } returns SyncScope("collection", "causal", "phone")
            coEvery { repository.deliveryRevision(any()) } answers { revision }
            coEvery { repository.publicationProgress(any()) } returns knownConfirmed?.let {
                SyncPublicationProgress(pending = 2L, confirmed = it)
            }
            coEvery { repository.publicationTitleProgress(any()) } returns null
            coEvery { repository.nextPublications(any(), any(), any()) } answers {
                when {
                    !offlineCancelled -> emptyList()
                    !barrierUploaded -> listOf(bookmark, clearBarrier)
                    else -> emptyList()
                }
            }
            coEvery { repository.nextPublication(any()) } answers {
                when {
                    !offlineCancelled -> null
                    !barrierUploaded -> bookmark
                    else -> null
                }
            }
            coEvery { repository.prepareDeliveryPrivacy(any()) } answers {
                listOf(oldControl1, oldControl2, offlineControl).filterNot { it.digest in reconciledDigests }
            }
            coEvery { repository.confirmServerPublications(any(), any()) } returns Unit
            coEvery { repository.reconcileServerPrivacy(any(), any(), any()) } coAnswers {
                reconciledDigests += firstArg<PrivacyControlRequest>().digest
            }
            coEvery { repository.applyServerDelivery(any(), any(), any(), any(), any()) } answers {
                secondArg()
            }

            try {
                val tokens = object : LatteAccessTokens {
                    override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
                    override fun invalidate() = Unit
                    override fun reportFailure(code: String) = Unit
                }
                val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
                val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
                val pass = LatteSyncConnection(mockk<Context>(), transport, admission, "installation", "collection") {
                    true
                }.open(stack) { true }.sync(repository, true, { true })

                pass.caughtUp shouldBe true
                offlineCancelled shouldBe true
                bookmarkUploaded shouldBe true
                barrierUploaded shouldBe true
                reconciledDigests shouldBe setOf(oldControl1.digest, oldControl2.digest, offlineControl.digest)
                if (knownConfirmed != null) {
                    // Prioritized unsent offline marker runs FIRST (zero wasted 409s before CANCELLED!).
                    privacyCalls.first() shouldBe ("offline" to 200)
                }
            } finally {
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `privacy-reconcile-batch-v1 batches confirmed controls and handles partial pending-dependency`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val accountId = sha256("https://issuer.fixture.invalid\u0000owner".encodeToByteArray())
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val cycle = CycleRef("edition-cycle", "item-cycle")
        fun markerFor(seq: Long, id: String): StoredOperation {
            val orig = StoredOperation.create(
                Operation(
                    "collection",
                    stack,
                    "causal",
                    "phone",
                    seq,
                    id,
                    RecordActivity("session-$seq", item, cycle, 123, 0, emptySet(), "Title", "Item"),
                    context = if (seq > 1L) mapOf("phone" to seq - 1L) else emptyMap(),
                ),
            )
            return StoredOperation.create(
                orig.operation.copy(
                    payload = RedactedActivity(
                        id,
                        orig.hash,
                        orig.operation.dot,
                        "session-$seq",
                        editionId = edition.id,
                        itemId = item.id,
                        itemUrlHash = item.urlHash,
                        validation = ActivityValidation(cycle, 0, emptySet()),
                    ),
                ),
            )
        }

        val barrier1 = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                10L,
                "clear-1",
                ClearHistory(HistoryScope()),
                context = mapOf("phone" to 9L),
            ),
        )
        val barrier2 = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                12L,
                "clear-2",
                ClearHistory(HistoryScope()),
                context = mapOf("phone" to 11L),
            ),
        )
        val c1 = PrivacyControlRequest.create(accountId, markerFor(1L, "act-1"), barrier1)
        val c2 = PrivacyControlRequest.create(accountId, markerFor(2L, "act-2"), barrier1)
        val c3 = PrivacyControlRequest.create(accountId, markerFor(3L, "act-3"), barrier2)
        val c4 = PrivacyControlRequest.create(accountId, markerFor(4L, "act-4"), barrier2)

        val reconciledDigests = mutableSetOf<String>()
        var barrier2Uploaded = false
        var revision = 10L
        var privacyGeneration = 1
        val batchSizes = mutableListOf<Int>()
        val repoBatchSizes = mutableListOf<Int>()

        fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "generation")
            block()
        }
        fun scopeObj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
            put("scopeId", "scope")
            put("epoch", "http")
            put("privacyGeneration", privacyGeneration)
            block()
        }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val response = when {
                request.url.encodedPath == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(listOf(JsonPrimitive("privacy-reconcile-batch-v1"))))
                }
                request.url.encodedPath.endsWith("/open") -> scopeObj {
                    put("collectionId", "collection")
                    put("dataEpoch", "causal")
                    put("head", revision)
                    put("floor", 0)
                    put("writer", "phone")
                    put("bootstrap", "events")
                }
                request.url.encodedPath.endsWith("privacy:reconcile-batch") -> {
                    val items = requireNotNull(body).getValue("controls").jsonArray
                    batchSizes += items.size
                    val reconciled = mutableListOf<kotlinx.serialization.json.JsonObject>()
                    var hitPending = false
                    for (raw in items) {
                        val digest = raw.jsonObject.string("requestDigest")
                        if ((digest == c3.digest || digest == c4.digest) && !barrier2Uploaded) {
                            hitPending = true
                            break
                        }
                        reconciled += scopeObj {
                            put("requestDigest", digest)
                            put("outcome", "SUPPRESSED")
                            put("commitId", "commit-$digest")
                        }
                    }
                    scopeObj {
                        put("reconciled", JsonArray(reconciled))
                        if (hitPending) {
                            put("remainingError", buildJsonObject { put("code", "pending-dependency") })
                        } else {
                            put("remainingError", JsonNull)
                        }
                    }
                }
                request.url.encodedPath.endsWith("events:append") -> {
                    barrier2Uploaded = true
                    revision = 11L
                    scopeObj {
                        put("acceptedCount", 1)
                        put(
                            "confirmations",
                            JsonArray(
                                listOf(
                                    scopeObj {
                                        put("operationId", barrier2.operation.operationId)
                                        put("writer", "phone")
                                        put("sequence", 12L)
                                        put("operationHash", barrier2.hash)
                                        put("revision", 11L)
                                        put("commitId", "clear-2-commit")
                                    },
                                ),
                            ),
                        )
                    }
                }
                request.url.encodedPath.endsWith("events:read") -> scopeObj {
                    put("deliveryId", "delivery")
                    put("upperRevision", revision)
                    put("throughRevision", revision)
                    put("privacyComplete", true)
                    put("privacy", JsonArray(emptyList()))
                    put("events", JsonArray(emptyList()))
                }
                request.url.encodedPath.endsWith("/acks") -> envelope {
                    put("requestId", requireNotNull(body).string("requestId"))
                }
                else -> error("Unexpected fixture route ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()

        val repository = mockk<ServerDeliveryPersistence>()
        every { repository.scope } returns SyncScope("collection", "causal", "phone")
        coEvery { repository.deliveryRevision(any()) } answers { revision }
        coEvery { repository.publicationProgress(any()) } returns SyncPublicationProgress(pending = 1L, confirmed = 10L)
        coEvery { repository.publicationTitleProgress(any()) } returns null
        coEvery { repository.nextPublications(any(), any(), any()) } answers {
            if (barrier2Uploaded) emptyList() else listOf(barrier2)
        }
        coEvery { repository.nextPublication(any()) } answers {
            if (barrier2Uploaded) null else barrier2
        }
        coEvery { repository.prepareDeliveryPrivacy(any()) } answers {
            listOf(c1, c2, c3, c4).filterNot { it.digest in reconciledDigests }
        }
        coEvery { repository.confirmServerPublications(any(), any()) } returns Unit
        coEvery { repository.reconcileServerPrivacyBatch(any(), any()) } coAnswers {
            val pairs = firstArg<List<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>>()
            repoBatchSizes += pairs.size
            pairs.forEach { (req, _) -> reconciledDigests += req.digest }
        }
        coEvery { repository.applyServerDelivery(any(), any(), any(), any(), any()) } answers { secondArg() }

        try {
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            admission.supportsPrivacyReconcileBatch shouldBe true
            val pass = LatteSyncConnection(mockk<Context>(), transport, admission, "installation", "collection") {
                true
            }.open(stack) { true }.sync(repository, true, { true })

            pass.caughtUp shouldBe true
            barrier2Uploaded shouldBe true
            reconciledDigests shouldBe setOf(c1.digest, c2.digest, c3.digest, c4.digest)
            // First batch sent all 4, committed prefix [c1, c2] on partial pending-dependency;
            // after barrier2 uploaded, second batch reconciled [c3, c4] in 1 call!
            batchSizes shouldBe listOf(4, 2)
            repoBatchSizes shouldBe listOf(2, 2)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `ack-out-of-range during delivery ack refreshes fence and returns nonterminal pass without throwing`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val fixture = Fixture(stack, ackErrorCodeOnce = "ack-out-of-range")
        val first = fixture.sync()
        first.caughtUp shouldBe false
        first.appliedRevision shouldBe 2L
        fixture.routes shouldBe listOf("control", "append-clear", "control", "read", "ack-out-of-range")
        val second = fixture.sync()
        second.caughtUp shouldBe true
        second.appliedRevision shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `stale-fence retry after skipped open re-runs pre-publish migration retirements`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val op = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                2L,
                "bm-1",
                SetBookmark(edition.id, item.id, true),
                context = mapOf("phone" to 1L),
            ),
        )
        val migManifest = MigrationTransferManifest(
            "mig-1",
            "causal",
            MigrationLocator(1L, "/old"),
            MigrationLocator(2L, "/new"),
            true,
            listOf(MigrationTransferPair("/old-0", "/new-0", "a".repeat(64), "b".repeat(64))),
        )
        val migDigest = latteMigrationDigest(migManifest, latteMigrationPages(migManifest))
        var revision = 1L
        var published = false
        var retired = false
        var appendAttempts = 0
        var openCount = 0
        val routes = mutableListOf<String>()
        var privacyGeneration = 0

        fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "generation")
            block()
        }
        fun scopeObj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
            put("scopeId", "scope")
            put("epoch", "http")
            put("privacyGeneration", privacyGeneration)
            block()
        }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            var code = 200
            val response = when {
                request.url.encodedPath == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(emptyList()))
                }
                request.url.encodedPath.endsWith("/open") -> {
                    openCount++
                    routes += "open-$openCount"
                    scopeObj {
                        put("collectionId", "collection")
                        put("dataEpoch", "causal")
                        put("head", revision)
                        put("floor", 0)
                        put("writer", "phone")
                        put("bootstrap", "events")
                        put("capabilities", JsonArray(listOf(JsonPrimitive(MIGRATION_LIFECYCLE_CAPABILITY))))
                        put("migrationHead", 0)
                    }
                }
                request.url.encodedPath.endsWith(":retire") -> {
                    routes += "retire"
                    if (appendAttempts == 0) {
                        code = 409
                        privacyGeneration = 1
                        envelope { put("code", "fence-stale") }
                    } else {
                        retired = true
                        scopeObj {
                            put("migrationId", "mig-1")
                            put("dataEpoch", "causal")
                            put(
                                "source",
                                buildJsonObject {
                                    put("sourceId", "1")
                                    put("url", "/old")
                                },
                            )
                            put(
                                "destination",
                                buildJsonObject {
                                    put("sourceId", "2")
                                    put("url", "/new")
                                },
                            )
                            put("replacesSource", true)
                            put("pairCount", 1)
                            put("pageCount", 1)
                            put("revision", 2)
                            put("digest", migDigest)
                            put("routeState", "RETIRED")
                            put("commitRevision", 1)
                            put("statusRevision", 2)
                        }
                    }
                }
                request.url.encodedPath.endsWith("events:append") -> {
                    appendAttempts++
                    routes += "append-$appendAttempts"
                    if (appendAttempts == 1) {
                        code = 409
                        privacyGeneration = 1
                        envelope { put("code", "fence-stale") }
                    } else {
                        published = true
                        revision = 2L
                        scopeObj {
                            put("acceptedCount", 1)
                            put(
                                "confirmations",
                                JsonArray(
                                    listOf(
                                        scopeObj {
                                            put("operationId", op.operation.operationId)
                                            put("writer", "phone")
                                            put("sequence", 2L)
                                            put("operationHash", op.hash)
                                            put("revision", 2L)
                                            put("commitId", "bm-commit")
                                        },
                                    ),
                                ),
                            )
                        }
                    }
                }
                request.url.encodedPath.endsWith("events:read") -> scopeObj {
                    put("deliveryId", "delivery")
                    put("upperRevision", revision)
                    put("throughRevision", revision)
                    put("privacyComplete", true)
                    put("privacy", JsonArray(emptyList()))
                    put("events", JsonArray(emptyList()))
                }
                request.url.encodedPath.endsWith("/acks") -> envelope {
                    put("requestId", requireNotNull(body).string("requestId"))
                }
                else -> error("Unexpected route ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()

        val repository = mockk<ServerDeliveryPersistence>(
            moreInterfaces = arrayOf(MigrationTransferPersistence::class, MigrationPersistence::class),
        )
        val migrations = repository as MigrationTransferPersistence
        val migrationPersistence = repository as MigrationPersistence
        every { repository.scope } returns SyncScope("collection", "causal", "phone")
        coEvery { repository.deliveryRevision(any()) } answers { revision }
        coEvery { repository.publicationProgress(any()) } returns null
        coEvery { repository.publicationTitleProgress(any()) } returns null
        coEvery { repository.nextPublications(any(), any(), any()) } answers {
            if (published) emptyList() else listOf(op)
        }
        coEvery { repository.nextPublication(any()) } answers { if (published) null else op }
        coEvery { repository.prepareDeliveryPrivacy(any()) } returns emptyList()
        coEvery { repository.confirmServerPublications(any(), any()) } returns Unit
        coEvery { repository.applyServerDelivery(any(), any(), any(), any(), any()) } answers { secondArg() }
        coEvery { repository.secondaryContentWitness(any()) } returns null
        coEvery { migrationPersistence.reconcileMigrationContinuity(any()) } returns MigrationContinuityResult()
        coEvery { migrations.pendingMigrationRetirements(any(), any()) } answers {
            // Only present after appendAttempts >= 1 (simulating stale-fence retry needing pre-publish retirement!).
            if (appendAttempts >= 1 && !retired) {
                listOf(ConfirmedMigrationTransfer(migManifest, 1L, migDigest))
            } else {
                emptyList()
            }
        }
        coEvery { migrations.confirmMigrationRetirement(any(), any()) } coAnswers { retired = true }
        coEvery { migrations.pendingMigrationTransfers(any(), any()) } returns emptyList()
        coEvery { migrations.migrationTransferRevision(any()) } returns 0L
        coEvery { migrations.prepareMigrationTransferContext(any(), any()) } returns Unit
        coEvery { migrations.completeMigrationTransferContext(any()) } returns Unit

        try {
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            val stream = LatteSyncConnection(mockk<Context>(), transport, admission, "installation", "collection") {
                true
            }.open(stack) { true }
            // Pass 1 consumes freshlyOpened so Pass 2 takes the skippedPreAppendOpen fast path.
            val prevPublished = published
            published = true
            stream.sync(repository, true, { true })
            published = prevPublished

            // Pass 2 skips /open, hits fence-stale on append-1, refreshes fence, AND re-runs retire before append-2!
            routes.clear()
            stream.sync(repository, true, { true })
            retired shouldBe true
            published shouldBe true
            routes.indexOf("retire") shouldBe (routes.indexOf("append-2") - 1)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    private class Fixture(
        val stack: Stack,
        barrierAvailable: Boolean = true,
        private val ackPrivacyChangedOnce: Boolean = false,
        private val ackErrorCodeOnce: String? = null,
        private val conflictWithResolvingDelivery: Boolean = false,
        private val conflictWithoutResolution: Boolean = false,
    ) {
        val routes = mutableListOf<String>()
        var confirmed = false
        var reconciled = false
        var revision = 1L
        var privacyGeneration = 0
        private var ackConflictInjected = false
        private val edition = EditionKey("collection", stack, 1, "/title")
        private val item = ItemKey(edition.id, "/item")
        private val cycle = CycleRef("edition-cycle", "item-cycle")
        private val original = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                1,
                "activity",
                RecordActivity("session", item, cycle, 123, 0, emptySet(), "Title", "Item"),
            ),
        )
        private val marker = StoredOperation.create(
            original.operation.copy(
                payload = RedactedActivity(
                    "activity",
                    original.hash,
                    original.operation.dot,
                    "session",
                    editionId = edition.id,
                    itemId = item.id,
                    itemUrlHash = item.urlHash,
                    validation = ActivityValidation(cycle, 0, emptySet()),
                ),
            ),
        )
        private val barrier = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "phone",
                2,
                "clear",
                ClearHistory(HistoryScope(edition.id)),
                context = mapOf("phone" to 1),
            ),
        )
        private val later = StoredOperation.create(
            barrier.operation.copy(sequence = 3, operationId = "later", context = mapOf("phone" to 2)),
        )
        private val control = PrivacyControlRequest.create(
            sha256("https://issuer.fixture.invalid\u0000owner".encodeToByteArray()),
            marker,
            barrier,
        )
        private val peerBarrier = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                "tablet",
                1,
                "peer-clear",
                ClearHistory(HistoryScope(edition.id)),
                context = mapOf("phone" to 1),
            ),
        )
        private val peerControl = PrivacyControlRequest.create(
            sha256("https://issuer.fixture.invalid\u0000owner".encodeToByteArray()),
            marker,
            peerBarrier,
        )
        val repository = mockk<ServerDeliveryPersistence>()
        private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "generation")
            block()
        }
        private fun scope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
            put("scopeId", "scope")
            put("epoch", "http")
            put("privacyGeneration", maxOf(privacyGeneration, if (confirmed) 1 else 0))
            block()
        }
        private fun confirmation() = scope {
            put("operationId", "clear")
            put("writer", "phone")
            put("sequence", 2)
            put("operationHash", barrier.hash)
            put("revision", 2)
            put("commitId", "clear-commit")
        }
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            var code = 200
            val response = when {
                request.url.encodedPath == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put("capabilities", JsonArray(emptyList()))
                }
                request.url.encodedPath.endsWith("/open") -> scope {
                    put("collectionId", "collection")
                    put("dataEpoch", "causal")
                    put("head", if (confirmed) 2 else 1)
                    put("floor", 0)
                    put("writer", "phone")
                    put("bootstrap", "events")
                }
                request.url.encodedPath.endsWith("privacy:reconcile") -> {
                    if (!confirmed) {
                        routes += "control"
                        code = 409
                        envelope { put("code", "pending-dependency") }
                    } else if (conflictWithResolvingDelivery || conflictWithoutResolution) {
                        routes += "control-conflict"
                        code = 409
                        envelope { put("code", "operation-conflict") }
                    } else {
                        routes += "control"
                        scope {
                            put("requestDigest", control.digest)
                            put("outcome", "SUPPRESSED")
                            put("commitId", "control-commit")
                        }
                    }
                }
                request.url.encodedPath.endsWith("events:append") -> {
                    routes += "append-clear"
                    requireNotNull(body).getValue("operations") shouldBe JsonArray(listOf(latteOperationWire(barrier)))
                    confirmed = true
                    scope {
                        put("acceptedCount", 1)
                        put("confirmations", JsonArray(listOf(confirmation())))
                    }
                }
                request.url.encodedPath.endsWith("events:read") -> {
                    routes += "read"
                    val deliveredPrivacy = if (conflictWithResolvingDelivery) {
                        listOf(
                            buildJsonObject {
                                put("controlWireBase64", Base64.getEncoder().encodeToString(peerControl.bytes()))
                                put(
                                    "confirmation",
                                    scope {
                                        put("requestDigest", peerControl.digest)
                                        put("outcome", "SUPPRESSED")
                                        put("commitId", "peer-control-commit")
                                    },
                                )
                            },
                        )
                    } else {
                        emptyList()
                    }
                    scope {
                        put("deliveryId", "delivery")
                        put("upperRevision", 2)
                        put("throughRevision", 2)
                        put("privacyComplete", true)
                        put("privacy", JsonArray(deliveredPrivacy))
                        put(
                            "events",
                            JsonArray(
                                listOf(
                                    buildJsonObject {
                                        put("operation", latteOperationWire(barrier))
                                        put("confirmation", confirmation())
                                    },
                                ),
                            ),
                        )
                    }
                }
                request.url.encodedPath.endsWith("/acks") -> {
                    val injectedCode = ackErrorCodeOnce ?: if (ackPrivacyChangedOnce) "privacy-changed" else null
                    if (injectedCode != null && !ackConflictInjected) {
                        ackConflictInjected = true
                        if (injectedCode == "privacy-changed") privacyGeneration = 2
                        routes += if (injectedCode == "privacy-changed") "ack-privacy-changed" else injectedCode
                        code = 409
                        envelope { put("code", injectedCode) }
                    } else {
                        routes += "ack"
                        envelope { put("requestId", requireNotNull(body).string("requestId")) }
                    }
                }
                else -> error("Unexpected fixture route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()

        init {
            every { repository.scope } returns SyncScope("collection", "causal", "phone")
            coEvery { repository.deliveryRevision(any()) } answers { revision }
            coEvery { repository.publicationProgress(any()) } returns null
            coEvery { repository.publicationTitleProgress(any()) } returns null
            coEvery { repository.nextPublications(any(), any(), any()) } answers {
                if (confirmed) emptyList() else listOf(if (barrierAvailable) barrier else later)
            }
            coEvery { repository.nextPublication(any()) } answers {
                if (confirmed) {
                    null
                } else if (barrierAvailable) {
                    barrier
                } else {
                    later
                }
            }
            coEvery { repository.prepareDeliveryPrivacy(any()) } answers {
                if (reconciled) emptyList() else listOf(control)
            }
            coEvery { repository.confirmServerPublications(any(), any()) } returns Unit
            coEvery { repository.reconcileServerPrivacy(control, any(), any()) } coAnswers {
                reconciled = true
                Unit
            }
            coEvery { repository.applyServerDelivery(any(), any(), any(), any(), any()) } coAnswers {
                val deliveredControls = arg<List<aniyomi.domain.sync.causal.SyncDeliveryPrivacy>>(3)
                if (deliveredControls.any { it.request.marker.operation.operationId == "activity" }) {
                    reconciled = true
                }
                revision = secondArg()
                revision
            }
        }

        suspend fun sync(
            onProgress: (LibrarySyncProgressUpdate) -> Unit = {},
        ): eu.kanade.domain.sync.LibrarySyncPass {
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            return LatteSyncConnection(mockk<Context>(), transport, admission, "installation", "collection") { true }
                .open(stack) { true }.sync(repository, true, { true }, onProgress)
        }
    }
}
