package eu.kanade.test

import cafe.adriel.voyager.core.annotation.InternalVoyagerApi
import cafe.adriel.voyager.core.model.ScreenModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin

@OptIn(InternalVoyagerApi::class)
internal suspend fun disposeAndJoinScreenModels(holderKey: String) {
    val field = ScreenModelStore::class.java.getDeclaredField("dependencies").apply { isAccessible = true }
    val dependencies = field.get(ScreenModelStore) as Map<*, *>
    val jobs = dependencies.entries.filter { (it.key as? String)?.startsWith(holderKey) == true }
        .mapNotNull { (it.value as? Pair<*, *>)?.first as? CoroutineScope }
        .mapNotNull { it.coroutineContext[Job] }
        .distinct()
    ScreenModelStore.onDisposeNavigator(holderKey)
    jobs.forEach { it.cancelAndJoin() }
}
