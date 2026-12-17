package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import java.util.concurrent.atomic.AtomicBoolean

internal object PlayerNativeLaunchSelection {
    data class Identity(val titleId: Long, val sourceId: Long, val url: String)
    data class RestoredOrigin(val privateOrigin: Boolean?, val ambiguous: Boolean)

    fun restoreOrigin(hasState: Boolean, privateOrigin: Boolean?, replacedIntent: Boolean): RestoredOrigin =
        if (replacedIntent) {
            RestoredOrigin(null, false)
        } else {
            RestoredOrigin(privateOrigin, hasState && privateOrigin == null)
        }

    class Selection internal constructor(
        val identity: Identity?,
        val isPrivate: Boolean,
        private val providerGeneration: Long,
        private val privacyStillMatches: () -> Boolean = { true },
    ) {
        private val closed = AtomicBoolean()
        val isCurrent: Boolean
            get() {
                val changing = ContentPrivacyBoundary.isChanging
                if (providerGeneration != ContentSessions.providerGeneration ||
                    (!changing && !privacyStillMatches())
                ) {
                    closed.set(true)
                }
                return !closed.get() && !changing
            }

        fun matches(titleId: Long, sourceId: Long, url: String): Boolean =
            isCurrent && (identity == null || identity == Identity(titleId, sourceId, url))
    }

    suspend fun resolve(
        temporary: Boolean,
        titleId: Long,
        retainedPrivate: Boolean?,
        readIdentity: suspend (Long) -> Identity?,
        isPrivate: (Long) -> Boolean,
    ): Selection? = resolve(temporary, titleId, retainedPrivate, readIdentity, isPrivate, false)

    suspend fun resolve(
        temporary: Boolean,
        titleId: Long,
        retainedPrivate: Boolean?,
        readIdentity: suspend (Long) -> Identity?,
        isPrivate: (Long) -> Boolean,
        ambiguousRestoredState: Boolean,
    ): Selection? {
        if (ambiguousRestoredState && !temporary) return null
        val provider = ContentSessions.providerGeneration
        val privacy = ContentPrivacyBoundary.generation
        fun current() = provider == ContentSessions.providerGeneration &&
            privacy == ContentPrivacyBoundary.generation &&
            !ContentPrivacyBoundary.isChanging
        if (!current()) return null
        if (temporary) return Selection(null, true, provider)
        if (titleId < 0) return null
        val identity = readIdentity(titleId) ?: return null
        if (identity.titleId != titleId || !current()) return null
        val privateMode = retainedPrivate == true || isPrivate(identity.sourceId)
        if (!current() || readIdentity(titleId) != identity || !current()) return null
        return Selection(identity, privateMode, provider) {
            if (retainedPrivate == true) {
                true
            } else {
                isPrivate(identity.sourceId) == privateMode
            }
        }
    }
}
