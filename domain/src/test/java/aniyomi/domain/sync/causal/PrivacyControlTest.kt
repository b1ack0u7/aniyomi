package aniyomi.domain.sync.causal

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PrivacyControlTest {
    private fun request(stack: Stack = Stack.MANGA): PrivacyControlRequest {
        val edition = EditionKey("collection", stack, 1, "/title")
        val item = ItemKey(edition.id, "/item")
        val cycle = CycleRef("edition-cycle", "item-cycle")
        val original = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "device",
                1,
                "activity",
                RecordActivity("session", item, cycle, 123, 0, emptySet(), "PRIVATE TITLE", "PRIVATE ITEM"),
            ),
        )
        val marker = StoredOperation.create(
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
        val barrier = StoredOperation.create(
            Operation(
                "collection",
                stack,
                "epoch",
                "device",
                2,
                "clear",
                ClearHistory(HistoryScope()),
                context = mapOf("device" to 1),
            ),
        )
        return PrivacyControlRequest.create("account", marker, barrier)
    }

    @Test
    fun `control bytes round trip without retained names URLs or timestamps`() {
        Stack.entries.forEach { stack ->
            val request = request(stack)
            val bytes = request.bytes()
            val decoded = PrivacyControlRequest.decode(bytes)
            decoded.digest shouldBe request.digest
            decoded.marker shouldBe request.marker
            decoded.barrier shouldBe request.barrier
            val encoded = String(bytes, Charsets.UTF_8)
            listOf("PRIVATE TITLE", "PRIVATE ITEM", "/item", "/title", "occurredAtUtcMs").forEach {
                encoded.contains(it) shouldBe false
            }
            bytes.fill(0)
            request.digest shouldBe decoded.digest
        }
    }

    @Test
    fun `request digest covers account stack marker and exact barrier bytes`() {
        val request = request()
        val changedAccount = PrivacyControlRequest.create("another", request.marker, request.barrier)
        (request.digest == changedAccount.digest) shouldBe false
        (request.digest == request(Stack.ANIME).digest) shouldBe false
        val changedBarrier = StoredOperation.create(request.barrier.operation.copy(operationId = "other-clear"))
        (request.digest == PrivacyControlRequest.create("account", request.marker, changedBarrier).digest) shouldBe
            false
        val marker = request.marker.operation.payload as RedactedActivity
        val changedMarker = StoredOperation.create(
            request.marker.operation.copy(payload = marker.copy(originalHash = "f".repeat(64))),
        )
        (request.digest == PrivacyControlRequest.create("account", changedMarker, request.barrier).digest) shouldBe
            false
    }

    @Test
    fun `request excludes arbitrary nonprivacy operations and invalid scopes`() {
        val request = request()
        shouldThrow<IllegalArgumentException> {
            PrivacyControlRequest.create("account", request.barrier, request.barrier)
        }
        shouldThrow<IllegalArgumentException> {
            PrivacyControlRequest.create("account", request.marker, request.marker)
        }
        shouldThrow<IllegalArgumentException> {
            PrivacyControlRequest.create(
                "account",
                request.marker,
                StoredOperation.create(request.barrier.operation.copy(dataEpoch = "another-epoch")),
            )
        }
        shouldThrow<IllegalArgumentException> {
            PrivacyControlRequest.create(
                "account",
                request.marker,
                StoredOperation.create(request.barrier.operation.copy(origin = Origin.INCOGNITO)),
            )
        }
    }

    @Test
    fun `quarantined or barrier aware activity cannot authorize cancellation`() {
        val request = request()
        val marker = request.marker.operation.payload as RedactedActivity
        listOf(
            marker.copy(invalidActivity = true),
            marker.copy(validation = marker.validation!!.copy(observedBarriers = setOf("clear"))),
        ).forEach { payload ->
            shouldThrow<IllegalArgumentException> {
                PrivacyControlRequest.create(
                    "account",
                    StoredOperation.create(request.marker.operation.copy(payload = payload)),
                    request.barrier,
                )
            }
        }
    }

    @Test
    fun `import recovery basis cannot authorize cancellation through an observed barrier`() {
        Stack.entries.forEach { stack ->
            val request = request(stack)
            val marker = request.marker.operation.payload as RedactedActivity
            val imported = StoredOperation.create(
                request.marker.operation.copy(
                    origin = Origin.IMPORT,
                    basis = setOf(request.barrier.operation.operationId),
                    payload = marker.copy(
                        importSourceId = "1".repeat(64),
                        decisionId = "recover-decision",
                        decisionHash = "2".repeat(64),
                    ),
                ),
            )
            shouldThrow<IllegalArgumentException> {
                PrivacyControlRequest.create("account", imported, request.barrier)
            }
            val laterBarrier = StoredOperation.create(request.barrier.operation.copy(operationId = "later-clear"))
            PrivacyControlRequest.create("account", imported, laterBarrier).marker shouldBe imported
        }
    }

    @Test
    fun `control decoder rejects truncation appended bytes wrong label and version`() {
        val request = request()
        val bytes = request.bytes()
        shouldThrow<IllegalArgumentException> { PrivacyControlRequest.decode(bytes.copyOf(bytes.size - 1)) }
        shouldThrow<IllegalArgumentException> { PrivacyControlRequest.decode(bytes + byteArrayOf(0)) }
        shouldThrow<IllegalArgumentException> { PrivacyControlRequest.decode(bytes.copyOf().also { it[4] = 0 }) }
        val versionOffset = 4 + "aniyomi-sync/privacy-request".length
        shouldThrow<IllegalArgumentException> {
            PrivacyControlRequest.decode(bytes.copyOf().also { it[versionOffset + 3] = 2 })
        }
    }

    @Test
    fun `receipt signed bytes bind outcome account authority and digest`() {
        val request = request()
        val receipt =
            PrivacyControlReceipt(request.digest, "account", "authority", PrivacyControlOutcome.CANCELLED, "proof")
        val decoded = PrivacyControlReceipt.decode(receipt.bytes())
        decoded shouldBe receipt
        decoded.validateAgainst(request)
        receipt.signedBytes().contentEquals(
            receipt.copy(outcome = PrivacyControlOutcome.SUPPRESSED).signedBytes(),
        ) shouldBe
            false
        receipt.signedBytes().contentEquals(receipt.copy(accountId = "other").signedBytes()) shouldBe false
        receipt.signedBytes().contentEquals(receipt.copy(authorityId = "other").signedBytes()) shouldBe false
        shouldThrow<IllegalArgumentException> { receipt.copy(requestDigest = "0".repeat(64)).validateAgainst(request) }
        shouldThrow<IllegalArgumentException> { receipt.copy(accountId = "other").validateAgainst(request) }
        PrivacyReceiptVerifier.Reject.verify(request, receipt) shouldBe false
    }

    @Test
    fun `suppression target requires the same canonical edition and item`() {
        val request = request()
        val marker = request.marker.operation.payload as RedactedActivity
        val state = SyncReducer.reduce(emptyList())
        fun scoped(edition: String, item: String) = PrivacyControlRequest.create(
            "account",
            request.marker,
            StoredOperation.create(request.barrier.operation.copy(payload = ClearHistory(HistoryScope(edition, item)))),
        )
        val editionId = requireNotNull(marker.editionId)
        val itemId = requireNotNull(marker.itemId)
        scoped(editionId, itemId).validateSuppression(state)
        shouldThrow<IllegalArgumentException> { scoped("other-edition", itemId).validateSuppression(state) }
        shouldThrow<IllegalArgumentException> { scoped(editionId, "other-item").validateSuppression(state) }
        scoped("alias-edition", "alias-item").validateSuppression(
            state.copy(
                editionAliases = mapOf("alias-edition" to editionId),
                itemAliases = mapOf("alias-item" to itemId),
            ),
        )
    }

    @Test
    fun `receipt decoder rejects ambiguous altered or unsupported framing`() {
        val receipt =
            PrivacyControlReceipt(request().digest, "account", "authority", PrivacyControlOutcome.SUPPRESSED, "proof")
        shouldThrow<IllegalArgumentException> { PrivacyControlReceipt.decode(receipt.bytes() + byteArrayOf(0)) }
        shouldThrow<IllegalArgumentException> { PrivacyControlReceipt.decode(receipt.bytes().copyOf(10)) }
        shouldThrow<IllegalArgumentException> { receipt.copy(controlVersion = 2) }
        shouldThrow<IllegalArgumentException> { receipt.copy(requestDigest = "not-a-digest") }
    }
}
