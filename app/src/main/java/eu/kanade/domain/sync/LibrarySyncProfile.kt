package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import java.security.MessageDigest

internal data class LibrarySyncProfile(
    val owner: String,
    val enabled: Boolean,
    val accountId: String? = null,
    val stacks: Map<Stack, SyncScope> = emptyMap(),
    val restoringEmptyLibraries: Boolean = false,
) {
    init {
        require(owner.matches(DIGEST))
        require(enabled || !restoringEmptyLibraries)
        require(stacks.isEmpty() == (accountId == null))
        if (accountId != null) {
            require(accountId.matches(IDENTIFIER))
            val collection = stacks.values.map { it.collectionId }.distinct().single()
            require(owner == librarySyncOwner(accountId, collection))
            require(stacks.values.all { it.dataEpoch.matches(IDENTIFIER) && it.deviceId.matches(IDENTIFIER) })
            require(collection.matches(IDENTIFIER))
        }
    }

    fun encode(): ByteArray = buildList {
        add(owner)
        add(enabled.toString())
        if (accountId != null) {
            add(accountId)
            stacks.toSortedMap().forEach { (stack, scope) ->
                add(listOf(stack.name, scope.collectionId, scope.dataEpoch, scope.deviceId).joinToString("\t"))
            }
        }
        if (restoringEmptyLibraries) add(RESTORING)
    }.joinToString("\n").encodeToByteArray()

    companion object {
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        private const val RESTORING = "restore-empty-libraries"

        fun decode(bytes: ByteArray): LibrarySyncProfile {
            require(bytes.size in 1..1024)
            val stored = bytes.decodeToString(throwOnInvalidSequence = true).lines()
            val restoring = stored.last() == RESTORING
            val lines = if (restoring) stored.dropLast(1) else stored
            require(lines.size == 2 || lines.size in 4..5)
            val entries = lines.drop(3).associate { entry ->
                val parts = entry.split('\t')
                require(parts.size == 4)
                val (stack, collection, epoch, writer) = parts
                Stack.valueOf(stack) to SyncScope(collection, epoch, writer)
            }
            require(entries.size == lines.drop(3).size)
            return LibrarySyncProfile(lines[0], lines[1].toBooleanStrict(), lines.getOrNull(2), entries, restoring)
        }
    }
}

internal fun librarySyncOwner(accountId: String, collectionId: String): String = MessageDigest.getInstance("SHA-256")
    .digest("${accountId.length}:$accountId$collectionId".encodeToByteArray())
    .joinToString("") { "%02x".format(it) }

internal fun SyncScope.hasSameLibraryProjection(other: SyncScope): Boolean =
    collectionId == other.collectionId && dataEpoch == other.dataEpoch
