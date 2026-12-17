package eu.kanade.tachiyomi.ui.player

import eu.kanade.tachiyomi.data.database.models.anime.EpisodeImpl
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PlayerProgressCheckpointerTest {
    @Test
    fun `continuous 1Hz playback throttles checkpoints and flushes final position once on pause and close`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 10_000L
        val checkpointer = PlayerProgressCheckpointer(
            periodicIntervalMs = 30_000L,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val episode = EpisodeImpl().apply {
            id = 3L
            last_second_seen = 0L
            total_seconds = 1_440_000L
        }

        val emitted = mutableListOf<PlayerProgressCheckpointer.Checkpoint>()
        for (sec in 0..300) {
            val prevPos = episode.last_second_seen
            val positionMs = sec * 1_000L
            episode.last_second_seen = positionMs
            emitted += checkpointer.onProgress(
                episode = episode,
                episodeId = 3L,
                positionMs = positionMs,
                durationMs = 1_440_000L,
                seen = false,
                completed = false,
                positionChanged = positionMs != prevPos,
                durationChanged = false,
                deliberate = false,
                historyObservation = 0L,
            )
            wallMs += 1_000L
            monotonicMs += 1_000L
        }

        // Emits on first real progress (1s) and every 30s (31s..271s) = 10 periodic checkpoints.
        emitted.map { it.positionMs } shouldBe listOf(
            1_000L,
            31_000L,
            61_000L,
            91_000L,
            121_000L,
            151_000L,
            181_000L,
            211_000L,
            241_000L,
            271_000L,
        )

        // Advance wall clock after playback stopped to verify flush preserves tick capture time.
        val lastTickWallMs = 1_700_000_300_000L
        wallMs += 600_000L
        monotonicMs += 600_000L

        val flushedOnPause = checkpointer.flush()!!
        flushedOnPause.positionMs shouldBe 300_000L
        flushedOnPause.historyActivity shouldBe true
        flushedOnPause.deliberate shouldBe false
        flushedOnPause.occurredAtUtcMs shouldBe lastTickWallMs

        // Repeated boundary flushes (pause -> onPause -> onSaveInstanceState -> onCleared) are no-ops.
        checkpointer.flush() shouldBe null
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `deliberate rewind flushes immediately and subsequent advances preserve pending progress for close`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = PlayerProgressCheckpointer(
            periodicIntervalMs = 30_000L,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val episode = EpisodeImpl().apply {
            id = 3L
            last_second_seen = 180_000L
            total_seconds = 1_440_000L
        }

        // First advance at 181s flushes immediately; 182s..185s stay pending.
        checkpointer.onProgress(episode, 3L, 181_000L, 1_440_000L, false, false, true, false, false, 0L)
            .shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(episode, 3L, 182_000L, 1_440_000L, false, false, true, false, false, 0L)
            .shouldBeEmpty()

        // Explicit rewind to 60s (PRO-07 / PRO-08) flushes immediately and discards stale pending 182s.
        wallMs += 1_000L
        monotonicMs += 1_000L
        val rewindTime = wallMs
        val rewind = checkpointer.onProgress(episode, 3L, 60_000L, 1_440_000L, false, false, true, false, true, 0L)
        rewind.shouldHaveSize(1)
        rewind.single().positionMs shouldBe 60_000L
        rewind.single().deliberate shouldBe true
        rewind.single().historyActivity shouldBe true
        rewind.single().occurredAtUtcMs shouldBe rewindTime

        // Subsequent forward ticks (61s..65s) stay pending and flush on pause/close as non-deliberate advances.
        for (sec in 61..65) {
            wallMs += 1_000L
            monotonicMs += 1_000L
            checkpointer.onProgress(episode, 3L, sec * 1_000L, 1_440_000L, false, false, true, false, false, 0L)
                .shouldBeEmpty()
        }
        val finalAdvanceTime = wallMs
        wallMs += 50_000L

        val flushed = checkpointer.flush()!!
        flushed.positionMs shouldBe 65_000L
        flushed.deliberate shouldBe false
        flushed.historyActivity shouldBe true
        flushed.occurredAtUtcMs shouldBe finalAdvanceTime
    }

    @Test
    fun `completion crossing flushes immediately within periodic window`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = PlayerProgressCheckpointer(
            periodicIntervalMs = 30_000L,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val episode = EpisodeImpl().apply { id = 3L }

        checkpointer.onProgress(episode, 3L, 84_000L, 100_000L, false, false, true, false, false, 0L)
            .shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L

        val completed = checkpointer.onProgress(episode, 3L, 85_000L, 100_000L, true, true, true, false, false, 0L)
        completed.shouldHaveSize(1)
        completed.single().positionMs shouldBe 85_000L
        completed.single().completed shouldBe true
        completed.single().seen shouldBe true
        completed.single().occurredAtUtcMs shouldBe wallMs
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `switching episodes flushes outgoing pending progress before recording next episode`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = PlayerProgressCheckpointer(
            periodicIntervalMs = 30_000L,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val ep3 = EpisodeImpl().apply { id = 3L }
        val ep4 = EpisodeImpl().apply { id = 4L }

        checkpointer.onProgress(ep3, 3L, 1_000L, 100_000L, false, false, true, false, false, 0L).shouldHaveSize(1)
        wallMs += 10_000L
        monotonicMs += 10_000L
        val ep3Time = wallMs
        checkpointer.onProgress(ep3, 3L, 11_000L, 100_000L, false, false, true, false, false, 0L).shouldBeEmpty()

        wallMs += 5_000L
        monotonicMs += 5_000L
        val ep4Time = wallMs
        val emitted = checkpointer.onProgress(ep4, 4L, 1_000L, 100_000L, false, false, true, false, false, 0L)
        emitted.shouldHaveSize(2)
        emitted[0].episodeId shouldBe 3L
        emitted[0].positionMs shouldBe 11_000L
        emitted[0].occurredAtUtcMs shouldBe ep3Time
        emitted[1].episodeId shouldBe 4L
        emitted[1].positionMs shouldBe 1_000L
        emitted[1].occurredAtUtcMs shouldBe ep4Time
    }

    @Test
    fun `no-activity tick after barrier cannot adopt newer barrier generation for pending activity`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = PlayerProgressCheckpointer(
            periodicIntervalMs = 30_000L,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val episode = EpisodeImpl().apply { id = 3L }

        // Initial tick at same position and duration does not emit or buffer anything.
        checkpointer.onProgress(episode, 3L, 60_000L, 100_000L, false, false, false, false, false, 0L)
            .shouldBeEmpty()
        checkpointer.flush() shouldBe null

        // Real activity at 61s flushes; 62s stays pending under barrier generation 0.
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(episode, 3L, 61_000L, 100_000L, false, false, true, false, false, 0L).shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L
        val tick62Time = wallMs
        checkpointer.onProgress(episode, 3L, 62_000L, 100_000L, false, false, true, false, false, 0L).shouldBeEmpty()

        // A no-activity duration update under barrier generation 1 must keep observation 0 and tick62Time.
        wallMs += 2_000L
        monotonicMs += 2_000L
        checkpointer.onProgress(episode, 3L, 62_000L, 101_000L, false, false, false, true, false, 1L).shouldBeEmpty()

        val flushed = checkpointer.flush()!!
        flushed.historyActivity shouldBe true
        flushed.historyObservation shouldBe 0L
        flushed.occurredAtUtcMs shouldBe tick62Time
    }
}
