package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Private playback must not inherit scripts or config that can persist a media path or position. */
internal object TemporaryMpvConfiguration {
    fun configure(
        temporary: Boolean,
        configurePublicFiles: () -> Unit,
        option: (String, String) -> Unit,
    ) {
        if (!temporary) {
            configurePublicFiles()
            return
        }
        mapOf(
            "config" to "no",
            "input-conf" to "/dev/null",
            "load-scripts" to "no",
            "scripts" to "",
            "save-position-on-quit" to "no",
            "resume-playback" to "no",
            "watch-later-directory" to "/dev/null",
            "write-filename-in-watch-later-config" to "no",
            "log-file" to "",
            "msg-level" to "all=no",
            "gpu-shader-cache-dir" to "/dev/null",
            "icc-cache-dir" to "/dev/null",
            "screenshot-directory" to "/dev/null",
        ).forEach { (name, value) -> option(name, value) }
    }
}

/** libmpv is process-wide, so a callback from the previous activity must not configure its replacement. */
internal object MpvPlaybackContexts {
    private val generation = AtomicLong()

    @Synchronized
    fun begin(temporary: Boolean, originIsCurrent: () -> Boolean = { true }): Context =
        Context(temporary, generation.incrementAndGet(), originIsCurrent)

    class Context internal constructor(
        private val temporary: Boolean,
        private val version: Long,
        private val originIsCurrent: () -> Boolean,
    ) {
        private val provider = ContentSessions.providerGeneration
        private val closed = AtomicBoolean()
        val isCurrent: Boolean
            get() {
                val changing = ContentPrivacyBoundary.isChanging
                if (generation.get() != version ||
                    ContentSessions.providerGeneration != provider ||
                    (!changing && !originIsCurrent())
                ) {
                    closed.set(true)
                }
                return !closed.get() && !changing
            }
        val permitsCustomization: Boolean get() = !temporary && isCurrent

        fun close() = synchronized(MpvPlaybackContexts) {
            closed.set(true)
            generation.compareAndSet(version, version + 1)
            Unit
        }

        fun customize(block: () -> Unit): Boolean = synchronized(MpvPlaybackContexts) {
            if (!permitsCustomization) return@synchronized false
            block()
            true
        }

        fun loadFile(options: () -> String, load: (String) -> Unit): Boolean = synchronized(MpvPlaybackContexts) {
            if (!isCurrent) return@synchronized false
            var extraOptions = ""
            customize { extraOptions = options() }
            load(extraOptions)
            true
        }
    }
}
