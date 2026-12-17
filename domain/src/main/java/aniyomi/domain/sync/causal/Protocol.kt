@file:UseSerializers(
    DecimalLongSerializer::class,
    StrictStringSerializer::class,
    StrictBooleanSerializer::class,
    StrictIntSerializer::class,
)

package aniyomi.domain.sync.causal

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.UseSerializers
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

@Serializable
enum class Stack { MANGA, ANIME }

@Serializable
enum class Origin { LOCAL_PUBLIC, REMOTE, IMPORT, INCOGNITO }

@Serializable
data class Dot(val deviceId: String, val stack: Stack, val sequence: Long)

@Serializable
data class EditionKey(val collectionId: String, val stack: Stack, val sourceId: Long, val url: String) {
    @Transient
    @Volatile
    private var cachedId: String? = null

    val id: String get() = cachedId ?: identityHash(
        "aniyomi-sync/v1/edition",
        collectionId,
        stack.name.lowercase(),
        sourceId.toString(),
        url,
    ).also { cachedId = it }
}

@Serializable
data class ItemKey(val editionId: String, val url: String) {
    @Transient
    @Volatile
    private var cachedUrlHash: String? = null

    @Transient
    @Volatile
    private var cachedId: String? = null

    val urlHash: String
        get() = cachedUrlHash ?: identityHash("aniyomi-sync/v1/item-url", url).also { cachedUrlHash = it }
    val id: String get() = cachedId ?: itemIdentity(editionId, urlHash).also { cachedId = it }
}

@Serializable
data class CycleRef(val editionCycleId: String, val itemCycleId: String)

@Serializable
sealed interface Position {
    @Serializable
    @SerialName("pages")
    data class Pages(val pageIndex: Long) : Position

    @Serializable
    @SerialName("milliseconds")
    data class Milliseconds(val positionMs: Long, @Required val durationMs: Long? = null) : Position
}

@Serializable
enum class Field {
    FAVORITE,
    COMPLETION,
    BOOKMARK,
    FILLER,
    POSITION,
    CONTINUE,
    CATEGORY_NAME,
    CATEGORY_DELETED,
    MEMBERSHIP,
    CATEGORY_ORDER,
    SEASON_PARENT,
    SEASON_ORDER,
}

@Serializable
data class FieldRef(
    val kind: Field,
    val editionId: String? = null,
    val itemId: String? = null,
    val categoryId: String? = null,
    val cycle: CycleRef? = null,
)

@Serializable
sealed interface Value {
    @Serializable
    @SerialName("boolean")
    data class BooleanValue(val value: Boolean) : Value

    @Serializable
    @SerialName("text")
    data class TextValue(val value: String) : Value

    @Serializable
    @SerialName("position")
    data class PositionValue(val position: Position, val branchId: String) : Value

    @Serializable
    @SerialName("ids")
    data class IdsValue(val ids: List<String>) : Value

    @Serializable
    @SerialName("nullable-id")
    data class NullableIdValue(val id: String?) : Value

    @Serializable
    @SerialName("season-parent")
    data class SeasonParentValue(val parentId: String?, val number: String?) : Value
}

@Serializable
data class HistoryScope(val editionId: String? = null, val itemId: String? = null)

@Serializable
sealed interface Payload

@Serializable
@SerialName("DeclareEdition")
data class DeclareEdition(val key: EditionKey, val name: String, val sourceName: String) : Payload

@Serializable
@SerialName("DeclareItem")
data class DeclareItem(val key: ItemKey, val name: String, val sourceFiller: Boolean? = null) : Payload

@Serializable
@SerialName("AliasEdition")
data class AliasEdition(val from: EditionKey, val to: EditionKey, val evidenceId: String) : Payload

@Serializable
@SerialName("AliasItem")
data class AliasItem(val from: ItemKey, val to: ItemKey, val evidenceId: String) : Payload

@Serializable
@SerialName("SetFavorite")
data class SetFavorite(val editionId: String, val value: Boolean) : Payload

@Serializable
@SerialName("SetCompletion")
data class SetCompletion(
    val editionId: String,
    val itemId: String,
    val cycle: CycleRef,
    val value: Boolean,
    val manual: Boolean,
) : Payload

@Serializable
@SerialName("SetBookmark")
data class SetBookmark(val editionId: String, val itemId: String, val value: Boolean) : Payload

@Serializable
@SerialName("SetFiller")
data class SetFiller(val editionId: String, val itemId: String, val value: Boolean) : Payload

@Serializable
@SerialName("Advance")
data class Advance(
    val editionId: String,
    val itemId: String,
    val cycle: CycleRef,
    val position: Position,
    val branchId: String,
    val continuationBasis: Set<String> = emptySet(),
) : Payload

@Serializable
@SerialName("Reposition")
data class Reposition(
    val editionId: String,
    val itemId: String,
    val cycle: CycleRef,
    val position: Position,
    val branchId: String,
    val continuationBasis: Set<String> = emptySet(),
) : Payload

@Serializable
@SerialName("SelectContinue")
data class SelectContinue(val editionId: String, val itemId: String, val cycle: CycleRef) : Payload

@Serializable
@SerialName("ResetProgress")
data class ResetProgress(val editionId: String, val itemId: String? = null, val base: CycleRef) : Payload

@Serializable
@SerialName("CreateCategory")
data class CreateCategory(val categoryId: String, val name: String) : Payload

@Serializable
@SerialName("EditCategory")
data class EditCategory(val categoryId: String, val name: String) : Payload

@Serializable
@SerialName("DeleteCategory")
data class DeleteCategory(val categoryId: String) : Payload

@Serializable
@SerialName("AssociateCategories")
data class AssociateCategories(val categoryIds: Set<String>, val previewBasis: Set<String>) : Payload

@Serializable
@SerialName("SetMembership")
data class SetMembership(val editionId: String, val categoryId: String, val member: Boolean) : Payload

@Serializable
@SerialName("SetMemberships")
data class SetMemberships(val editionId: String, val categoryIds: Set<String>) : Payload

@Serializable
@SerialName("SetCategoryOrder")
data class SetCategoryOrder(val categoryIds: List<String>) : Payload

@Serializable
@SerialName("SetSeasonParent")
data class SetSeasonParent(val editionId: String, val parentId: String?, val number: String? = null) : Payload

@Serializable
@SerialName("SetSeasonOrder")
data class SetSeasonOrder(val parentId: String, val editionIds: List<String>) : Payload

@Serializable
@SerialName("RecordActivity")
data class RecordActivity(
    val activityId: String,
    val item: ItemKey,
    val cycle: CycleRef,
    val occurredAtUtcMs: Long,
    val checkpoint: Long,
    val observedBarriers: Set<String>,
    val editionName: String,
    val itemName: String,
    val startOperationId: String? = null,
) : Payload

@Serializable
@SerialName("ClearHistory")
data class ClearHistory(val scope: HistoryScope) : Payload

@Serializable
@SerialName("ResolveConflict")
data class ResolveConflict(val field: FieldRef, val conflictId: String, val choice: Value) : Payload

@Serializable
@SerialName("ImportDecision")
data class ImportDecision(
    val importSourceId: String,
    val decisionId: String,
    val previewBasis: Set<String>,
    val field: FieldRef? = null,
    val choice: Value? = null,
    val recoverHistory: Boolean = false,
    val activity: RecordActivity? = null,
) : Payload {
    @Transient
    @Volatile
    private var cachedPayloadHash: String? = null

    internal fun payloadHash(): String = cachedPayloadHash ?: SyncWire.computePayloadHash(this).also {
        cachedPayloadHash = it
    }
}

@Serializable
data class ActivityValidation(
    val cycle: CycleRef,
    val checkpoint: Long,
    val observedBarriers: Set<String>,
    val startOperationId: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("RedactedActivity")
data class RedactedActivity(
    val originalOperationId: String,
    val originalHash: String,
    val originalDot: Dot,
    val activityId: String,
    val importSourceId: String? = null,
    val decisionId: String? = null,
    val decisionHash: String? = null,
    val editionId: String? = null,
    val itemId: String? = null,
    val invalidActivity: Boolean = false,
    val itemUrlHash: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val validation: ActivityValidation? = null,
) : Payload

@Serializable
data class Operation(
    val collectionId: String,
    val stack: Stack,
    val dataEpoch: String,
    val deviceId: String,
    val sequence: Long,
    val operationId: String,
    val payload: Payload,
    @Required val context: Map<String, Long> = emptyMap(),
    @Required val basis: Set<String> = emptySet(),
    @Required val protocolMajor: Int = 1,
    @Required val operationVersion: Int = 1,
    @Required val origin: Origin = Origin.LOCAL_PUBLIC,
) {
    val dot: Dot get() = Dot(deviceId, stack, sequence)
}

private val bareAuthorityPattern = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]+$")

fun trailingSlashAlternate(url: String): String? {
    if (url.isEmpty() || url == "/" || '?' in url || '#' in url) return null
    return if (url.endsWith('/')) {
        val trimmed = url.dropLast(1)
        if (trimmed.isEmpty() || bareAuthorityPattern.matches(trimmed)) null else trimmed
    } else {
        if (bareAuthorityPattern.matches(url)) null else "$url/"
    }
}

internal fun itemIdentity(editionId: String, urlHash: String): String =
    identityHash("aniyomi-sync/v1/item", editionId, urlHash)

private const val MAX_IDENTITY_MEMO_ENTRIES = 4096
private const val MAX_IDENTITY_MEMO_CHARS = 1_048_576
private const val MAX_IDENTITY_MEMO_KEY_PARTS = 16
private const val MAX_IDENTITY_MEMO_KEY_CHARS = 8192

private class IdentityHashLookupProbe : AbstractList<String>() {
    private var count = 0
    private var p0: String? = null
    private var p1: String? = null
    private var p2: String? = null
    private var p3: String? = null
    private var p4: String? = null
    private var p5: String? = null
    private var p6: String? = null

    override val size: Int get() = count

    fun prepare(count: Int, p0: String, p1: String, p2: String, p3: String, p4: String, p5: String, p6: String) {
        this.p0 = p0
        this.p1 = p1
        this.p2 = if (count >= 3) p2 else null
        this.p3 = if (count >= 4) p3 else null
        this.p4 = if (count >= 5) p4 else null
        this.p5 = if (count >= 6) p5 else null
        this.p6 = if (count >= 7) p6 else null
        this.count = count
    }

    fun clear() {
        count = 0
        p0 = null
        p1 = null
        p2 = null
        p3 = null
        p4 = null
        p5 = null
        p6 = null
    }

    override fun get(index: Int): String {
        if (index < 0 || index >= count) throw IndexOutOfBoundsException(index.toString())
        return requireNotNull(
            when (index) {
                0 -> p0
                1 -> p1
                2 -> p2
                3 -> p3
                4 -> p4
                5 -> p5
                else -> p6
            },
        )
    }

    override fun hashCode(): Int {
        var result = 1
        var index = 0
        while (index < count) {
            result = 31 * result + get(index).hashCode()
            index++
        }
        return result
    }

    override fun equals(other: Any?): Boolean {
        if (other === this) return true
        if (other !is List<*> || other.size != count) return false
        var index = 0
        while (index < count) {
            if (get(index) != other[index]) return false
            index++
        }
        return true
    }
}

private class IdentityHashMemo {
    val values = HashMap<List<String>, String>()
    val lookupProbe = IdentityHashLookupProbe()
    var retainedChars = 0L
}

private val identityHashMemo = ThreadLocal<IdentityHashMemo>()

internal fun <T> withIdentityHashMemo(block: () -> T): T {
    val previous = identityHashMemo.get()
    val memo = IdentityHashMemo()
    identityHashMemo.set(memo)
    return try {
        block()
    } finally {
        memo.lookupProbe.clear()
        memo.values.clear()
        memo.retainedChars = 0
        if (previous == null) identityHashMemo.remove() else identityHashMemo.set(previous)
    }
}

internal fun identityHash(p0: String, p1: String): String =
    identityHashFixed(2, p0, p1, "", "", "", "", "")

internal fun identityHash(p0: String, p1: String, p2: String): String =
    identityHashFixed(3, p0, p1, p2, "", "", "", "")

internal fun identityHash(p0: String, p1: String, p2: String, p3: String): String =
    identityHashFixed(4, p0, p1, p2, p3, "", "", "")

internal fun identityHash(p0: String, p1: String, p2: String, p3: String, p4: String): String =
    identityHashFixed(5, p0, p1, p2, p3, p4, "", "")

internal fun identityHash(p0: String, p1: String, p2: String, p3: String, p4: String, p5: String, p6: String): String =
    identityHashFixed(7, p0, p1, p2, p3, p4, p5, p6)

private fun identityHashFixed(
    count: Int,
    p0: String,
    p1: String,
    p2: String,
    p3: String,
    p4: String,
    p5: String,
    p6: String,
): String {
    val memo = identityHashMemo.get()
    val chars = p0.length.toLong() + p1.length + p2.length + p3.length + p4.length + p5.length + p6.length
    if (memo != null && chars <= MAX_IDENTITY_MEMO_KEY_CHARS) {
        val probe = memo.lookupProbe
        val cached = try {
            probe.prepare(count, p0, p1, p2, p3, p4, p5, p6)
            memo.values[probe]
        } finally {
            probe.clear()
        }
        if (cached != null) return cached
    }
    val owned = when (count) {
        2 -> arrayOf(p0, p1)
        3 -> arrayOf(p0, p1, p2)
        4 -> arrayOf(p0, p1, p2, p3)
        5 -> arrayOf(p0, p1, p2, p3, p4)
        7 -> arrayOf(p0, p1, p2, p3, p4, p5, p6)
        else -> error("Unsupported fixed identity arity")
    }
    return identityHash(*owned)
}

fun identityHash(vararg parts: String): String {
    val memo = identityHashMemo.get()
    if (memo == null || parts.size > MAX_IDENTITY_MEMO_KEY_PARTS) return identityHashUncached(parts)
    val chars = parts.sumOf { it.length.toLong() }
    if (chars > MAX_IDENTITY_MEMO_KEY_CHARS) return identityHashUncached(parts)
    val key = parts.toList()
    memo.values[key]?.let { return it }
    val result = identityHashUncached(key.toTypedArray())
    if (memo.values.size < MAX_IDENTITY_MEMO_ENTRIES && memo.retainedChars + chars <= MAX_IDENTITY_MEMO_CHARS) {
        memo.values[key] = result
        memo.retainedChars += chars
    }
    return result
}

private fun identityHashUncached(parts: Array<out String>): String {
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use { stream ->
        parts.forEach { part ->
            val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(part))
            val bytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
            stream.writeInt(bytes.size)
            stream.write(bytes)
        }
    }
    return sha256(output.toByteArray())
}

internal fun sha256(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val alphabet = "0123456789abcdef"
    val result = CharArray(digest.size * 2)
    digest.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        result[index * 2] = alphabet[value ushr 4]
        result[index * 2 + 1] = alphabet[value and 0xf]
    }
    return String(result)
}
