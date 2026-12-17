package aniyomi.domain.sync.causal

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

private val credentialUrlPattern = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*:)?//[^/?#]*@")
private val secretQueryParameterPattern = Regex(
    "[?&](token|password|secret|api[_-]?key|authorization)=",
    RegexOption.IGNORE_CASE,
)

object DecimalLongSerializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("DecimalLong", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Long) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): Long {
        val value = if (decoder is JsonDecoder) {
            val primitive = decoder.decodeJsonElement() as? JsonPrimitive
                ?: throw SerializationException("Expected decimal string")
            require(primitive.isString) { "64-bit integers require JSON strings" }
            primitive.content
        } else {
            decoder.decodeString()
        }
        require(isCanonicalDecimal(value)) { "Non-canonical decimal" }
        return value.toLongOrNull() ?: throw SerializationException("Decimal outside signed 64-bit range")
    }
}

object StrictStringSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("StrictString", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
    override fun deserialize(decoder: Decoder): String {
        if (decoder !is JsonDecoder) return decoder.decodeString()
        val primitive = decoder.decodeJsonElement() as? JsonPrimitive
        require(primitive != null && primitive.isString) { "Expected JSON string" }
        return primitive.content
    }
}

object StrictBooleanSerializer : KSerializer<Boolean> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("StrictBoolean", PrimitiveKind.BOOLEAN)
    override fun serialize(encoder: Encoder, value: Boolean) = encoder.encodeBoolean(value)
    override fun deserialize(decoder: Decoder): Boolean {
        if (decoder !is JsonDecoder) return decoder.decodeBoolean()
        val primitive = decoder.decodeJsonElement() as? JsonPrimitive
        require(
            primitive != null && !primitive.isString && (primitive.content == "true" || primitive.content == "false"),
        ) {
            "Expected JSON boolean"
        }
        return primitive.content == "true"
    }
}

object StrictIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("StrictInt", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)
    override fun deserialize(decoder: Decoder): Int {
        if (decoder !is JsonDecoder) return decoder.decodeInt()
        val primitive = decoder.decodeJsonElement() as? JsonPrimitive
        require(primitive != null && !primitive.isString && isCanonicalDecimal(primitive.content)) {
            "Expected JSON integer"
        }
        return primitive.content.toInt()
    }
}

object SyncWire {
    const val MAX_OPERATION_BYTES = 64 * 1024
    const val MAX_BATCH_OPERATIONS = 32
    const val MAX_BATCH_BYTES = 256 * 1024
    const val MAX_REFERENCES = 256
    const val MAX_TEXT_BYTES = 4096
    const val MAX_URL_BYTES = 8192

    internal val json = Json {
        classDiscriminator = "kind"
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
        allowStructuredMapKeys = false
    }

    fun validateBatch(operations: List<StoredOperation>) {
        require(operations.size <= MAX_BATCH_OPERATIONS) { "Too many operations" }
        require(operations.sumOf { it.bytes().size } <= MAX_BATCH_BYTES) { "Batch too large" }
    }

    fun payloadHash(payload: Payload): String = if (payload is ImportDecision) {
        payload.payloadHash()
    } else {
        computePayloadHash(payload)
    }

    internal fun computePayloadHash(payload: Payload): String = sha256(
        canonical(json.encodeToJsonElement(Payload.serializer(), payload)).toString().toByteArray(Charsets.UTF_8),
    )

    fun decode(bytes: ByteArray): Operation {
        require(bytes.size <= MAX_OPERATION_BYTES) { "Operation too large" }
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        val keys = UniqueJsonKeys(text)
        keys.validate()
        val element = json.parseToJsonElement(text)
        validateSetArrays(element)
        // The tree decoder accepts bare enum names that the streaming decoder may reject.
        val operation = if (keys.hasBareSymbol) {
            json.decodeFromString(Operation.serializer(), text)
        } else {
            json.decodeFromJsonElement(Operation.serializer(), element)
        }
        operation.validate()
        return operation
    }

    internal fun encode(operation: Operation): ByteArray {
        operation.validate()
        val element = json.encodeToJsonElement(Operation.serializer(), operation)
        return canonical(element).toString().toByteArray(Charsets.UTF_8).also {
            require(it.size <= MAX_OPERATION_BYTES) { "Operation too large" }
        }
    }

    private fun canonical(
        element: JsonElement,
        key: String = "",
        parentKind: String = "",
    ): JsonElement = when (element) {
        is JsonObject -> {
            val kind = (element["kind"] as? JsonPrimitive)?.content.orEmpty()
            JsonObject(element.toSortedMap().mapValues { (name, value) -> canonical(value, name, kind) })
        }
        is JsonArray -> {
            val values = element.map { canonical(it) }
            val unordered = unordered(key, parentKind)
            JsonArray(if (unordered) values.sortedBy { it.toString() } else values)
        }
        else -> element
    }

    private val UNORDERED_KEYS = setOf("basis", "previewBasis", "observedBarriers", "continuationBasis")
    private val CATEGORY_ARRAY_KINDS = setOf("AssociateCategories", "SetMemberships")

    private fun unordered(key: String, parentKind: String): Boolean =
        key in UNORDERED_KEYS || (key == "categoryIds" && parentKind in CATEGORY_ARRAY_KINDS)

    private fun validateSetArrays(element: JsonElement, key: String = "", parentKind: String = "") {
        when (element) {
            is JsonObject -> {
                val kind = (element["kind"] as? JsonPrimitive)?.content.orEmpty()
                element.forEach { (name, value) -> validateSetArrays(value, name, kind) }
            }
            is JsonArray -> {
                require(!unordered(key, parentKind) || element.size == element.toSet().size) { "Duplicate set entries" }
                element.forEach { validateSetArrays(it) }
            }
            else -> Unit
        }
    }
}

class StoredOperation private constructor(
    private val content: ByteArray,
    predecoded: Operation? = null,
) {
    @Volatile
    private var cachedOperation: Operation? = predecoded

    val operation: Operation
        get() {
            val template = cachedOperation ?: SyncWire.decode(content).also { cachedOperation = it }
            return template.defensiveCopy()
        }
    val hash: String = sha256(content)
    fun bytes(): ByteArray = content.copyOf()

    override fun equals(other: Any?): Boolean = other is StoredOperation && content.contentEquals(other.content)
    override fun hashCode(): Int = content.contentHashCode()

    companion object {
        fun create(operation: Operation): StoredOperation = StoredOperation(SyncWire.encode(operation))
        fun decode(bytes: ByteArray): StoredOperation {
            val copy = bytes.copyOf()
            val decoded = SyncWire.decode(copy)
            return StoredOperation(copy, decoded)
        }
    }
}

private fun Operation.defensiveCopy(): Operation = copy(
    payload = payload.defensiveCopy(),
    context = LinkedHashMap(context),
    basis = LinkedHashSet(basis),
)

private fun Payload.defensiveCopy(): Payload = when (this) {
    is Advance -> copy(continuationBasis = LinkedHashSet(continuationBasis))
    is Reposition -> copy(continuationBasis = LinkedHashSet(continuationBasis))
    is AssociateCategories -> copy(
        categoryIds = LinkedHashSet(categoryIds),
        previewBasis = LinkedHashSet(previewBasis),
    )
    is SetMemberships -> copy(categoryIds = LinkedHashSet(categoryIds))
    is SetCategoryOrder -> copy(categoryIds = ArrayList(categoryIds))
    is SetSeasonOrder -> copy(editionIds = ArrayList(editionIds))
    is RecordActivity -> defensiveCopy()
    is ResolveConflict -> copy(choice = choice.defensiveCopy())
    is ImportDecision -> copy(
        previewBasis = LinkedHashSet(previewBasis),
        choice = choice?.defensiveCopy(),
        activity = activity?.defensiveCopy(),
    )
    is RedactedActivity -> copy(
        validation = validation?.let { it.copy(observedBarriers = LinkedHashSet(it.observedBarriers)) },
    )
    else -> this
}

private fun RecordActivity.defensiveCopy(): RecordActivity =
    copy(observedBarriers = LinkedHashSet(observedBarriers))

private fun Value.defensiveCopy(): Value = when (this) {
    is Value.IdsValue -> copy(ids = ArrayList(ids))
    else -> this
}

fun Operation.validate() {
    require(protocolMajor == 1 && operationVersion == 1) { "Unsupported operation version" }
    token(collectionId)
    token(dataEpoch)
    token(deviceId)
    token(operationId)
    require(sequence > 0) { "Sequence starts at one" }
    require(context.size <= SyncWire.MAX_REFERENCES) { "Context too large" }
    context.forEach { (device, sequence) ->
        token(device)
        require(sequence >= 0)
    }
    require((context[deviceId] ?: 0) == sequence - 1) { "Context must include exact own prefix" }
    references(basis)
    require(operationId !in basis) { "Self basis" }
    when (val p = payload) {
        is DeclareEdition -> {
            editionKey(p.key)
            text(p.name)
            text(p.sourceName)
        }
        is DeclareItem -> {
            itemKey(p.key)
            text(p.name)
            require(stack == Stack.ANIME || p.sourceFiller == null) { "Filler only exists for anime" }
        }
        is AliasEdition -> {
            editionKey(p.from)
            editionKey(p.to)
            require(p.from.sourceId == p.to.sourceId && p.from != p.to) { "Alias must stay within source" }
            token(p.evidenceId)
        }
        is AliasItem -> {
            itemKey(p.from)
            itemKey(p.to)
            require(p.from.editionId == p.to.editionId && p.from != p.to) { "Alias must stay within edition" }
            token(p.evidenceId)
        }
        is SetFavorite -> token(p.editionId)
        is SetCompletion -> {
            itemTarget(p.editionId, p.itemId)
            cycle(p.cycle)
        }
        is SetBookmark -> itemTarget(p.editionId, p.itemId)
        is SetFiller -> {
            require(stack == Stack.ANIME)
            itemTarget(p.editionId, p.itemId)
        }
        is Advance -> {
            itemTarget(p.editionId, p.itemId)
            cycle(p.cycle)
            position(p.position)
            token(p.branchId)
            references(p.continuationBasis)
        }
        is Reposition -> {
            itemTarget(p.editionId, p.itemId)
            cycle(p.cycle)
            position(p.position)
            token(p.branchId)
            references(p.continuationBasis)
        }
        is SelectContinue -> {
            itemTarget(p.editionId, p.itemId)
            cycle(p.cycle)
        }
        is ResetProgress -> {
            token(p.editionId)
            p.itemId?.let(::token)
            cycle(p.base)
        }
        is CreateCategory -> {
            category(p.categoryId)
            text(p.name)
        }
        is EditCategory -> {
            category(p.categoryId)
            text(p.name)
        }
        is DeleteCategory -> category(p.categoryId)
        is AssociateCategories -> {
            require(p.categoryIds.size >= 2)
            references(p.categoryIds)
            p.categoryIds.forEach(::category)
            references(p.previewBasis)
            require(p.previewBasis == basis) { "Association basis must match preview" }
        }
        is SetMembership -> {
            token(p.editionId)
            category(p.categoryId)
        }
        is SetMemberships -> {
            token(p.editionId)
            references(p.categoryIds)
            p.categoryIds.forEach(::category)
        }
        is SetCategoryOrder -> ordered(p.categoryIds, true)
        is SetSeasonParent -> {
            require(stack == Stack.ANIME)
            token(p.editionId)
            p.parentId?.let(::token)
            require(p.editionId != p.parentId) { "Self season parent" }
            p.number?.let(::text)
        }
        is SetSeasonOrder -> {
            require(stack == Stack.ANIME)
            token(p.parentId)
            ordered(p.editionIds)
        }
        is RecordActivity -> activity(p)
        is ClearHistory -> {
            p.scope.editionId?.let(::token)
            p.scope.itemId?.let(::token)
            require(p.scope.itemId == null || p.scope.editionId != null) { "Item scope needs edition" }
        }
        is ResolveConflict -> {
            token(p.conflictId)
            field(p.field, p.choice)
            require(basis.isNotEmpty())
        }
        is ImportDecision -> {
            require(isSha256(p.importSourceId)) { "Import source must be SHA-256" }
            token(p.decisionId)
            references(p.previewBasis)
            require(p.previewBasis == basis) { "Import basis must match preview" }
            require((p.activity != null) != (p.field != null && p.choice != null)) {
                "Choose exactly one import payload"
            }
            if (p.activity != null) {
                require(p.field == null && p.choice == null)
                activity(p.activity)
            } else {
                require(!p.recoverHistory)
                field(requireNotNull(p.field), requireNotNull(p.choice))
            }
        }
        is RedactedActivity -> {
            token(p.originalOperationId)
            require(isSha256(p.originalHash))
            token(p.originalDot.deviceId)
            require(p.originalDot.stack == stack && p.originalDot.sequence > 0)
            require(p.originalOperationId == operationId && p.originalDot == dot) { "Redaction must preserve identity" }
            token(p.activityId)
            p.validation?.let { proof ->
                require(p.editionId != null && p.itemId != null) { "Validation needs item binding" }
                cycle(proof.cycle)
                require(proof.checkpoint >= 0)
                references(proof.observedBarriers)
                if (proof.checkpoint == 0L) {
                    require(proof.startOperationId == null || proof.startOperationId == operationId)
                } else {
                    token(requireNotNull(proof.startOperationId))
                    require(proof.startOperationId != operationId)
                }
            }
            require(
                listOf(p.importSourceId, p.decisionId, p.decisionHash).all { it == null } ||
                    listOf(p.importSourceId, p.decisionId, p.decisionHash).all { it != null },
            ) { "Incomplete import receipt" }
            p.importSourceId?.let { require(isSha256(it)) }
            p.decisionId?.let(::token)
            p.decisionHash?.let { require(isSha256(it)) }
            require((p.editionId == null) == (p.itemId == null)) { "Incomplete item binding" }
            p.editionId?.let(::token)
            p.itemId?.let(::token)
            require((p.itemId == null) == (p.itemUrlHash == null)) { "Incomplete item fingerprint" }
            p.itemUrlHash?.let { fingerprint ->
                require(isSha256(fingerprint)) { "Invalid item fingerprint" }
                require(p.itemId == itemIdentity(requireNotNull(p.editionId), fingerprint)) { "Wrong item binding" }
            }
        }
    }
}

private fun Operation.editionKey(key: EditionKey) {
    require(key.collectionId == collectionId && key.stack == stack) { "Wrong edition scope" }
    require(key.sourceId != 0L) { "Local source is excluded" }
    url(key.url)
}

private fun itemKey(key: ItemKey) {
    token(key.editionId)
    url(key.url)
}
private fun itemTarget(editionId: String, itemId: String) {
    token(editionId)
    token(itemId)
}
private fun cycle(cycle: CycleRef) {
    token(cycle.editionCycleId)
    token(cycle.itemCycleId)
}

private fun Operation.position(position: Position) = when (position) {
    is Position.Pages -> {
        require(stack == Stack.MANGA)
        require(position.pageIndex >= 0)
    }
    is Position.Milliseconds -> {
        require(stack == Stack.ANIME)
        require(position.positionMs >= 0 && (position.durationMs == null || position.durationMs >= 0))
    }
}

private fun Operation.activity(activity: RecordActivity) {
    token(activity.activityId)
    itemKey(activity.item)
    cycle(activity.cycle)
    require(activity.checkpoint >= 0)
    if (activity.checkpoint == 0L) {
        require(activity.startOperationId == null || activity.startOperationId == operationId) {
            "Invalid activity start"
        }
    } else {
        token(requireNotNull(activity.startOperationId) { "Checkpoint needs activity start" })
        require(activity.startOperationId != operationId) { "Checkpoint cannot start itself" }
    }
    references(activity.observedBarriers)
    text(activity.editionName)
    text(activity.itemName)
}

private fun Operation.field(field: FieldRef, value: Value) {
    field.editionId?.let(::token)
    field.itemId?.let(::token)
    field.categoryId?.let(::category)
    field.cycle?.let(::cycle)
    val shape = when (field.kind) {
        Field.FAVORITE, Field.SEASON_PARENT, Field.SEASON_ORDER -> listOf(true, false, false, false)
        Field.COMPLETION, Field.POSITION -> listOf(true, true, false, true)
        Field.BOOKMARK, Field.FILLER -> listOf(true, true, false, false)
        Field.CONTINUE -> listOf(true, false, false, true)
        Field.CATEGORY_NAME, Field.CATEGORY_DELETED -> listOf(false, false, true, false)
        Field.MEMBERSHIP -> listOf(true, false, true, false)
        Field.CATEGORY_ORDER -> listOf(false, false, false, false)
    }
    require(
        listOf(field.editionId != null, field.itemId != null, field.categoryId != null, field.cycle != null) == shape,
    ) {
        "Invalid field scope"
    }
    require(field.kind != Field.CONTINUE || field.cycle?.itemCycleId == "continue") { "Invalid continuation cycle" }
    val itemField = field.kind in setOf(Field.COMPLETION, Field.BOOKMARK, Field.FILLER, Field.POSITION)
    require(!itemField || (field.editionId != null && field.itemId != null))
    require(field.kind !in setOf(Field.POSITION, Field.COMPLETION, Field.CONTINUE) || field.cycle != null)
    require(
        field.kind !in setOf(Field.CATEGORY_NAME, Field.CATEGORY_DELETED, Field.MEMBERSHIP) || field.categoryId != null,
    )
    require(field.kind != Field.FILLER || stack == Stack.ANIME)
    require(field.kind !in setOf(Field.SEASON_PARENT, Field.SEASON_ORDER) || stack == Stack.ANIME)
    when (field.kind) {
        Field.FAVORITE, Field.COMPLETION, Field.BOOKMARK, Field.FILLER,
        Field.CATEGORY_DELETED, Field.MEMBERSHIP,
        -> require(value is Value.BooleanValue)
        Field.CATEGORY_NAME -> {
            require(value is Value.TextValue)
            text(value.value)
        }
        Field.POSITION -> {
            require(value is Value.PositionValue)
            position(value.position)
            token(value.branchId)
        }
        Field.CONTINUE -> {
            require(value is Value.NullableIdValue)
            value.id?.let(::token)
        }
        Field.SEASON_PARENT -> {
            require(value is Value.SeasonParentValue)
            value.parentId?.let(::token)
            value.number?.let(::text)
            require(value.parentId != field.editionId)
        }
        Field.CATEGORY_ORDER, Field.SEASON_ORDER -> {
            require(value is Value.IdsValue)
            ordered(value.ids)
        }
    }
}

private fun isCanonicalDecimal(value: String): Boolean {
    if (value == "0") return true
    val first = if (value.isNotEmpty() && value[0] == '-') 1 else 0
    if (first >= value.length || value[first] !in '1'..'9') return false
    for (index in first + 1 until value.length) {
        if (value[index] !in '0'..'9') return false
    }
    return true
}

private fun isSha256(value: String): Boolean {
    if (value.length != 64) return false
    for (index in value.indices) {
        val character = value[index]
        if (character !in '0'..'9' && character !in 'a'..'f') return false
    }
    return true
}

private fun isAsciiAlphanumeric(value: Char): Boolean = value in 'A'..'Z' || value in 'a'..'z' || value in '0'..'9'

private fun isIdentifier(value: String): Boolean {
    if (value.isEmpty() || value.length > 128 || !isAsciiAlphanumeric(value[0])) return false
    for (index in 1 until value.length) {
        val character = value[index]
        val punctuation = character == '.' || character == '_' || character == ':' || character == '-'
        if (!isAsciiAlphanumeric(character) && !punctuation) return false
    }
    return true
}

private fun token(value: String) {
    require(isIdentifier(value)) { "Invalid identifier" }
}

private fun references(values: Collection<String>) {
    require(values.size <= SyncWire.MAX_REFERENCES)
    require(values.size == values.toSet().size) { "Duplicate references" }
    values.forEach(::token)
}

private fun category(value: String) {
    token(value)
    require(!value.startsWith("system:") && value != "0")
}
private fun ordered(values: List<String>, categories: Boolean = false) {
    references(values)
    if (categories) values.forEach(::category)
}

private fun text(value: String) = boundedUtf8(value, SyncWire.MAX_TEXT_BYTES)
private fun url(value: String) {
    boundedUtf8(value, SyncWire.MAX_URL_BYTES)
    require(value.isNotEmpty() && value.none { it.code < 32 }) { "Invalid URL" }
    require(!credentialUrlPattern.containsMatchIn(value)) { "Credentials in URL" }
    require(
        !secretQueryParameterPattern.containsMatchIn(value),
    ) { "Potential secret in URL" }
}

private fun boundedUtf8(value: String, maximum: Int) {
    val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value))
    require(encoded.remaining() <= maximum) { "Text too large" }
}

private class UniqueJsonKeys(private val text: String) {
    var hasBareSymbol = false
        private set
    private var index = 0
    private var depth = 0
    fun validate() {
        value()
        space()
        require(index == text.length) { "Trailing JSON" }
    }
    private fun space() {
        while (index < text.length && text[index] in " \n\r\t") index++
    }
    private fun take(char: Char) {
        space()
        require(index < text.length && text[index++] == char) { "Invalid JSON" }
    }
    private fun string(needValue: Boolean = true): String {
        space()
        val start = index
        take('"')
        val contentStart = index
        var hasSpecial = false
        while (index < text.length) {
            val ch = text[index++]
            when {
                ch == '\\' -> {
                    hasSpecial = true
                    index++
                }
                ch == '"' -> return when {
                    hasSpecial -> SyncWire.json.decodeFromString(text.substring(start, index))
                    needValue -> text.substring(contentStart, index - 1)
                    else -> ""
                }
                ch < ' ' -> hasSpecial = true
            }
        }
        error("Unterminated JSON string")
    }
    private fun value() {
        require(++depth <= 32) { "JSON nesting too deep" }
        space()
        require(index < text.length)
        when (text[index]) {
            '{' -> {
                take('{')
                val keys = mutableSetOf<String>()
                space()
                if (text.getOrNull(index) != '}') {
                    do {
                        require(keys.add(string(needValue = true))) { "Duplicate JSON key" }
                        take(':')
                        value()
                        space()
                        if (text.getOrNull(index) != ',') break
                        index++
                    } while (true)
                }
                take('}')
            }
            '[' -> {
                take('[')
                space()
                if (text.getOrNull(index) != ']') {
                    do {
                        value()
                        space()
                        if (text.getOrNull(index) != ',') break
                        index++
                    } while (true)
                }
                take(']')
            }
            '"' -> string(needValue = false)
            else -> {
                val start = index
                while (index < text.length && text[index] !in ",]} \r\n\t") index++
                require(index > start)
                val first = text[start]
                if (first != '-' && first !in '0'..'9') {
                    val length = index - start
                    val keyword = length == 4 &&
                        (text.startsWith("true", start) || text.startsWith("null", start)) ||
                        length == 5 &&
                        text.startsWith("false", start)
                    if (!keyword) hasBareSymbol = true
                }
            }
        }
        depth--
    }
}
