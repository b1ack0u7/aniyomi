package eu.kanade.domain.sync

import android.content.Context
import android.util.Log
import aniyomi.data.sync.causal.TrackerIncomingRows
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar

class TrackerIncomingAccountSpanTest {
    private val originalInjekt = Injekt
    private val values = mutableMapOf<String, String>()
    private val store = mockk<PreferenceStore>()
    private val tracker = mockk<BaseTracker>()
    private var beforeString: (String) -> Unit = {}
    private var beforeTypeRead: (String) -> Unit = {}

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        Injekt = InjektScope(DefaultRegistrar())
        mockkStatic(Log::class)
        every { Log.e(any(), any()) } returns 0
        mockkObject(
            TrackerIncomingRows,
            AnimeLibraryUpdateJob.Companion,
            MangaLibraryUpdateJob.Companion,
            BackupCreateJob.Companion,
        )
        every { AnimeLibraryUpdateJob.setupTask(any(), any()) } just Runs
        every { MangaLibraryUpdateJob.setupTask(any(), any()) } just Runs
        every { BackupCreateJob.setupTask(any(), any()) } just Runs
        val other = mockk<BaseTracker>()
        val manager = mockk<TrackerManager>()
        for ((service, id) in listOf(tracker to 7L, other to 8L)) {
            values[username(id)] = "controlled-old-user"
            values[password(id)] = "controlled-old-password"
            every { service.id } returns id
            every { service.isLoggedIn } returns true
            every { service.getUsername() } answers { values.getValue(username(id)) }
            every { service.getPassword() } answers { values.getValue(password(id)) }
            every { manager.get(id) } returns service
        }
        Injekt.addSingleton(manager)
        val mangaPrivacy = mockk<GetMangaIncognitoState>()
        val animePrivacy = mockk<GetAnimeIncognitoState>()
        every { mangaPrivacy.await(any()) } returns false
        every { animePrivacy.await(any()) } returns false
        Injekt.addSingleton(mangaPrivacy)
        Injekt.addSingleton(animePrivacy)
        val manga = mockk<MangaDatabaseHandler>()
        val anime = mockk<AnimeDatabaseHandler>()
        Injekt.addSingleton(manga)
        Injekt.addSingleton(anime)
        coEvery { TrackerIncomingRows.observe(manga, any(), any(), any()) } answers {
            local(Stack.MANGA, secondArg(), thirdArg())
        }
        coEvery { TrackerIncomingRows.observe(anime, any(), any(), any()) } answers {
            local(Stack.ANIME, secondArg(), thirdArg())
        }
        every { store.getString(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<String>()
            beforeString(key)
            mockk<Preference<String>>().also { preference ->
                every { preference.get() } answers { values[key] ?: default }
                every { preference.set(any()) } answers { values[key] = firstArg() }
            }
        }
        every { store.getBoolean(any(), any()) } returns mockk {
            every { set(any()) } just Runs
        }
        every { store.getAll() } answers {
            val snapshot = values.toMap()
            object : Map<String, String> by snapshot {
                override fun get(key: String): String? {
                    beforeTypeRead(key)
                    return snapshot[key]
                }
            }
        }
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(
            TrackerIncomingRows,
            AnimeLibraryUpdateJob.Companion,
            MangaLibraryUpdateJob.Companion,
            BackupCreateJob.Companion,
        )
        unmockkStatic(Log::class)
        Injekt = originalInjekt
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new incoming request cannot observe the gap between credentials in real setter`(stack: Stack) =
        runBlocking<Unit> {
            var probes = 0
            beforeString = { key ->
                if (key == password(7) && values[username(7)] == "controlled-new-user") {
                    probes++
                    probe(stack)
                }
            }
            TrackPreferences(store).setCredentials(tracker, "controlled-new-user", "controlled-new-password")
            probes shouldBe 1
            values[username(7)] shouldBe "controlled-new-user"
            values[password(7)] shouldBe "controlled-new-password"
            TrackerIncomingAccounts.isChanging(7) shouldBe false
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new incoming request cannot observe the gap between raw restored credential keys`(stack: Stack) =
        runBlocking<Unit> {
            var probes = 0
            beforeTypeRead = { key ->
                if (key == password(7) && values[username(7)] == "controlled-new-user") {
                    probes++
                    probe(stack)
                }
            }
            val restorer = PreferenceRestorer(mockk<Context>(), mockk(), mockk(), store)
            restorer.restoreApp(
                listOf(
                    BackupPreference(username(7), StringPreferenceValue("controlled-new-user")),
                    BackupPreference(password(7), StringPreferenceValue("controlled-new-password")),
                ),
                null,
                null,
            ) shouldBe emptyList()
            probes shouldBe 1
            values[username(7)] shouldBe "controlled-new-user"
            values[password(7)] shouldBe "controlled-new-password"
            TrackerIncomingAccounts.isChanging(7) shouldBe false
        }

    private fun probe(stack: Stack) = runBlocking {
        values[username(7)] shouldBe "controlled-new-user"
        values[password(7)] shouldBe "controlled-old-password"
        val manager: TrackerManager = Injekt.get()
        val affected = runCatching { TrackerIncomingInbox.observe(stack, 11, tracker) }
        affected.getOrNull()?.let(TrackerIncomingInbox::discard)
        affected.isFailure shouldBe true
        val unrelated = TrackerIncomingInbox.observe(stack, 22, requireNotNull(manager.get(8)))
        unrelated.isCurrent shouldBe true
        TrackerIncomingInbox.discard(unrelated)
    }

    private fun username(id: Long) = Preference.privateKey("pref_mangasync_username_$id")
    private fun password(id: Long) = Preference.privateKey("pref_mangasync_password_$id")
    private fun local(stack: Stack, parent: Long, service: Long) = TrackerIncomingLocal(
        stack,
        "Controlled public title",
        SecondaryContentIdentity(
            parent,
            1,
            "/controlled/$parent",
            editionGeneration = parent,
            editionBindings = emptySet(),
        ),
        service,
        TrackerIncomingTrack(
            service, parent, service, 81, null, "Controlled remote", 0.0,
            10, 1, 0.0, "/remote", 0, 0, false,
        ),
        1,
        emptyList(),
    )
}
