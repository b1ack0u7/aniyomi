package eu.kanade.tachiyomi.data.download

import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.PublicNotificationActions
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.security.MessageDigest
import java.util.UUID

/** Only a validated public notification may create a durable download command. */
@Serializable
data class NotificationDownloadProof internal constructor(
    val stack: Stack,
    val parentId: Long,
    val itemId: Long,
    val sourceId: Long,
    val parentUrlHash: String,
    val itemUrlHash: String,
    val parentGeneration: Long,
    val itemGeneration: Long,
    val parentBindingsHash: String,
    val itemBindingsHash: String,
    val commandId: String,
) {
    @Transient
    internal var freshlyCaptured = false
        private set

    internal fun persisted() {
        freshlyCaptured = false
    }

    val key: String
        get() = "v1:${if (stack == Stack.MANGA) "manga" else "anime"}:notification-v2:$commandId"

    internal fun valid(): Boolean = parentId >= 0 &&
        itemId >= 0 &&
        parentGeneration >= 0 &&
        itemGeneration >= 0 &&
        listOf(parentUrlHash, itemUrlHash, parentBindingsHash, itemBindingsHash).all { HASH.matches(it) } &&
        runCatching { UUID.fromString(commandId).toString() == commandId }.getOrDefault(false)

    internal fun matches(
        expectedStack: Stack,
        parent: Long,
        source: Long,
        parentUrl: String,
        item: Long,
        itemUrl: String,
    ): Boolean = valid() &&
        stack == expectedStack &&
        parentId == parent &&
        itemId == item &&
        sourceId == source &&
        parentUrlHash == urlHash(parentUrl) &&
        itemUrlHash == urlHash(itemUrl)

    internal fun matches(identity: SecondaryContentIdentity): Boolean =
        matches(stack, identity.editionId, identity.sourceId, identity.url, identity.itemId, identity.itemUrl ?: "") &&
            parentGeneration == identity.editionGeneration &&
            itemGeneration == identity.itemGeneration &&
            parentBindingsHash == identity.editionBindings?.let(::bindingsHash) &&
            itemBindingsHash == identity.itemBindings?.let(::bindingsHash)

    companion object {
        private val HASH = Regex("[0-9a-f]{64}")

        internal fun isNotificationKey(key: String): Boolean =
            key.startsWith("v1:manga:notification-") || key.startsWith("v1:anime:notification-")

        suspend fun capture(origin: PublicNotificationActions.Origin): Map<Long, NotificationDownloadProof>? {
            val selection = origin.selection ?: return null
            val expectedAction = "${BuildConfig.APPLICATION_ID}.NotificationReceiver." +
                if (origin.stack == Stack.MANGA) "ACTION_DOWNLOAD_CHAPTER" else "ACTION_DOWNLOAD_EPISODE"
            if (origin.action != expectedAction) return null
            if (selection.isPrivate || origin.context == null || !origin.validate()) return null
            val proofs = selection.identities.map { captured(origin.stack, it) }
            if (!origin.isCurrent) return null
            return proofs.associateBy { it.itemId }.takeIf { it.size == selection.identities.size }
        }

        internal fun captured(stack: Stack, identity: SecondaryContentIdentity) = NotificationDownloadProof(
            stack = stack,
            parentId = identity.editionId,
            itemId = identity.itemId,
            sourceId = identity.sourceId,
            parentUrlHash = urlHash(identity.url),
            itemUrlHash = urlHash(requireNotNull(identity.itemUrl)),
            parentGeneration = requireNotNull(identity.editionGeneration),
            itemGeneration = requireNotNull(identity.itemGeneration),
            parentBindingsHash = bindingsHash(requireNotNull(identity.editionBindings)),
            itemBindingsHash = bindingsHash(requireNotNull(identity.itemBindings)),
            commandId = UUID.randomUUID().toString(),
        ).also {
            require(it.valid())
            it.freshlyCaptured = true
        }

        internal fun urlHash(url: String) = ItemKey("fingerprint", url).urlHash

        internal fun bindingsHash(bindings: Set<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            bindings.sorted().forEach { value ->
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(
                    byteArrayOf(
                        (bytes.size ushr 24).toByte(),
                        (bytes.size ushr 16).toByte(),
                        (bytes.size ushr 8).toByte(),
                        bytes.size.toByte(),
                    ),
                )
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

@Serializable
internal data class NotificationDownloadEnvelope(val notificationDownload: NotificationDownloadRecord)

@Serializable
internal data class NotificationDownloadRecord(
    val proof: NotificationDownloadProof,
    val order: Int,
    val failed: Boolean = false,
    val schema: Int = 2,
) {
    fun valid(stack: Stack): Boolean = schema == 2 && order >= 0 && proof.stack == stack && proof.valid()
}
