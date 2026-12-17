package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPublicationProgress
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerConfirmation
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import eu.kanade.domain.sync.LibrarySyncHealth
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgress
import eu.kanade.domain.sync.LibrarySyncProgressUpdate
import eu.kanade.domain.sync.LibrarySyncStream
import eu.kanade.domain.sync.LibrarySyncWaitCursor
import eu.kanade.domain.sync.LibrarySyncWaitHint
import eu.kanade.domain.sync.advance
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Base64

class LatteSyncProgressIntegrationTest {
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `delivery preserves original bytes and hash until its durable application`(stack: Stack) = runBlocking<Unit> {
        val stored = operation("source", stack = stack)
        val fixture = Fixture(head = 1, readOperation = stored)
        fixture.stream(stack).sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true

        coVerify(exactly = 1) {
            fixture.repository.applyServerDelivery(
                0,
                1,
                match { records ->
                    records.size == 1 &&
                        records.single().stored == stored &&
                        records.single().originalHash == stored.hash &&
                        records.single().revision == 1L
                },
                emptyList(),
                any(),
            )
        }
        fixture.revision shouldBe 1L
        fixture.ackCalls shouldBe 1
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "operationId", "writer", "sequence", "string-sequence", "operationHash", "wireBase64", "oversized-wire",
            "confirmation-operationId", "confirmation-writer", "confirmation-sequence", "confirmation-operationHash",
        ],
    )
    fun `invalid delivery metadata never reaches SQLite or acknowledgement`(field: String) = runBlocking<Unit> {
        for (stack in Stack.entries) {
            val fixture = Fixture(head = 1, readOperation = operation("source", stack = stack))
            fixture.transformRecord = { record ->
                val container = if (field.startsWith("confirmation-")) "confirmation" else "operation"
                val key = when (field) {
                    "string-sequence" -> "sequence"
                    "oversized-wire" -> "wireBase64"
                    else -> field.removePrefix("confirmation-")
                }
                val invalid = when (field) {
                    "sequence", "confirmation-sequence" -> JsonPrimitive(2)
                    "string-sequence" -> JsonPrimitive("1")
                    "operationHash", "confirmation-operationHash" -> JsonPrimitive("0".repeat(64))
                    "wireBase64" -> JsonPrimitive(Base64.getEncoder().encodeToString("{}".encodeToByteArray()))
                    "oversized-wire" -> JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(65_537)))
                    else -> JsonPrimitive("different")
                }
                JsonObject(record + (container to JsonObject(record.getValue(container).jsonObject + (key to invalid))))
            }

            val stream = fixture.stream(stack)
            runCatching {
                stream.sync(fixture.repository, false, { true }, fixture.updates::add)
            }.exceptionOrNull() shouldNotBe null
            fixture.revision shouldBe 0L
            fixture.ackCalls shouldBe 0
            coVerify(exactly = 0) { fixture.repository.applyServerDelivery(any(), any(), any(), any(), any()) }
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `an acknowledged unchanged stack avoids empty delivery and acknowledgement`(stack: Stack) = runBlocking<Unit> {
        val fixture = Fixture(head = 7, initialRevision = 7, caughtUp = true, supportsDeliveryStatus = true)
        fixture.stream(stack).sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.reads.size shouldBe 0
        fixture.ackCalls shouldBe 0
        fixture.opens.last().getValue("knownDelivery").jsonObject.long("revision") shouldBe 7L
        fixture.opens.last().getValue("knownDelivery").jsonObject.string("writer") shouldBe "phone"
        coVerify(exactly = 0) { fixture.repository.applyServerDelivery(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an unchanged response never skips delivery after a local publication`() = runBlocking<Unit> {
        val fixture = Fixture(
            head = 1,
            initialRevision = 1,
            publication = operation("phone"),
            caughtUp = true,
            supportsDeliveryStatus = true,
        )
        fixture.stream().sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.appendCalls shouldBe 1
        fixture.reads.size shouldBe 1
        fixture.ackCalls shouldBe 1
    }

    @Test
    fun `an unchanged response with a different privacy generation still reads controls`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0, caughtUp = true, supportsDeliveryStatus = true)
        val stream = fixture.stream()
        fixture.openPrivacyGeneration = 1
        stream.sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.reads.size shouldBe 1
        fixture.ackCalls shouldBe 1
    }

    @Test
    fun `an unchanged response cannot hide a head beyond the applied cursor`() = runBlocking<Unit> {
        val fixture = Fixture(
            head = 1,
            readOperation = operation("source"),
            caughtUp = true,
            supportsDeliveryStatus = true,
        )
        fixture.stream().sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.reads.size shouldBe 1
        fixture.revision shouldBe 1L
    }

    @Test
    fun `a server without delivery status capability keeps the original open request and delivery flow`() =
        runBlocking<Unit> {
            val fixture = Fixture(head = 0, caughtUp = true)
            fixture.stream().sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true
            fixture.opens.all { "knownDelivery" !in it } shouldBe true
            fixture.reads.size shouldBe 1
            fixture.ackCalls shouldBe 1
        }

    @Test
    fun `a publication queued after draining prevents the unchanged shortcut`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0, caughtUp = true, supportsDeliveryStatus = true)
        coEvery { fixture.repository.nextPublication(any()) } returns operation("phone")
        fixture.stream().sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        fixture.reads.size shouldBe 1
        fixture.ackCalls shouldBe 1
    }

    @Test
    fun `upload advances only after the confirmation transaction and repeated passes do not confirm it twice`() =
        runBlocking<Unit> {
            val operation = operation("phone")
            val fixture = Fixture(head = 1, readOperation = operation, publication = operation)
            coEvery { fixture.repository.nextPublication(any()) } returns null
            val stream = fixture.stream()
            val report: (LibrarySyncProgressUpdate) -> Unit = { update ->
                if (update.phase == LibrarySyncPhase.PUBLISHING && update.processed == 1L) {
                    fixture.confirmed shouldBe 1L
                }
                fixture.updates += update
            }
            stream.sync(fixture.repository, true, { true }, report).caughtUp shouldBe true
            val upload = fixture.updates.filter { it.phase == LibrarySyncPhase.PUBLISHING }
            upload.map { it.processed } shouldBe listOf(0L, 1L)
            upload.map { it.total } shouldBe listOf(1L, 1L)
            upload.map { it.advanced } shouldBe listOf(false, true)
            stream.sync(fixture.repository, true, { true }, report).caughtUp shouldBe true
            fixture.updates.count { it.phase == LibrarySyncPhase.PUBLISHING && it.advanced } shouldBe 1
            fixture.appendCalls shouldBe 1
            coVerify(exactly = 1) { fixture.repository.confirmServerPublications(any(), any()) }
        }

    @Test
    fun `all upload batches finish before the first delivery page and acknowledgement`() = runBlocking<Unit> {
        val fixture = Fixture(head = 17, advancing = true, publication = operation("phone"), publicationCount = 17)
        val stream = fixture.stream()
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        fixture.confirmed shouldBe 16L
        fixture.reads.size shouldBe 0
        fixture.ackCalls shouldBe 0
        fixture.updates.none { it.phase == LibrarySyncPhase.DOWNLOADING } shouldBe true
        fixture.onRead = { fixture.confirmed shouldBe 17L }
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        fixture.confirmed shouldBe 17L
        fixture.reads.size shouldBe 16
        fixture.ackCalls shouldBe 16
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.revision shouldBe 17L
        fixture.appendCalls shouldBe 17
    }

    @Test
    fun `a remote privacy change reconciles delivery without switching the upload presentation`() = runBlocking<Unit> {
        val fixture = Fixture(head = 1, readOperation = operation("source"), publication = operation("phone"))
        fixture.failAppendForPrivacy = true
        fixture.onRead = { fixture.failAppendForPrivacy = false }
        val stream = fixture.stream()
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        fixture.confirmed shouldBe 0L
        fixture.revision shouldBe 1L
        fixture.ackCalls shouldBe 1
        fixture.updates.none {
            it.phase in setOf(LibrarySyncPhase.DOWNLOADING, LibrarySyncPhase.APPLYING)
        } shouldBe true
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe true
        fixture.confirmed shouldBe 1L
        fixture.appendCalls shouldBe 2
    }

    @Test
    fun `privacy rejection after a confirmed prefix preserves that prefix and reconciles`() = runBlocking<Unit> {
        val operation = operation("phone")
        val fixture = Fixture(head = 1, readOperation = operation, publication = operation, publicationCount = 2)
        fixture.privacyErrorAfterConfirmation = true
        fixture.stream().sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        fixture.confirmed shouldBe 1L
        fixture.revision shouldBe 1L
        fixture.ackCalls shouldBe 1
        fixture.updates.last { it.phase == LibrarySyncPhase.PUBLISHING }.pendingChanges shouldBe 1L
        fixture.updates.none {
            it.phase in setOf(LibrarySyncPhase.DOWNLOADING, LibrarySyncPhase.APPLYING)
        } shouldBe true
        coVerify(exactly = 1) { fixture.repository.confirmServerPublications(any(), any()) }
    }

    @Test
    fun `an expired owner between upload chunks cannot publish or read the remaining changes`() = runBlocking<Unit> {
        val fixture = Fixture(head = 17, publication = operation("phone"), publicationCount = 17)
        val stream = fixture.stream()
        stream.sync(fixture.repository, true, { true }, fixture.updates::add).caughtUp shouldBe false
        val result = runCatching { stream.sync(fixture.repository, true, { false }, fixture.updates::add) }
        result.isFailure shouldBe true
        fixture.confirmed shouldBe 16L
        fixture.appendCalls shouldBe 16
        fixture.reads.size shouldBe 0
    }

    @Test
    fun `an empty acknowledged check does not reopen the current library progress card`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0)
        fixture.stream().sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true
        var displayed = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT, lastCheckedAt = 10)
        for (update in fixture.updates) {
            displayed = displayed.advance(update, 20)
            displayed.displayCurrent shouldBe true
            displayed.health shouldBe LibrarySyncHealth.ACTIVE
            displayed.lastCheckedAt shouldBe 10L
        }
        fixture.ackCalls shouldBe 1
    }

    @Test
    fun `an incomplete privacy delivery exposes work even when its event revision does not move`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0, privacyComplete = false)
        fixture.stream().sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe false
        var displayed = LibrarySyncProgress(health = LibrarySyncHealth.CURRENT)
        for (update in fixture.updates) displayed = displayed.advance(update, 20)
        displayed.displayCurrent shouldBe false
        fixture.updates.filter { it.phase == LibrarySyncPhase.APPLYING }.all { !it.quiet } shouldBe true
        fixture.ackCalls shouldBe 16
    }

    @Test
    fun `an HTTP acknowledgement failure never reports committed delivery as newly acknowledged progress`() =
        runBlocking<Unit> {
            val fixture = Fixture(head = 1, readOperation = operation("source"))
            fixture.failAck = true
            val stream = fixture.stream()
            val failure = runCatching {
                stream.sync(fixture.repository, false, { true }, fixture.updates::add)
            }.exceptionOrNull()
            failure?.message shouldBe "maintenance"
            fixture.ackCalls shouldBe 1
            fixture.revision shouldBe 1L
            coVerify(exactly = 1) { fixture.repository.applyServerDelivery(any(), any(), any(), any(), any()) }
            fixture.updates.none { it.advanced } shouldBe true
            fixture.updates.none { it.processed == 1L } shouldBe true
            fixture.failAck = false
            fixture.updates.clear()
            stream.sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe true
            fixture.updates.last().processed shouldBe 1L
            fixture.updates.last().total shouldBe 1L
            fixture.updates.none { it.advanced } shouldBe true
        }

    @Test
    fun `a failed SQLite publication confirmation cannot advance a bar after a successful append response`() =
        runBlocking<Unit> {
            val fixture = Fixture(head = 1, publication = operation("phone"))
            fixture.failConfirmation = true
            val failure = runCatching {
                fixture.stream().sync(fixture.repository, true, { true }, fixture.updates::add)
            }.exceptionOrNull()
            failure?.message shouldBe "Injected confirmation transaction failure"
            fixture.appendCalls shouldBe 1
            fixture.confirmed shouldBe 0L
            fixture.updates.none { it.advanced } shouldBe true
            fixture.updates.last { it.phase == LibrarySyncPhase.PUBLISHING }.processed shouldBe 0L
            coVerify(exactly = 1) { fixture.repository.publicationProgress(any()) }
            coVerify(exactly = 1) { fixture.repository.confirmServerPublications(any(), any()) }
        }

    @Test
    fun `sixteen page passes resume real committed revisions against the same upper cut`() =
        runBlocking<Unit> {
            val fixture = Fixture(head = 300, initialRevision = 100, advancing = true)
            val stream = fixture.stream()
            repeat(2) { pass ->
                fixture.updates.clear()
                stream.sync(fixture.repository, false, { true }, fixture.updates::add).caughtUp shouldBe false
                fixture.updates.first { it.phase == LibrarySyncPhase.DOWNLOADING }.let { update ->
                    update.processed shouldBe 100L + pass * 16
                    update.total shouldBe 300L
                    update.advanced shouldBe false
                }
            }
            fixture.reads.size shouldBe 32
            fixture.ackCalls shouldBe 32
            fixture.reads.forEachIndexed { index, request -> request.long("afterRevision") shouldBe 100L + index }
            fixture.revision shouldBe 132L
            fixture.reads.filterIndexed { index, _ -> index % 16 != 0 }.forEach {
                it.long("upperRevision") shouldBe 300L
            }
            fixture.updates.none { it.processed == it.total && it.total != null } shouldBe true
        }

    @Test
    fun `contiguous self-ack capability advances delivery locally without redundant reads while gaps still read`() =
        runBlocking<Unit> {
            val op = operation("phone")
            val contiguous = Fixture(
                head = 0,
                initialRevision = 0,
                publication = op,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
            )
            contiguous.stream().sync(contiguous.repository, true, { true }, contiguous.updates::add)
                .caughtUp shouldBe true
            contiguous.appendCalls shouldBe 1
            contiguous.appends.single()["selfAck"]?.jsonPrimitive?.content shouldBe "true"
            contiguous.reads.size shouldBe 0
            contiguous.ackCalls shouldBe 0
            contiguous.revision shouldBe 1L
            coVerify(exactly = 1) {
                contiguous.repository.confirmServerPublicationsAndApplyDelivery(
                    any(),
                    0L,
                    1L,
                    match { it.size == 1 && it.single().revision == 1L },
                    emptyList(),
                    any(),
                )
            }
            coVerify(exactly = 0) { contiguous.repository.confirmServerPublications(any(), any()) }
            coVerify(exactly = 0) { contiguous.repository.applyServerDelivery(any(), any(), any(), any(), any()) }

            val unackedByServer = Fixture(
                head = 1,
                initialRevision = 0,
                publication = op,
                readOperation = op,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                omitSelfAckedThrough = true,
            )
            unackedByServer.stream().sync(unackedByServer.repository, true, { true }, unackedByServer.updates::add)
                .caughtUp shouldBe true
            unackedByServer.appendCalls shouldBe 1
            unackedByServer.appends.single()["selfAck"]?.jsonPrimitive?.content shouldBe "true"
            unackedByServer.reads.size shouldBe 1
            unackedByServer.ackCalls shouldBe 1
            unackedByServer.revision shouldBe 1L

            val gapped = Fixture(
                head = 2,
                initialRevision = 0,
                publication = op,
                advancing = true,
                caughtUp = false,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                appendRevisionOffset = 1,
            )
            gapped.stream().sync(gapped.repository, true, { true }, gapped.updates::add).caughtUp shouldBe true
            gapped.appendCalls shouldBe 1
            gapped.reads.size shouldBe 2
            gapped.revision shouldBe 2L
        }

    @Test
    fun `cached fence skips pre-append open and falls back to open plus retry on 409 stale fence`() =
        runBlocking<Unit> {
            val op = operation("phone")
            val happy = Fixture(
                head = 0,
                initialRevision = 0,
                publication = op,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
            )
            val happyStream = happy.stream()
            happy.opens.size shouldBe 1
            happyStream.sync(happy.repository, true, { true }, happy.updates::add).caughtUp shouldBe true
            happy.opens.size shouldBe 1
            happy.appendCalls shouldBe 1
            happy.reads.size shouldBe 0
            happy.ackCalls shouldBe 0

            val fallback = Fixture(
                head = 0,
                initialRevision = 0,
                publication = op,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                failFirstAppendWith = 409 to "replay-required",
            )
            val fallbackStream = fallback.stream()
            fallback.opens.size shouldBe 1
            fallbackStream.sync(fallback.repository, true, { true }, fallback.updates::add).caughtUp shouldBe true
            fallback.opens.size shouldBe 2
            fallback.appendCalls shouldBe 2
            fallback.reads.size shouldBe 0
            fallback.revision shouldBe 1L
        }

    @Test
    fun `initial open response is reused once without a duplicate open request`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0, initialRevision = 0, caughtUp = true, supportsDeliveryStatus = true)
        val cachedOpen = scope {
            put("collectionId", "collection")
            put("dataEpoch", "causal")
            put("head", 0)
            put("floor", 0)
            put("writer", "phone")
            put("bootstrap", "events")
        }
        val connection = fixture.connection(initialOpens = mapOf(Stack.MANGA to cachedOpen))
        connection.open(Stack.MANGA) { true }
        fixture.opens.size shouldBe 0
        connection.open(Stack.ANIME) { true }
        fixture.opens.size shouldBe 1
    }

    @Test
    fun `long-poll wait sends wire contract and waitHint skips redundant open on changed stack`() =
        runBlocking<Unit> {
            val remoteOp = operation("peer")
            val fixture = Fixture(
                head = 1,
                initialRevision = 0,
                readOperation = remoteOp,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsLongPollWait = true,
            )
            val connection = fixture.connection()
            connection.supportsLongPollWait shouldBe true
            val stream = connection.open(Stack.MANGA) { true }
            fixture.opens.size shouldBe 1

            val cursor = requireNotNull(stream.waitCursor(0L))
            cursor shouldBe LibrarySyncWaitCursor(
                stack = Stack.MANGA,
                knownRevision = 0L,
                knownPrivacyGeneration = 0L,
                knownMigrationRevision = 0L,
                knownEpoch = "http",
            )
            val waitResult = connection.waitForChanges(listOf(cursor), 25) { true }
            waitResult.timedOut shouldBe false
            val hint = requireNotNull(waitResult.stacks[Stack.MANGA])
            hint.changed shouldBe true
            hint.head shouldBe 1L
            fixture.waits.size shouldBe 1
            fixture.waits.single().long("timeoutSeconds") shouldBe 25L
            val sentStack = fixture.waits.single().getValue("stacks").jsonArray.single().jsonObject
            sentStack.string("stack") shouldBe "MANGA"
            sentStack.long("knownRevision") shouldBe 0L
            sentStack.string("knownEpoch") shouldBe "http"

            stream.sync(fixture.repository, false, { true }, hint, fixture.updates::add).caughtUp shouldBe true
            fixture.opens.size shouldBe 1
            fixture.reads.size shouldBe 1
            fixture.ackCalls shouldBe 1
            fixture.revision shouldBe 1L

            val mismatchedEpochHint = LibrarySyncWaitHint(
                stack = Stack.MANGA,
                changed = true,
                scopeId = "scope",
                head = 1L,
                epoch = "different-epoch",
                dataEpoch = "causal",
                privacyGeneration = 0L,
                migrationRevision = 0L,
            )
            stream.sync(fixture.repository, false, { true }, mismatchedEpochHint, fixture.updates::add)
            fixture.opens.size shouldBe 2
        }

    @Test
    fun `contiguous self-ack prefix advances atomically on fence change remaining error and partial gap`() =
        runBlocking<Unit> {
            val op = operation("phone")

            // 1. Fence change (privacyGeneration advanced) with prefix self-ack advances revision atomically
            //    but does NOT skip delivery, reading events:read starting from selfAckedThrough.
            val fenceChanged = Fixture(
                head = 2,
                initialRevision = 0,
                publication = op,
                publicationCount = 2,
                batchSize = 2,
                advancing = true,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                appendPrivacyGeneration = 1L,
                overrideSelfAckedThrough = 1L,
            )
            fenceChanged.stream().sync(fenceChanged.repository, true, { true }, fenceChanged.updates::add)
                .caughtUp shouldBe true
            fenceChanged.reads.first().long("afterRevision") shouldBe 1L
            fenceChanged.revision shouldBe 2L
            coVerify(exactly = 1) {
                fenceChanged.repository.confirmServerPublicationsAndApplyDelivery(
                    match { it.size == 2 },
                    0L,
                    1L,
                    match { it.size == 1 && it.single().revision == 1L },
                    emptyList(),
                    any(),
                )
            }

            // 2. Remaining error (privacy-changed) after self-acked prefix advances revision atomically and
            //    reconciles events:read starting from the self-acked revision (not 0).
            val remainingError = Fixture(
                head = 2,
                initialRevision = 0,
                publication = op,
                publicationCount = 2,
                advancing = true,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                overrideSelfAckedThrough = 1L,
            )
            remainingError.privacyErrorAfterConfirmation = true
            remainingError.stream().sync(remainingError.repository, true, { true }, remainingError.updates::add)
                .caughtUp shouldBe false
            remainingError.reads.first().long("afterRevision") shouldBe 1L
            remainingError.revision shouldBe 2L
            coVerify(exactly = 1) {
                remainingError.repository.confirmServerPublicationsAndApplyDelivery(
                    match { it.size == 1 },
                    0L,
                    1L,
                    match { it.size == 1 && it.single().revision == 1L },
                    emptyList(),
                    any(),
                )
            }

            // 3. Multi-group split with interleaved remote op (confirmations at [1, 3], selfAckedThrough=1):
            //    confirms both ops and advances only the contiguous prefix [1], then reads from afterRevision=1.
            val splitWithGap = Fixture(
                head = 3,
                initialRevision = 0,
                publication = op,
                publicationCount = 2,
                batchSize = 2,
                advancing = true,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                overrideAppendRevisions = listOf(1L, 3L),
                overrideSelfAckedThrough = 1L,
            )
            splitWithGap.stream().sync(splitWithGap.repository, true, { true }, splitWithGap.updates::add)
                .caughtUp shouldBe true
            splitWithGap.reads.first().long("afterRevision") shouldBe 1L
            splitWithGap.revision shouldBe 3L
            coVerify(exactly = 1) {
                splitWithGap.repository.confirmServerPublicationsAndApplyDelivery(
                    match { it.size == 2 },
                    0L,
                    1L,
                    match { it.size == 1 && it.single().revision == 1L },
                    emptyList(),
                    any(),
                )
            }
        }

    @Test
    fun `an owner or privacy eligibility fence suppresses every subsequent progress callback`() = runBlocking<Unit> {
        val fixture = Fixture(head = 0)
        var eligible = true
        val updates = mutableListOf<LibrarySyncProgressUpdate>()
        fixture.onRead = { eligible = false }
        fixture.stream().sync(fixture.repository, false, { eligible }) { updates += it }
        updates.map { it.phase } shouldBe listOf(LibrarySyncPhase.CONNECTING, LibrarySyncPhase.DOWNLOADING)
    }

    @Test
    fun `append remainingError JsonNull does not crash and still skips redundant delivery`() = runBlocking<Unit> {
        val op = operation("phone", 1)
        val fixture = Fixture(
            head = 0,
            initialRevision = 0,
            publication = op,
            publicationCount = 1,
            batchSize = 1,
            caughtUp = true,
            supportsDeliveryStatus = true,
            supportsContiguousSelfAck = true,
            includeNullRemainingError = true,
        )
        val conn = fixture.connection()
        val stream = conn.open(Stack.MANGA) { true }
        val pass = stream.sync(fixture.repository, publish = true, isCurrent = { true }, progress = {})
        pass.caughtUp shouldBe true
        pass.appliedRevision shouldBe 1L
        fixture.reads.size shouldBe 0
        conn.recentPublishedCountForTest(stream) shouldBe 0
    }

    @Test
    fun `partial selfAckedPrefix caches only non-self-acked tail and finally clears recentlyPublished on failure`() =
        runBlocking<Unit> {
            LatteSyncConnection.MAX_RECENT_PUBLISHED shouldBe 2_048

            val op = operation("phone", 1)
            val fixture = Fixture(
                head = 0,
                initialRevision = 0,
                publication = op,
                publicationCount = 3,
                batchSize = 3,
                advancing = true,
                caughtUp = true,
                supportsDeliveryStatus = true,
                supportsContiguousSelfAck = true,
                overrideSelfAckedThrough = 1L,
                overrideAppendRevisions = listOf(1L, 2L, 3L),
            )
            fixture.failAck = true
            val conn = fixture.connection()
            val stream = conn.open(Stack.MANGA) { true }
            var cachedDuringRead = -1
            fixture.onRead = {
                if (cachedDuringRead == -1) {
                    cachedDuringRead = conn.recentPublishedCountForTest(stream)
                }
            }
            runCatching {
                stream.sync(fixture.repository, publish = true, isCurrent = { true }, progress = {})
            }.exceptionOrNull() shouldNotBe null
            // Only indices [1, 2] (outside selfAckedPrefix of size 1) should have been cached during delivery.
            cachedDuringRead shouldBe 2
            // Even though delivery threw on ack failure, finally cleared recentlyPublished.
            conn.recentPublishedCountForTest(stream) shouldBe 0
        }

    internal class Fixture(
        private val head: Long,
        initialRevision: Long = 0,
        private val readOperation: StoredOperation? = null,
        private val publication: StoredOperation? = null,
        private val publicationCount: Int = if (publication == null) 0 else 1,
        private val batchSize: Int = 1,
        private val privacyComplete: Boolean = true,
        private val advancing: Boolean = false,
        private val caughtUp: Boolean? = null,
        private val supportsDeliveryStatus: Boolean = false,
        private val supportsContiguousSelfAck: Boolean = false,
        private val supportsLongPollWait: Boolean = false,
        private val omitSelfAckedThrough: Boolean = false,
        private val failFirstAppendWith: Pair<Int, String>? = null,
        private val appendRevisionOffset: Long = 0,
        private val appendPrivacyGeneration: Long? = null,
        private val overrideSelfAckedThrough: Long? = null,
        private val overrideAppendRevisions: List<Long>? = null,
        private val includeNullRemainingError: Boolean = false,
        var openPrivacyGeneration: Long = 0,
    ) {
        var revision = initialRevision
        var confirmed = 0L
        var failAppendForPrivacy = false
        var privacyErrorAfterConfirmation = false
        var failAck = false
        var failConfirmation = false
        var appendCalls = 0
        var ackCalls = 0
        var onRead: () -> Unit = {}
        var transformRecord: (JsonObject) -> JsonObject = { it }
        val paths = mutableListOf<String>()
        val reads = mutableListOf<JsonObject>()
        val opens = mutableListOf<JsonObject>()
        val appends = mutableListOf<JsonObject>()
        val waits = mutableListOf<JsonObject>()
        val updates = mutableListOf<LibrarySyncProgressUpdate>()
        val repository = mockk<ServerDeliveryPersistence>()
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths += request.url.encodedPath
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val body = if (buffer.size == 0L) null else Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            var code = 200
            val response = when {
                request.url.encodedPath == "/v3/session" -> envelope {
                    put("issuer", "https://issuer.fixture.invalid")
                    put("subject", "owner")
                    put(
                        "capabilities",
                        JsonArray(
                            listOfNotNull(
                                "delivery-status-v1".takeIf {
                                    supportsDeliveryStatus
                                },
                                "contiguous-self-ack-v1".takeIf {
                                    supportsContiguousSelfAck
                                },
                                "long-poll-wait-v1".takeIf {
                                    supportsLongPollWait
                                },
                            ).map(::JsonPrimitive),
                        ),
                    )
                }
                request.url.encodedPath.endsWith("/open") -> scope {
                    opens += requireNotNull(body)
                    if (!supportsDeliveryStatus) require("knownDelivery" !in body)
                    put("privacyGeneration", openPrivacyGeneration)
                    caughtUp?.let { put("caughtUp", it) }
                    put("collectionId", "collection")
                    put("dataEpoch", "causal")
                    put("head", head)
                    put("floor", 0)
                    put("writer", "phone")
                    put("bootstrap", "events")
                }
                request.url.encodedPath == "/v3/wait" -> {
                    val value = requireNotNull(body)
                    waits += value
                    val requested = value.getValue("stacks").jsonArray.map { it.jsonObject }
                    envelope {
                        put("timedOut", false)
                        put(
                            "stacks",
                            JsonArray(
                                requested.map { item ->
                                    val knownRev = item.long("knownRevision")
                                    buildJsonObject {
                                        put("stack", item.string("stack"))
                                        put("changed", head != knownRev)
                                        put("scopeId", "scope")
                                        put("head", head)
                                        put("epoch", "http")
                                        put("dataEpoch", "causal")
                                        put("privacyGeneration", openPrivacyGeneration)
                                        put("migrationRevision", 0)
                                    }
                                },
                            ),
                        )
                    }
                }
                request.url.encodedPath.endsWith("events:append") -> {
                    appendCalls++
                    val appendBody = requireNotNull(body)
                    appends += appendBody
                    if (appendCalls == 1 && failFirstAppendWith != null) {
                        code = failFirstAppendWith.first
                        envelope { put("code", failFirstAppendWith.second) }
                    } else if (failAppendForPrivacy) {
                        code = 409
                        envelope { put("code", "privacy-changed") }
                    } else {
                        val requestedSelfAck = appendBody["selfAck"]?.jsonPrimitive?.content == "true"
                        val opCount = appendBody.getValue("operations").jsonArray.size
                        val responsePrivacyGen = appendPrivacyGeneration ?: openPrivacyGeneration
                        scope {
                            put("privacyGeneration", responsePrivacyGen)
                            put("acceptedCount", opCount)
                            val selfAckValue = overrideSelfAckedThrough ?: (confirmed + opCount).takeIf {
                                supportsContiguousSelfAck &&
                                    requestedSelfAck &&
                                    appendRevisionOffset == 0L &&
                                    !privacyErrorAfterConfirmation &&
                                    !omitSelfAckedThrough
                            }
                            if (selfAckValue != null) {
                                put("selfAckedThrough", selfAckValue)
                            }
                            if (privacyErrorAfterConfirmation) {
                                put("remainingError", buildJsonObject { put("code", "privacy-changed") })
                            } else if (includeNullRemainingError) {
                                put("remainingError", JsonNull)
                            }
                            put(
                                "confirmations",
                                JsonArray(
                                    (0 until opCount).map { idx ->
                                        val seq = confirmed + idx + 1
                                        val rev = overrideAppendRevisions?.getOrNull(idx)
                                            ?: (seq + appendRevisionOffset)
                                        confirmation(
                                            requireNotNull(publication).let {
                                                operation(it.operation.deviceId, seq, it.operation.stack)
                                            },
                                            rev,
                                            privacyGeneration = responsePrivacyGen,
                                        )
                                    },
                                ),
                            )
                        }
                    }
                }
                request.url.encodedPath.endsWith("events:read") -> {
                    val value = requireNotNull(body)
                    reads += value
                    onRead()
                    val after = value.long("afterRevision")
                    val incoming = if (advancing && after < head) {
                        operation(publication?.operation?.deviceId ?: "source", after + 1)
                    } else {
                        readOperation?.takeIf { after < 1 }
                    }
                    val through = when {
                        incoming == null -> after
                        advancing -> after + 1
                        else -> 1L
                    }
                    val readPrivacyGen = appendPrivacyGeneration ?: openPrivacyGeneration
                    scope {
                        put("deliveryId", "page-${reads.size}")
                        put("privacyGeneration", readPrivacyGen)
                        put("upperRevision", head)
                        put("throughRevision", through)
                        put("privacyComplete", privacyComplete)
                        put("privacy", JsonArray(emptyList()))
                        put(
                            "events",
                            JsonArray(
                                incoming?.let {
                                    listOf(transformRecord(record(it, through, readPrivacyGen)))
                                }.orEmpty(),
                            ),
                        )
                    }
                }
                request.url.encodedPath.endsWith("/acks") -> {
                    ackCalls++
                    if (failAck) {
                        code = 503
                        envelope { put("code", "maintenance") }
                    } else {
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
            coEvery { repository.applyServerDelivery(any(), any(), any(), any(), any()) } coAnswers {
                revision = secondArg()
                revision
            }
            coEvery { repository.publicationProgress(any()) } answers {
                SyncPublicationProgress(publicationCount - confirmed, confirmed)
            }
            coEvery { repository.nextPublications(any(), any(), any()) } answers {
                val base = publication ?: return@answers emptyList()
                val remaining = (publicationCount - confirmed).coerceAtMost(batchSize.toLong()).toInt()
                if (remaining <= 0) {
                    emptyList()
                } else {
                    (1..remaining).map { offset ->
                        operation(base.operation.deviceId, confirmed + offset, base.operation.stack)
                    }
                }
            }
            coEvery { repository.nextPublication(any()) } answers {
                publication?.takeIf { confirmed < publicationCount }
                    ?.let { operation(it.operation.deviceId, confirmed + 1, it.operation.stack) }
            }
            coEvery { repository.publicationTitleProgress(any()) } answers {
                SyncPublicationTitleProgress(publicationCount.toLong(), confirmed)
            }
            coEvery { repository.prepareDeliveryPrivacy(any()) } returns emptyList()
            coEvery { repository.confirmServerPublications(any(), any()) } coAnswers {
                if (failConfirmation) error("Injected confirmation transaction failure")
                confirmed += firstArg<List<Pair<StoredOperation, ServerConfirmation>>>().size
            }
            coEvery {
                repository.confirmServerPublicationsAndApplyDelivery(any(), any(), any(), any(), any(), any())
            } coAnswers {
                if (failConfirmation) error("Injected confirmation transaction failure")
                confirmed += firstArg<List<Pair<StoredOperation, ServerConfirmation>>>().size
                val fromExclusive = secondArg<Long>()
                val through = thirdArg<Long>()
                val records = arg<List<SyncDeliveryRecord>>(3)
                if (records.isNotEmpty() || through > fromExclusive) {
                    revision = through
                }
                revision
            }
        }

        suspend fun connection(initialOpens: Map<Stack, JsonObject> = emptyMap()): LatteSyncConnection {
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
            val admission = LatteServerAdmission.open(transport, "https://issuer.fixture.invalid") { true }
            return LatteSyncConnection(
                mockk<Context>(),
                transport,
                admission,
                "installation",
                "collection",
                initialOpens = initialOpens,
            ) { true }
        }

        suspend fun stream(stack: Stack = Stack.MANGA): LibrarySyncStream = connection().open(stack) { true }
    }

    private companion object {
        fun operation(writer: String, sequence: Long = 1, stack: Stack = Stack.MANGA) = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "causal",
                writer,
                sequence,
                "event-$sequence",
                DeclareEdition(EditionKey("collection", stack, 1, "/title/$sequence"), "Title", "Source"),
                context = if (sequence == 1L) emptyMap() else mapOf(writer to sequence - 1),
            ),
        )

        fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "generation")
            block()
        }

        fun scope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = envelope {
            put("scopeId", "scope")
            put("epoch", "http")
            put("privacyGeneration", 0)
            block()
        }

        fun confirmation(stored: StoredOperation, revision: Long = 1, privacyGeneration: Long = 0) = scope {
            put("privacyGeneration", privacyGeneration)
            put("operationId", stored.operation.operationId)
            put("writer", stored.operation.deviceId)
            put("sequence", stored.operation.sequence)
            put("operationHash", stored.hash)
            put("revision", revision)
            put("commitId", "commit")
        }

        fun record(stored: StoredOperation, revision: Long = 1, privacyGeneration: Long = 0) = buildJsonObject {
            put(
                "operation",
                buildJsonObject {
                    put("operationId", stored.operation.operationId)
                    put("writer", stored.operation.deviceId)
                    put("sequence", stored.operation.sequence)
                    put("operationHash", stored.hash)
                    put("wireBase64", Base64.getEncoder().encodeToString(stored.bytes()))
                },
            )
            put("confirmation", confirmation(stored, revision, privacyGeneration))
        }
    }
}
