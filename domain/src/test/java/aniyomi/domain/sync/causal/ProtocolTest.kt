package aniyomi.domain.sync.causal

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ProtocolTest {
    private val cycle = CycleRef("edition-root", "item-root")
    private val edition = EditionKey("collection", Stack.MANGA, Long.MIN_VALUE, "/書?chapter=1#x")
    private val item = ItemKey(edition.id, "/child")

    private fun op(payload: Payload, stack: Stack = Stack.MANGA) = Operation(
        collectionId = "collection",
        stack = stack,
        dataEpoch = "epoch",
        deviceId = "phone",
        sequence = 1,
        operationId = "operation",
        payload = payload,
    )

    @Test
    fun `identity has independent length prefixed UTF8 golden and signed source`() {
        edition.id shouldBe "c75d45f3657d753a27b8021cb7591b75a68b176a2e48c9ff8b38b8cc98cab809"
        identityHash("ab", "c") shouldNotBe identityHash("a", "bc")
        edition.copy(url = "/書?chapter=1#X").id shouldNotBe edition.id
        edition.copy(sourceId = Long.MAX_VALUE).id shouldNotBe edition.id
        edition.copy(stack = Stack.ANIME).id shouldNotBe edition.id
        val fingerprinted = ItemKey("parent", "/第1?x=2")
        fingerprinted.urlHash shouldBe "a109d6ef779d11ebba3a1a134fa3b9891c59dc400aa02afc9bdbbce433f0d358"
        fingerprinted.id shouldBe "daeda21b2bc79ae149fc51f3b534441e18237837618dad3fa933ccd4c061ddf5"
        item.copy(editionId = "another-parent").id shouldNotBe item.id
        identityHash("é") shouldNotBe identityHash("e\u0301")
    }

    @Test
    fun `every family has a typed strict wire roundtrip`() {
        val payloads = listOf(
            DeclareEdition(edition, "Title", "Source"),
            DeclareItem(item, "Child"),
            AliasEdition(edition, edition.copy(url = "/new"), "proof"),
            AliasItem(item, item.copy(url = "/new-child"), "proof"),
            SetFavorite(edition.id, false),
            SetCompletion(edition.id, item.id, cycle, true, false),
            SetBookmark(edition.id, item.id, false),
            Advance(edition.id, item.id, cycle, Position.Pages(0), "forward"),
            Reposition(edition.id, item.id, cycle, Position.Pages(13), "operation"),
            SelectContinue(edition.id, item.id, cycle),
            ResetProgress(edition.id, base = cycle),
            CreateCategory("category-a", "Name"),
            EditCategory("category-a", "Rename"),
            DeleteCategory("category-a"),
            AssociateCategories(setOf("category-a", "category-b"), emptySet()),
            SetMembership(edition.id, "category-a", true),
            SetMemberships(edition.id, emptySet()),
            SetCategoryOrder(listOf("category-b", "category-a")),
            RecordActivity("activity", item, cycle, Long.MIN_VALUE, 0, emptySet(), "Title", "Child"),
            ClearHistory(HistoryScope(edition.id, item.id)),
            ImportDecision(
                "a".repeat(64),
                "decision",
                emptySet(),
                FieldRef(Field.FAVORITE, edition.id),
                Value.BooleanValue(false),
            ),
            RedactedActivity(
                "operation",
                "b".repeat(64),
                Dot("phone", Stack.MANGA, 1),
                "activity",
                editionId = edition.id,
                itemId = item.id,
                invalidActivity = true,
                itemUrlHash = item.urlHash,
            ),
        )
        payloads.forEach { payload ->
            val operation = op(payload)
            StoredOperation.decode(StoredOperation.create(operation).bytes()).operation shouldBe operation
        }
        val anime = listOf(
            SetFiller(edition.id, item.id, true),
            SetSeasonParent(edition.id, "parent", "2.5"),
            SetSeasonOrder("parent", listOf("season-b", "season-a")),
            Advance(edition.id, item.id, cycle, Position.Milliseconds(Long.MAX_VALUE, null), "forward"),
        )
        anime.forEach { payload ->
            val operation = op(payload, Stack.ANIME)
            StoredOperation.decode(StoredOperation.create(operation).bytes()).operation shouldBe operation
        }
        val resolution = op(
            ResolveConflict(FieldRef(Field.FAVORITE, edition.id), "conflict", Value.BooleanValue(true)),
        ).copy(basis = setOf("a", "b"))
        StoredOperation.create(resolution).operation shouldBe resolution
    }

    @Test
    fun `signed 64 bit fields are canonical strings and malformed numbers never round`() {
        val operation = op(DeclareEdition(edition, "Title", "Source"))
        val bytes = StoredOperation.create(operation).bytes()
        val json = bytes.toString(Charsets.UTF_8)
        json.contains("\"sourceId\":\"-9223372036854775808\"") shouldBe true
        listOf("1", "1.0", "\"01\"", "\"-0\"", "\"+1\"", "\"9223372036854775808\"").forEach { value ->
            val broken = json.replace("\"sequence\":\"1\"", "\"sequence\":$value")
            assertThrows<IllegalArgumentException> { StoredOperation.decode(broken.toByteArray()) }
        }
    }

    @Test
    fun `stored bytes are immutable even through mutable inputs and decoded collections`() {
        val context = mutableMapOf("tablet" to 2L)
        val original = op(SetFavorite(edition.id, true)).copy(context = context)
        val stored = StoredOperation.create(original)
        val hash = stored.hash
        context["tablet"] = 9
        val output = stored.bytes()
        output[0] = 0
        stored.operation.context["tablet"] shouldBe 2
        stored.hash shouldBe hash
        val input = stored.bytes()
        val recovered = StoredOperation.decode(input)
        input[0] = 0
        recovered.bytes().contentEquals(stored.bytes()) shouldBe true
    }

    @Test
    fun `canonical encoding sorts maps sets and preserves explicit list order`() {
        val first = op(SetFavorite(edition.id, true)).copy(
            context = linkedMapOf("tablet" to 1, "other" to 2),
            basis = linkedSetOf("b", "a"),
        )
        val second = first.copy(context = linkedMapOf("other" to 2, "tablet" to 1), basis = linkedSetOf("a", "b"))
        StoredOperation.create(first) shouldBe StoredOperation.create(second)
        StoredOperation.create(op(SetCategoryOrder(listOf("a", "b")))) shouldNotBe
            StoredOperation.create(op(SetCategoryOrder(listOf("b", "a"))))
    }

    @Test
    fun `tree decoding agrees with streaming for field types and preserves original wire bytes`() {
        val encoded = StoredOperation.create(op(SetFavorite(edition.id, true))).bytes().decodeToString()
        val samples = listOf(
            encoded,
            " \n" + encoded + "\t",
            encoded.replace("\"MANGA\"", "MANGA"),
            encoded.replace("\"LOCAL_PUBLIC\"", "LOCAL_PUBLIC"),
            encoded.replace("\"SetFavorite\"", "SetFavorite"),
            encoded.replace("\"SetFavorite\"", "\"UnknownPayload\""),
            encoded.replace("\"value\":true", "\"value\":\"true\""),
            encoded.replace("\"value\":true", "\"value\":TRUE"),
            encoded.replace("\"value\":true", "\"value\":1"),
            encoded.replace("\"sequence\":\"1\"", "\"sequence\":1"),
            encoded.replace("\"protocolMajor\":1", "\"protocolMajor\":1.0"),
            encoded.replace("\"dataEpoch\":\"epoch\"", "\"dataEpoch\":null"),
            encoded.replace("\"context\":{}", "\"context\":{\"peer\":\"1\"}"),
            encoded.replaceFirst("{", "{\"extra\":null,"),
        )
        samples.forEach { sample ->
            val expected = runCatching {
                SyncWire.json.decodeFromString(Operation.serializer(), sample).also { it.validate() }
            }
            val bytes = sample.encodeToByteArray()
            val actual = runCatching { StoredOperation.decode(bytes) }
            actual.isSuccess shouldBe expected.isSuccess
            if (expected.isSuccess) {
                val stored = actual.getOrThrow()
                stored.operation shouldBe expected.getOrThrow()
                stored.bytes().contentEquals(bytes) shouldBe true
                stored.hash shouldBe sha256(bytes)
            }
        }
    }

    @Test
    fun `strict wire rejects unknown fields operations versions duplicate keys and invalid UTF8`() {
        val json = StoredOperation.create(op(SetFavorite(edition.id, true))).bytes().toString(Charsets.UTF_8)
        val invalid = listOf(
            json.replace("SetFavorite", "FutureOperation"),
            json.replace("\"protocolMajor\":1", "\"protocolMajor\":2"),
            json.replaceFirst("{", "{\"future\":true,"),
            json.replaceFirst("{", "{\"protocolMajor\":1,"),
            json.replace("\"value\":true", "\"value\":true,\"value\":false"),
            json.replace("\"kind\":\"SetFavorite\"", "\"kind\":\"SetFavorite\",\"hidden\":true"),
            json.replace("\"protocolMajor\":1", "\"protocolMajor\":\"1\""),
            json.replace("\"value\":true", "\"value\":\"true\""),
            json.replace("\"editionId\":\"${edition.id}\"", "\"editionId\":123"),
            json.replace("\"basis\":[]", "\"basis\":[\"a\",\"a\"]"),
            json.replace("\"basis\":[],", ""),
        )
        invalid.forEach { assertThrows<IllegalArgumentException> { StoredOperation.decode(it.toByteArray()) } }
        assertThrows<java.nio.charset.CharacterCodingException> {
            StoredOperation.decode(byteArrayOf(0xc3.toByte(), 0x28))
        }
    }

    @Test
    fun `invalid field scopes and activity inception cannot masquerade as valid choices`() {
        val invalid = listOf(
            op(
                ResolveConflict(
                    FieldRef(Field.FAVORITE, edition.id, item.id),
                    "conflict",
                    Value.BooleanValue(true),
                ),
            ).copy(basis = setOf("a", "b")),
            op(
                ResolveConflict(
                    FieldRef(Field.POSITION, edition.id, item.id, cycle = cycle),
                    "conflict",
                    Value.BooleanValue(true),
                ),
            ).copy(basis = setOf("a", "b")),
            op(RecordActivity("activity", item, cycle, 0, 1, emptySet(), "Title", "Child")),
            op(RedactedActivity("other", "a".repeat(64), Dot("phone", Stack.MANGA, 1), "activity")),
            op(
                RedactedActivity(
                    "operation",
                    "a".repeat(64),
                    Dot("phone", Stack.MANGA, 1),
                    "activity",
                    editionId = edition.id,
                    itemId = item.id,
                    itemUrlHash = "a".repeat(64),
                ),
            ),
            op(
                RedactedActivity(
                    "operation",
                    "a".repeat(64),
                    Dot("phone", Stack.MANGA, 1),
                    "activity",
                    editionId = edition.id,
                ),
            ),
        )
        invalid.forEach { assertThrows<IllegalArgumentException> { StoredOperation.create(it) } }
        assertThrows<IllegalArgumentException> {
            val deeplyNested = "[".repeat(33) + "0" + "]".repeat(33)
            StoredOperation.decode(deeplyNested.toByteArray())
        }
        assertThrows<java.nio.charset.CharacterCodingException> { identityHash("\ud800") }
    }

    @Test
    fun `scope units local source credentials and unsupported filler are rejected`() {
        val invalid = listOf(
            op(DeclareEdition(edition.copy(collectionId = "other"), "Title", "Source")),
            op(DeclareEdition(edition.copy(sourceId = 0), "Title", "Source")),
            op(DeclareEdition(edition.copy(url = "https://user:pass@example.org/title"), "Title", "Source")),
            op(DeclareEdition(edition.copy(url = "/title?token=secret"), "Title", "Source")),
            op(Advance(edition.id, item.id, cycle, Position.Pages(-1), "forward")),
            op(Advance(edition.id, item.id, cycle, Position.Milliseconds(0), "forward")),
            op(SetFiller(edition.id, item.id, true)),
            op(SetSeasonParent(edition.id, "parent")),
            op(CreateCategory("system:manga", "System")),
            op(SetCategoryOrder(listOf("a", "a"))),
            op(ClearHistory(HistoryScope(itemId = item.id))),
            op(SetFavorite(edition.id, true)).copy(sequence = 2),
            op(SetFavorite(edition.id, true)).copy(context = mapOf("phone" to 1)),
            op(SetFavorite(edition.id, true)).copy(basis = setOf("operation")),
        )
        invalid.forEach { assertThrows<IllegalArgumentException> { StoredOperation.create(it) } }
    }

    @Test
    fun `limits fail without truncation and UTF16 does not collapse identities`() {
        assertThrows<IllegalArgumentException> {
            StoredOperation.create(op(DeclareEdition(edition, "x".repeat(SyncWire.MAX_TEXT_BYTES + 1), "Source")))
        }
        assertThrows<IllegalArgumentException> { StoredOperation.decode(ByteArray(SyncWire.MAX_OPERATION_BYTES + 1)) }
        assertThrows<IllegalArgumentException> {
            SyncWire.validateBatch(List(33) { StoredOperation.create(op(SetFavorite(edition.id, true))) })
        }
        assertThrows<java.nio.charset.CharacterCodingException> {
            StoredOperation.create(op(DeclareEdition(edition.copy(url = "/\ud800"), "Title", "Source")))
        }
    }
}
