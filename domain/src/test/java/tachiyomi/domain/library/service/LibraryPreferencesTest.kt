package tachiyomi.domain.library.service

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.season.interactor.SeasonPresentation
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LibraryPreferencesTest {

    @Test
    fun `saving season defaults preserves the distinct bits of all six filters`() {
        val preferences = preferences()
        val expectedFilters = mapOf(
            "default_season_filter_by_downloaded" to Anime.SEASON_SHOW_NOT_DOWNLOADED,
            "default_season_filter_by_unseen" to Anime.SEASON_SHOW_UNSEEN,
            "default_season_filter_by_started" to Anime.SEASON_SHOW_NOT_STARTED,
            "default_season_filter_by_completed" to Anime.SEASON_SHOW_COMPLETED,
            "default_season_filter_by_bookmarked" to Anime.SEASON_SHOW_NOT_BOOKMARKED,
            "default_season_filter_by_fillermarked" to Anime.SEASON_SHOW_FILLERMARKED,
        )
        val flags = expectedFilters.values.reduce(Long::or)

        val values = preferences.seasonDefaultValues(flags, includeDownloadFilter = true)

        values.filterKeys(expectedFilters::containsKey) shouldBe expectedFilters
    }

    @Test
    fun `season default snapshot masks a legacy crossed filter and retains independent saved fields`() {
        val values = ConcurrentHashMap<String, Any>()
        values["default_season_filter_by_downloaded"] = Anime.SEASON_SHOW_UNSEEN
        values["default_season_filter_by_unseen"] = Anime.SEASON_SHOW_SEEN
        values["default_season_filter_by_started"] = Anime.SEASON_SHOW_STARTED
        values["default_season_grid_display_mode"] = 3L
        values["default_season_grid_display_size"] = 6
        values["default_season_lang_overlay"] = true
        val preferences = preferences(values)

        val seasonFlags = Anime.create().copy(seasonFlags = preferences.seasonDefaultPresentation().bits)

        seasonFlags.seasonDownloadedFilterRaw shouldBe Anime.SHOW_ALL
        seasonFlags.seasonUnseenFilterRaw shouldBe Anime.SEASON_SHOW_SEEN
        seasonFlags.seasonStartedFilterRaw shouldBe Anime.SEASON_SHOW_STARTED
        seasonFlags.seasonDisplayGridSize shouldBe 6
        seasonFlags.seasonLangOverlay shouldBe true
        seasonFlags.seasonUnseenOverlay shouldBe true
    }

    @Test
    fun `reserved legacy sort displays and transfers source order with the stored direction`() {
        val legacy = Anime.SEASON_SORT_MASK or Anime.SEASON_SORT_ASC or Anime.SEASON_SHOW_BOOKMARKED
        val anime = Anime.create().copy(seasonFlags = legacy)
        val presentation = SeasonPresentation.fromDisplayed(legacy, downloadedOnly = false)
        val values = preferences().seasonDefaultValues(presentation.bits, includeDownloadFilter = true)

        anime.seasonSorting shouldBe Anime.SEASON_SORT_SOURCE
        anime.seasonSortDescending() shouldBe false
        presentation.bits shouldBe (Anime.SEASON_SORT_ASC or Anime.SEASON_SHOW_BOOKMARKED)
        values["default_season_sort_by_source_or_number"] shouldBe Anime.SEASON_SORT_SOURCE
        values["default_season_sort_by_ascending_or_descending"] shouldBe Anime.SEASON_SORT_ASC
    }

    @Test
    fun `both libraries retain every update from concurrent sources`() {
        val preferences = preferences()
        preferences.newMangaUpdatesCount().set(7)
        preferences.newAnimeUpdatesCount().set(11)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(5)
        try {
            val tasks = (1..5).map { count ->
                executor.submit {
                    start.await()
                    repeat(100) {
                        preferences.incrementNewMangaUpdatesCount(count)
                        preferences.incrementNewAnimeUpdatesCount(count * 2)
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        preferences.newMangaUpdatesCount().get() shouldBe 1507
        preferences.newAnimeUpdatesCount().get() shouldBe 3011
    }

    @Test
    fun `resetting one library leaves the other count intact and accepts subsequent updates`() {
        val preferences = preferences()
        preferences.incrementNewMangaUpdatesCount(2)
        preferences.incrementNewAnimeUpdatesCount(3)

        preferences.resetNewMangaUpdatesCount()
        preferences.newMangaUpdatesCount().get() shouldBe 0
        preferences.newAnimeUpdatesCount().get() shouldBe 3
        preferences.incrementNewMangaUpdatesCount(5)
        preferences.resetNewAnimeUpdatesCount()

        preferences.newMangaUpdatesCount().get() shouldBe 5
        preferences.newAnimeUpdatesCount().get() shouldBe 0
    }

    @Test
    fun `success timestamps are independent and do not reuse the ambiguous legacy timestamp`() {
        val values = ConcurrentHashMap<String, Any>()
        values[Preference.appStateKey("library_update_last_timestamp")] = 123L
        val preferences = preferences(values)

        preferences.mangaLastUpdatedTimestamp().get() shouldBe 0L
        preferences.animeLastUpdatedTimestamp().get() shouldBe 0L
        preferences.mangaLastUpdatedTimestamp().set(456L)
        preferences.animeLastUpdatedTimestamp().get() shouldBe 0L
        preferences.animeLastUpdatedTimestamp().set(789L)

        preferences.mangaLastUpdatedTimestamp().get() shouldBe 456L
        preferences.animeLastUpdatedTimestamp().get() shouldBe 789L
        Preference.isAppState(preferences.mangaLastUpdatedTimestamp().key()) shouldBe true
        Preference.isAppState(preferences.animeLastUpdatedTimestamp().key()) shouldBe true
    }

    private fun preferences(values: ConcurrentHashMap<String, Any> = ConcurrentHashMap()): LibraryPreferences {
        val store = mockk<PreferenceStore>()
        val ints = ConcurrentHashMap<String, Preference<Int>>()
        val longs = ConcurrentHashMap<String, Preference<Long>>()
        val booleans = ConcurrentHashMap<String, Preference<Boolean>>()
        every { store.getAll() } answers { values.toMap() }
        every { store.getInt(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<Int>()
            ints.computeIfAbsent(key) { preference(key, default, values) }
        }
        every { store.getLong(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<Long>()
            longs.computeIfAbsent(key) { preference(key, default, values) }
        }
        every { store.getBoolean(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<Boolean>()
            booleans.computeIfAbsent(key) { preference(key, default, values) }
        }
        return LibraryPreferences(store)
    }

    private inline fun <reified T : Any> preference(
        preferenceKey: String,
        default: T,
        values: ConcurrentHashMap<String, Any>,
    ): Preference<T> = mockk {
        every { key() } returns preferenceKey
        every { defaultValue() } returns default
        every { get() } answers { values[preferenceKey] as? T ?: default }
        every { set(any()) } answers {
            values[preferenceKey] = firstArg<T>()
            Unit
        }
    }
}
