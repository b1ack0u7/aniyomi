package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import android.util.Log
import eu.kanade.tachiyomi.data.backup.create.BackupCreateJob
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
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
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories

class CategoryReferenceBackupTest {
    private val values = mutableMapOf<String, Any>()
    private val store = mockk<PreferenceStore>()
    private val context = mockk<Context>()

    @BeforeEach
    fun prepare() {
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
                every { preference.get() } answers { values[key] as? String ?: default }
                every { preference.set(any()) } answers { values[key] = firstArg<String>() }
            }
        }
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(AnimeLibraryUpdateJob.Companion, MangaLibraryUpdateJob.Companion, BackupCreateJob.Companion)
        unmockkStatic(Log::class)
    }

    @Test
    fun `proof metadata is excluded with either private-settings backup option and six preference types survive`() {
        values.putAll(
            mapOf(
                "integer" to 7,
                "long" to 8L,
                "float" to 0.5f,
                "boolean" to true,
                "string" to "text",
                "set" to setOf("7"),
                CategoryPreferenceWitness.PREFIX + "integer" to "secret-lifetime",
                Preference.appStateKey("category_reference_revision") to 42L,
            ),
        )
        val creator = PreferenceBackupCreator(mockk(), mockk(), store)
        listOf(false, true).forEach { includePrivate ->
            val backup = creator.createApp(includePrivate)
            backup.map { it.key }.toSet() shouldBe setOf("integer", "long", "float", "boolean", "string", "set")
            backup.map { it.value::class }.toSet().size shouldBe 6
        }
    }

    @Test
    fun `incoming backup cannot replace local witness with an internal metadata key`() = runBlocking<Unit> {
        val proofKey = CategoryPreferenceWitness.PREFIX + "default_manga_category"
        values[proofKey] = "current-local-proof"
        val restorer = PreferenceRestorer(
            context,
            mockk<GetMangaCategories>(),
            mockk<GetAnimeCategories>(),
            store,
        )
        restorer.restoreApp(
            listOf(BackupPreference(proofKey, StringPreferenceValue("backup-old-proof"))),
            null,
            null,
        ) shouldBe emptyList()
        values[proofKey] shouldBe "current-local-proof"
    }

    @Test
    fun `incoming backup cannot install proof for previously absent local metadata`() = runBlocking<Unit> {
        val proofKey = CategoryPreferenceWitness.PREFIX + "new-category-reference"
        val restorer = PreferenceRestorer(
            context,
            mockk<GetMangaCategories>(),
            mockk<GetAnimeCategories>(),
            store,
        )
        restorer.restoreApp(
            listOf(BackupPreference(proofKey, StringPreferenceValue("remote-proof"))),
            null,
            null,
        ) shouldBe emptyList()
        values.containsKey(proofKey) shouldBe false
    }
}
