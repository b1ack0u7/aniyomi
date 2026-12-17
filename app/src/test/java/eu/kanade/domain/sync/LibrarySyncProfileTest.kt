package eu.kanade.domain.sync

import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LibrarySyncProfileTest {
    private val owner = librarySyncOwner("account", "collection")

    @Test
    fun `a new writer can share the physical projection only within the same collection and epoch`() {
        val original = SyncScope("collection", "epoch-1", "manga-writer")
        assertTrue(original.hasSameLibraryProjection(original.copy(deviceId = "replacement")))
        assertFalse(original.hasSameLibraryProjection(original.copy(collectionId = "other-collection")))
        assertFalse(original.hasSameLibraryProjection(original.copy(dataEpoch = "epoch-2")))
    }

    @Test
    fun `legacy consent retains its default without inferring admitted stacks`() {
        assertEquals(LibrarySyncProfile(owner, true), LibrarySyncProfile.decode("$owner\ntrue".encodeToByteArray()))
        assertEquals(LibrarySyncProfile(owner, false), LibrarySyncProfile.decode("$owner\nfalse".encodeToByteArray()))
    }

    @Test
    fun `initial recovery survives reopening before and after receiving a stack`() {
        val initial = LibrarySyncProfile(owner, true, restoringEmptyLibraries = true)
        assertEquals(initial, LibrarySyncProfile.decode(initial.encode()))
        val receiving = initial.copy(
            accountId = "account",
            stacks = mapOf(Stack.MANGA to SyncScope("collection", "epoch-1", "manga-writer")),
        )
        assertEquals(receiving, LibrarySyncProfile.decode(receiving.encode()))
        val complete = receiving.copy(restoringEmptyLibraries = false)
        assertFalse(LibrarySyncProfile.decode(complete.encode()).restoringEmptyLibraries)
    }

    @Test
    fun `captures only the scopes stored under the same owner`() {
        val profile = LibrarySyncProfile(
            owner,
            true,
            "account",
            mapOf(
                Stack.MANGA to SyncScope("collection", "epoch-1", "manga-writer"),
                Stack.ANIME to SyncScope("collection", "epoch-2", "anime-writer"),
            ),
        )
        assertEquals(profile, LibrarySyncProfile.decode(profile.encode()))
        val encoded = profile.encode().decodeToString()
        assertThrows(IllegalArgumentException::class.java) {
            LibrarySyncProfile.decode(encoded.replace("\naccount\n", "\nforeign\n").encodeToByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            LibrarySyncProfile.decode(encoded.replace("\nANIME\t", "\nMANGA\t").encodeToByteArray())
        }
    }
}
