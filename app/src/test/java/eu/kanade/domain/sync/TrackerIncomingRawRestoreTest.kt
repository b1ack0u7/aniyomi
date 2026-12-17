package eu.kanade.domain.sync

import android.content.Context
import android.util.Log
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.TrackerIncomingLocal
import aniyomi.domain.sync.causal.TrackerIncomingObservation
import aniyomi.domain.sync.causal.TrackerIncomingTrack
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class TrackerIncomingRawRestoreTest {
    private val values = mutableMapOf<String, String>()
    private var afterWrite: (String) -> Unit = {}
    private val store = mockk<PreferenceStore>()
    private val context = mockk<Context>()
    private val restorer = PreferenceRestorer(context, mockk(), mockk(), store)

    @BeforeEach
    fun prepare() {
        ContentSessions.provider = null
        mockkStatic(Log::class)
        every { Log.e(any(), any()) } returns 0
        mockkObject(AnimeLibraryUpdateJob.Companion, MangaLibraryUpdateJob.Companion, BackupCreateJob.Companion)
        every { AnimeLibraryUpdateJob.setupTask(any(), any()) } just Runs
        every { MangaLibraryUpdateJob.setupTask(any(), any()) } just Runs
        every { BackupCreateJob.setupTask(any(), any()) } just Runs
        every { store.getAll() } answers { values.toMap() }
        every { store.getString(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<String>()
            mockk<Preference<String>>().also { preference ->
                every { preference.get() } answers { values[key] ?: default }
                every { preference.set(any()) } answers {
                    values[key] = firstArg()
                    afterWrite(key)
                }
            }
        }
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(AnimeLibraryUpdateJob.Companion, MangaLibraryUpdateJob.Companion, BackupCreateJob.Companion)
        unmockkStatic(Log::class)
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `raw restore credential ABA expires a newly captured late response`(stack: Stack) = runBlocking<Unit> {
        for (prefix in listOf("pref_mangasync_username_", "pref_mangasync_password_", "track_token_")) {
            val key = Preference.privateKey("${prefix}7")
            values[key] = "controlled-original"
            ContentPrivacyBoundary.invalidate()
            val initialPrivacy = ContentPrivacyBoundary.generation
            val account = TrackerIncomingAccounts.generation(7)
            val observation = TrackerIncomingObservation.open(local(stack)) {
                TrackerIncomingAccounts.generation(7) == account &&
                    !TrackerIncomingAccounts.isChanging(7) &&
                    values[key] == "controlled-original"
            }
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val response = async(start = CoroutineStart.UNDISPATCHED) {
                entered.complete(Unit)
                resume.await()
                runCatching { observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0)) }
            }
            entered.await()
            var checkedIntermediate = false
            afterWrite = { restoredKey ->
                if (restoredKey == "between_credential_keys") {
                    checkedIntermediate = true
                    TrackerIncomingAccounts.isChanging(7) shouldBe true
                    TrackerIncomingAccounts.isChanging(8) shouldBe false
                    val intermediate = TrackerIncomingAccounts.generation(7)
                    runBlocking {
                        runCatching {
                            TrackerIncomingObservation.open(local(stack)) {
                                TrackerIncomingAccounts.generation(7) == intermediate &&
                                    !TrackerIncomingAccounts.isChanging(7)
                            }
                        }.isFailure shouldBe true
                    }
                }
            }
            restorer.restoreApp(
                listOf(
                    BackupPreference(key, StringPreferenceValue("controlled-replacement")),
                    BackupPreference("between_credential_keys", StringPreferenceValue("controlled-marker")),
                    BackupPreference(key, StringPreferenceValue("controlled-original")),
                ),
                null,
                null,
            ) shouldBe emptyList()
            checkedIntermediate shouldBe true
            values[key] shouldBe "controlled-original"
            ContentPrivacyBoundary.generation shouldBe initialPrivacy
            resume.complete(Unit)
            response.await().isFailure shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `unknown keys and another service keep this public review current`(stack: Stack) = runBlocking<Unit> {
        ContentPrivacyBoundary.invalidate()
        val account = TrackerIncomingAccounts.generation(7)
        val observation = TrackerIncomingObservation.open(local(stack)) {
            TrackerIncomingAccounts.generation(7) == account && !TrackerIncomingAccounts.isChanging(7)
        }
        val unrelated = TrackerIncomingAccounts.generation(8)
        var checkedUnrelated = false
        afterWrite = { key ->
            if (key == "ordinary_setting") {
                checkedUnrelated = true
                TrackerIncomingAccounts.isChanging(7) shouldBe false
                TrackerIncomingAccounts.isChanging(8) shouldBe true
                observation.isCurrent shouldBe true
            }
        }
        val keys = listOf(
            "ordinary_setting",
            Preference.privateKey("pref_mangasync_username_07"),
            Preference.privateKey("track_token_7_extra"),
            Preference.privateKey("pref_mangasync_password_8"),
        )
        restorer.restoreApp(
            keys.map { BackupPreference(it, StringPreferenceValue("controlled-setting")) },
            null,
            null,
        ) shouldBe emptyList()
        checkedUnrelated shouldBe true
        keys.forEach { values[it] shouldBe "controlled-setting" }
        TrackerIncomingAccounts.generation(7) shouldBe account
        (TrackerIncomingAccounts.generation(8) > unrelated) shouldBe true
        observation.preview(requireNotNull(observation.local.track).copy(progress = 1.0)).isCurrent shouldBe true
    }

    private fun local(stack: Stack) = TrackerIncomingLocal(
        stack,
        "Controlled public fixture",
        SecondaryContentIdentity(11, 1, "/controlled/title", editionGeneration = 1, editionBindings = emptySet()),
        7,
        TrackerIncomingTrack(8, 11, 7, 100, null, "Controlled remote", 0.0, 12, 1, 0.0, "/remote", 0, 0, false),
        1,
        emptyList(),
    )
}
