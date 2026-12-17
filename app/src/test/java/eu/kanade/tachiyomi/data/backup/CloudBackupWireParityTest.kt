package eu.kanade.tachiyomi.data.backup

import android.content.Context
import aniyomi.domain.sync.causal.Advance
import aniyomi.domain.sync.causal.ClearHistory
import aniyomi.domain.sync.causal.CreateCategory
import aniyomi.domain.sync.causal.CycleRef
import aniyomi.domain.sync.causal.DeclareEdition
import aniyomi.domain.sync.causal.DeclareItem
import aniyomi.domain.sync.causal.EditionKey
import aniyomi.domain.sync.causal.HistoryScope
import aniyomi.domain.sync.causal.ItemKey
import aniyomi.domain.sync.causal.Operation
import aniyomi.domain.sync.causal.Payload
import aniyomi.domain.sync.causal.Position
import aniyomi.domain.sync.causal.ProgressCycles
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.SetBookmark
import aniyomi.domain.sync.causal.SetCompletion
import aniyomi.domain.sync.causal.SetFavorite
import aniyomi.domain.sync.causal.SetMembership
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupV1
import eu.kanade.tachiyomi.data.backup.cloud.shouldPublishBackupComponent
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeTracking
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCategoryLayout
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupCustomButtons
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlanner
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.id
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.core.common.preference.Preference
import kotlin.random.Random

class CloudBackupWireParityTest {
    private val parser = ProtoBuf
    private val codec = CloudBackupCodec(parser) { source, key -> source == "source_42" && key == "display_language" }
    private val privateAppKey = Preference.privateKey("synthetic_login")
    private val publicAppSetting = setting("pref_display_mode_catalogue", "COMPACT_GRID")
    private val publicSourceSetting = setting("display_language", "es")
    private val unclassifiedSourceSetting = setting("unclassified_token", "synthetic_credential")

    @Test
    fun `remote only changes are preserved and local changes on separate keys are published`() {
        val original = listOf("original")
        val remote = listOf("remote")
        val local = listOf("local")
        shouldPublishBackupComponent(original, remote, original, null) shouldBe false
        shouldPublishBackupComponent(local, original, original, null) shouldBe true
        assertThrows<CloudBackupConflict> {
            shouldPublishBackupComponent(local, remote, original, null)
        }
        shouldPublishBackupComponent(local, remote, original, remote) shouldBe true
        assertThrows<CloudBackupConflict> {
            shouldPublishBackupComponent(original, remote, original, local)
        }
    }

    @Test
    fun `direct cloud model and downloaded file recover the same two-stack fixture offline`() {
        val local = fixture()
        val cloud = codec.encode(local, BackupOptions(privateSettings = true, extensions = true))
        val direct = codec.decode(cloud.asReversed().asSequence())
        val downloaded = readFile(writeFile(direct))

        parser.encodeToByteArray(Backup.serializer(), downloaded).toList() shouldBe
            parser.encodeToByteArray(Backup.serializer(), direct).toList()

        val manga = downloaded.backupManga.single()
        manga.source shouldBe 0L
        manga.url shouldBe local.backupManga.single().url
        manga.chapters.single().memo.toList() shouldBe local.backupManga.single().chapters.single().memo.toList()
        manga.history.single().readDuration shouldBe 210L
        manga.tracking.single().mediaId shouldBe 71L
        downloaded.backupCategories.single().hidden shouldBe true
        manga.categories.single() shouldBe downloaded.backupCategories.single().order

        val parent = downloaded.backupAnime.single { it.url == "/show" }
        val season = downloaded.backupAnime.single { it.url == "/show/season" }
        season.parentId shouldBe parent.id
        season.seasonNumber shouldBe 2.0
        season.history.single().readDuration shouldBe 420L
        season.tracking.single().mediaId shouldBe 81L
        season.episodes.single().summary shouldBe "Episode notes"
        downloaded.backupAnimeCategories.single().hidden shouldBe true
        season.categories.single() shouldBe downloaded.backupAnimeCategories.single().order

        downloaded.backupPreferences.toSet() shouldBe setOf(
            publicAppSetting,
            setting(privateAppKey, "synthetic_login"),
            BackupPreference("incognito_anime_extensions", StringSetPreferenceValue(setOf("pkg.anime"))),
            BackupPreference("incognito_manga_extensions", StringSetPreferenceValue(setOf("pkg.manga"))),
        )
        downloaded.backupSourcePreferences.single().prefs.toSet() shouldBe
            setOf(publicSourceSetting, unclassifiedSourceSetting)
        downloaded.backupMangaExtensionRepo.single().indexUrl shouldBe "https://manga.invalid/index.pb"
        downloaded.backupAnimeExtensionRepo.single().indexUrl shouldBe "https://anime.invalid/repo.json"
        downloaded.backupCustomButton.single().name shouldBe "Skip"
        downloaded.backupExtensions shouldBe local.backupExtensions
    }

    @Test
    fun `private settings and APKs stay independent while incognito extensions travel and global stays local`() {
        val local = fixture()

        for (privateSettings in listOf(false, true)) {
            for (extensions in listOf(false, true)) {
                val options = BackupOptions(privateSettings = privateSettings, extensions = extensions, history = false)
                val components = codec.encode(local, options)
                val recovered = codec.decode(components.asSequence())
                val preferenceKeys = recovered.backupPreferences.map { it.key }.toSet()
                val sourceKeys = recovered.backupSourcePreferences.single().prefs.map { it.key }.toSet()
                (CloudBackupKind.PRIVATE_SETTINGS in components.map { it.kind }) shouldBe privateSettings
                (CloudBackupKind.EXTENSION_APKS in components.map { it.kind }) shouldBe extensions
                preferenceKeys shouldBe if (privateSettings) {
                    setOf(
                        publicAppSetting.key,
                        privateAppKey,
                        "incognito_anime_extensions",
                        "incognito_manga_extensions",
                    )
                } else {
                    setOf(
                        publicAppSetting.key,
                        "incognito_anime_extensions",
                        "incognito_manga_extensions",
                    )
                }
                sourceKeys shouldBe if (privateSettings) {
                    setOf(publicSourceSetting.key, unclassifiedSourceSetting.key)
                } else {
                    setOf(publicSourceSetting.key)
                }
                recovered.backupManga.single().history.isEmpty() shouldBe true
                recovered.backupAnime.all { it.history.isEmpty() } shouldBe true
                recovered.backupExtensions.isNotEmpty() shouldBe extensions
            }
        }
    }

    @Test
    fun `unselected cloud components are never serialized and selected bytes retain the full encoding order`() {
        val local = fixture()
        val full = codec.encode(local, BackupOptions(privateSettings = true, extensions = true))
        val encoded = mutableListOf<Pair<CloudBackupKind, Int>>()
        val measured = CloudBackupCodec(parser, onEncodedComponent = { kind, bytes -> encoded += kind to bytes }) {
                source,
                key,
            ->
            source == "source_42" && key == "display_language"
        }
        val masks = listOf(
            BackupOptions(),
            BackupOptions(chapters = false, history = false, tracking = false),
            BackupOptions(privateSettings = true, extensions = true),
            BackupOptions(libraryEntries = false, categories = false, sourceSettings = false, extensions = true),
            BackupOptions(libraryEntries = false, appSettings = false, sourceSettings = false, categories = false),
        )

        for (options in masks) {
            encoded.clear()
            val expected = full.filter { it.kind in codec.kinds(options) }
            val actual = measured.encode(local, options)
            actual.map { Triple(it.kind, it.key, it.payload.toList()) } shouldBe
                expected.map { Triple(it.kind, it.key, it.payload.toList()) }
            encoded shouldBe actual.map { it.kind to it.payload.size }
        }
    }

    @Test
    fun `restored metadata outside the accepted selection is filtered before serialization`() {
        val encoded = mutableListOf<CloudBackupKind>()
        val measured = CloudBackupCodec(parser, onEncodedComponent = { kind, _ -> encoded += kind })
        val options = BackupOptions(libraryEntries = false, privateSettings = true, extensions = true)

        val components = measured.encodeRestored(
            fixture(),
            options,
            setOf(ReviewedBackupSection.APP_SETTINGS.id(publicAppSetting.key)),
        )

        components.map { it.key } shouldBe listOf(codec.appSettingKey(publicAppSetting.key))
        encoded shouldBe listOf(CloudBackupKind.APP_SETTING)
    }

    @Test
    fun `large corpus metadata capture serializes only selected components instead of twenty thousand item payloads`() {
        val local = Backup(
            backupManga = List(209) { title ->
                BackupManga(
                    source = 1,
                    url = "/manga/$title",
                    chapters = List(20_182 / 209 + if (title < 20_182 % 209) 1 else 0) {
                        BackupChapter("/manga/$title/chapter/$it", "Chapter")
                    },
                    history = List(1_348 / 209 + if (title < 1_348 % 209) 1 else 0) {
                        BackupHistory("/manga/$title/chapter/$it", it.toLong())
                    },
                    tracking = if (title < 57) listOf(BackupTracking(syncId = 1, libraryId = 0)) else emptyList(),
                )
            },
            backupAnime = List(20) { title ->
                BackupAnime(
                    source = 2,
                    url = "/anime/$title",
                    episodes = List(262 / 20 + if (title < 262 % 20) 1 else 0) {
                        BackupEpisode("/anime/$title/episode/$it", "Episode")
                    },
                    history = List(43 / 20 + if (title < 43 % 20) 1 else 0) {
                        BackupAnimeHistory("/anime/$title/episode/$it", it.toLong())
                    },
                    tracking = if (title < 17) listOf(BackupAnimeTracking(syncId = 1, libraryId = 0)) else emptyList(),
                )
            },
            backupCategories = List(6) { BackupCategory("Manga category $it", order = it.toLong(), id = it + 1L) },
            backupAnimeCategories = List(4) { BackupCategory("Anime category $it", order = it.toLong(), id = it + 1L) },
            backupPreferences = listOf(publicAppSetting),
            backupExtensions = List(25) { BackupExtension("synthetic.extension.$it", byteArrayOf(1, 2, 3)) },
        )
        var encoded = 0
        val measured = CloudBackupCodec(parser, onEncodedComponent = { _, _ -> encoded++ })
        val full = measured.encode(local, BackupOptions(privateSettings = true, extensions = true))
        encoded shouldBe 22_194
        full.size shouldBe encoded
        encoded = 0

        val metadata = measured.encode(
            local,
            BackupOptions(
                chapters = false,
                history = false,
                tracking = false,
                appSettings = false,
                sourceSettings = false,
                extensionRepoSettings = false,
                customButton = false,
            ),
        )

        encoded shouldBe 259
        metadata.size shouldBe encoded
        metadata.none {
            it.kind in setOf(CloudBackupKind.MANGA_ITEM, CloudBackupKind.ANIME_ITEM, CloudBackupKind.EXTENSION_APKS)
        } shouldBe true
        println("Cloud backup encoding work: full=22194, metadataOnly=259, itemRows=20444, titles=229, apkCount=25")
    }

    @Test
    fun `changing one metadata entry keeps its identity and leaves the other components byte identical`() {
        val local = fixture()
        val options = BackupOptions()
        val original = codec.encode(local, options).associateBy { it.kind to it.key }
        val edited = local.copy(backupManga = listOf(local.backupManga.single().copy(title = "Edited")))
        val updated = codec.encode(edited, options).associateBy { it.kind to it.key }

        original.keys shouldBe updated.keys
        original.keys.filter { !original.getValue(it).payload.contentEquals(updated.getValue(it).payload) }
            .map { it.first } shouldBe listOf(CloudBackupKind.MANGA_ENTRY)
    }

    @Test
    fun `category-valued preferences still reference the exported categories`() {
        val local = fixture().copy(
            backupCategories = listOf(BackupCategory("Reading", order = 4, id = 27)),
            backupAnimeCategories = listOf(BackupCategory("Watching", order = 7, id = 27)),
            backupPreferences = listOf(
                BackupPreference("default_category", IntPreferenceValue(27)),
                BackupPreference("default_anime_category", IntPreferenceValue(27)),
                BackupPreference("download_new_categories", StringSetPreferenceValue(setOf("27"))),
                BackupPreference("animelib_update_categories_exclude", StringSetPreferenceValue(setOf("27"))),
            ),
        )
        val decoded = codec.decode(codec.encode(local, BackupOptions()).asSequence())
        val file = readFile(writeFile(decoded))
        val mangaCategoryId = file.backupCategories.single().id
        val animeCategoryId = file.backupAnimeCategories.single().id
        val settings = file.backupPreferences.associate { it.key to it.value }

        (settings["default_category"] as IntPreferenceValue).value.toLong() shouldBe mangaCategoryId
        (settings["default_anime_category"] as IntPreferenceValue).value.toLong() shouldBe animeCategoryId
        settings["download_new_categories"] shouldBe StringSetPreferenceValue(setOf(mangaCategoryId.toString()))
        settings["animelib_update_categories_exclude"] shouldBe
            StringSetPreferenceValue(setOf(animeCategoryId.toString()))
    }

    @Test
    fun `portable file round trips multiple large block components with APKs`() {
        val random = Random(508)
        val extensions = List(4) { index ->
            BackupExtension("fixture.extension$index", random.nextBytes(7 * 1024 * 1024))
        }
        val local = Backup(backupExtensions = extensions)
        val components = codec.encode(local, BackupOptions(extensions = true))
        val restored = codec.decode(
            components.asSequence().map { component ->
                val wire = Buffer()
                val blockSize = 256 * 1024
                for (offset in component.payload.indices step blockSize) {
                    wire.write(component.payload, offset, minOf(blockSize, component.payload.size - offset))
                }
                component.copy(payload = wire.readByteArray())
            },
        )
        val file = writeFile(restored)
        (file.size > 24 * 1024 * 1024) shouldBe true
        check(readFile(file).backupExtensions == extensions)
    }

    @Test
    fun `a public entry descriptor cannot carry history in its protobuf payload`() {
        val local = fixture()
        val entry = codec.encode(local, BackupOptions()).single { it.kind == CloudBackupKind.MANGA_ENTRY }
        val withHistory = Backup(isLegacy = false, backupManga = local.backupManga)
        val malformed = entry.copy(payload = parser.encodeToByteArray(Backup.serializer(), withHistory))

        assertThrows<IllegalArgumentException> { codec.decode(sequenceOf(malformed)) }
    }

    @Test
    fun `numberless declarations and history use unknown while saved zero numbers survive`() {
        val events = frozenOperations(Stack.MANGA, "/manga", "/chapter", Position.Pages(9)) +
            frozenOperations(Stack.ANIME, "/anime", "/episode", Position.Milliseconds(9_000, 60_000))
        val metadata = Backup(
            backupManga = listOf(BackupManga(42, "/manga", chapters = listOf(BackupChapter("/chapter", "Zero")))),
            backupAnime = listOf(BackupAnime(42, "/anime", episodes = listOf(BackupEpisode("/episode", "Zero")))),
        )
        val projection = CloudBackupV1(events, emptySet(), codec.kinds(BackupOptions()))
        val unknown = readFile(writeFile(projection.reconstruct(Backup())))
        unknown.backupManga.single().chapters.single().chapterNumber shouldBe -1F
        unknown.backupAnime.single().episodes.single().episodeNumber shouldBe -1F
        val zero = readFile(writeFile(projection.reconstruct(metadata)))
        zero.backupManga.single().chapters.single().chapterNumber shouldBe 0F
        zero.backupAnime.single().episodes.single().episodeNumber shouldBe 0F

        val historyOnly = CloudBackupV1(events, emptySet(), codec.kinds(BackupOptions(chapters = false)))
            .reconstruct(Backup())
        historyOnly.backupManga.single().history.single().chapter?.chapterNumber shouldBe -1F
        historyOnly.backupAnime.single().history.single().episode?.episodeNumber shouldBe -1F
    }

    @Test
    fun `both libraries keep the correct category when visual order ties`() {
        fun events(stack: Stack, url: String, item: String, position: Position): List<Operation> {
            val base = frozenOperations(stack, url, item, position)
            val edition = (base.first().payload as DeclareEdition).key.id
            val last = base.last()
            val payloads = listOf(
                CreateCategory("keep", "Keep"),
                CreateCategory("remove", "Remove"),
                SetMembership(edition, "keep", true),
                SetMembership(edition, "remove", false),
            )
            return base + payloads.mapIndexed { index, payload ->
                val sequence = last.sequence + index + 1
                last.copy(
                    sequence = sequence,
                    operationId = "$stack-category-$sequence",
                    payload = payload,
                    context = mapOf(last.deviceId to sequence - 1),
                )
            }
        }
        val ops = events(Stack.MANGA, "/manga", "/chapter", Position.Pages(9)) +
            events(Stack.ANIME, "/anime", "/episode", Position.Milliseconds(9_000, 60_000))
        val kinds = codec.kinds(BackupOptions())
        val oldCategories = listOf(BackupCategory("Keep", 2, 21, hidden = true), BackupCategory("Remove", 3, 22))
        val extras = Backup(
            backupCategories = oldCategories,
            backupAnimeCategories = oldCategories,
            backupManga = listOf(BackupManga(42, "/manga", "Title", categories = listOf(3))),
            backupAnime = listOf(BackupAnime(42, "/anime", "Title", categories = listOf(3))),
        )
        val projected = CloudBackupV1(ops, emptySet(), kinds).reconstruct(extras)
        val mangaOrders = projected.backupCategories.associate { it.name to it.order }
        val animeOrders = projected.backupAnimeCategories.associate { it.name to it.order }
        projected.backupManga.single().categories shouldBe listOf(mangaOrders.getValue("Keep"))
        projected.backupAnime.single().categories shouldBe listOf(animeOrders.getValue("Keep"))
        projected.backupCategories.single { it.name == "Keep" }.hidden shouldBe true

        val withoutExtras = CloudBackupV1(ops, emptySet(), kinds).reconstruct(Backup())
        val local = BackupCategoryLayout(listOf(BackupCategory("Remove", 0, 41), BackupCategory("Keep", 0, 42)))
        val captured = withoutExtras.copy(
            backupCategories = local.categories,
            backupAnimeCategories = local.categories,
            backupManga = withoutExtras.backupManga.map { it.copy(categories = local.orders(listOf(42))) },
            backupAnime = withoutExtras.backupAnime.map { it.copy(categories = local.orders(listOf(42))) },
        )
        ReviewedBackupPlanner(parser).review(captured, withoutExtras).first shouldBe emptyList()
    }

    @Test
    fun `frozen v1 supplies progress and history while supplemental metadata and Local survive`() {
        val local = fixture()
        val localManga = local.backupManga.single()
        val syncedManga = localManga.copy(source = 42, url = "/remote/manga", title = "Remote manga")
        val both = local.copy(backupManga = listOf(localManga, syncedManga))
        val options = BackupOptions()
        val events = frozenOperations(Stack.MANGA, syncedManga.url, "/chapter", Position.Pages(9)) +
            frozenOperations(Stack.ANIME, "/show/season", "/episode", Position.Milliseconds(120_000, 180_000))
        val projection = CloudBackupV1(events, emptySet(), codec.kinds(options))
        val supplemental = projection.supplemental(both)
        supplemental.backupManga.single { it.source == 42L }.history.single().lastRead shouldBe 0L
        supplemental.backupAnime.single { it.url == "/show/season" }.history.single().lastRead shouldBe 0L

        val payload = codec.decode(codec.encode(supplemental, options).asSequence())
        val rebuilt = readFile(writeFile(projection.reconstruct(payload)))
        val chapter = rebuilt.backupManga.single { it.source == 42L }.chapters.single()
        chapter.read shouldBe true
        chapter.bookmark shouldBe true
        chapter.lastPageRead shouldBe 9L
        val mangaHistory = rebuilt.backupManga.single { it.source == 42L }.history.single()
        mangaHistory.lastRead shouldBe 500L
        mangaHistory.readDuration shouldBe 210L
        rebuilt.backupManga.single { it.source == 0L }.history.single().lastRead shouldBe 90L

        val season = rebuilt.backupAnime.single { it.url == "/show/season" }
        season.episodes.single().let { episode ->
            episode.seen shouldBe true
            episode.bookmark shouldBe true
            episode.lastSecondSeen shouldBe 120_000L
            episode.totalSeconds shouldBe 180_000L
            episode.summary shouldBe "Episode notes"
        }
        season.history.single().lastRead shouldBe 500L
        season.history.single().readDuration shouldBe 420L
        val lastManga = events.last { it.stack == Stack.MANGA }
        val clear = lastManga.copy(
            sequence = lastManga.sequence + 1,
            operationId = "clear-manga-history",
            payload = ClearHistory(HistoryScope()),
            context = mapOf(lastManga.deviceId to lastManga.sequence),
        )
        val cleared = CloudBackupV1(events + clear, emptySet(), codec.kinds(options)).reconstruct(payload)
        cleared.backupManga.single { it.source == 42L }.history.isEmpty() shouldBe true
        cleared.backupManga.single { it.source == 0L }.history.size shouldBe 1
        cleared.backupAnime.single { it.url == "/show/season" }.history.size shouldBe 1
    }

    private fun frozenOperations(stack: Stack, url: String, itemUrl: String, position: Position): List<Operation> {
        val collection = "fixture"
        val device = "fixture-${stack.name.lowercase()}"
        val edition = EditionKey(collection, stack, 42L, url)
        val item = ItemKey(edition.id, itemUrl)
        val root = ProgressCycles.editionRoot(collection, stack, edition.id)
        val cycle = CycleRef(root, ProgressCycles.itemRoot(root, item.id))
        val payloads: List<Payload> = listOf(
            DeclareEdition(edition, "Title", "Source"),
            DeclareItem(item, "Item"),
            SetFavorite(edition.id, true),
            SetBookmark(edition.id, item.id, true),
            SetCompletion(edition.id, item.id, cycle, true, manual = true),
            Advance(edition.id, item.id, cycle, position, ProgressCycles.forwardBranch(cycle)),
            RecordActivity("activity-$device", item, cycle, 500, 0, emptySet(), "Title", "Item"),
        )
        return payloads.mapIndexed { index, payload ->
            Operation(
                collection,
                stack,
                "epoch-1",
                device,
                index + 1L,
                "$device-$index",
                payload,
                if (index == 0) emptyMap() else mapOf(device to index.toLong()),
            )
        }
    }

    private fun writeFile(model: Backup): ByteArray {
        val output = Buffer()
        GzipSink(output).buffer().use { sink ->
            val writer = BackupWriter(sink, parser)
            writer.writeMetadata(model.copy(backupManga = emptyList(), backupAnime = emptyList()))
            model.backupManga.forEach(writer::writeEntry)
            model.backupAnime.forEach(writer::writeAnimeEntry)
        }
        return output.readByteArray()
    }

    private fun readFile(file: ByteArray): Backup {
        val decoder = BackupDecoder(mockk<Context>(), parser)
        return decoder.openReader(file.inputStream(), legacy = false, collectMetadata = true).use { reader ->
            val manga = mutableListOf<BackupManga>()
            val anime = mutableListOf<BackupAnime>()
            while (true) {
                when (reader.nextEntry()) {
                    BackupEntryType.MANGA -> manga += reader.readMangaEntry()
                    BackupEntryType.ANIME -> anime += reader.readAnimeEntry()
                    null -> break
                }
            }
            reader.readMetadata().copy(backupManga = manga, backupAnime = anime)
        }
    }

    private fun fixture(): Backup {
        val chapter = BackupChapter("/chapter", "Chapter", memo = """{"note":"manga notes"}""".encodeToByteArray())
        val episode = BackupEpisode("/episode", "Episode", summary = "Episode notes")
        return Backup(
            isLegacy = false,
            backupManga = listOf(
                BackupManga(
                    source = 0,
                    url = "/local/manga",
                    title = "Local manga",
                    chapters = listOf(chapter),
                    history = listOf(BackupHistory(chapter.url, 90, 210, chapter.historyMetadata())),
                    categories = listOf(4),
                    tracking = listOf(BackupTracking(syncId = 2, libraryId = 3, mediaId = 71)),
                ),
            ),
            backupAnime = listOf(
                BackupAnime(42, "/show", id = 200),
                BackupAnime(
                    source = 42,
                    url = "/show/season",
                    parentId = 200,
                    id = 201,
                    seasonNumber = 2.0,
                    episodes = listOf(episode),
                    history = listOf(BackupAnimeHistory(episode.url, 180, 420, episode.historyMetadata())),
                    categories = listOf(7),
                    tracking = listOf(BackupAnimeTracking(syncId = 4, libraryId = 5, mediaId = 81)),
                ),
            ),
            backupCategories = listOf(BackupCategory("Reading", order = 4, hidden = true)),
            backupAnimeCategories = listOf(BackupCategory("Watching", order = 7, hidden = true)),
            backupPreferences = listOf(
                publicAppSetting,
                setting(privateAppKey, "synthetic_login"),
                setting("incognito_mode", "synthetic_app_state"),
                setting(Preference.appStateKey("incognito_mode"), "synthetic_app_state"),
                BackupPreference("incognito_anime_extensions", StringSetPreferenceValue(setOf("pkg.anime"))),
                BackupPreference("incognito_manga_extensions", StringSetPreferenceValue(setOf("pkg.manga"))),
            ),
            backupSourcePreferences = listOf(
                BackupSourcePreferences("source_42", listOf(publicSourceSetting, unclassifiedSourceSetting)),
            ),
            backupMangaExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://manga.invalid/index.pb",
                    name = "Manga",
                    badgeLabel = "Manga",
                    contactWebsite = "",
                    signingKey = "key",
                    isLegacy = false,
                ),
            ),
            backupAnimeExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://anime.invalid/repo.json",
                    name = "Anime",
                    badgeLabel = "Anime",
                    contactWebsite = "",
                    signingKey = "key",
                    isLegacy = true,
                ),
            ),
            backupCustomButton = listOf(BackupCustomButtons("Skip", true, 0, "seek 90", "seek 180", "")),
            backupExtensions = listOf(BackupExtension("synthetic.extension", Random(42).nextBytes(280_000))),
        )
    }

    private fun setting(key: String, value: String) = BackupPreference(key, StringPreferenceValue(value))
}
