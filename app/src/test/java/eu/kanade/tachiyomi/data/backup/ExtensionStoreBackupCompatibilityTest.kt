package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import data.History
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlanner
import eu.kanade.tachiyomi.data.backup.restore.restorers.AnimeExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaExtensionStoreRestorer
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.domain.extensionstore.model.ExtensionStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.mi.data.AnimeDatabase
import data.Chapter as SqlChapter
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

@OptIn(ExperimentalSerializationApi::class)
class ExtensionStoreBackupCompatibilityTest {

    private val parser = ProtoBuf

    @Serializable
    private data class OldAniyomiBackupExtensionRepos(
        @ProtoNumber(1) val baseUrl: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val shortName: String? = null,
        @ProtoNumber(4) val website: String,
        @ProtoNumber(5) val signingKeyFingerprint: String,
    )

    @Serializable
    private data class OldAniyomiBackup(
        @ProtoNumber(106) val backupMangaExtensionRepo: List<OldAniyomiBackupExtensionRepos> = emptyList(),
        @ProtoNumber(500) val isLegacy: Boolean = true,
        @ProtoNumber(505) val backupAnimeExtensionRepo: List<OldAniyomiBackupExtensionRepos> = emptyList(),
    )

    @Serializable
    private data class UpstreamMihonBackupExtensionStore(
        @ProtoNumber(1) val indexUrl: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val badgeLabel: String? = null,
        @ProtoNumber(5) val signingKey: String,
        @ProtoNumber(4) val contactWebsite: String,
        @ProtoNumber(6) val contactDiscord: String? = null,
        @ProtoNumber(7) val isLegacy: Boolean? = null,
        @ProtoNumber(8) val extensionListUrl: String? = null,
        @ProtoNumber(9) val iconUrl: String? = null,
    )

    @Serializable
    private data class UpstreamMihonBackup(
        @ProtoNumber(106) val backupExtensionStores: List<UpstreamMihonBackupExtensionStore> = emptyList(),
    )

    @Test
    fun `old Aniyomi backup decodes raw fields verbatim and normalizes legacy URLs and blank strings`() {
        val oldBackup = OldAniyomiBackup(
            isLegacy = false,
            backupMangaExtensionRepo = listOf(
                OldAniyomiBackupExtensionRepos(
                    baseUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/",
                    name = "Keiyoushi",
                    shortName = null,
                    website = "https://keiyoushi.github.io",
                    signingKeyFingerprint = "abc123",
                ),
                OldAniyomiBackupExtensionRepos(
                    baseUrl = "https://mirror.example/repo.json",
                    name = "Mirror",
                    shortName = "",
                    website = "",
                    signingKeyFingerprint = "abc123",
                ),
                OldAniyomiBackupExtensionRepos(
                    baseUrl = "https://v2.example/index.pb",
                    name = "AlreadyV2Url",
                    shortName = "V2",
                    website = "https://v2.example",
                    signingKeyFingerprint = "def456",
                ),
            ),
            backupAnimeExtensionRepo = listOf(
                OldAniyomiBackupExtensionRepos(
                    baseUrl = "https://anime.example/extensions",
                    name = "AnimeRepo",
                    shortName = "AR",
                    website = "https://anime.example",
                    signingKeyFingerprint = "fff999",
                ),
            ),
        )

        val bytes = parser.encodeToByteArray(OldAniyomiBackup.serializer(), oldBackup)
        BackupDetector.isLegacyBackup(bytes) shouldBe false

        val decoded = parser.decodeFromByteArray(Backup.serializer(), bytes)
        decoded.backupMangaExtensionRepo.size shouldBe 3
        decoded.backupMangaExtensionRepo[0].isLegacy shouldBe null
        decoded.backupMangaExtensionRepo[0].badgeLabel shouldBe null
        decoded.backupMangaExtensionRepo[1].badgeLabel shouldBe ""

        val normalizedManga = decoded.backupMangaExtensionRepo.map { it.normalized() }
        normalizedManga[0] shouldBe BackupExtensionStore(
            indexUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/repo.json",
            name = "Keiyoushi",
            badgeLabel = "Keiyoushi",
            contactWebsite = "https://keiyoushi.github.io",
            signingKey = "abc123",
            contactDiscord = null,
            isLegacy = true,
            extensionListUrl = null,
            iconUrl = null,
        )
        normalizedManga[1].indexUrl shouldBe "https://mirror.example/repo.json"
        normalizedManga[1].badgeLabel shouldBe "Mirror"
        normalizedManga[1].isLegacy shouldBe true
        normalizedManga[2].indexUrl shouldBe "https://v2.example/index.pb"
        normalizedManga[2].badgeLabel shouldBe "V2"
        normalizedManga[2].isLegacy shouldBe true

        val normalizedAnime = decoded.backupAnimeExtensionRepo.single().normalized()
        normalizedAnime.indexUrl shouldBe "https://anime.example/extensions/repo.json"
        normalizedAnime.badgeLabel shouldBe "AR"
        normalizedAnime.isLegacy shouldBe true
    }

    @Test
    fun `upstream Mihon backup with tag 5 before tag 4 and tags 6 through 9 decodes accurately`() {
        val upstream = UpstreamMihonBackup(
            backupExtensionStores = listOf(
                UpstreamMihonBackupExtensionStore(
                    indexUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.pb",
                    name = "Keiyoushi",
                    badgeLabel = "Keiyoushi",
                    signingKey = "47ab1234",
                    contactWebsite = "https://keiyoushi.github.io",
                    contactDiscord = "https://discord.gg/keiyoushi",
                    isLegacy = false,
                    extensionListUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/extensions.pb",
                    iconUrl = "https://keiyoushi.github.io/icon.png",
                ),
            ),
        )

        val bytes = parser.encodeToByteArray(UpstreamMihonBackup.serializer(), upstream)
        BackupDetector.isLegacyBackup(bytes) shouldBe false

        val decoded = parser.decodeFromByteArray(Backup.serializer(), bytes)
        decoded.backupMangaExtensionRepo.single() shouldBe BackupExtensionStore(
            indexUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.pb",
            name = "Keiyoushi",
            badgeLabel = "Keiyoushi",
            contactWebsite = "https://keiyoushi.github.io",
            signingKey = "47ab1234",
            contactDiscord = "https://discord.gg/keiyoushi",
            isLegacy = false,
            extensionListUrl = "https://raw.githubusercontent.com/keiyoushi/extensions/repo/extensions.pb",
            iconUrl = "https://keiyoushi.github.io/icon.png",
        )
    }

    @Test
    fun `new backup with tags 6 through 9 is readable by old Aniyomi decoder skipping unknown tags`() {
        val modern = Backup(
            isLegacy = false,
            backupMangaExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://store.example/index.pb",
                    name = "Modern Manga",
                    badgeLabel = "MM",
                    contactWebsite = "https://store.example",
                    signingKey = "deadbeef",
                    contactDiscord = "https://discord.gg/modern",
                    isLegacy = false,
                    extensionListUrl = "https://store.example/list.pb",
                    iconUrl = "https://store.example/icon.png",
                ),
            ),
            backupAnimeExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://anime-store.example/index.pb",
                    name = "Modern Anime",
                    badgeLabel = "MA",
                    contactWebsite = "",
                    signingKey = "cafebabe",
                    contactDiscord = "https://discord.gg/anime",
                    isLegacy = false,
                    extensionListUrl = "https://anime-store.example/list.pb",
                    iconUrl = "https://anime-store.example/icon.png",
                ),
            ),
        )

        val bytes = parser.encodeToByteArray(Backup.serializer(), modern)
        val downgraded = parser.decodeFromByteArray(OldAniyomiBackup.serializer(), bytes)

        downgraded.isLegacy shouldBe false
        downgraded.backupMangaExtensionRepo.single() shouldBe OldAniyomiBackupExtensionRepos(
            baseUrl = "https://store.example/index.pb",
            name = "Modern Manga",
            shortName = "MM",
            website = "https://store.example",
            signingKeyFingerprint = "deadbeef",
        )
        downgraded.backupAnimeExtensionRepo.single() shouldBe OldAniyomiBackupExtensionRepos(
            baseUrl = "https://anime-store.example/index.pb",
            name = "Modern Anime",
            shortName = "MA",
            website = "",
            signingKeyFingerprint = "cafebabe",
        )
    }

    @Test
    fun `BackupDetector does not misclassify upstream v2 store backup without modern marker as legacy`() {
        val backup = Backup(
            backupMangaExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://store.example/index.pb",
                    name = "Store",
                    badgeLabel = null,
                    contactWebsite = "",
                    signingKey = "key123",
                    isLegacy = false,
                ),
            ),
        )
        val bytes = parser.encodeToByteArray(Backup.serializer(), backup)
        BackupDetector.isLegacyBackup(bytes) shouldBe false
    }

    @Test
    fun `ReviewedBackupPlanner matches legacy unnormalized backup against migrated local store with zero conflicts`() {
        val planner = ReviewedBackupPlanner(parser)
        val local = Backup(
            backupMangaExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://keiyoushi.example/repo/repo.json",
                    name = "Keiyoushi",
                    badgeLabel = "Keiyoushi",
                    contactWebsite = "https://keiyoushi.example",
                    signingKey = "key123",
                    contactDiscord = null,
                    isLegacy = true,
                    extensionListUrl = null,
                    iconUrl = null,
                ),
            ),
        )
        val incoming = Backup(
            backupMangaExtensionRepo = listOf(
                BackupExtensionStore(
                    indexUrl = "https://keiyoushi.example/repo",
                    name = "Keiyoushi",
                    badgeLabel = null,
                    contactWebsite = "https://keiyoushi.example",
                    signingKey = "key123",
                    contactDiscord = "",
                    isLegacy = null,
                    extensionListUrl = "",
                    iconUrl = "",
                ),
            ),
        )

        val (entries, _) = planner.review(local, incoming)
        entries shouldBe emptyList()
    }

    @Test
    fun `restorers normalize legacy entries, allow shared signing keys across URLs, and enforce pinning on same URL`() =
        runBlocking<Unit> {
            val mangaDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            val mangaDb = Database(
                mangaDriver,
                chapterAdapter = SqlChapter.Adapter(MemoColumnAdapter),
                historyAdapter = History.Adapter(DateColumnAdapter),
                mangaAdapter = SqlManga.Adapter(
                    StringListColumnAdapter,
                    MangaUpdateStrategyColumnAdapter,
                    MemoColumnAdapter,
                ),
            )
            Database.Schema.create(mangaDriver)
            val mangaHandler = AndroidMangaDatabaseHandler(mangaDb, mangaDriver)
            val mangaRestorer = MangaExtensionStoreRestorer(mangaHandler)

            val animeDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            val animeDb = AnimeDatabase(
                animeDriver,
                anime_historyAdapter = SqlAnimeHistory.Adapter(DateColumnAdapter),
                animeAdapter = SqlAnime.Adapter(
                    StringListColumnAdapter,
                    AnimeUpdateStrategyColumnAdapter,
                    FetchTypeColumnAdapter,
                ),
            )
            AnimeDatabase.Schema.create(animeDriver)
            val animeHandler = AndroidAnimeDatabaseHandler(animeDb, animeDriver)
            val animeRestorer = AnimeExtensionStoreRestorer(animeHandler)

            try {
                val legacyManga = BackupExtensionStore(
                    indexUrl = "https://primary.example/repo",
                    name = "Primary",
                    badgeLabel = null,
                    contactWebsite = "https://primary.example",
                    signingKey = "aabbcc",
                    isLegacy = null,
                )
                val mirrorManga = BackupExtensionStore(
                    indexUrl = "https://mirror.example/index.pb",
                    name = "Mirror",
                    badgeLabel = "Mirror",
                    contactWebsite = "https://mirror.example",
                    signingKey = "aabbcc",
                    contactDiscord = "https://discord.gg/mirror",
                    isLegacy = false,
                    extensionListUrl = "https://mirror.example/list.pb",
                    iconUrl = "https://mirror.example/icon.png",
                )
                mangaRestorer(legacyManga)
                mangaRestorer(mirrorManga)

                val mangaRows = mangaDb.extension_storeQueries.getAll().executeAsList()
                mangaRows.size shouldBe 2
                val primaryRow = mangaRows.single { it.index_url == "https://primary.example/repo/repo.json" }
                primaryRow.is_legacy shouldBe true
                primaryRow.badge_label shouldBe "Primary"

                // Same indexUrl with different signingKey MUST fail (pinning guard).
                assertThrows<IllegalStateException> {
                    runBlocking {
                        mangaRestorer(
                            legacyManga.copy(signingKey = "different-key"),
                        )
                    }
                }

                // Placeholder signing key on existing store can be upgraded cleanly.
                mangaDb.extension_storeQueries.upsert(
                    indexUrl = "https://placeholder.example/repo.json",
                    name = "Old",
                    badgeLabel = "Old",
                    signingKey = ExtensionStore.NO_SIGNING_KEY,
                    contactWebsite = "",
                    contactDiscord = null,
                    isLegacy = true,
                    extensionListUrl = null,
                    iconUrl = null,
                )
                mangaRestorer(
                    BackupExtensionStore(
                        indexUrl = "https://placeholder.example/repo.json",
                        name = "Upgraded",
                        badgeLabel = "Up",
                        contactWebsite = "https://placeholder.example",
                        signingKey = "realkey123",
                        isLegacy = true,
                    ),
                )
                mangaDb.extension_storeQueries.getOne("https://placeholder.example/repo.json").executeAsOne()
                    .signing_key shouldBe "realkey123"

                // Anime mirror + pinning parity check.
                val animePrimary = BackupExtensionStore(
                    indexUrl = "https://anime.example/repo",
                    name = "Anime Primary",
                    badgeLabel = null,
                    contactWebsite = "",
                    signingKey = "112233",
                    isLegacy = null,
                )
                val animeMirror = BackupExtensionStore(
                    indexUrl = "https://anime-mirror.example/index.pb",
                    name = "Anime Mirror",
                    badgeLabel = "AM",
                    contactWebsite = "https://anime-mirror.example",
                    signingKey = "112233",
                    isLegacy = false,
                )
                animeRestorer(animePrimary)
                animeRestorer(animeMirror)
                animeDb.extension_storeQueries.getAll().executeAsList().size shouldBe 2
                assertThrows<IllegalStateException> {
                    runBlocking {
                        animeRestorer(animePrimary.copy(signingKey = "evil-key"))
                    }
                }
            } finally {
                mangaDriver.close()
                animeDriver.close()
            }
        }
}
