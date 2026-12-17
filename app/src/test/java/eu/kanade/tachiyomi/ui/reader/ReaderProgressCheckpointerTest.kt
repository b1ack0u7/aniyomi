package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.data.database.models.manga.ChapterImpl
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ReaderProgressCheckpointerTest {

    private fun chapter(id: Long): ReaderChapter = ReaderChapter(
        ChapterImpl().apply {
            this.id = id
            name = "Chapter $id"
        },
    )

    @Test
    fun `normal 25-page reading throttles checkpoints and flushes completion immediately`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 10_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        val emitted = mutableListOf<ReaderProgressCheckpointer.Checkpoint>()
        for (page in 0..24) {
            emitted += checkpointer.onProgress(
                readerChapter = readerChapter,
                chapterId = 71L,
                pageIndex = page,
                completed = page == 24,
                deliberate = false,
                historyActivity = true,
                historyObservation = 0L,
            )
            wallMs += 1_000L
            monotonicMs += 1_000L
        }

        emitted.map { it.pageIndex } shouldBe listOf(0, 5, 10, 15, 20, 24)
        emitted.dropLast(1).all { !it.completed } shouldBe true
        emitted.last().completed shouldBe true
        emitted.last().occurredAtUtcMs shouldBe 1_700_000_024_000L
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `incomplete reading flushes pending page once on pause and preserves capture time across repeated flushes`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 10_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        val emitted = mutableListOf<ReaderProgressCheckpointer.Checkpoint>()
        for (page in 0..12) {
            emitted += checkpointer.onProgress(
                readerChapter = readerChapter,
                chapterId = 71L,
                pageIndex = page,
                completed = false,
                deliberate = false,
                historyActivity = true,
                historyObservation = 0L,
            )
            wallMs += 1_000L
            monotonicMs += 1_000L
        }

        emitted.map { it.pageIndex } shouldBe listOf(0, 5, 10)

        val lastPageWallMs = 1_700_000_012_000L
        wallMs += 600_000L
        monotonicMs += 600_000L

        val flushedOnPause = checkpointer.flush()!!
        flushedOnPause.pageIndex shouldBe 12
        flushedOnPause.completed shouldBe false
        flushedOnPause.historyActivity shouldBe true
        flushedOnPause.deliberate shouldBe false
        flushedOnPause.occurredAtUtcMs shouldBe lastPageWallMs

        // Repeated boundary flushes (onPause -> onActivityFinish -> onCleared) are no-ops.
        checkpointer.flush() shouldBe null
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `periodic time threshold flushes slow page-by-page reading after interval elapses`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        val emitted = mutableListOf<ReaderProgressCheckpointer.Checkpoint>()
        for (page in 0..4) {
            emitted += checkpointer.onProgress(
                readerChapter = readerChapter,
                chapterId = 71L,
                pageIndex = page,
                completed = false,
                deliberate = false,
                historyActivity = true,
                historyObservation = 0L,
            )
            wallMs += 10_000L
            monotonicMs += 10_000L
        }

        emitted.map { it.pageIndex } shouldBe listOf(0, 2, 4)
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `deliberate seek and rewind flush immediately and discard stale pending page`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        checkpointer.onProgress(readerChapter, 71L, 0, false, false, true, 0L).shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 1, false, false, true, 0L).shouldBeEmpty()
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 2, false, false, true, 0L).shouldBeEmpty()

        wallMs += 1_000L
        monotonicMs += 1_000L
        val seekTime = wallMs
        val seek = checkpointer.onProgress(readerChapter, 71L, 18, false, true, true, 0L)
        seek.shouldHaveSize(1)
        seek.single().pageIndex shouldBe 18
        seek.single().deliberate shouldBe true
        seek.single().occurredAtUtcMs shouldBe seekTime

        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 19, false, false, true, 0L).shouldBeEmpty()

        wallMs += 1_000L
        monotonicMs += 1_000L
        val rewindTime = wallMs
        val rewind = checkpointer.onProgress(readerChapter, 71L, 7, false, true, true, 0L)
        rewind.shouldHaveSize(1)
        rewind.single().pageIndex shouldBe 7
        rewind.single().deliberate shouldBe true
        rewind.single().occurredAtUtcMs shouldBe rewindTime

        for (page in 8..9) {
            wallMs += 1_000L
            monotonicMs += 1_000L
            checkpointer.onProgress(readerChapter, 71L, page, false, false, true, 0L).shouldBeEmpty()
        }
        val finalAdvanceTime = wallMs
        wallMs += 50_000L

        val flushed = checkpointer.flush()!!
        flushed.pageIndex shouldBe 9
        flushed.deliberate shouldBe false
        flushed.historyActivity shouldBe true
        flushed.occurredAtUtcMs shouldBe finalAdvanceTime
    }

    @Test
    fun `completion crossing flushes immediately within periodic window`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        checkpointer.onProgress(readerChapter, 71L, 0, false, false, true, 0L).shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 1, false, false, true, 0L).shouldBeEmpty()

        wallMs += 1_000L
        monotonicMs += 1_000L
        val completed = checkpointer.onProgress(readerChapter, 71L, 2, true, false, true, 0L)
        completed.shouldHaveSize(1)
        completed.single().pageIndex shouldBe 2
        completed.single().completed shouldBe true
        completed.single().occurredAtUtcMs shouldBe wallMs
        checkpointer.flush() shouldBe null
    }

    @Test
    fun `switching chapters flushes outgoing pending progress before recording next chapter`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val ch1 = chapter(71L)
        val ch2 = chapter(72L)

        checkpointer.onProgress(ch1, 71L, 0, false, false, true, 0L).shouldHaveSize(1)
        wallMs += 2_000L
        monotonicMs += 2_000L
        val ch1Time = wallMs
        checkpointer.onProgress(ch1, 71L, 3, false, false, true, 0L).shouldBeEmpty()

        wallMs += 3_000L
        monotonicMs += 3_000L
        val ch2Time = wallMs
        val emitted = checkpointer.onProgress(ch2, 72L, 0, false, false, true, 0L)
        emitted.shouldHaveSize(2)
        emitted[0].chapterId shouldBe 71L
        emitted[0].pageIndex shouldBe 3
        emitted[0].occurredAtUtcMs shouldBe ch1Time
        emitted[1].chapterId shouldBe 72L
        emitted[1].pageIndex shouldBe 0
        emitted[1].occurredAtUtcMs shouldBe ch2Time
    }

    @Test
    fun `explicit flush before chapter switch prevents duplicate outgoing checkpoint`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val ch1 = chapter(71L)
        val ch2 = chapter(72L)

        checkpointer.onProgress(ch1, 71L, 0, false, false, true, 0L).shouldHaveSize(1)
        wallMs += 2_000L
        monotonicMs += 2_000L
        checkpointer.onProgress(ch1, 71L, 2, false, false, true, 0L).shouldBeEmpty()

        val flushed = checkpointer.flush(71L)!!
        flushed.chapterId shouldBe 71L
        flushed.pageIndex shouldBe 2

        wallMs += 1_000L
        monotonicMs += 1_000L
        val next = checkpointer.onProgress(ch2, 72L, 0, false, false, true, 0L)
        next.shouldHaveSize(1)
        next.single().chapterId shouldBe 72L
        next.single().pageIndex shouldBe 0
    }

    @Test
    fun `repeated identical positions without completion change do not spam redundant writes`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        checkpointer.onProgress(readerChapter, 71L, 4, false, false, true, 0L).shouldHaveSize(1)

        wallMs += 20_000L
        monotonicMs += 20_000L
        checkpointer.onProgress(readerChapter, 71L, 4, false, false, false, 0L).shouldBeEmpty()
        checkpointer.onProgress(readerChapter, 71L, 4, false, false, true, 0L).shouldBeEmpty()
        checkpointer.flush() shouldBe null

        // Completion crossing at the same page index still flushes immediately.
        val completed = checkpointer.onProgress(readerChapter, 71L, 4, true, false, false, 0L)
        completed.shouldHaveSize(1)
        completed.single().completed shouldBe true

        // Subsequent non-deliberate duplicate callbacks on the completed page do not re-emit.
        wallMs += 20_000L
        monotonicMs += 20_000L
        checkpointer.onProgress(readerChapter, 71L, 4, true, false, false, 0L).shouldBeEmpty()
        checkpointer.onProgress(readerChapter, 71L, 4, true, false, true, 0L).shouldBeEmpty()
        checkpointer.flush() shouldBe null

        // Explicit deliberate seek to the same page still flushes immediately.
        val deliberate = checkpointer.onProgress(readerChapter, 71L, 4, true, true, true, 0L)
        deliberate.shouldHaveSize(1)
        deliberate.single().deliberate shouldBe true
    }

    @Test
    fun `no-activity duplicate callback cannot adopt newer barrier generation for pending activity`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        checkpointer.onProgress(readerChapter, 71L, 0, false, false, false, 0L).shouldBeEmpty()
        checkpointer.flush() shouldBe null

        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 0, false, false, true, 0L).shouldHaveSize(1)

        wallMs += 1_000L
        monotonicMs += 1_000L
        val page1Time = wallMs
        checkpointer.onProgress(readerChapter, 71L, 1, false, false, true, 0L).shouldBeEmpty()

        wallMs += 2_000L
        monotonicMs += 2_000L
        checkpointer.onProgress(readerChapter, 71L, 1, false, false, false, 1L).shouldBeEmpty()

        val flushed = checkpointer.flush()!!
        flushed.pageIndex shouldBe 1
        flushed.historyActivity shouldBe true
        flushed.historyObservation shouldBe 0L
        flushed.occurredAtUtcMs shouldBe page1Time
    }

    @Test
    fun `reset clears active chapter and pending progress`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val readerChapter = chapter(71L)

        checkpointer.onProgress(readerChapter, 71L, 0, false, false, true, 0L).shouldHaveSize(1)
        wallMs += 1_000L
        monotonicMs += 1_000L
        checkpointer.onProgress(readerChapter, 71L, 1, false, false, true, 0L).shouldBeEmpty()

        checkpointer.reset()
        checkpointer.flush() shouldBe null

        wallMs += 1_000L
        monotonicMs += 1_000L
        val afterReset = checkpointer.onProgress(readerChapter, 71L, 1, false, false, true, 0L)
        afterReset.shouldHaveSize(1)
        afterReset.single().pageIndex shouldBe 1
    }

    @Test
    fun `integrates with ReaderProgressIntent across restore, normal reading, seek, and chapter switch`() {
        var wallMs = 1_700_000_000_000L
        var monotonicMs = 1_000L
        val intent = ReaderProgressIntent(71L to 9)
        val checkpointer = ReaderProgressCheckpointer(
            periodicIntervalMs = 15_000L,
            periodicPageInterval = 5,
            wallClock = { wallMs },
            monotonicClock = { monotonicMs },
        )
        val ch1 = chapter(71L)
        val ch2 = chapter(72L)
        val emitted = mutableListOf<ReaderProgressCheckpointer.Checkpoint>()

        fun select(target: ReaderChapter, index: Int, lastIndex: Int) {
            val chapterId = target.chapter.id!!
            val selection = intent.select(chapterId, index)
            if (!selection.restored) {
                emitted += checkpointer.onProgress(
                    readerChapter = target,
                    chapterId = chapterId,
                    pageIndex = index,
                    completed = index == lastIndex,
                    deliberate = selection.deliberate,
                    historyActivity = selection.historyActivity,
                    historyObservation = 0L,
                )
            }
            wallMs += 1_000L
            monotonicMs += 1_000L
        }

        // Restored page and duplicate render callback produce no checkpoints.
        select(ch1, 9, 24)
        select(ch1, 9, 24)
        emitted.shouldBeEmpty()

        // Normal reading from 10..24 throttles to first progress, every 5 pages, and completion.
        for (page in 10..24) {
            select(ch1, page, 24)
        }
        emitted.map { it.chapterId to it.pageIndex } shouldBe listOf(
            71L to 10,
            71L to 15,
            71L to 20,
            71L to 24,
        )

        // Deliberate slider seek backward and a subsequent advance flushed on chapter switch.
        intent.seek(71L, 12)
        select(ch1, 12, 24)
        select(ch1, 13, 24)
        select(ch2, 0, 19)

        emitted.drop(4).map { Triple(it.chapterId, it.pageIndex, it.deliberate) } shouldBe listOf(
            Triple(71L, 12, true),
            Triple(71L, 13, false),
            Triple(72L, 0, false),
        )
    }
}
