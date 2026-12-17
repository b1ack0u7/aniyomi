package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import androidx.core.content.edit
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncPlatform
import eu.kanade.domain.sync.showNotificationActionBlocked
import eu.kanade.tachiyomi.data.download.CatalogDownloadOrder
import eu.kanade.tachiyomi.data.download.DownloadQueueMigration
import eu.kanade.tachiyomi.data.download.NotificationDownloadEnvelope
import eu.kanade.tachiyomi.data.download.NotificationDownloadProof
import eu.kanade.tachiyomi.data.download.NotificationDownloadRecord
import eu.kanade.tachiyomi.data.download.NotificationDownloadRows
import eu.kanade.tachiyomi.data.download.catalogOrderCurrent
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This class is used to persist active downloads across application restarts.
 */
class MangaDownloadStore(
    context: Context,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val migration: DownloadQueueMigration = DownloadQueueMigration(),
    private val onNotificationExpired: (Int) -> Unit = { if (it > 0) showNotificationActionBlocked() },
    private val onNotificationUnavailable: (Int) -> Unit = { if (it > 0) showNotificationActionBlocked() },
) {

    /**
     * Preference file where active downloads are stored.
     */
    private val preferences = context.getSharedPreferences(
        LibrarySyncPlatform.privateStoreName("active_downloads"),
        Context.MODE_PRIVATE,
    )

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    internal fun <T> withQueueLock(block: () -> T): T = synchronized(preferences, block)

    internal fun storedItemIds(): Set<Long> = synchronized(preferences) {
        preferences.all.mapNotNullTo(mutableSetOf()) { (key, raw) ->
            val value = raw as? String ?: return@mapNotNullTo null
            if (key.startsWith("v1:manga:notification-v2:")) {
                deserializeNotification(value)?.takeIf { it.proof.key == key }?.proof?.itemId
            } else {
                deserialize(value)?.chapterId
            }
        }
    }

    /**
     * Adds a list of downloads to the store.
     *
     * @param downloads the list of downloads to add.
     */
    fun addAll(downloads: List<MangaDownload>) = synchronized(preferences) {
        val proofs = downloads.mapNotNull { it.notificationProof }
        require(proofs.groupBy { it.commandId }.values.all { it.distinct().size == 1 }) {
            "Notification queue command was reused with a different identity"
        }
        require(proofs.groupBy { it.itemId }.values.all { it.distinct().size == 1 }) {
            "A notification batch cannot introduce competing commands for the same item"
        }
        val current = preferences.all
        downloads.forEach { download ->
            validateNotificationDownload(download)
            download.notificationProof?.let { proof ->
                val existing = current[getKey(download)]
                require(existing != null || proof.freshlyCaptured) { "Notification queue command has expired" }
                require(existing == null || (existing as? String)?.let(::deserializeNotification)?.proof == proof) {
                    "Notification queue command was replaced"
                }
            }
        }
        val previous = current.mapNotNull { (key, raw) ->
            if (key.startsWith("v1:manga:notification-v2:")) {
                (raw as? String)?.let(::deserializeNotification)?.takeIf { it.proof.key == key }
                    ?.let { Triple(key, raw, it) }
            } else {
                null
            }
        }
        val editor = preferences.edit()
        val touched = mutableSetOf<String>()
        val hasCatalogOrders = downloads.any { it.catalogOrder != null }
        val writtenProtected = mutableSetOf<String>()
        downloads.forEach { download ->
            val key = getKey(download)
            val proof = download.notificationProof
            if (proof != null && !writtenProtected.add(key)) return@forEach
            val superseded = if (proof != null && current[key] == null) {
                previous.filter { it.third.proof.itemId == proof.itemId }
            } else {
                emptyList()
            }
            superseded.forEach { (oldKey, raw, _) ->
                if (current[oldKey] == raw) {
                    touched += oldKey
                    editor.remove(oldKey)
                }
            }
            val order = (current[key] as? String)?.let(::storedOrder)
                ?: superseded.minOfOrNull { it.third.order } ?: counter++
            touched += key
            editor.putString(key, serialize(download, order))
        }
        if (proofs.isEmpty() && !hasCatalogOrders) {
            editor.apply()
        } else {
            if (!editor.commit()) {
                if (hasCatalogOrders) {
                    // commit() may update the process cache even when the disk write fails.
                    preferences.edit(commit = true) {
                        touched.forEach { key ->
                            val original = current[key] as? String
                            if (original == null) remove(key) else putString(key, original)
                        }
                    }
                }
                error("Download queue commands could not be persisted")
            }
            proofs.forEach(NotificationDownloadProof::persisted)
        }
    }

    fun update(download: MangaDownload) = synchronized(preferences) {
        validateNotificationDownload(download)
        val key = getKey(download)
        val raw = preferences.getString(key, null) ?: return@synchronized
        if (download.notificationProof == null && deserialize(raw)?.catalogOrder != download.catalogOrder) {
            return@synchronized
        }
        val order = if (download.notificationProof == null) {
            deserialize(raw)?.order
        } else {
            deserializeNotification(raw)?.takeIf { it.proof == download.notificationProof }?.order
        } ?: return@synchronized
        preferences.edit {
            putString(key, serialize(download, order))
        }
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: MangaDownload) = synchronized(preferences) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<MangaDownload>) = synchronized(preferences) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
    }

    /**
     * Removes all the downloads from the store.
     */
    fun clear() = synchronized(preferences) {
        preferences.edit {
            preferences.all.forEach { (key, value) ->
                if (key.startsWith("v1:manga:") || (value as? String)?.let(::deserialize) != null) remove(key)
            }
        }
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: MangaDownload): String {
        return download.notificationProof?.key ?: "v1:manga:${download.chapter.id}"
    }

    private fun validateNotificationDownload(download: MangaDownload) {
        val proof = download.notificationProof ?: return
        require(
            proof.matches(
                Stack.MANGA,
                download.manga.id,
                download.manga.source,
                download.manga.url,
                download.chapter.id,
                download.chapter.url,
            ),
        ) { "Notification download identity changed" }
    }

    private fun storedOrder(raw: String): Int? = deserializeNotification(raw)?.order ?: deserialize(raw)?.order

    private fun deserializeNotification(raw: String): NotificationDownloadRecord? = runCatching {
        json.decodeFromString<NotificationDownloadEnvelope>(raw).notificationDownload
            .takeIf { it.valid(Stack.MANGA) }
    }.getOrNull()

    /**
     * Returns the list of downloads to restore.
     */
    suspend fun restore(publishQueue: (List<MangaDownload>) -> Unit = {}): List<MangaDownload> {
        val prefix = "v1:manga:notification-v2:"
        val protected = preferences.all.filterKeys { it.startsWith(prefix) }.map { (key, raw) ->
            Triple(key, raw, (raw as? String)?.let(::deserializeNotification)?.takeIf { it.proof.key == key })
        }
        if (protected.isEmpty()) return restoreLegacy(publishQueue)
        var legacySlots = emptyList<LegacyQueueSlot>()
        val legacy = restoreLegacy(captureSlots = { legacySlots = it })
        val legacyValues = legacy.associate { getKey(it) to preferences.all[getKey(it)] }
        var expired = 0
        var unavailable = 0
        fun publish(rows: Map<String, Pair<Manga, Chapter>?>): List<MangaDownload> = synchronized(preferences) {
            counter = maxOf(counter, (protected.mapNotNull { it.third?.order }.maxOrNull() ?: -1) + 1)
            val current = preferences.all
            val snapshotValues = protected.associate { it.first to it.second }
            val newerIds = current.mapNotNull { (key, raw) ->
                val text = raw as? String ?: return@mapNotNull null
                if (key.startsWith(prefix)) {
                    deserializeNotification(text)?.takeIf { snapshotValues[key] != raw }?.proof?.itemId
                } else if (!NotificationDownloadProof.isNotificationKey(key)) {
                    deserialize(text)?.takeIf { entry ->
                        entry.identityVersion >= 1 && legacySlots.none { it.key == key && it.raw == raw }
                    }?.chapterId
                } else {
                    null
                }
            }.toSet()
            val candidates = mutableListOf<Triple<String, NotificationDownloadRecord, MangaDownload>>()
            val removals = mutableSetOf<String>()
            protected.forEach { (key, raw, record) ->
                if (current[key] != raw) return@forEach
                val models = record?.let { rows[it.proof.commandId] }
                if (record == null || models == null) {
                    removals += key
                    record?.let { rejected ->
                        legacySlots.filter {
                            it.itemId == rejected.proof.itemId && !it.catalogOrder && current[it.key] == it.raw
                        }.forEach { removals += it.key }
                    }
                    expired++
                    return@forEach
                }
                val source = sourceManager.get(models.first.source) as? HttpSource
                if (source == null) {
                    unavailable++
                    return@forEach
                }
                val download = MangaDownload(
                    source,
                    models.first,
                    models.second,
                    notificationProof = record.proof,
                ).apply { if (record.failed) status = MangaDownload.State.ERROR }
                candidates += Triple(key, record, download)
            }
            val protectedIds = current.filterKeys { it.startsWith(prefix) }.values.mapNotNull { raw ->
                (raw as? String)?.let(::deserializeNotification)?.proof?.itemId
            }.toSet()
            val ordered = legacy.filter {
                current[getKey(it)] == legacyValues[getKey(it)] &&
                    (it.chapter.id !in protectedIds || it.catalogOrder != null)
            }.map { download ->
                ((current[getKey(download)] as? String)?.let(::storedOrder) ?: Int.MAX_VALUE) to download
            }.toMutableList()
            candidates.groupBy { it.second.proof.itemId }.values.forEach { entries ->
                val chosen = entries.minBy { it.second.order }
                if (chosen.second.proof.itemId in newerIds) {
                    entries.forEach { removals += it.first }
                    expired++
                    return@forEach
                }
                val old = legacy.firstOrNull { it.chapter.id == chosen.second.proof.itemId }
                if (old != null &&
                    !chosen.second.proof.matches(
                        Stack.MANGA,
                        old.manga.id,
                        old.manga.source,
                        old.manga.url,
                        old.chapter.id,
                        old.chapter.url,
                    )
                ) {
                    unavailable++
                    return@forEach
                }
                if (old?.catalogOrder != null) {
                    val oldOrder = (current[getKey(old)] as? String)?.let(::storedOrder)
                    if (oldOrder != null && oldOrder < chosen.second.order) {
                        entries.forEach { removals += it.first }
                        return@forEach
                    }
                    ordered.removeAll { it.second === old }
                }
                entries.filter { it.first != chosen.first }.forEach { removals += it.first }
                if (old != null && current[getKey(old)] == legacyValues[getKey(old)]) removals += getKey(old)
                ordered += chosen.second.order to chosen.third
            }
            val downloads = ordered.sortedBy { it.first }.map { it.second }
            if (removals.isNotEmpty()) {
                val editor = preferences.edit()
                removals.forEach { editor.remove(it) }
                check(editor.commit()) { "Notification queue expiration could not be persisted" }
            }
            publishQueue(downloads)
            downloads
        }
        val restored = NotificationDownloadRows.restoreManga(protected.mapNotNull { it.third?.proof }, ::publish)
        if (expired > 0) onNotificationExpired(expired)
        if (unavailable > 0) onNotificationUnavailable(unavailable)
        return restored
    }

    private data class LegacyQueueSlot(
        val key: String,
        val raw: String,
        val itemId: Long,
        val catalogOrder: Boolean,
    )

    private suspend fun restoreLegacy(
        publishQueue: (List<MangaDownload>) -> Unit = {},
        captureSlots: (List<LegacyQueueSlot>) -> Unit = {},
    ): List<MangaDownload> {
        val snapshot = preferences.all.mapNotNull { (key, value) ->
            if (NotificationDownloadProof.isNotificationKey(key)) return@mapNotNull null
            (value as? String)?.let { raw -> deserialize(raw)?.let { Triple(key, raw, it) } }
        }.sortedBy { it.third.order }
        val originalValues = snapshot.associate { it.first to it.second }
        val candidates = mutableListOf<Triple<String, String, Pair<DownloadObject, MangaDownload>>>()
        val cachedParents = mutableMapOf<Long, Manga?>()
        val cachedItems = mutableMapOf<Long, Map<Long, Chapter>>()
        val resolvedSlots = mutableListOf<LegacyQueueSlot>()
        val expiredCatalogSlots = mutableListOf<Pair<String, String>>()
        for ((key, raw, obj) in snapshot) {
            val mapped = try {
                if (obj.identityVersion == 0) migration.manga(obj.mangaId, obj.chapterId) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                continue
            }
            val parentId = if (mapped == null) obj.mangaId else mapped.parentId ?: continue
            val itemId = if (mapped == null) obj.chapterId else mapped.itemId ?: continue
            resolvedSlots += LegacyQueueSlot(key, raw, itemId, obj.catalogOrder != null)
            val entry = cachedParents.getOrPut(parentId) { getManga.await(parentId) } ?: continue
            val source = sourceManager.get(entry.source) as? HttpSource ?: continue
            val items = cachedItems.getOrPut(parentId) {
                getChaptersByMangaId.await(parentId).associateBy(Chapter::id)
            }
            val child = items[itemId] ?: continue
            if (obj.catalogOrder != null &&
                (
                    !obj.catalogOrder.matches(entry.source, entry.url, child.url) ||
                        !Injekt.get<MangaDatabaseHandler>().catalogOrderCurrent(obj.catalogOrder, parentId, itemId)
                    )
            ) {
                expiredCatalogSlots += key to raw
                continue
            }
            candidates += Triple(
                key,
                raw,
                obj.copy(mangaId = parentId, chapterId = itemId, identityVersion = maxOf(1, obj.identityVersion)) to
                    MangaDownload(source, entry, child, catalogOrder = obj.catalogOrder).apply {
                        if (obj.failed) status = MangaDownload.State.ERROR
                    },
            )
        }
        return synchronized(preferences) {
            counter = maxOf(counter, (snapshot.maxOfOrNull { it.third.order } ?: -1) + 1)
            val current = preferences.all
            val catalogIds = snapshot.mapNotNull { (_, _, entry) ->
                entry.chapterId.takeIf { entry.catalogOrder != null }
            }.toSet()
            val valid = candidates.filter { (key, raw, candidate) ->
                current[key] == raw &&
                    (candidate.first.chapterId !in catalogIds || candidate.first.catalogOrder != null)
            }.groupBy { it.third.first.chapterId }
            val downloads = mutableListOf<MangaDownload>()
            val normalized = mutableMapOf<Long, Pair<String, String>>()
            preferences.edit(commit = true) {
                expiredCatalogSlots.forEach { (key, raw) -> if (current[key] == raw) remove(key) }
                resolvedSlots.filter { !it.catalogOrder && it.itemId in catalogIds && current[it.key] == it.raw }
                    .forEach { remove(it.key) }
                valid.forEach { (id, entries) ->
                    val canonicalKey = "v1:manga:$id"
                    val changed = current[canonicalKey] != originalValues[canonicalKey]
                    if (changed) {
                        // Honor a newer enqueue or removal instead of resurrecting the snapshot.
                        entries.forEach { (key, _, _) -> if (key != canonicalKey) remove(key) }
                        return@forEach
                    }
                    val (first, download) = entries.first().third
                    val merged = first.copy(failed = entries.any { it.third.first.failed })
                    if (merged.failed) download.status = MangaDownload.State.ERROR
                    entries.forEach { (key, _, _) -> remove(key) }
                    val encoded = encode(merged)
                    putString(canonicalKey, encoded)
                    normalized[id] = canonicalKey to encoded
                    downloads += download
                }
            }
            val after = preferences.all
            captureSlots(
                resolvedSlots.mapNotNull { slot ->
                    if (!slot.catalogOrder && slot.itemId in catalogIds) return@mapNotNull null
                    if (after[slot.key] == slot.raw) {
                        slot
                    } else {
                        normalized[slot.itemId]?.takeIf { (key, raw) -> after[key] == raw }
                            ?.let { (key, raw) -> slot.copy(key = key, raw = raw) }
                    }
                }.distinctBy { it.key },
            )
            publishQueue(downloads)
            downloads
        }
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: MangaDownload, order: Int = counter++): String {
        download.notificationProof?.let { proof ->
            return json.encodeToString(
                NotificationDownloadEnvelope(
                    NotificationDownloadRecord(proof, order, failed = download.status == MangaDownload.State.ERROR),
                ),
            )
        }
        val obj = DownloadObject(
            download.manga.id,
            download.chapter.id,
            order,
            failed = download.status == MangaDownload.State.ERROR,
            identityVersion = if (download.catalogOrder == null) 1 else 2,
            catalogOrder = download.catalogOrder,
        )
        return encode(obj)
    }

    private fun encode(entry: DownloadObject): String = if (entry.catalogOrder == null) {
        json.encodeToString(entry)
    } else {
        json.encodeToString(CatalogOrderEnvelope(entry))
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): DownloadObject? =
        runCatching { json.decodeFromString<DownloadObject>(string) }.getOrNull()
            ?.takeIf { it.identityVersion in 0..1 && it.catalogOrder == null }
            ?: runCatching { json.decodeFromString<CatalogOrderEnvelope>(string).automaticOrder }.getOrNull()
                ?.takeIf { it.identityVersion == 2 && it.catalogOrder != null }
}

/**
 * Class used for download serialization
 *
 * @param mangaId the id of the manga.
 * @param chapterId the id of the chapter.
 * @param order the order of the download in the queue.
 */
@Serializable
private data class DownloadObject(
    val mangaId: Long,
    val chapterId: Long,
    val order: Int,
    val failed: Boolean = false,
    val identityVersion: Int = 0,
    val catalogOrder: CatalogDownloadOrder? = null,
)

@Serializable
private data class CatalogOrderEnvelope(val automaticOrder: DownloadObject)
