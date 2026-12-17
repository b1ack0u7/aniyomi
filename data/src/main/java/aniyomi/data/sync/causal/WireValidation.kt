package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.Value

internal object WireValidation {
    private val credentialUrlPattern = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*:)?//[^/?#]*@")
    private val secretQueryParameterPattern = Regex(
        "[?&](token|password|secret|api[_-]?key|authorization)=",
        RegexOption.IGNORE_CASE,
    )

    fun isValidToken(value: String): Boolean {
        if (value.isEmpty() || value.length > 128) return false
        val first = value[0]
        if (!isAlphaNum(first)) return false
        for (i in 1 until value.length) {
            val ch = value[i]
            if (!isAlphaNum(ch) && ch != '.' && ch != '_' && ch != ':' && ch != '-') return false
        }
        return true
    }

    private fun isAlphaNum(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'

    fun utf8ByteLength(value: String): Int {
        var bytes = 0
        var i = 0
        val n = value.length
        while (i < n) {
            val code = value[i].code
            when {
                code < 0x80 -> bytes += 1
                code < 0x800 -> bytes += 2
                code in 0xD800..0xDBFF -> {
                    if (i + 1 >= n || value[i + 1].code !in 0xDC00..0xDFFF) return -1
                    bytes += 4
                    i++
                }
                code in 0xDC00..0xDFFF -> return -1
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    fun isValidText(value: String): Boolean = utf8ByteLength(value) in 0..SyncWire.MAX_TEXT_BYTES

    fun isValidUrl(value: String): Boolean {
        if (value.isEmpty()) return false
        for (i in value.indices) {
            if (value[i].code < 32) return false
        }
        if (utf8ByteLength(value) !in 0..SyncWire.MAX_URL_BYTES) return false
        return !credentialUrlPattern.containsMatchIn(value) &&
            !secretQueryParameterPattern.containsMatchIn(value)
    }

    fun safeIdentityInput(value: String): String {
        if (utf8ByteLength(value) >= 0) return value
        val out = StringBuilder(value.length + 16)
        var i = 0
        val n = value.length
        while (i < n) {
            val ch = value[i]
            val code = ch.code
            when {
                code in 0xD800..0xDBFF -> {
                    if (i + 1 < n && value[i + 1].code in 0xDC00..0xDFFF) {
                        out.append(ch)
                        out.append(value[i + 1])
                        i++
                    } else {
                        out.append("\\u").append(code.toString(16).padStart(4, '0'))
                    }
                }
                code in 0xDC00..0xDFFF -> out.append("\\u").append(code.toString(16).padStart(4, '0'))
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    fun isValidDeclareEdition(
        scope: SyncScope,
        stack: Stack,
        edition: EditionKey,
        name: String,
        sourceName: String = "Source ${edition.sourceId}",
    ): Boolean = edition.collectionId == scope.collectionId &&
        edition.stack == stack &&
        edition.sourceId != 0L &&
        isValidUrl(edition.url) &&
        isValidText(name) &&
        isValidText(sourceName) &&
        isValidToken(edition.id)

    fun isValidDeclareItem(
        editionId: String,
        item: ItemKey,
        name: String,
        position: Int,
    ): Boolean = isValidToken(editionId) &&
        item.editionId == editionId &&
        isValidUrl(item.url) &&
        isValidText(name) &&
        position >= 0 &&
        isValidToken(item.id)

    fun isValidValue(stack: Stack, field: Field, value: Value): Boolean = when (field) {
        Field.FAVORITE, Field.COMPLETION, Field.BOOKMARK, Field.CATEGORY_DELETED, Field.MEMBERSHIP ->
            value is Value.BooleanValue
        Field.FILLER -> stack == Stack.ANIME && value is Value.BooleanValue
        Field.POSITION -> {
            val pos = (value as? Value.PositionValue)?.position
            when (stack) {
                Stack.MANGA -> pos is Position.Pages && pos.pageIndex >= 0
                Stack.ANIME -> pos is Position.Milliseconds && pos.positionMs >= 0
            }
        }
        Field.CONTINUE -> {
            val v = value as? Value.NullableIdValue
            v != null && (v.id == null || isValidToken(v.id!!))
        }
        Field.CATEGORY_NAME -> (value as? Value.TextValue)?.let { isValidText(it.value) } == true
        Field.CATEGORY_ORDER, Field.SEASON_ORDER -> {
            val ids = (value as? Value.IdsValue)?.ids
            ids != null &&
                ids.size <= SyncWire.MAX_REFERENCES &&
                ids.all(::isValidToken) &&
                ids.distinct().size == ids.size
        }
        Field.SEASON_PARENT -> {
            val v = value as? Value.SeasonParentValue
            stack == Stack.ANIME &&
                v != null &&
                (v.parentId == null || isValidToken(v.parentId!!)) &&
                (v.number == null || isValidText(v.number!!))
        }
    }

    fun isValidFastPayload(scope: SyncScope, stack: Stack, payload: Payload): Boolean? = when (payload) {
        is DeclareEdition -> isValidDeclareEdition(scope, stack, payload.key, payload.name, payload.sourceName)
        is DeclareItem -> isValidDeclareItem(payload.key.editionId, payload.key, payload.name, 0)
        else -> null
    }
}
