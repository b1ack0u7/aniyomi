package eu.kanade.tachiyomi.data.backup.importer

import aniyomi.domain.sync.causal.BackupImportEdition
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeSource
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LegacyBackup
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.PreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import io.kotest.matchers.shouldBe
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class BackupImportReaderTest {
    private val reader = BackupImportReader()

    @Test
    fun `source identity is SHA256 of exact bytes before decompression`() {
        val bytes = byteArrayOf(0xa0.toByte(), 0x1f, 0)
        val raw = reader.read(bytes)
        raw.importSourceId shouldBe "247a708cac833bd45d732e44e6ff9687ecb3a61b4d7bd25030e250eb0b645e91"
        reader.read(bytes).importSourceId shouldBe raw.importSourceId
        val zipped = reader.read(gzip(bytes))
        (zipped.importSourceId == raw.importSourceId) shouldBe false
        zipped.manga.titles shouldBe emptyList()
        zipped.isLegacy shouldBe false
    }

    @Test
    fun `independently encoded protobuf keeps both stacks and exact URLs`() {
        val bytes = byteArrayOf(
            0x0a, 0x09, 0x08, 0x05, 0x12, 0x02, 0x2f, 0x6d, 0x1a, 0x01, 0x4d,
            0xaa.toByte(), 0x1f, 0x09, 0x08, 0x06, 0x12, 0x02, 0x2f, 0x61, 0x1a, 0x01, 0x41,
            0xa0.toByte(), 0x1f, 0x00,
        )
        val imported = reader.read(bytes)
        imported.isLegacy shouldBe false
        imported.manga.titles.single().apply {
            sourceId shouldBe 5L
            url shouldBe "/m"
            name shouldBe "M"
        }
        imported.anime.titles.single().apply {
            sourceId shouldBe 6L
            url shouldBe "/a"
            name shouldBe "A"
        }
    }

    @Test
    fun `current manga and anime map exact identities original UTC and native position units`() {
        val imported = reader.read(encode(backup()))
        imported.isLegacy shouldBe false
        imported.manga.stack shouldBe Stack.MANGA
        imported.anime.stack shouldBe Stack.ANIME
        imported.manga.importSourceId shouldBe imported.importSourceId
        imported.anime.importSourceId shouldBe imported.importSourceId
        val manga = imported.manga.titles.single()
        manga.sourceId shouldBe 81L
        manga.sourceName shouldBe "Missing manga extension"
        manga.url shouldBe "/Title/%2f?x=A"
        manga.name shouldBe "A title"
        manga.favorite shouldBe false
        manga.items.single().apply {
            url shouldBe "/Chapter/%2F"
            name shouldBe "Chapter 01"
            completed shouldBe true
            bookmark shouldBe true
            position shouldBe 7L
            filler shouldBe null
            historyUtcMs shouldBe listOf(1_600_000_000_123L)
        }
        val episode = imported.anime.titles.first().items.single()
        episode.position shouldBe 987_654L
        episode.completed shouldBe false
        episode.bookmark shouldBe true
        episode.filler shouldBe true
        episode.historyUtcMs shouldBe listOf(1_500_000_000_999L)
    }

    @Test
    fun `legacy anime fields use active legacy model without losing manga or history`() {
        val current = backup()
        val bytes = ProtoBuf.encodeToByteArray(
            LegacyBackup.serializer(),
            LegacyBackup(
                backupManga = current.backupManga,
                backupAnime = current.backupAnime,
                backupCategories = current.backupCategories,
                backupAnimeCategories = current.backupAnimeCategories,
                backupSources = current.backupSources,
                backupAnimeSources = current.backupAnimeSources,
            ),
        )
        val legacy = reader.read(gzip(bytes))
        val modern = reader.read(encode(current))
        legacy.isLegacy shouldBe true
        legacy.manga.titles shouldBe modern.manga.titles
        legacy.anime.titles shouldBe modern.anime.titles
        legacy.manga.categories shouldBe modern.manga.categories
        legacy.anime.categories shouldBe modern.anime.categories
    }

    @Test
    fun `modern marker takes precedence over retired legacy anime fields`() {
        val bytes = ProtoBuf.encodeToByteArray(
            LegacyBackup.serializer(),
            LegacyBackup(backupAnime = listOf(BackupAnime(999, "/obsolete", "Obsolete"))),
        ) + encode(backup())
        val imported = reader.read(bytes)
        imported.isLegacy shouldBe false
        imported.anime.titles.map { it.url } shouldBe listOf("/show", "/season")
    }

    @Test
    fun `category file orders map to independent identities without using IDs or equal names`() {
        val imported = reader.read(encode(backup()))
        imported.manga.categories.map { it.id } shouldBe listOf(1L, 2L)
        imported.manga.categories.map { it.name } shouldBe listOf("Same name", "Same name")
        imported.manga.titles.single().categories shouldBe listOf(2L)
        imported.anime.categories.map { it.id } shouldBe listOf(1L)
        imported.anime.titles.first().categories shouldBe listOf(1L)
    }

    @Test
    fun `ambiguous or missing category references suppress membership decisions`() {
        val backup = backup().apply {
            backupCategories = listOf(BackupCategory("A", 8, 71), BackupCategory("B", 8, 72))
            backupManga.single().categories = listOf(8, 77)
        }
        val source = reader.read(encode(backup)).manga
        source.categories.size shouldBe 2
        source.titles.single().includeCategories shouldBe false
        source.titles.single().categories shouldBe emptyList()
        source.exclusions.any { it.contains("ambiguous category references") } shouldBe true
    }

    @Test
    fun `season parent resolves only a unique file ID to exact source and URL`() {
        val imported = reader.read(encode(backup()))
        imported.manga.seasonsPresent shouldBe false
        imported.anime.seasonsPresent shouldBe true
        imported.anime.titles[1].apply {
            parent shouldBe BackupImportEdition(82, "/show")
            seasonNumber shouldBe "2.5"
            seasonOrder shouldBe 3L
            includeSeason shouldBe true
        }
    }

    @Test
    fun `missing or ambiguous parent IDs cannot become a null parent decision`() {
        val current = backup()
        current.backupAnime.first().id = 99
        val source = reader.read(encode(current)).anime
        source.titles[1].parent shouldBe null
        source.titles[1].includeSeason shouldBe false
        source.exclusions.any { it.contains("missing or ambiguous season parent") } shouldBe true

        val duplicate = backup()
        duplicate.backupAnime.first().id = 11
        val bytes = encode(duplicate.copy(backupAnime = duplicate.backupAnime + BackupAnime(83, "/other", id = 11)))
        reader.read(bytes).anime.titles[1].includeSeason shouldBe false
    }

    @Test
    fun `history only children do not fabricate progress and retain all original dates without durations`() {
        val current = backup()
        current.backupManga.single().chapters = emptyList()
        current.backupManga.single().history = listOf(
            BackupHistory("/history", 123_456_789, 999, BackupChapter("/history", "Historic chapter", read = true)),
            BackupHistory("/history", 987_654_321, 999),
            BackupHistory("/without-metadata", 456_789_123, 999),
        )
        current.backupAnime.first().episodes = emptyList()
        current.backupAnime.first().history = listOf(
            BackupAnimeHistory("/old-episode", 567_891_234, 888, BackupEpisode("/wrong-url", "Wrong child")),
        )
        val result = reader.read(encode(current))
        result.manga.titles.single().items.first().apply {
            name shouldBe "Historic chapter"
            includeProgress shouldBe false
            historyUtcMs shouldBe listOf(123_456_789L, 987_654_321L)
        }
        result.manga.titles.single().items[1].name shouldBe "/without-metadata"
        result.anime.titles.first().items.single().apply {
            name shouldBe "/old-episode"
            includeProgress shouldBe false
            filler shouldBe null
            historyUtcMs shouldBe listOf(567_891_234L)
        }
    }

    @Test
    fun `different values for duplicate exact entities are not reduced by maxima or timestamps`() {
        val current = backup()
        val old = current.backupManga.single().chapters.single()
        current.backupManga.single().chapters = listOf(old, old.copy(read = false, lastPageRead = 2))
        val result = reader.read(encode(current))
        result.manga.titles.single().items.map { it.completed to it.position } shouldBe
            listOf(true to 7L, false to 2L)
    }

    @Test
    fun `import choices do not infer removals from omitted categories or history`() {
        val result = reader.read(encode(backup()), BackupImportOptions(categories = false, history = false))
        result.manga.categories shouldBe emptyList()
        result.anime.categories shouldBe emptyList()
        result.manga.categoriesPresent shouldBe false
        result.manga.titles.single().includeCategories shouldBe false
        result.manga.titles.single().items.single().historyUtcMs shouldBe emptyList()
        result.anime.titles.first().items.single().historyUtcMs shouldBe emptyList()
        val categoriesOnly = reader.read(encode(backup()), BackupImportOptions(libraryEntries = false, history = false))
        categoriesOnly.manga.titles shouldBe emptyList()
        categoriesOnly.anime.titles shouldBe emptyList()
        categoriesOnly.manga.categories.size shouldBe 2
    }

    @Test
    fun `history choice imports original dates independently of library progress and organization`() {
        val result = reader.read(encode(backup()), BackupImportOptions(libraryEntries = false))
        result.manga.titles.single().apply {
            includeFavorite shouldBe false
            includeCategories shouldBe false
            includeSeason shouldBe false
            items.single().includeProgress shouldBe false
            items.single().historyUtcMs shouldBe listOf(1_600_000_000_123L)
        }
        result.anime.titles.single().apply {
            url shouldBe "/show"
            includeFavorite shouldBe false
            includeSeason shouldBe false
            items.single().includeProgress shouldBe false
            items.single().historyUtcMs shouldBe listOf(1_500_000_000_999L)
        }
        result.anime.seasonsPresent shouldBe false
    }

    @Test
    fun `all six preference discriminators remain decodable but cannot enter import data`() {
        val values = listOf<PreferenceValue>(
            IntPreferenceValue(1),
            LongPreferenceValue(2),
            FloatPreferenceValue(3.5f),
            StringPreferenceValue("secret-token"),
            BooleanPreferenceValue(true),
            StringSetPreferenceValue(setOf("private-device")),
        )
        val current = backup().apply {
            backupPreferences = values.mapIndexed { index, value -> BackupPreference("private-$index", value) }
        }
        val bytes = encode(current)
        val decoded = ProtoBuf.decodeFromByteArray(Backup.serializer(), bytes)
        decoded.backupPreferences.map { it.value } shouldBe values
        val expectedNames = listOf(
            "IntPreferenceValue",
            "LongPreferenceValue",
            "FloatPreferenceValue",
            "StringPreferenceValue",
            "BooleanPreferenceValue",
            "StringSetPreferenceValue",
        )
        expectedNames.forEach {
            String(bytes, Charsets.ISO_8859_1).contains("eu.kanade.tachiyomi.data.backup.models.$it") shouldBe true
        }
        val imported = reader.read(bytes)
        imported.manga.titles shouldBe reader.read(encode(backup())).manga.titles
        imported.toString().contains("secret-token") shouldBe false
        imported.toString().contains("private-device") shouldBe false
    }

    @Test
    fun `unknown additive fields and retired numbers are skipped without changing entities`() {
        val bytes = encode(backup())
        val extended = Buffer().write(bytes)
            .write(byteArrayOf(0xa2.toByte(), 0x06, 0x03, 0x0f, 0x00, 0x01))
            .write(byteArrayOf(0xb2.toByte(), 0x06, 0x03, 0x0f, 0x00, 0x02))
            .write(byteArrayOf(0xa2.toByte(), 0x38, 0x03, 0x11, 0x22, 0x33))
            .readByteArray()
        val original = reader.read(bytes)
        val updated = reader.read(extended)
        (original.importSourceId == updated.importSourceId) shouldBe false
        updated.manga.titles shouldBe original.manga.titles
        updated.anime.titles shouldBe original.anime.titles
        ProtoBuf.decodeFromByteArray(Backup.serializer(), extended).backupManga.single().url shouldBe "/Title/%2f?x=A"
    }

    @Test
    fun `truncated framing invalid wire types empty files and truncated gzip are rejected`() {
        listOf(
            byteArrayOf(),
            byteArrayOf(0x0a, 0x20, 0x01),
            byteArrayOf(0x0f),
            byteArrayOf(0x08, 0x01),
            gzip(encode(backup())).dropLast(8).toByteArray(),
        ).forEach { bytes -> assertThrows<IOException> { reader.read(bytes) } }
    }

    private fun backup() = Backup(
        isLegacy = false,
        backupManga = listOf(
            BackupManga(
                source = 81,
                url = "/Title/%2f?x=A",
                title = "A title",
                favorite = false,
                chapters = listOf(
                    BackupChapter("/Chapter/%2F", "Chapter 01", read = true, bookmark = true, lastPageRead = 7),
                ),
                categories = listOf(9),
                history = listOf(BackupHistory("/Chapter/%2F", 1_600_000_000_123, readDuration = 123_456)),
            ),
        ),
        backupAnime = listOf(
            BackupAnime(
                source = 82,
                url = "/show",
                title = "A show",
                id = 11,
                episodes = listOf(
                    BackupEpisode(
                        "/episode",
                        "Episode 01",
                        bookmark = true,
                        lastSecondSeen = 987_654,
                        fillermark = true,
                    ),
                ),
                categories = listOf(0),
                history = listOf(BackupAnimeHistory("/episode", 1_500_000_000_999, readDuration = 555_444)),
            ),
            BackupAnime(
                82,
                "/season",
                "Another season",
                id = 12,
                parentId = 11,
                seasonNumber = 2.5,
                seasonSourceOrder = 3,
            ),
        ),
        backupCategories = listOf(BackupCategory("Same name", 8, 999), BackupCategory("Same name", 9, 998)),
        backupAnimeCategories = listOf(BackupCategory("Same name", 0, 999)),
        backupSources = listOf(BackupSource("Missing manga extension", 81)),
        backupAnimeSources = listOf(BackupAnimeSource("Missing anime extension", 82)),
    )

    private fun encode(backup: Backup) = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { output ->
        GZIPOutputStream(output).use { it.write(bytes) }
        output.toByteArray()
    }
}
