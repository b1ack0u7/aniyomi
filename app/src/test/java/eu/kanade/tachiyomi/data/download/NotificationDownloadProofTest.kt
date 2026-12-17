package eu.kanade.tachiyomi.data.download

import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.PublicNotificationActions
import eu.kanade.domain.sync.SecondaryContentContext
import eu.kanade.tachiyomi.BuildConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class NotificationDownloadProofTest {
    private val identity = SecondaryContentIdentity(
        7, -991, "/exact/title?public=1", 8, "/exact/item", 20, 30,
        setOf("original-binding:owner-two", "original-binding:owner-one"), emptySet(),
    )
    private val json = Json { ignoreUnknownKeys = true }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `proof fixes exact identity independently of command owner`(stack: Stack) {
        val first = NotificationDownloadProof.captured(stack, identity)
        val second = NotificationDownloadProof.captured(stack, identity)
        first.commandId shouldNotBe second.commandId
        first.key shouldNotBe second.key
        first.matches(identity) shouldBe true
        first.matches(identity.copy(url = "/exact/title?public=2")) shouldBe false
        first.matches(identity.copy(itemUrl = "/other-item")) shouldBe false
        first.matches(identity.copy(sourceId = 991)) shouldBe false
        first.matches(identity.copy(editionGeneration = 21)) shouldBe false
        first.matches(identity.copy(itemGeneration = 31)) shouldBe false
        first.matches(identity.copy(editionBindings = setOf("other-owner"))) shouldBe false
        first.matches(identity.copy(itemBindings = setOf("bound-item"))) shouldBe false
        val reordered = identity.copy(
            editionBindings = linkedSetOf(
                "original-binding:owner-one",
                "original-binding:owner-two",
            ),
        )
        first.matches(reordered) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `new envelope is rejected by both legacy decoders even with unknown fields ignored`(stack: Stack) {
        val proof = NotificationDownloadProof.captured(stack, identity)
        val encoded = json.encodeToString(NotificationDownloadEnvelope(NotificationDownloadRecord(proof, 11)))
        shouldThrow<SerializationException> { json.decodeFromString<LegacyManga>(encoded) }
        shouldThrow<SerializationException> { json.decodeFromString<LegacyAnime>(encoded) }
        val decoded = json.decodeFromString<NotificationDownloadEnvelope>(encoded).notificationDownload
        decoded.proof shouldBe proof
        decoded.order shouldBe 11
        decoded.valid(stack) shouldBe true
        decoded.valid(if (stack == Stack.MANGA) Stack.ANIME else Stack.MANGA) shouldBe false
        encoded.contains(identity.url) shouldBe false
        encoded.contains(identity.itemUrl!!) shouldBe false
        encoded.contains("original-binding:owner-one") shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `private origin cannot create a public durable command before any validation`(stack: Stack) =
        runBlocking<Unit> {
            val origin = origin(stack, privateSelection = true)
            NotificationDownloadProof.capture(origin) shouldBe null
            coVerify(exactly = 0) { origin.validate() }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `another notification action cannot mint a download command`(stack: Stack) = runBlocking<Unit> {
        val origin = origin(stack, action = "notification.open-item")
        NotificationDownloadProof.capture(origin) shouldBe null
        coVerify(exactly = 0) { origin.validate() }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `expired validation cannot create a durable command`(stack: Stack) = runBlocking<Unit> {
        val origin = origin(stack)
        coEvery { origin.validate() } returns false
        NotificationDownloadProof.capture(origin) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public download proof keeps the original selection and no context holder`(stack: Stack) = runBlocking<Unit> {
        val origin = origin(stack)
        val proofs = NotificationDownloadProof.capture(origin).shouldNotBeNull()
        proofs.keys shouldBe setOf(8L)
        proofs.getValue(8).matches(identity) shouldBe true
        proofs.getValue(8).stack shouldBe stack
        coVerify(exactly = 1) { origin.validate() }
    }

    private fun origin(
        stack: Stack,
        privateSelection: Boolean = false,
        action: String = "${BuildConfig.APPLICATION_ID}.NotificationReceiver." +
            if (stack == Stack.MANGA) "ACTION_DOWNLOAD_CHAPTER" else "ACTION_DOWNLOAD_EPISODE",
    ): PublicNotificationActions.Origin = mockk {
        every { this@mockk.stack } returns stack
        every { this@mockk.action } returns action
        every { selection } returns SecondaryContentContext.Selection(Any(), listOf(identity), privateSelection)
        every { context } returns mockk<SecondaryContentContext>()
        every { isCurrent } returns true
        coEvery { validate() } returns true
    }

    @Serializable
    private data class LegacyManga(val mangaId: Long, val chapterId: Long, val order: Int)

    @Serializable
    private data class LegacyAnime(val animeId: Long, val episodeId: Long, val order: Int)
}
