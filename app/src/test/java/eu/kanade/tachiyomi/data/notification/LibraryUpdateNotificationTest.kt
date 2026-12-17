package eu.kanade.tachiyomi.data.notification

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.PublicNotificationActions
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.tachiyomi.core.common.Constants
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateNotifier
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.notify
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR

class LibraryUpdateNotificationTest {

    private val context = mockk<Context>()
    private val manager = mockk<NotificationManager>()

    @BeforeEach
    fun setUp() {
        mockkStatic("eu.kanade.tachiyomi.util.system.NotificationExtensionsKt")
        every { context.notificationManager } returns manager
        every { context.cancelNotification(any<Int>()) } just Runs
        every { context.cancelNotification(any<String>(), any()) } just Runs
        every { context.cancelNotification(null, any()) } just Runs
        every { context.notify(any(), any<String>(), any()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("eu.kanade.tachiyomi.util.system.NotificationExtensionsKt")
    }

    @Test
    fun `dismissing anime leaves manga with the same id untouched`() {
        val animeTag = LibraryUpdateType.ANIME.notificationTag(1)
        val mangaTag = LibraryUpdateType.MANGA.notificationTag(1)
        every { manager.activeNotifications } returns arrayOf(
            notification(1, animeTag, Notifications.GROUP_NEW_EPISODES),
            notification(Notifications.ID_NEW_EPISODES, null, Notifications.GROUP_NEW_EPISODES),
            notification(1, mangaTag, Notifications.GROUP_NEW_CHAPTERS),
            notification(Notifications.ID_NEW_CHAPTERS, null, Notifications.GROUP_NEW_CHAPTERS),
        )

        NotificationReceiver.dismissNotification(context, 1, Notifications.ID_NEW_EPISODES, animeTag)

        verify(exactly = 1) { context.cancelNotification(animeTag, 1) }
        verify(exactly = 1) { context.cancelNotification(Notifications.ID_NEW_EPISODES) }
        verify(exactly = 0) { context.cancelNotification(mangaTag, any()) }
        verify(exactly = 0) { context.cancelNotification(Notifications.ID_NEW_CHAPTERS) }
    }

    @Test
    fun `dismissing one manga keeps its summary when another update remains`() {
        val firstTag = LibraryUpdateType.MANGA.notificationTag(1)
        val secondTag = LibraryUpdateType.MANGA.notificationTag(2)
        every { manager.activeNotifications } returns arrayOf(
            notification(1, firstTag, Notifications.GROUP_NEW_CHAPTERS),
            notification(2, secondTag, Notifications.GROUP_NEW_CHAPTERS),
            notification(Notifications.ID_NEW_CHAPTERS, null, Notifications.GROUP_NEW_CHAPTERS),
        )

        NotificationReceiver.dismissNotification(context, 1, Notifications.ID_NEW_CHAPTERS, firstTag)

        verify(exactly = 1) { context.cancelNotification(firstTag, 1) }
        verify(exactly = 0) { context.cancelNotification(Notifications.ID_NEW_CHAPTERS) }
        verify(exactly = 0) { context.cancelNotification(secondTag, any()) }
    }

    @Test
    fun `legacy fallback only dismisses untagged entries in the requested library`() {
        val animeTag = LibraryUpdateType.ANIME.notificationTag(1)
        every { manager.activeNotifications } returns arrayOf(
            notification(1, null, Notifications.GROUP_NEW_CHAPTERS),
            notification(Notifications.ID_NEW_CHAPTERS, null, Notifications.GROUP_NEW_CHAPTERS),
        )

        NotificationReceiver.dismissNotification(context, 1, Notifications.ID_NEW_EPISODES, animeTag)

        verify(exactly = 0) { context.cancelNotification(animeTag, 1) }
        verify(exactly = 0) { context.cancelNotification(null, 1) }
        verify(exactly = 0) { context.cancelNotification(Notifications.ID_NEW_CHAPTERS) }
    }

    @Test
    fun `legacy notification from the requested library can still be dismissed`() {
        val animeTag = LibraryUpdateType.ANIME.notificationTag(1)
        every { manager.activeNotifications } returns arrayOf(
            notification(1, null, Notifications.GROUP_NEW_EPISODES),
            notification(Notifications.ID_NEW_EPISODES, null, Notifications.GROUP_NEW_EPISODES),
        )

        NotificationReceiver.dismissNotification(context, 1, Notifications.ID_NEW_EPISODES, animeTag)

        verify(exactly = 1) { context.cancelNotification(null, 1) }
        verify(exactly = 1) { context.cancelNotification(Notifications.ID_NEW_EPISODES) }
    }

    @Test
    fun `progress cancellation and error notifications stay in their own library`() {
        val animeNotifier = AnimeLibraryUpdateNotifier(context, mockk(), mockk())
        val mangaNotifier = MangaLibraryUpdateNotifier(context, mockk(), mockk())
        val uri = mockk<Uri>()

        animeNotifier.cancelProgressNotification()
        animeNotifier.showUpdateErrorNotification(1, uri)

        verify(exactly = 1) { context.cancelNotification(Notifications.ID_ANIME_LIBRARY_PROGRESS) }
        verify(exactly = 0) { context.cancelNotification(Notifications.ID_LIBRARY_PROGRESS) }
        verify(exactly = 1) {
            context.notify(Notifications.ID_ANIME_LIBRARY_ERROR, Notifications.CHANNEL_LIBRARY_ERROR, any())
        }
        verify(exactly = 0) {
            context.notify(Notifications.ID_LIBRARY_ERROR, Notifications.CHANNEL_LIBRARY_ERROR, any())
        }

        mangaNotifier.cancelProgressNotification()
        mangaNotifier.showUpdateErrorNotification(1, uri)

        verify(exactly = 1) { context.cancelNotification(Notifications.ID_LIBRARY_PROGRESS) }
        verify(exactly = 1) {
            context.notify(Notifications.ID_LIBRARY_ERROR, Notifications.CHANNEL_LIBRARY_ERROR, any())
        }
    }

    @Test
    fun `anime download action dismisses the episode group`() {
        mockkObject(NotificationReceiver)
        try {
            val anime = Anime.create().copy(id = 1)
            val episodes = arrayOf(Episode.create())
            val pendingIntent = mockk<PendingIntent>()
            every {
                NotificationReceiver.downloadEpisodesPendingBroadcast(context, anime, episodes, any())
            } returns pendingIntent
            val notifier = AnimeLibraryUpdateNotifier(context, mockk(), mockk())

            notifier.downloadEpisodesIntent(anime, episodes) shouldBe pendingIntent

            verify(exactly = 1) {
                NotificationReceiver.downloadEpisodesPendingBroadcast(
                    context,
                    anime,
                    episodes,
                    Notifications.ID_NEW_EPISODES,
                )
            }
        } finally {
            unmockkObject(NotificationReceiver)
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a delayed library notification keeps the catalog row lives for every action`(
        stack: Stack,
    ) = runBlocking<Unit> {
        val parent = SecondaryContentIdentity(5, 9, "/title")
        val child = parent.copy(itemId = 8, itemUrl = "/item")
        val edition = parent.copy(editionGeneration = 17, editionBindings = emptySet())
        val inserted = edition.copy(itemId = 8, itemUrl = "/item", itemGeneration = 18, itemBindings = emptySet())
        val owner = PublicNotificationActions().beginNotification(stack, 5, listOf(inserted))
        mockkObject(SecondaryContentRows)
        try {
            coEvery { SecondaryContentRows.current(stack, listOf(edition)) } returns true
            coEvery { SecondaryContentRows.current(stack, listOf(inserted)) } returns true
            NotificationReceiver.observedNotificationRows(stack, listOf(parent), owner) shouldBe listOf(edition)
            NotificationReceiver.observedNotificationRows(stack, listOf(child), owner) shouldBe listOf(inserted)

            coEvery { SecondaryContentRows.current(stack, listOf(edition)) } returns false
            coEvery { SecondaryContentRows.current(stack, listOf(inserted)) } returns false
            NotificationReceiver.observedNotificationRows(stack, listOf(parent), owner) shouldBe null
            NotificationReceiver.observedNotificationRows(stack, listOf(child), owner) shouldBe null
            coVerify(exactly = 0) { SecondaryContentRows.identities(any(), any()) }
        } finally {
            unmockkObject(SecondaryContentRows)
        }
    }

    @Test
    fun `reader pending intents remain distinct and opaque when parent request codes collide`() {
        mockkConstructor(Intent::class)
        mockkStatic(PendingIntent::class, Uri::class)
        try {
            val firstId = 1L
            val secondId = 1L shl 32
            firstId.hashCode() shouldBe secondId.hashCode()
            val assignedData = mutableListOf<Uri>()
            every { anyConstructed<Intent>().setAction(any()) } answers { self as Intent }
            every { anyConstructed<Intent>().setData(capture(assignedData)) } answers { self as Intent }
            every { anyConstructed<Intent>().data } answers { assignedData.lastOrNull() }
            val firstUri = mockk<Uri>()
            val secondUri = mockk<Uri>()
            val parsedValues = mutableListOf<String>()
            every { Uri.parse(capture(parsedValues)) } returnsMany listOf(firstUri, secondUri)
            every { PendingIntent.getActivity(context, any(), any(), any()) } returns mockk()
            val chapter = Chapter.create().copy(id = 1)

            NotificationReceiver.openChapterPendingActivity(context, Manga.create().copy(id = firstId), chapter)
            NotificationReceiver.openChapterPendingActivity(context, Manga.create().copy(id = secondId), chapter)

            assignedData shouldBe listOf(firstUri, secondUri)
            parsedValues.size shouldBe 2
            parsedValues.distinct().size shouldBe 2
            parsedValues.forEach {
                it.startsWith("aniyomi://secondary-navigation/") shouldBe true
                java.util.UUID.fromString(it.substringAfterLast('/')).toString() shouldBe it.substringAfterLast('/')
            }
            verify(exactly = 2) {
                PendingIntent.getActivity(
                    context,
                    any(),
                    any(),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            }
            verify(exactly = 0) { anyConstructed<Intent>().putExtra(any<String>(), any<Long>()) }
            verify(exactly = 0) { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) }
        } finally {
            unmockkConstructor(Intent::class)
            unmockkStatic(PendingIntent::class, Uri::class)
        }
    }

    @Test
    fun `category warning notifications attach actionable intents auto cancel and big text style`() {
        mockkConstructor(Intent::class)
        mockkStatic(PendingIntent::class)
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        try {
            val actions = mutableListOf<String>()
            val stackExtras = mutableListOf<String>()
            every { anyConstructed<Intent>().setFlags(any()) } answers { self as Intent }
            every { anyConstructed<Intent>().setAction(capture(actions)) } answers { self as Intent }
            every {
                anyConstructed<Intent>().putExtra(MainActivity.EXTRA_CATEGORY_REFERENCE_STACK, capture(stackExtras))
            } answers { self as Intent }
            val pendingIntent = mockk<PendingIntent>()
            every {
                PendingIntent.getActivity(
                    context,
                    any(),
                    any(),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } returns pendingIntent
            every { context.stringResource(MR.strings.label_warning) } returns "Warning"
            every { context.stringResource(AYMR.strings.sync_reference_update_pending) } returns "Pending"
            every { context.stringResource(AYMR.strings.sync_reference_category_changed) } returns "Expired"

            val blockSlot = slot<NotificationCompat.Builder.() -> Unit>()
            every { context.notify(any(), Notifications.CHANNEL_LIBRARY_ERROR, capture(blockSlot)) } just Runs

            val animeNotifier = AnimeLibraryUpdateNotifier(context, mockk(), mockk())
            val mangaNotifier = MangaLibraryUpdateNotifier(context, mockk(), mockk())

            fun verifyBuilder(call: () -> Unit) {
                val builder = mockk<NotificationCompat.Builder>(relaxed = true)
                call()
                blockSlot.captured.invoke(builder)
                verify(exactly = 1) { builder.setContentIntent(pendingIntent) }
                verify(exactly = 1) { builder.setAutoCancel(true) }
                verify(exactly = 1) { builder.setStyle(any<NotificationCompat.BigTextStyle>()) }
            }

            verifyBuilder { animeNotifier.showCategoryReferencesPending() }
            verifyBuilder { mangaNotifier.showCategoryReferencesPending() }
            verifyBuilder { animeNotifier.showCategoryRequestExpired() }
            verifyBuilder { mangaNotifier.showCategoryRequestExpired() }

            actions shouldBe listOf(
                MainActivity.SHORTCUT_CATEGORY_REFERENCE_REVIEW,
                MainActivity.SHORTCUT_CATEGORY_REFERENCE_REVIEW,
                Constants.SHORTCUT_ANIMELIB,
                Constants.SHORTCUT_LIBRARY,
            )
            stackExtras shouldBe listOf(Stack.ANIME.name, Stack.MANGA.name)
        } finally {
            unmockkConstructor(Intent::class)
            unmockkStatic(PendingIntent::class)
            unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
        }
    }

    private fun notification(id: Int, tag: String?, group: String): StatusBarNotification {
        val content = mockk<Notification>()
        every { content.group } returns group
        val notification = mockk<StatusBarNotification>()
        every { notification.id } returns id
        every { notification.tag } returns tag
        every { notification.groupKey } returns group
        every { notification.notification } returns content
        return notification
    }
}
