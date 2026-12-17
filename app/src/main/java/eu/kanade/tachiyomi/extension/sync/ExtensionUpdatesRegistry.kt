package eu.kanade.tachiyomi.extension.sync

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object ExtensionUpdatesRegistry {
    internal data class NotificationPlan(
        val names: List<String>,
        val anime: Boolean,
    )

    private val byStack = mutableMapOf<Stack, Map<String, String>>()
    private var lastNotifiedPackages = emptySet<String>()
    private var lastNotifiedAnime: Boolean? = null
    private val mutablePackages = MutableStateFlow<Set<String>>(emptySet())
    val packages = mutablePackages.asStateFlow()
    private val mutableScannedStacks = MutableStateFlow<Set<Stack>>(emptySet())
    val scannedStacks = mutableScannedStacks.asStateFlow()

    @Synchronized
    fun update(stack: Stack, packages: Map<String, String>) {
        byStack[stack] = packages.toMap()
        mutablePackages.value = byStack.values.flatMap { it.keys }.toSet()
        mutableScannedStacks.value = byStack.keys.toSet()
    }

    @Synchronized
    internal fun resetForTest() {
        byStack.clear()
        lastNotifiedPackages = emptySet()
        lastNotifiedAnime = null
        mutablePackages.value = emptySet()
        mutableScannedStacks.value = emptySet()
    }

    internal fun badgeCount(
        livePackages: Set<String>,
        scanned: Set<Stack>,
        persistedAnimeCount: Int,
        persistedMangaCount: Int,
    ): Int {
        if (Stack.ANIME in scanned && Stack.MANGA in scanned) {
            return livePackages.size
        }
        val fallbackAnime = if (Stack.ANIME in scanned) 0 else persistedAnimeCount.coerceAtLeast(0)
        val fallbackManga = if (Stack.MANGA in scanned) 0 else persistedMangaCount.coerceAtLeast(0)
        return livePackages.size + fallbackAnime + fallbackManga
    }

    @Synchronized
    internal fun computeNotificationPlan(): NotificationPlan? {
        val packages = mutablePackages.value
        if (packages.isEmpty()) {
            if (lastNotifiedPackages.isEmpty()) return null
            lastNotifiedPackages = emptySet()
            lastNotifiedAnime = null
            return NotificationPlan(emptyList(), anime = false)
        }
        val animeUpdates = byStack[Stack.ANIME].orEmpty()
        val mangaUpdates = byStack[Stack.MANGA].orEmpty()
        val anime = when {
            animeUpdates.isNotEmpty() && mangaUpdates.isEmpty() -> true
            mangaUpdates.isNotEmpty() && animeUpdates.isEmpty() -> false
            else -> animeUpdates.size >= mangaUpdates.size
        }
        if (packages == lastNotifiedPackages && anime == lastNotifiedAnime) return null
        lastNotifiedPackages = packages
        lastNotifiedAnime = anime
        val names = byStack.values.flatMap { it.entries }.associate { it.key to it.value }.values.toList()
        return NotificationPlan(names, anime)
    }

    @Synchronized
    fun notifyIfChanged(context: Context) {
        val plan = computeNotificationPlan() ?: return
        val notifier = ExtensionUpdateNotifier(context)
        if (plan.names.isEmpty()) {
            notifier.dismiss()
        } else {
            notifier.promptUpdates(
                plan.names,
                anime = plan.anime,
            )
        }
    }
}
