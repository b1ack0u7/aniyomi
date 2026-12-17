package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test

class ReviewedRestoreRequestSerializationTest {
    private val json = Json { allowStructuredMapKeys = true }
    private val parser = ProtoBuf

    @Test
    fun `metadata retains nullable observations and structured keys while backup payloads remain separate`() {
        val manga = ReviewedBackupSection.MANGA.id("/manga?name=é", "17")
        val anime = ReviewedBackupSection.ANIME.id("/anime", "19")
        val setting = ReviewedBackupSection.APP_SETTINGS.id("__PRIVATE_token")
        val secret = "only-in-protobuf-payload"
        val localPayload = Backup(
            backupManga = listOf(
                BackupManga(17, manga.key, "Manga", chapters = listOf(BackupChapter("/one", "One", read = true))),
            ),
            backupAnime = listOf(BackupAnime(19, anime.key, "Anime")),
            backupPreferences = listOf(BackupPreference(setting.key, StringPreferenceValue(secret))),
        )
        val cloudPayload = Backup(backupManga = listOf(BackupManga(23, "/cloud-only", "Cloud payload")))
        val entries = listOf(
            ReviewedBackupEntry(manga, "Manga", ReviewedBackupKind.ADDITION),
            ReviewedBackupEntry(anime, "Anime", ReviewedBackupKind.CONFLICT),
            ReviewedBackupEntry(setting, "Token", ReviewedBackupKind.CONFLICT),
        )
        val plan = ReviewedBackupPlan(
            isLegacy = true,
            entries = entries,
            retainedChoices = mapOf(anime to ReviewedBackupChoice.KEEP_DEVICE),
            payload = localPayload,
            observations = mapOf(manga to null, anime to "anime-fingerprint", setting to null),
            identity = ReviewedBackupIdentity("a".repeat(64), true, false),
            completed = setOf("previous-title"),
            providerGeneration = 4,
            privacyGeneration = 6,
            excludedAnimeParentIds = setOf(87),
            includeOutsideLibrary = false,
            publicationPending = true,
        )
        val cloud = CloudBackupRead(
            backup = cloudPayload,
            id = null,
            identity = "cloud-read",
            includePrivateSettings = true,
            includeExtensions = false,
            observed = mapOf(
                (CloudBackupKind.MANGA_ENTRY to "/cloud-only") to listOf("block-one", "block-two"),
                (CloudBackupKind.APP_SETTING to "appearance") to emptyList(),
            ),
            permissionGenerations = mapOf(CloudBackupKind.PRIVATE_SETTINGS to "permission-generation"),
        )
        val protection = ReviewedPreferenceRestoreGuard(
            "job",
            mapOf(setting.key to "user-revision"),
            mapOf("source" to mapOf("appearance" to "source-revision")),
        )
        val request = ReviewedRestoreRequest(
            plan,
            mapOf(manga to ReviewedBackupChoice.USE_BACKUP, anime to ReviewedBackupChoice.KEEP_DEVICE),
            cloud,
            "account-context",
            "process-session",
            protection,
            "durable-authorization",
        )

        val metadata = json.encodeToString(request)
        val localBytes = parser.encodeToByteArray(Backup.serializer(), localPayload)
        val cloudBytes = parser.encodeToByteArray(Backup.serializer(), cloudPayload)
        val decoded = json.decodeFromString<ReviewedRestoreRequest>(metadata)
        val loadedPlan = decoded.plan.withPayload(parser.decodeFromByteArray(Backup.serializer(), localBytes))
        val cloudMetadata = checkNotNull(decoded.cloudRead)
        val loadedCloud = CloudBackupRead(
            parser.decodeFromByteArray(Backup.serializer(), cloudBytes),
            cloudMetadata.id,
            cloudMetadata.identity,
            cloudMetadata.includePrivateSettings,
            cloudMetadata.includeExtensions,
            cloudMetadata.observed,
            cloudMetadata.permissionGenerations,
        )

        metadata.contains(secret) shouldBe false
        decoded.plan.payload shouldBe Backup()
        cloudMetadata.backup shouldBe Backup()
        loadedPlan.entries shouldBe entries
        loadedPlan.observations shouldBe plan.observations
        loadedPlan.retainedChoices shouldBe plan.retainedChoices
        loadedPlan.excludedAnimeParentIds shouldBe setOf(87L)
        loadedPlan.includeOutsideLibrary shouldBe false
        loadedPlan.publicationPending shouldBe true
        loadedPlan.payload.backupManga.single().chapters.single().read shouldBe true
        loadedPlan.payload.backupPreferences.single().value shouldBe StringPreferenceValue(secret)
        loadedCloud.backup.backupManga.single().url shouldBe "/cloud-only"
        loadedCloud.id shouldBe null
        loadedCloud.observed shouldBe cloud.observed
        loadedCloud.permissionGenerations shouldBe cloud.permissionGenerations
        decoded.choices shouldBe request.choices
        decoded.protection shouldBe protection
        decoded.authorization shouldBe "durable-authorization"
    }

    @Test
    fun `local request and completion result retain absent values and preserved identities`() {
        val id = ReviewedBackupSection.APP_SETTINGS.id("appearance")
        val plan = ReviewedBackupPlan(
            isLegacy = false,
            entries = emptyList(),
            retainedChoices = emptyMap(),
            observations = mapOf(id to null),
            identity = ReviewedBackupIdentity("b".repeat(64), false, false),
            completed = emptySet(),
            providerGeneration = 0,
            privacyGeneration = 0,
        )
        val request = ReviewedRestoreRequest(
            plan,
            emptyMap(),
            null,
            "local-context",
            "session",
            ReviewedPreferenceRestoreGuard("job", emptyMap(), emptyMap()),
        )

        val decoded = json.decodeFromString<ReviewedRestoreRequest>(json.encodeToString(request))
        val result = ReviewedBackupResult.Applied(
            applied = 1,
            failed = 0,
            accepted = emptySet(),
            skipped = null,
            preserved = setOf(id),
            syncPending = true,
        )

        decoded.cloudRead shouldBe null
        decoded.plan.observations shouldBe mapOf(id to null)
        json.decodeFromString<ReviewedBackupResult.Applied>(json.encodeToString(result)) shouldBe result
    }
}
