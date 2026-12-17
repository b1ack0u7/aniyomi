package eu.kanade.tachiyomi.data.notification

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import aniyomi.domain.sync.causal.SecondaryContentIdentity
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.manga.interactor.GetMangaIncognitoState
import eu.kanade.domain.sync.NotificationCaptureBoundary
import eu.kanade.domain.sync.NotificationMutationOrigins
import eu.kanade.domain.sync.NotificationNavigation
import eu.kanade.domain.sync.PublicNotificationActions
import eu.kanade.domain.sync.SecondaryContentRows
import eu.kanade.domain.sync.showNotificationActionBlocked
import eu.kanade.tachiyomi.core.common.Constants
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreJob
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupRestoreJob
import eu.kanade.tachiyomi.data.download.NotificationDownloadProof
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import eu.kanade.tachiyomi.data.library.LibraryUpdateType
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import eu.kanade.tachiyomi.data.updater.AppUpdateDownloadJob
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.getParcelableExtraCompat
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.toShareIntent
import kotlinx.coroutines.runBlocking
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import eu.kanade.tachiyomi.BuildConfig.APPLICATION_ID as ID

/**
 * Global [BroadcastReceiver] that runs on UI thread
 * Pending Broadcasts should be made from here.
 * NOTE: Use local broadcasts if possible.
 */
class NotificationReceiver : BroadcastReceiver() {

    private val getManga: GetManga by injectLazy()
    private val getAnime: GetAnime by injectLazy()
    private val getChapter: GetChapter by injectLazy()
    private val getEpisode: GetEpisode by injectLazy()
    private val mangaDownloadManager: MangaDownloadManager by injectLazy()
    private val animeDownloadManager: AnimeDownloadManager by injectLazy()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(
                ACTION_MARK_AS_READ,
                ACTION_MARK_AS_SEEN,
                ACTION_DOWNLOAD_CHAPTER,
                ACTION_DOWNLOAD_EPISODE,
            )
        ) {
            val token = intent.getStringExtra(EXTRA_MUTATION_ORIGIN)
            val urls = intent.getStringArrayExtra(EXTRA_CHAPTER_URL)
            if (token == null ||
                intent.data != "aniyomi://secondary-action/$token".toUri() ||
                urls == null ||
                urls.isEmpty() ||
                urls.size != urls.toSet().size
            ) {
                showNotificationActionBlocked()
                return
            }
        }
        when (intent.action) {
            ACTION_CANCEL_CONTENT_ORIGINS -> intent.getStringArrayExtra(EXTRA_CANCEL_ORIGINS)
                ?.forEach(NotificationMutationOrigins.actions::cancel)
            // Dismiss notification
            ACTION_DISMISS_NOTIFICATION -> dismissNotification(
                context,
                intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1),
            )
            // Resume the download service
            ACTION_RESUME_DOWNLOADS -> mangaDownloadManager.startDownloads()
            // Pause the download service
            ACTION_PAUSE_DOWNLOADS -> mangaDownloadManager.pauseDownloads()
            // Clear the download queue
            ACTION_CLEAR_DOWNLOADS -> mangaDownloadManager.clearQueue()
            ACTION_RESUME_ANIME_DOWNLOADS -> animeDownloadManager.startDownloads()
            // Pause the download service
            ACTION_PAUSE_ANIME_DOWNLOADS -> animeDownloadManager.pauseDownloads()
            // Clear the download queue
            ACTION_CLEAR_ANIME_DOWNLOADS -> animeDownloadManager.clearQueue()
            // Launch share activity and dismiss notification
            ACTION_SHARE_IMAGE ->
                shareImage(
                    context,
                    intent.getStringExtra(EXTRA_URI)!!.toUri(),
                )
            // Share backup file
            ACTION_SHARE_BACKUP ->
                shareFile(
                    context,
                    intent.getParcelableExtraCompat(EXTRA_URI)!!,
                    "application/x-protobuf+gzip",
                )
            ACTION_CANCEL_RESTORE -> cancelRestore(context)
            // Cancel library update and dismiss notification
            ACTION_CANCEL_LIBRARY_UPDATE -> cancelLibraryUpdate(context)
            ACTION_CANCEL_ANIMELIB_UPDATE -> cancelAnimelibUpdate(context)
            // Start downloading app update
            ACTION_START_APP_UPDATE -> startDownloadAppUpdate(context, intent)
            // Cancel downloading app update
            ACTION_CANCEL_APP_UPDATE_DOWNLOAD -> cancelDownloadAppUpdate(context)
            ACTION_OPEN_CHAPTER, ACTION_OPEN_EPISODE -> showNotificationActionBlocked()
            // Mark updated manga chapters as read
            ACTION_MARK_AS_READ -> {
                if (intent.getStringExtra(EXTRA_MUTATION_ORIGIN) == null) {
                    showNotificationActionBlocked()
                    return
                }
                val urls = intent.getStringArrayExtra(EXTRA_CHAPTER_URL) ?: return
                val mangaId = intent.getLongExtra(EXTRA_MANGA_ID, -1)
                if (mangaId > -1) {
                    markAsRead(intent.getStringExtra(EXTRA_MUTATION_ORIGIN), urls, mangaId)
                }
            }
            // Mark updated anime episodes as seen
            ACTION_MARK_AS_SEEN -> {
                if (intent.getStringExtra(EXTRA_MUTATION_ORIGIN) == null) {
                    showNotificationActionBlocked()
                    return
                }
                val urls = intent.getStringArrayExtra(EXTRA_CHAPTER_URL) ?: return
                val animeId = intent.getLongExtra(EXTRA_MANGA_ID, -1)
                if (animeId > -1) {
                    markAsSeen(intent.getStringExtra(EXTRA_MUTATION_ORIGIN), urls, animeId)
                }
            }
            // Download manga chapters
            ACTION_DOWNLOAD_CHAPTER -> {
                if (intent.getStringExtra(EXTRA_MUTATION_ORIGIN) == null) {
                    showNotificationActionBlocked()
                    return
                }
                val urls = intent.getStringArrayExtra(EXTRA_CHAPTER_URL) ?: return
                val mangaId = intent.getLongExtra(EXTRA_MANGA_ID, -1)
                if (mangaId > -1) {
                    downloadChapters(intent.getStringExtra(EXTRA_MUTATION_ORIGIN), urls, mangaId)
                }
            }
            // Download anime episodes
            ACTION_DOWNLOAD_EPISODE -> {
                if (intent.getStringExtra(EXTRA_MUTATION_ORIGIN) == null) {
                    showNotificationActionBlocked()
                    return
                }
                val urls = intent.getStringArrayExtra(EXTRA_CHAPTER_URL) ?: return
                val animeId = intent.getLongExtra(EXTRA_MANGA_ID, -1)
                if (animeId > -1) {
                    downloadEpisodes(intent.getStringExtra(EXTRA_MUTATION_ORIGIN), urls, animeId)
                }
            }
        }
    }

    /**
     * Dismiss the notification
     *
     * @param notificationId the id of the notification
     */
    private fun dismissNotification(context: Context, notificationId: Int) {
        context.cancelNotification(notificationId)
        context.notificationManager.cancelAll()
    }

    /**
     * Called to start share intent to share image
     *
     * @param context context of application
     * @param uri path of file
     */
    private fun shareImage(context: Context, uri: Uri) {
        context.startActivity(uri.toShareIntent(context))
    }

    /**
     * Called to start share intent to share backup file
     *
     * @param context context of application
     * @param path path of file
     */
    private fun shareFile(context: Context, uri: Uri, fileMimeType: String) {
        context.startActivity(uri.toShareIntent(context, fileMimeType))
    }

    /**
     * Method called when user wants to stop a backup restore job.
     *
     * @param context context of application
     */
    private fun cancelRestore(context: Context) {
        BackupRestoreJob.stop(context)
        ReviewedBackupRestoreJob.stop(context)
    }

    /**
     * Method called when user wants to stop a library update
     *
     * @param context context of application
     */
    private fun cancelLibraryUpdate(context: Context) {
        MangaLibraryUpdateJob.stop(context)
    }

    /**
     * Method called when user wants to stop a library update
     *
     * @param context context of application
     */
    private fun cancelAnimelibUpdate(context: Context) {
        AnimeLibraryUpdateJob.stop(context)
    }

    private fun startDownloadAppUpdate(context: Context, intent: Intent) {
        val url = intent.getStringExtra(AppUpdateDownloadJob.EXTRA_DOWNLOAD_URL) ?: return
        AppUpdateDownloadJob.start(context, url)
    }

    private fun cancelDownloadAppUpdate(context: Context) {
        AppUpdateDownloadJob.stop(context)
    }

    /**
     * Method called when user wants to mark manga chapters as read
     *
     * @param chapterUrls URLs of chapter to mark as read
     * @param mangaId id of manga
     */
    private fun markAsRead(token: String?, urls: Array<String>, mangaId: Long) {
        val origin = NotificationMutationOrigins.actions.take(
            token,
            Stack.MANGA,
            mangaId,
            urls.toSet(),
            ACTION_MARK_AS_READ,
        )
        if (origin == null || origin.context == null || origin.selection == null) {
            origin?.close()
            showNotificationActionBlocked()
            return
        }
        val downloadPreferences: DownloadPreferences = Injekt.get()
        val sourceManager: MangaSourceManager = Injekt.get()
        launchIO {
            try {
                val parent = getManga.await(mangaId) ?: return@launchIO
                if (parent.source != origin.source || parent.url != origin.url) {
                    origin.close()
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val selected = urls.toSet().mapNotNull { getChapter.await(it, mangaId) }
                if (selected.size != origin.itemUrls.size || !origin.validate()) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                if (origin.selection != null &&
                    selected.map { it.id to it.url }.toSet() !=
                    origin.selection.identities.map { it.itemId to it.itemUrl }.toSet()
                ) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val items = selected.filterNot { it.read }
                if (items.isEmpty()) return@launchIO
                val batch = origin.complete(
                    origin.selection.identities.filter { identity -> items.any { it.id == identity.itemId } },
                ) ?: return@launchIO
                origin.commit(
                    write = {
                        val currentParent = getManga.await(mangaId)
                        check(
                            currentParent != null &&
                                currentParent.source == origin.source &&
                                currentParent.url == origin.url,
                        ) {
                            "Notification parent identity changed"
                        }
                        items.forEach { expected ->
                            val current = getChapter.await(expected.id)
                            check(current != null && current.mangaId == mangaId && current.url == expected.url) {
                                "Notification child identity changed"
                            }
                        }
                        check(origin.gate.allow()) { "Notification origin closed" }
                        check(origin.context.commit(batch))
                    },
                    effects = effects@{
                        if (!downloadPreferences.removeAfterMarkedAsRead().get()) return@effects
                        val currentParent = getManga.await(mangaId)
                        if (!origin.gate.allow()) return@effects
                        if (currentParent == null ||
                            currentParent.source != origin.source ||
                            currentParent.url != origin.url
                        ) {
                            return@effects
                        }
                        if (!origin.validate()) return@effects
                        val completed = mutableListOf<Chapter>()
                        items.forEach { expected ->
                            val current = getChapter.await(expected.id)
                            if (!origin.gate.allow()) return@effects
                            if (current == null || current.mangaId != mangaId || current.url != expected.url) {
                                return@effects
                            }
                            val identity = origin.selection.identities.singleOrNull { it.itemId == expected.id }
                            if (current.read && (identity != null && batch.permitsEffects(identity))) {
                                completed += current
                            }
                        }
                        if (completed.isEmpty() || !origin.gate.allow()) return@effects
                        val effectIdentities = origin.selection.identities.filter { identity ->
                            completed.any { it.id == identity.itemId }
                        }
                        val source = sourceManager.get(currentParent.source) ?: return@effects
                        mangaDownloadManager.deleteChapters(
                            completed,
                            currentParent,
                            source,
                            isCurrent = { origin.gate.allow() && batch.isCurrentContext },
                            validate = { origin.validate() && effectIdentities.all(batch::permitsEffects) },
                        ).join()
                    },
                )
            } catch (_: Exception) {
                showNotificationActionBlocked()
            } finally {
                origin.close()
            }
        }
    }

    /**
     * Method called when user wants to mark anime episodes as seen
     *
     * @param episodeUrls URLs of episodes to mark as seen
     * @param animeId id of anime
     */
    private fun markAsSeen(token: String?, urls: Array<String>, animeId: Long) {
        val origin = NotificationMutationOrigins.actions.take(
            token,
            Stack.ANIME,
            animeId,
            urls.toSet(),
            ACTION_MARK_AS_SEEN,
        )
        if (origin == null || origin.context == null || origin.selection == null) {
            origin?.close()
            showNotificationActionBlocked()
            return
        }
        val downloadPreferences: DownloadPreferences = Injekt.get()
        val sourceManager: AnimeSourceManager = Injekt.get()
        launchIO {
            try {
                val parent = getAnime.await(animeId) ?: return@launchIO
                if (parent.source != origin.source || parent.url != origin.url) {
                    origin.close()
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val selected = urls.toSet().mapNotNull { getEpisode.await(it, animeId) }
                if (selected.size != origin.itemUrls.size || !origin.validate()) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                if (origin.selection != null &&
                    selected.map { it.id to it.url }.toSet() !=
                    origin.selection.identities.map { it.itemId to it.itemUrl }.toSet()
                ) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val items = selected.filterNot { it.seen }
                if (items.isEmpty()) return@launchIO
                val batch = origin.complete(
                    origin.selection.identities.filter { identity -> items.any { it.id == identity.itemId } },
                ) ?: return@launchIO
                origin.commit(
                    write = {
                        val currentParent = getAnime.await(animeId)
                        check(
                            currentParent != null &&
                                currentParent.source == origin.source &&
                                currentParent.url == origin.url,
                        ) {
                            "Notification parent identity changed"
                        }
                        items.forEach { expected ->
                            val current = getEpisode.await(expected.id)
                            check(current != null && current.animeId == animeId && current.url == expected.url) {
                                "Notification child identity changed"
                            }
                        }
                        check(origin.gate.allow()) { "Notification origin closed" }
                        check(origin.context.commit(batch))
                    },
                    effects = effects@{
                        if (!downloadPreferences.removeAfterMarkedAsRead().get()) return@effects
                        val currentParent = getAnime.await(animeId)
                        if (!origin.gate.allow()) return@effects
                        if (currentParent == null ||
                            currentParent.source != origin.source ||
                            currentParent.url != origin.url
                        ) {
                            return@effects
                        }
                        if (!origin.validate()) return@effects
                        val completed = mutableListOf<Episode>()
                        items.forEach { expected ->
                            val current = getEpisode.await(expected.id)
                            if (!origin.gate.allow()) return@effects
                            if (current == null || current.animeId != animeId || current.url != expected.url) {
                                return@effects
                            }
                            val identity = origin.selection.identities.singleOrNull { it.itemId == expected.id }
                            if (current.seen && (identity != null && batch.permitsEffects(identity))) {
                                completed += current
                            }
                        }
                        if (completed.isEmpty() || !origin.gate.allow()) return@effects
                        val effectIdentities = origin.selection.identities.filter { identity ->
                            completed.any { it.id == identity.itemId }
                        }
                        val source = sourceManager.get(currentParent.source) ?: return@effects
                        animeDownloadManager.deleteEpisodes(
                            completed,
                            currentParent,
                            source,
                            isCurrent = { origin.gate.allow() && batch.isCurrentContext },
                            validate = { origin.validate() && effectIdentities.all(batch::permitsEffects) },
                        ).join()
                    },
                )
            } catch (_: Exception) {
                showNotificationActionBlocked()
            } finally {
                origin.close()
            }
        }
    }

    /**
     * Method called when user wants to download chapters
     *
     * @param chapterUrls URLs of chapter to download
     * @param mangaId id of manga
     */
    private fun downloadChapters(token: String?, urls: Array<String>, mangaId: Long) {
        val origin = NotificationMutationOrigins.actions.take(
            token,
            Stack.MANGA,
            mangaId,
            urls.toSet(),
            ACTION_DOWNLOAD_CHAPTER,
        )
        if (origin == null || origin.context == null || origin.selection == null) {
            origin?.close()
            showNotificationActionBlocked()
            return
        }
        launchIO {
            try {
                val parent = getManga.await(mangaId) ?: return@launchIO
                if (parent.source != origin.source || parent.url != origin.url) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val items = urls.toSet().mapNotNull { getChapter.await(it, mangaId) }
                if (items.size != origin.itemUrls.size || !origin.validate()) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                if (origin.selection != null &&
                    items.map { it.id to it.url }.toSet() !=
                    origin.selection.identities.map { it.itemId to it.itemUrl }.toSet()
                ) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val proofs = NotificationDownloadProof.capture(origin)
                if (proofs == null) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                mangaDownloadManager.downloadChapters(
                    parent,
                    items,
                    isCurrent = { runBlocking { origin.validate() } },
                    notificationProofs = proofs,
                )
            } catch (_: Exception) {
                showNotificationActionBlocked()
            } finally {
                origin.close()
            }
        }
    }

    /**
     * Method called when user wants to download episodes
     *
     * @param episodeUrls URLs of episode to download
     * @param animeId id of manga
     */
    private fun downloadEpisodes(token: String?, urls: Array<String>, animeId: Long) {
        val origin = NotificationMutationOrigins.actions.take(
            token,
            Stack.ANIME,
            animeId,
            urls.toSet(),
            ACTION_DOWNLOAD_EPISODE,
        )
        if (origin == null || origin.context == null || origin.selection == null) {
            origin?.close()
            showNotificationActionBlocked()
            return
        }
        launchIO {
            try {
                val parent = getAnime.await(animeId) ?: return@launchIO
                if (parent.source != origin.source || parent.url != origin.url) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val items = urls.toSet().mapNotNull { getEpisode.await(it, animeId) }
                if (items.size != origin.itemUrls.size || !origin.validate()) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                if (origin.selection != null &&
                    items.map { it.id to it.url }.toSet() !=
                    origin.selection.identities.map { it.itemId to it.itemUrl }.toSet()
                ) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                val proofs = NotificationDownloadProof.capture(origin)
                if (proofs == null) {
                    showNotificationActionBlocked()
                    return@launchIO
                }
                animeDownloadManager.downloadEpisodes(
                    parent,
                    items,
                    isCurrent = { runBlocking { origin.validate() } },
                    notificationProofs = proofs,
                )
            } catch (_: Exception) {
                showNotificationActionBlocked()
            } finally {
                origin.close()
            }
        }
    }

    companion object {
        internal suspend fun observedNotificationRows(
            stack: Stack,
            requested: List<SecondaryContentIdentity>,
            owner: PublicNotificationActions.NotificationOwner?,
        ): List<SecondaryContentIdentity>? {
            val catalogItems = owner?.catalogItems ?: return SecondaryContentRows.identities(stack, requested)
            if (owner.stack != stack || requested.any { it.editionId != owner.parentId }) return null
            val observed = requested.map { target ->
                val item = catalogItems.firstOrNull {
                    it.editionId == target.editionId &&
                        it.sourceId == target.sourceId &&
                        it.url == target.url &&
                        (target.itemId == -1L || it.itemId == target.itemId && it.itemUrl == target.itemUrl)
                } ?: return null
                if (target.itemId == -1L) {
                    item.copy(itemId = -1L, itemUrl = null, itemGeneration = null, itemBindings = null)
                } else {
                    item
                }
            }
            return observed.takeIf { it.isNotEmpty() && SecondaryContentRows.current(stack, it) }
        }

        private fun captureContentOrigin(
            stack: Stack,
            parentId: Long,
            source: Long,
            url: String,
            privateNow: () -> Boolean,
            changes: kotlinx.coroutines.flow.Flow<Boolean>,
            items: List<SecondaryContentIdentity>,
            action: String,
            notificationOwner: PublicNotificationActions.NotificationOwner?,
        ): String? = runBlocking {
            val boundary = NotificationCaptureBoundary(privateNow)
            fun current() = boundary.current() &&
                (notificationOwner == null || NotificationMutationOrigins.actions.current(notificationOwner))
            if (!current()) return@runBlocking null
            if (!boundary.observeTargets(stack, items)) return@runBlocking null
            try {
                val identities = observedNotificationRows(stack, items, notificationOwner) ?: return@runBlocking null
                if (!current() || !boundary.validate()) return@runBlocking null
                val token = NotificationMutationOrigins.actions.captureContent(
                    stack, parentId, source, url, privateNow, changes, NotificationMutationOrigins.scope,
                    identities, action, captureCurrent = ::current,
                )
                if (current() && boundary.validate()) {
                    token
                } else {
                    NotificationMutationOrigins.actions.cancel(token)
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun navigationPendingActivity(
            context: Context,
            stack: Stack,
            identity: SecondaryContentIdentity,
            groupId: Int,
            owner: PublicNotificationActions.NotificationOwner?,
        ): PendingIntent {
            val action = if (identity.itemId == -1L) {
                NotificationNavigation.OPEN_TITLE
            } else {
                NotificationNavigation.OPEN_ITEM
            }
            val token = runCatching {
                runBlocking {
                    val privateNow: () -> Boolean
                    val changes: kotlinx.coroutines.flow.Flow<Boolean>
                    when (stack) {
                        Stack.MANGA -> {
                            val incognito: GetMangaIncognitoState = Injekt.get()
                            privateNow = { incognito.await(identity.sourceId) }
                            changes = incognito.subscribe(identity.sourceId)
                        }
                        Stack.ANIME -> {
                            val incognito: GetAnimeIncognitoState = Injekt.get()
                            privateNow = { incognito.await(identity.sourceId) }
                            changes = incognito.subscribe(identity.sourceId)
                        }
                    }
                    val boundary = NotificationCaptureBoundary(privateNow)
                    fun current() = boundary.current() &&
                        (owner == null || NotificationMutationOrigins.actions.current(owner))
                    if (!current() || !boundary.observeTargets(stack, listOf(identity))) return@runBlocking null
                    try {
                        val physical = observedNotificationRows(stack, listOf(identity), owner)?.single()
                            ?: return@runBlocking null
                        if (!current() || !boundary.validate()) return@runBlocking null
                        val captured = NotificationMutationOrigins.actions.captureNavigation(
                            stack, identity.editionId, identity.sourceId, identity.url, privateNow, changes,
                            NotificationMutationOrigins.scope, physical, action, groupId, ::current,
                        )
                        if (current() && boundary.validate()) {
                            captured
                        } else {
                            NotificationMutationOrigins.actions.cancel(captured)
                            null
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }.getOrNull()
            val intent = Intent(context, NotificationNavigationActivity::class.java)
                .setAction(action)
                .setData("aniyomi://secondary-navigation/${token ?: java.util.UUID.randomUUID()}".toUri())
            return PendingIntent.getActivity(
                context,
                intent.data.hashCode(),
                intent,
                PendingIntent.FLAG_IMMUTABLE,
            )
        }

        @JvmOverloads
        internal fun contentNotificationDismissPendingBroadcast(
            context: Context,
            stack: Stack,
            parentId: Long,
            owner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CANCEL_CONTENT_ORIGINS
                putExtra(
                    EXTRA_CANCEL_ORIGINS,
                    NotificationMutationOrigins.actions.currentTokens(stack, parentId, owner),
                )
                data = "aniyomi://secondary-dismiss/${java.util.UUID.randomUUID()}".toUri()
            }
            return PendingIntent.getBroadcast(
                context,
                intent.data.hashCode(),
                intent,
                PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private const val NAME = "NotificationReceiver"
        private const val EXTRA_MUTATION_ORIGIN = "secondary_mutation_origin"
        private const val EXTRA_CANCEL_ORIGINS = "secondary_cancel_origins"
        private const val ACTION_CANCEL_CONTENT_ORIGINS = "$ID.$NAME.CANCEL_CONTENT_ORIGINS"

        private const val ACTION_SHARE_IMAGE = "$ID.$NAME.SHARE_IMAGE"

        private const val ACTION_SHARE_BACKUP = "$ID.$NAME.SEND_BACKUP"

        private const val ACTION_CANCEL_RESTORE = "$ID.$NAME.CANCEL_RESTORE"

        private const val ACTION_CANCEL_LIBRARY_UPDATE = "$ID.$NAME.CANCEL_LIBRARY_UPDATE"
        private const val ACTION_CANCEL_ANIMELIB_UPDATE = "$ID.$NAME.CANCEL_ANIMELIB_UPDATE"

        private const val ACTION_START_APP_UPDATE = "$ID.$NAME.ACTION_START_APP_UPDATE"
        private const val ACTION_CANCEL_APP_UPDATE_DOWNLOAD = "$ID.$NAME.CANCEL_APP_UPDATE_DOWNLOAD"

        private const val ACTION_MARK_AS_READ = "$ID.$NAME.MARK_AS_READ"
        private const val ACTION_MARK_AS_SEEN = "$ID.$NAME.MARK_AS_SEEN"
        private const val ACTION_OPEN_CHAPTER = "$ID.$NAME.ACTION_OPEN_CHAPTER"
        private const val ACTION_OPEN_EPISODE = "$ID.$NAME.ACTION_OPEN_EPISODE"
        private const val ACTION_DOWNLOAD_CHAPTER = "$ID.$NAME.ACTION_DOWNLOAD_CHAPTER"
        private const val ACTION_DOWNLOAD_EPISODE = "$ID.$NAME.ACTION_DOWNLOAD_EPISODE"

        private const val ACTION_OPEN_ENTRY = "$ID.$NAME.ACTION_OPEN_ENTRY"

        private const val ACTION_RESUME_DOWNLOADS = "$ID.$NAME.ACTION_RESUME_DOWNLOADS"
        private const val ACTION_PAUSE_DOWNLOADS = "$ID.$NAME.ACTION_PAUSE_DOWNLOADS"
        private const val ACTION_CLEAR_DOWNLOADS = "$ID.$NAME.ACTION_CLEAR_DOWNLOADS"

        private const val ACTION_RESUME_ANIME_DOWNLOADS = "$ID.$NAME.ACTION_RESUME_ANIME_DOWNLOADS"
        private const val ACTION_PAUSE_ANIME_DOWNLOADS = "$ID.$NAME.ACTION_PAUSE_ANIME_DOWNLOADS"
        private const val ACTION_CLEAR_ANIME_DOWNLOADS = "$ID.$NAME.ACTION_CLEAR_ANIME_DOWNLOADS"

        private const val ACTION_DISMISS_NOTIFICATION = "$ID.$NAME.ACTION_DISMISS_NOTIFICATION"

        private const val EXTRA_URI = "$ID.$NAME.URI"
        const val EXTRA_NOTIFICATION_TAG = "notificationTag"
        private const val EXTRA_NOTIFICATION_ID = "$ID.$NAME.NOTIFICATION_ID"
        private const val EXTRA_GROUP_ID = "$ID.$NAME.EXTRA_GROUP_ID"
        private const val EXTRA_MANGA_ID = "$ID.$NAME.EXTRA_MANGA_ID"
        private const val EXTRA_CHAPTER_ID = "$ID.$NAME.EXTRA_CHAPTER_ID"
        private const val EXTRA_CHAPTER_URL = "$ID.$NAME.EXTRA_CHAPTER_URL"

        /**
         * Returns a [PendingIntent] that resumes the download of a chapter
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun resumeDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_RESUME_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that pauses the download queue
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun pauseDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_PAUSE_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns a [PendingIntent] that clears the download queue
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun clearDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CLEAR_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns a [PendingIntent] that resumes the download of a chapter
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun resumeAnimeDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_RESUME_ANIME_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that pauses the download queue
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun pauseAnimeDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_PAUSE_ANIME_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns a [PendingIntent] that clears the download queue
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun clearAnimeDownloadsPendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CLEAR_ANIME_DOWNLOADS
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a service which dismissed the notification
         *
         * @param context context of application
         * @param notificationId id of notification
         * @return [PendingIntent]
         */
        internal fun dismissNotificationPendingBroadcast(context: Context, notificationId: Int): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_DISMISS_NOTIFICATION
                putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a service which dismissed the notification
         *
         * @param context context of application
         * @param notificationId id of notification
         * @return [PendingIntent]
         */
        internal fun dismissNotification(
            context: Context,
            notificationId: Int,
            groupId: Int? = null,
            notificationTag: String? = null,
        ) {
            val expectedGroup = when (groupId) {
                Notifications.ID_NEW_CHAPTERS -> Notifications.GROUP_NEW_CHAPTERS
                Notifications.ID_NEW_EPISODES -> Notifications.GROUP_NEW_EPISODES
                else -> null
            }
            val activeNotifications = context.notificationManager.activeNotifications
            val notification = activeNotifications.find {
                it.id == notificationId &&
                    it.tag == notificationTag &&
                    (expectedGroup == null || it.notification.group == expectedGroup)
            } ?: activeNotifications.find {
                // Notifications posted before tags were introduced still need to be dismissible.
                notificationTag != null &&
                    expectedGroup != null &&
                    it.id == notificationId &&
                    it.tag == null &&
                    it.notification.group == expectedGroup
            }

            if (notification == null && expectedGroup != null) return

            context.cancelNotification(if (notification != null) notification.tag else notificationTag, notificationId)
            if (notification != null && groupId != null && groupId != 0) {
                val groupNotifications = activeNotifications.filter { it.groupKey == notification.groupKey }
                if (groupNotifications.size == 2) {
                    context.cancelNotification(groupId)
                }
            }
        }

        /**
         * Returns [PendingIntent] that starts a share activity
         *
         * @param context context of application
         * @param uri location path of file
         * @param notificationId id of notification
         * @return [PendingIntent]
         */
        internal fun shareImagePendingBroadcast(context: Context, uri: Uri): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_SHARE_IMAGE
                putExtra(EXTRA_URI, uri.toString())
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a watcher activity containing episode.
         *
         * @param context context of application
         * @param anime anime of episode
         * @param episode episode that needs to be opened
         */
        @JvmOverloads
        internal fun openEpisodePendingActivity(
            context: Context,
            anime: Anime,
            episode: Episode,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent = navigationPendingActivity(
            context,
            Stack.ANIME,
            SecondaryContentIdentity(anime.id, anime.source, anime.url, episode.id, episode.url),
            0,
            notificationOwner,
        )

        /**
         * Returns [PendingIntent] that opens the anime info controller.
         *
         * @param context context of application
         * @param anime anime of episode
         */
        @JvmOverloads
        internal fun openEpisodePendingActivity(
            context: Context,
            anime: Anime,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent = navigationPendingActivity(
            context,
            Stack.ANIME,
            SecondaryContentIdentity(anime.id, anime.source, anime.url),
            groupId,
            notificationOwner,
        )

        /**
         * Returns [PendingIntent] that marks an episode as seen and deletes it if preferred
         *
         * @param context context of application
         * @param anime anime of episode
         */
        @JvmOverloads
        internal fun markAsViewedPendingBroadcast(
            context: Context,
            anime: Anime,
            episodes: Array<Episode>,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent {
            val incognito: GetAnimeIncognitoState = Injekt.get()
            val urls = episodes.map { it.url }.toSet()
            val token = captureContentOrigin(
                Stack.ANIME,
                anime.id,
                anime.source,
                anime.url,
                { incognito.await(anime.source) },
                incognito.subscribe(anime.source),
                episodes.map { SecondaryContentIdentity(anime.id, anime.source, anime.url, it.id, it.url) },
                ACTION_MARK_AS_SEEN,
                notificationOwner,
            )
            val newIntent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_MARK_AS_SEEN
                if (token != null) {
                    putExtra(EXTRA_MUTATION_ORIGIN, token)
                    putExtra(EXTRA_CHAPTER_URL, urls.toTypedArray())
                    putExtra(EXTRA_MANGA_ID, anime.id)
                    putExtra(EXTRA_NOTIFICATION_ID, anime.id.hashCode())
                    putExtra(EXTRA_NOTIFICATION_TAG, LibraryUpdateType.ANIME.notificationTag(anime.id))
                    putExtra(EXTRA_GROUP_ID, groupId)
                }
                data = "aniyomi://secondary-action/${token ?: java.util.UUID.randomUUID()}".toUri()
            }
            return PendingIntent.getBroadcast(
                context,
                newIntent.data.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a reader activity containing chapter.
         *
         * @param context context of application
         * @param manga manga of chapter
         * @param chapter chapter that needs to be opened
         */
        @JvmOverloads
        internal fun openChapterPendingActivity(
            context: Context,
            manga: Manga,
            chapter: Chapter,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent = navigationPendingActivity(
            context,
            Stack.MANGA,
            SecondaryContentIdentity(manga.id, manga.source, manga.url, chapter.id, chapter.url),
            0,
            notificationOwner,
        )

        /**
         * Returns [PendingIntent] that opens the manga info controller.
         *
         * @param context context of application
         * @param manga manga of chapter
         */
        @JvmOverloads
        internal fun openChapterPendingActivity(
            context: Context,
            manga: Manga,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent = navigationPendingActivity(
            context,
            Stack.MANGA,
            SecondaryContentIdentity(manga.id, manga.source, manga.url),
            groupId,
            notificationOwner,
        )

        /**
         * Returns [PendingIntent] that marks a chapter as read and deletes it if preferred
         *
         * @param context context of application
         * @param manga manga of chapter
         */
        @JvmOverloads
        internal fun markAsViewedPendingBroadcast(
            context: Context,
            manga: Manga,
            chapters: Array<Chapter>,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent {
            val incognito: GetMangaIncognitoState = Injekt.get()
            val urls = chapters.map { it.url }.toSet()
            val token = captureContentOrigin(
                Stack.MANGA,
                manga.id,
                manga.source,
                manga.url,
                { incognito.await(manga.source) },
                incognito.subscribe(manga.source),
                chapters.map { SecondaryContentIdentity(manga.id, manga.source, manga.url, it.id, it.url) },
                ACTION_MARK_AS_READ,
                notificationOwner,
            )
            val newIntent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_MARK_AS_READ
                if (token != null) {
                    putExtra(EXTRA_MUTATION_ORIGIN, token)
                    putExtra(EXTRA_CHAPTER_URL, urls.toTypedArray())
                    putExtra(EXTRA_MANGA_ID, manga.id)
                    putExtra(EXTRA_NOTIFICATION_ID, manga.id.hashCode())
                    putExtra(EXTRA_NOTIFICATION_TAG, LibraryUpdateType.MANGA.notificationTag(manga.id))
                    putExtra(EXTRA_GROUP_ID, groupId)
                }
                data = "aniyomi://secondary-action/${token ?: java.util.UUID.randomUUID()}".toUri()
            }
            return PendingIntent.getBroadcast(
                context,
                newIntent.data.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that downloads chapters
         *
         * @param context context of application
         * @param manga manga of chapter
         */
        @JvmOverloads
        internal fun downloadChaptersPendingBroadcast(
            context: Context,
            manga: Manga,
            chapters: Array<Chapter>,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent {
            val incognito: GetMangaIncognitoState = Injekt.get()
            val urls = chapters.map { it.url }.toSet()
            val token = captureContentOrigin(
                Stack.MANGA,
                manga.id,
                manga.source,
                manga.url,
                { incognito.await(manga.source) },
                incognito.subscribe(manga.source),
                chapters.map { SecondaryContentIdentity(manga.id, manga.source, manga.url, it.id, it.url) },
                ACTION_DOWNLOAD_CHAPTER,
                notificationOwner,
            )
            val newIntent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_DOWNLOAD_CHAPTER
                if (token != null) {
                    putExtra(EXTRA_MUTATION_ORIGIN, token)
                    putExtra(EXTRA_CHAPTER_URL, urls.toTypedArray())
                    putExtra(EXTRA_MANGA_ID, manga.id)
                    putExtra(EXTRA_NOTIFICATION_ID, manga.id.hashCode())
                    putExtra(EXTRA_NOTIFICATION_TAG, LibraryUpdateType.MANGA.notificationTag(manga.id))
                    putExtra(EXTRA_GROUP_ID, groupId)
                }
                data = "aniyomi://secondary-action/${token ?: java.util.UUID.randomUUID()}".toUri()
            }
            return PendingIntent.getBroadcast(
                context,
                newIntent.data.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that downloads episodes
         *
         * @param context context of application
         * @param anime anime of episode
         */
        @JvmOverloads
        internal fun downloadEpisodesPendingBroadcast(
            context: Context,
            anime: Anime,
            episodes: Array<Episode>,
            groupId: Int,
            notificationOwner: PublicNotificationActions.NotificationOwner? = null,
        ): PendingIntent {
            val incognito: GetAnimeIncognitoState = Injekt.get()
            val urls = episodes.map { it.url }.toSet()
            val token = captureContentOrigin(
                Stack.ANIME,
                anime.id,
                anime.source,
                anime.url,
                { incognito.await(anime.source) },
                incognito.subscribe(anime.source),
                episodes.map { SecondaryContentIdentity(anime.id, anime.source, anime.url, it.id, it.url) },
                ACTION_DOWNLOAD_EPISODE,
                notificationOwner,
            )
            val newIntent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_DOWNLOAD_EPISODE
                if (token != null) {
                    putExtra(EXTRA_MUTATION_ORIGIN, token)
                    putExtra(EXTRA_CHAPTER_URL, urls.toTypedArray())
                    putExtra(EXTRA_MANGA_ID, anime.id)
                    putExtra(EXTRA_NOTIFICATION_ID, anime.id.hashCode())
                    putExtra(EXTRA_NOTIFICATION_TAG, LibraryUpdateType.ANIME.notificationTag(anime.id))
                    putExtra(EXTRA_GROUP_ID, groupId)
                }
                data = "aniyomi://secondary-action/${token ?: java.util.UUID.randomUUID()}".toUri()
            }
            return PendingIntent.getBroadcast(
                context,
                newIntent.data.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that opens the manga info controller
         *
         * @param context context of application
         * @param mangaId id of the entry to open
         */
        internal fun openMangaEntryPendingActivity(context: Context, mangaId: Long): PendingIntent {
            val newIntent = Intent(context, MainActivity::class.java).setAction(Constants.SHORTCUT_MANGA)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Constants.MANGA_EXTRA, mangaId)
                .putExtra("notificationId", mangaId.hashCode())
            return PendingIntent.getActivity(
                context,
                mangaId.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that opens the anime info controller
         *
         * @param context context of application
         * @param animeId id of the entry to open
         */
        internal fun openAnimeEntryPendingActivity(context: Context, animeId: Long): PendingIntent {
            val newIntent = Intent(context, MainActivity::class.java).setAction(Constants.SHORTCUT_ANIME)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(Constants.ANIME_EXTRA, animeId)
                .putExtra("notificationId", animeId.hashCode())
            return PendingIntent.getActivity(
                context,
                animeId.hashCode(),
                newIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a service which stops the library update
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun cancelLibraryUpdatePendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CANCEL_LIBRARY_UPDATE
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a service which stops the library update
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun cancelAnimelibUpdatePendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CANCEL_ANIMELIB_UPDATE
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts the [AppUpdateDownloadJob] to download an app update.
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun downloadAppUpdatePendingBroadcast(
            context: Context,
            url: String,
            title: String? = null,
        ): PendingIntent {
            return Intent(context, NotificationReceiver::class.java).run {
                action = ACTION_START_APP_UPDATE
                putExtra(AppUpdateDownloadJob.EXTRA_DOWNLOAD_URL, url)
                title?.let { putExtra(AppUpdateDownloadJob.EXTRA_DOWNLOAD_TITLE, it) }
                PendingIntent.getBroadcast(
                    context,
                    0,
                    this,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }

        /**
         *
         */
        internal fun cancelDownloadAppUpdatePendingBroadcast(context: Context): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CANCEL_APP_UPDATE_DOWNLOAD
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that opens the extensions controller.
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun openExtensionsPendingActivity(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Constants.SHORTCUT_EXTENSIONS
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that opens the extensions controller.
         *
         * @param context context of application
         * @return [PendingIntent]
         */
        internal fun openAnimeExtensionsPendingActivity(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Constants.SHORTCUT_ANIMEEXTENSIONS
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that starts a share activity for a backup file.
         *
         * @param context context of application
         * @param uri uri of backup file
         * @return [PendingIntent]
         */
        internal fun shareBackupPendingBroadcast(context: Context, uri: Uri): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_SHARE_BACKUP
                putExtra(EXTRA_URI, uri)
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Returns [PendingIntent] that opens the error log file in an external viewer
         *
         * @param context context of application
         * @param uri uri of error log file
         * @return [PendingIntent]
         */
        internal fun openErrorLogPendingActivity(context: Context, uri: Uri): PendingIntent {
            val intent = Intent().apply {
                action = Intent.ACTION_VIEW
                setDataAndType(uri, "text/plain")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }

        /**
         * Returns [PendingIntent] that cancels a backup restore job.
         *
         * @param context context of application
         * @param notificationId id of notification
         * @return [PendingIntent]
         */
        internal fun cancelRestorePendingBroadcast(context: Context, notificationId: Int): PendingIntent {
            val intent = Intent(context, NotificationReceiver::class.java).apply {
                action = ACTION_CANCEL_RESTORE
                putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            }
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
