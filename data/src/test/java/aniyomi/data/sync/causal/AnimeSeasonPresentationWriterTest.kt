package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.Stack
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.data.entries.anime.AnimeRepositoryImpl
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.season.interactor.SeasonPresentation

class AnimeSeasonPresentationWriterTest {
    @Test
    fun `frozen selection updates only its flags and preserves excluded titles and other columns`() = animeDb {
        val donor = title("/donor", flags = Anime.SEASON_SHOW_UNSEEN or Anime.SEASON_SHOW_NOT_DOWNLOADED)
        val selected = title("/one", flags = Anime.SEASON_SHOW_DOWNLOADED)
        val unselected = title("/two")
        val private = title("/private", source = 55)
        val episodes = title("/episodes", seasonTitle = false)
        val notFavorite = title("/not-favorite", favorite = false)
        val writer = writer()
        val origin = writer.observe(donor) { true }
        val presentation = SeasonPresentation.fromDisplayed(origin.flags, downloadedOnly = true)
        val preview = writer.candidates(origin, presentation.mask, { it != 55L }) { true }
        preview.excluded shouldBe 2
        preview.eligible.map { it.identity.editionId }.toSet() shouldBe setOf(donor, selected, unselected)

        val addedLater = title("/new-favorite")
        seedCategory(9, "Keep")
        execute("INSERT INTO anime_category(anime_id, category_id) VALUES($selected, 9)")
        execute("UPDATE episode SET user_seen = 1, user_last_second_seen = 15 WHERE anime_id = $selected")
        execute(
            "UPDATE anime SET user_season_flags = user_season_flags | $OUTSIDE_MASK, user_episode_flags = 92, " +
                "parent_id = $donor, remote_season_number = 7, remote_season_source_order = 61 WHERE id = $selected",
        )
        val selectedObservation = preview.eligible.single { it.identity.editionId == selected }
        writer.apply(origin, listOf(selectedObservation), presentation) { true }

        flags(selected) shouldBe (OUTSIDE_MASK or Anime.SEASON_SHOW_DOWNLOADED or Anime.SEASON_SHOW_UNSEEN)
        listOf(unselected, private, episodes, notFavorite, addedLater).forEach { flags(it) shouldBe 0L }
        flags(donor) shouldBe (Anime.SEASON_SHOW_UNSEEN or Anime.SEASON_SHOW_NOT_DOWNLOADED)
        rows(
            "SELECT favorite, user_episode_flags, parent_id, remote_season_number, remote_season_source_order " +
                "FROM anime WHERE id=$selected",
            5,
        ) shouldBe listOf(listOf("1", "92", donor.toString(), "7.0", "61"))
        rows("SELECT user_seen, user_last_second_seen FROM episode WHERE anime_id=$selected", 2) shouldBe
            listOf(listOf("1", "15"))
        scalar("SELECT category_id FROM anime_category WHERE anime_id=$selected") shouldBe "9"
        noEffects()
    }

    @Test
    fun `same numeric ID and identical display after replacement has a different donor lifetime`() = animeDb {
        val donor = title("/donor", flags = Anime.SEASON_SHOW_COMPLETED)
        val writer = writer()
        val repository = AnimeRepositoryImpl(requireNotNull(animeHandler))
        val before = repository.getObservedAnimeById(donor)
        val original = writer.observe(donor) { true }

        execute("INSERT OR REPLACE INTO anime SELECT * FROM anime WHERE id=$donor")
        val after = repository.getObservedAnimeById(donor)

        before.anime shouldBe after.anime
        (before.editionGeneration == after.editionGeneration) shouldBe false
        writer.observe(donor) { true }.sameLifetime(original) shouldBe false
        var committed = false
        assertThrows<IllegalArgumentException> {
            writer.withObservedDonor(original, SeasonPresentation.ALL_MASK, { true }) { committed = true }
        }
        committed shouldBe false
        noEffects()
    }

    @Test
    fun `changed favorite masked value fetch type and repeated same-identity row invalidate the whole selection`() =
        animeDb {
            val donor = title("/donor", flags = Anime.SEASON_SHOW_UNSEEN)
            val first = title("/first")
            val last = title("/last")
            val writer = writer()
            val original = writer.observe(donor) { true }
            val value = SeasonPresentation.fromDisplayed(original.flags, false)

            val changes = listOf(
                "UPDATE anime SET favorite=0 WHERE id=$last" to "UPDATE anime SET favorite=1 WHERE id=$last",
                "UPDATE anime SET user_season_flags=2 WHERE id=$last" to
                    "UPDATE anime SET user_season_flags=0 WHERE id=$last",
                "UPDATE anime SET remote_fetch_type=1 WHERE id=$last" to
                    "UPDATE anime SET remote_fetch_type=0 WHERE id=$last",
                "INSERT OR REPLACE INTO anime SELECT * FROM anime WHERE id=$last" to null,
            )
            changes.forEach { (change, restore) ->
                val selected = listOf(first, last).map { id -> writer.observe(id) { true } }
                execute(change)
                assertThrows<IllegalArgumentException> { writer.apply(original, selected, value) { true } }
                flags(first) shouldBe 0L
                restore?.let { execute(it) }
            }
            noEffects()
        }

    @Test
    fun `scoped opt-in checks binding while dormant binding can receive local flags and emit nothing`() = animeDb {
        val donor = title("/donor", flags = Anime.SEASON_SHOW_UNSEEN)
        val destination = title("/destination")
        val writer = writer()
        val original = writer.observe(donor) { true }
        val unbound = writer.observe(destination) { true }
        val value = SeasonPresentation.fromDisplayed(original.flags, false)
        val repo = repository()
        val key = EditionKey("collection", Stack.ANIME, 1, "/destination")
        repo.author(DeclareEdition(key, "Target", "Source"))
        repo.bindEdition(key, destination)
        val bound = writer.observe(destination) { true }
        val before = rows("SELECT * FROM sync_binding ORDER BY stable_id", 7)
        val outbox = scalar("SELECT COUNT(*) FROM sync_outbox")

        unbound.matchesTarget(repo.scope, key) shouldBe false
        bound.matchesTarget(repo.scope, key) shouldBe true
        bound.matchesTarget(repo.scope, null) shouldBe false
        bound.matchesTarget(null, null) shouldBe true
        assertThrows<IllegalArgumentException> { writer.apply(original, listOf(unbound), value) { true } }
        writer.apply(original, listOf(bound), value) { true }
        flags(destination) shouldBe Anime.SEASON_SHOW_UNSEEN
        rows("SELECT * FROM sync_binding ORDER BY stable_id", 7) shouldBe before
        scalar("SELECT COUNT(*) FROM sync_outbox") shouldBe outbox
    }

    @Test
    fun `failure on final destination rolls back earlier writes and requires a new reviewed batch`() = animeDb {
        val donor = title("/donor", flags = Anime.SEASON_SHOW_COMPLETED)
        val first = title("/first")
        val last = title("/last")
        val writer = writer()
        val original = writer.observe(donor) { true }
        val value = SeasonPresentation.fromDisplayed(original.flags, false)
        val selected = listOf(first, last).map { id -> writer.observe(id) { true } }
        execute(
            "CREATE TRIGGER presentation_abort BEFORE UPDATE OF user_season_flags ON anime " +
                "WHEN NEW.id=$last BEGIN SELECT RAISE(ABORT, 'last title'); END",
        )

        assertThrows<Exception> { writer.apply(original, selected, value) { true } }
        flags(first) shouldBe 0L
        flags(last) shouldBe 0L
        execute("DROP TRIGGER presentation_abort")
        var checkpoints = 0
        assertThrows<IllegalStateException> { writer.apply(original, selected, value) { ++checkpoints < 3 } }
        flags(first) shouldBe 0L
        flags(last) shouldBe 0L

        val reviewedAgain = writer.candidates(original, value.mask, { true }) { true }
        writer.apply(original, reviewedAgain.eligible.filter { it.identity.editionId != donor }, value) { true }
        flags(first) shouldBe Anime.SEASON_SHOW_COMPLETED
        flags(last) shouldBe Anime.SEASON_SHOW_COMPLETED
        noEffects()
    }

    @Test
    fun `default initialization reads an observed nonfavorite life and keeps unowned bits`() = animeDb {
        val id = title("/new", flags = OUTSIDE_MASK, favorite = false)
        val writer = writer()
        val repository = AnimeRepositoryImpl(requireNotNull(animeHandler))
        val initial = repository.getObservedAnimeById(id)
        val value = SeasonPresentation.fromDisplayed(Anime.SEASON_SHOW_UNSEEN, false)

        writer.initializeDefaults(initial, value) { false }
        flags(id) shouldBe OUTSIDE_MASK
        execute("INSERT OR REPLACE INTO anime SELECT * FROM anime WHERE id=$id")
        writer.initializeDefaults(initial, value) { true }
        flags(id) shouldBe OUTSIDE_MASK
        writer.initializeDefaults(repository.getObservedAnimeById(id), value) { true }
        flags(id) shouldBe (OUTSIDE_MASK or Anime.SEASON_SHOW_UNSEEN)
        noEffects()
    }

    private fun animeDb(block: suspend SyncSqliteFixture.() -> Unit) = runBlocking {
        SyncSqliteFixture(Stack.ANIME).use { it.block() }
    }

    private fun SyncSqliteFixture.writer() = AnimeSeasonPresentationWriter(requireNotNull(animeHandler))

    private suspend fun SyncSqliteFixture.title(
        url: String,
        flags: Long = 0,
        favorite: Boolean = true,
        source: Long = 1,
        seasonTitle: Boolean = true,
    ): Long {
        val (id, _) = seed(url, "$url/item", source)
        execute(
            "UPDATE anime SET favorite=${if (favorite) 1 else 0}, user_season_flags=$flags, " +
                "remote_fetch_type=${if (seasonTitle) 0 else 1} WHERE id=$id",
        )
        return id
    }

    private suspend fun SyncSqliteFixture.flags(id: Long): Long =
        requireNotNull(scalar("SELECT user_season_flags FROM anime WHERE id=$id")).toLong()

    private suspend fun SyncSqliteFixture.noEffects() {
        listOf("sync_outbox", "sync_event", "sync_season_projection", "anime_track", "anime_history").forEach {
            scalar("SELECT COUNT(*) FROM $it") shouldBe "0"
        }
    }

    companion object {
        private const val OUTSIDE_MASK = 1L shl 56
    }
}
