package tachiyomi.core.common.preference

import android.content.Context
import android.content.SharedPreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.AndroidPreferenceStore.CommitResult

class SeasonPreferenceCommitIndependentTest {
    private val download = "default_season_filter_by_downloaded"
    private val unseen = "default_season_filter_by_unseen"
    private val gridSize = "default_season_grid_display_size"
    private val localBadge = "default_season_local_overlay"
    private val original = mapOf(download to 4L, unseen to 8L, gridSize to 3, localBadge to true)
    private val incoming = mapOf(download to 2L, unseen to 16L, gridSize to 5, localBadge to false)

    @Test
    fun `context invalidation while the editor stages values cancels before commit`() {
        val disk = PreferenceDisk(original)
        val store = disk.open()
        val observed = store.compareKeys(incoming.keys)
        var authorized = true
        var staged = 0
        disk.onStage = {
            staged++
            if (staged == 2) authorized = false
        }

        store.commitCompared(observed, incoming) { authorized } shouldBe CommitResult.Changed

        staged shouldBe incoming.size
        disk.commitAttempts shouldBe 0
        store.isCompared(observed) shouldBe true
        store.getAll() shouldBe original
        disk.persisted() shouldBe original
    }

    @Test
    fun `same values restored by ordinary writes do not revive a reviewed defaults token`() {
        val disk = PreferenceDisk(original)
        val store = disk.open()
        val observed = store.compareKeys(incoming.keys)

        val legacyPreference = store.getLong(download)
        legacyPreference.set(2L)
        legacyPreference.set(4L)

        store.getAll() shouldBe original
        disk.persisted() shouldBe original
        store.isCompared(observed) shouldBe false
        store.commitCompared(observed, incoming) { true } shouldBe CommitResult.Changed
        disk.commitAttempts shouldBe 0
    }

    @Test
    fun `failed disk commit is unconfirmed even when all proposed values are visible in memory`() {
        val unrelated = "manga_preference" to 27
        val disk = PreferenceDisk(original + unrelated)
        val store = disk.open()
        val observed = store.compareKeys(incoming.keys)
        disk.commitSucceeds = false

        store.commitCompared(observed, incoming) { true } shouldBe CommitResult.Unconfirmed

        store.getAll() shouldBe incoming + unrelated
        disk.persisted() shouldBe original + unrelated
        val reviewedAfterFailure = store.compareKeys(incoming.keys)
        reviewedAfterFailure.contains(incoming) shouldBe false
        disk.open().compareKeys(original.keys).contains(original) shouldBe true

        disk.commitSucceeds = true
        store.commitCompared(observed, incoming) { true } shouldBe CommitResult.Changed
        store.commitCompared(reviewedAfterFailure, incoming) { true } shouldBe CommitResult.Saved

        disk.commitAttempts shouldBe 2
        store.compareKeys(incoming.keys).contains(incoming) shouldBe true
        disk.open().getAll() shouldBe incoming + unrelated
    }

    private class PreferenceDisk(initial: Map<String, Any>) {
        private var durable = initial.toMap()
        var commitSucceeds = true
        var onStage: () -> Unit = {}
        var commitAttempts = 0
            private set

        fun persisted(): Map<String, Any> = durable

        fun open(): AndroidPreferenceStore {
            val memory = durable.toMutableMap()
            val preferences = mockk<SharedPreferences>()
            every { preferences.all } answers { memory.toMutableMap() }
            every { preferences.edit() } answers {
                val staged = mutableMapOf<String, Any>()
                val editor = mockk<SharedPreferences.Editor>()
                every { editor.putLong(any(), any()) } answers {
                    staged[firstArg<String>()] = secondArg<Long>()
                    onStage()
                    editor
                }
                every { editor.putInt(any(), any()) } answers {
                    staged[firstArg<String>()] = secondArg<Int>()
                    onStage()
                    editor
                }
                every { editor.putBoolean(any(), any()) } answers {
                    staged[firstArg<String>()] = secondArg<Boolean>()
                    onStage()
                    editor
                }
                every { editor.commit() } answers {
                    commitAttempts++
                    memory.putAll(staged)
                    if (commitSucceeds) durable = memory.toMap()
                    commitSucceeds
                }
                every { editor.apply() } answers {
                    memory.putAll(staged)
                    durable = memory.toMap()
                }
                editor
            }
            return AndroidPreferenceStore(mockk<Context>(), preferences)
        }
    }
}
