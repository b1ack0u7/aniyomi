package eu.kanade.domain.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

object NotificationNavigation {
    const val OPEN_ITEM = "notification.open-item"
    const val OPEN_TITLE = "notification.open-title"
    val actions = setOf(OPEN_ITEM, OPEN_TITLE)

    fun handoff(
        origin: PublicNotificationActions.Origin,
        isAlive: () -> Boolean,
        open: () -> Boolean,
    ): Boolean {
        val selection = origin.selection ?: return false
        fun current() = origin.isCurrent && origin.context?.current(selection) == true
        if (!isAlive() || !current()) return false
        val physicalCurrent = runBlocking(Dispatchers.IO) {
            NotificationContentRows.dispatchCurrent(origin.stack, selection.identities, ::current)
        }
        if (!physicalCurrent || !isAlive() || !current()) return false
        return open()
    }

    suspend fun dispatch(
        token: String?,
        action: String?,
        open: suspend (PublicNotificationActions.Origin) -> Boolean,
    ): Boolean {
        if (action !in actions) return false
        val origin = NotificationMutationOrigins.actions.takeNavigation(token, requireNotNull(action)) ?: return false
        try {
            val identity = origin.selection?.identities?.singleOrNull() ?: return false
            if (action == OPEN_ITEM && identity.itemId == -1L || action == OPEN_TITLE && identity.itemId != -1L) {
                return false
            }
            if (!origin.validate()) return false
            return open(origin)
        } finally {
            origin.close()
        }
    }
}
