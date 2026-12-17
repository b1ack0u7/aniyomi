package eu.kanade.tachiyomi.ui.entries.anime

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import eu.kanade.domain.sync.SecondaryRouteGate
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tachiyomi.domain.entries.anime.model.Anime

class AnimeAiringMetadataTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @Test
    fun `opening a private anime with a configured tracker does not fetch or write airing metadata`() = runTest {
        val f = Fixture(private = true)
        f.adapter.update(f.anime, listOf(mockk<AnimeTrackItem>()), manual = false) shouldBe null
        f.calls shouldBe emptyList()
    }

    @Test
    fun `unchanged public airing metadata avoids the update that would advance backup timestamps`() = runTest {
        val f = Fixture()
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe f.cached
        f.calls shouldBe listOf("load", "read")
    }

    @Test
    fun `changed public metadata persists only after loading and revalidating the current identity`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.adapter.update(f.anime, emptyList(), manual = true) shouldBe (2 to 120L)
        f.calls shouldBe listOf("load", "read", "write")
        f.written shouldBe (2 to 120L)
    }

    @Test
    fun `private transition while metadata is suspended rejects its late public write`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.onLoad = { f.private = true }
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.calls shouldBe listOf("load")
    }

    @Test
    fun `a privacy round trip without a flow emission invalidates the old metadata callback`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.onLoad = { ContentPrivacyBoundary.change { Unit } }
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.calls shouldBe listOf("load")
    }

    @Test
    fun `provider replacement during metadata lookup cannot write into a later context`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.onLoad = {
            ContentSessions.provider = ContentSyncProvider { _, _, _ -> null }
            ContentSessions.provider = null
        }
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.calls shouldBe listOf("load")
    }

    @Test
    fun `reused anime identity closes metadata callbacks permanently`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.current = f.anime.copy(url = "/replacement")
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.current = f.anime
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.calls shouldBe listOf("load", "read")
    }

    @Test
    fun `privacy change during the final identity read suppresses persistence`() = runTest {
        val f = Fixture()
        f.loaded = 2 to 120L
        f.onRead = { f.private = true }
        f.adapter.update(f.anime, emptyList(), manual = false) shouldBe null
        f.calls shouldBe listOf("load", "read")
    }

    private class Fixture(var private: Boolean = false) {
        val anime = Anime.create().copy(id = 7, source = 1, url = "/anime")
        val cached = anime.nextEpisodeToAir to anime.nextEpisodeAiringAt
        var loaded = cached
        var current = anime
        var onLoad: () -> Unit = {}
        var onRead: () -> Unit = {}
        var written: Pair<Int, Long>? = null
        val calls = mutableListOf<String>()
        private val gate = SecondaryRouteGate(privateNow = { private }, allowScoped = true, onBlocked = {})
        val adapter = AnimeAiringMetadata(
            gate = gate,
            isPrivate = { private },
            read = {
                it shouldBe 7L
                calls += "read"
                onRead()
                current
            },
            load = { _, _, _ ->
                calls += "load"
                onLoad()
                loaded
            },
            write = { expected, value, isCurrent ->
                expected.id shouldBe 7L
                isCurrent() shouldBe true
                calls += "write"
                written = value
                true
            },
        )
    }
}
