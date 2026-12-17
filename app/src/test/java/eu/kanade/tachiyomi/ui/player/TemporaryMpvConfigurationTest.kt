package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class TemporaryMpvConfigurationTest {
    @AfterEach
    fun invalidateContexts() {
        MpvPlaybackContexts.begin(true).close()
        ContentSessions.provider = null
    }

    @Test
    fun `public playback still reads its custom files without installing temporary overrides`() {
        var publicReads = 0
        val options = mutableMapOf<String, String>()
        TemporaryMpvConfiguration.configure(false, { publicReads++ }) { name, value -> options[name] = value }

        publicReads shouldBe 1
        options shouldBe emptyMap()
    }

    @Test
    fun `temporary playback never evaluates custom files and blocks persistent native sinks`() {
        val options = mutableMapOf<String, String>()
        TemporaryMpvConfiguration.configure(true, {
            error("User script would persist a private canary")
        }) { name, value ->
            options[name] = value
        }

        options["config"] shouldBe "no"
        options["load-scripts"] shouldBe "no"
        options["scripts"] shouldBe ""
        options["input-conf"] shouldBe "/dev/null"
        options["save-position-on-quit"] shouldBe "no"
        options["resume-playback"] shouldBe "no"
        options["log-file"] shouldBe ""
        options["msg-level"] shouldBe "all=no"
        listOf("watch-later-directory", "screenshot-directory", "gpu-shader-cache-dir", "icc-cache-dir").forEach {
            options[it] shouldBe "/dev/null"
        }
    }

    @Test
    fun `a private native instance rejects customization from itself and its public predecessor`() {
        var writes = 0
        val public = MpvPlaybackContexts.begin(false)
        public.customize { writes++ } shouldBe true
        val private = MpvPlaybackContexts.begin(true)

        public.customize { writes++ } shouldBe false
        private.customize { writes++ } shouldBe false
        private.isCurrent shouldBe true
        writes shouldBe 1
    }

    @Test
    fun `closing an old native instance cannot invalidate its newer public replacement`() {
        val old = MpvPlaybackContexts.begin(false)
        val replacement = MpvPlaybackContexts.begin(false)
        old.close()

        old.permitsCustomization shouldBe false
        replacement.permitsCustomization shouldBe true
        replacement.close()
        replacement.isCurrent shouldBe false
        replacement.customize { error("Closed native context") } shouldBe false
    }

    @Test
    fun `a customization callback suspended before replacement cannot load a script into private playback`() =
        runBlocking<Unit> {
            val old = MpvPlaybackContexts.begin(false)
            val resume = CompletableDeferred<Unit>()
            var loads = 0
            val callback = async(start = CoroutineStart.UNDISPATCHED) {
                resume.await()
                old.customize { loads++ }
            }
            MpvPlaybackContexts.begin(true)
            resume.complete(Unit)

            callback.await() shouldBe false
            loads shouldBe 0
        }

    @Test
    fun `provider ABA and effective origin privacy flip permanently invalidate native customization tokens`() {
        val provider = MpvPlaybackContexts.begin(false)
        ContentSessions.provider = null
        ContentSessions.provider = null
        provider.customize { error("Provider ABA") } shouldBe false

        var originAllowed = true
        val privacy = MpvPlaybackContexts.begin(false) { originAllowed }
        // Unrelated boundary bump (e.g. cross-stack sync) does not invalidate when origin stays allowed.
        ContentPrivacyBoundary.invalidate()
        var customizations = 0
        privacy.customize { customizations++ } shouldBe true
        customizations shouldBe 1

        // Effective origin invalidation permanently closes the token even if flipped back.
        originAllowed = false
        privacy.customize { error("Effective privacy flip") } shouldBe false
        originAllowed = true
        privacy.customize { error("Invalidated context cannot revive") } shouldBe false
    }

    @Test
    fun `temporary file loading omits every extra option without evaluating it`() {
        val context = MpvPlaybackContexts.begin(true)
        var reads = 0
        val nativeLoads = mutableListOf<String>()

        context.loadFile(
            options = {
                reads++
                "options/log-file=private.log,watch-later-directory=private,resume-playback=yes,unknown-option=value"
            },
            load = nativeLoads::add,
        ) shouldBe true

        reads shouldBe 0
        nativeLoads shouldBe listOf("")
    }

    @Test
    fun `public file loading forwards custom native options unchanged`() {
        val context = MpvPlaybackContexts.begin(false)
        val options = "log-file=public.log,options/log-file=alias.log,save-position-on-quit=yes,unknown-option=value"
        val nativeLoads = mutableListOf<String>()

        context.loadFile({ options }, nativeLoads::add) shouldBe true

        nativeLoads shouldBe listOf(options)
    }

    @Test
    fun `a delayed public file load cannot read options or replace the private native file`() = runBlocking<Unit> {
        val old = MpvPlaybackContexts.begin(false)
        val resume = CompletableDeferred<Unit>()
        var reads = 0
        var loads = 0
        val callback = async(start = CoroutineStart.UNDISPATCHED) {
            resume.await()
            old.loadFile(
                options = {
                    reads++
                    "log-file=private-canary.log"
                },
                load = { loads++ },
            )
        }
        MpvPlaybackContexts.begin(true)
        resume.complete(Unit)

        callback.await() shouldBe false
        reads shouldBe 0
        loads shouldBe 0
    }

    @Test
    fun `closed and invalidated native instances reject file loading before reading custom options`() {
        val closed = MpvPlaybackContexts.begin(false)
        closed.close()
        closed.loadFile({ error("Read closed options") }, { error("Loaded closed file") }) shouldBe false
        var originAllowed = true
        val privacy = MpvPlaybackContexts.begin(false) { originAllowed }
        originAllowed = false
        privacy.loadFile({ error("Read private options") }, { error("Loaded stale file") }) shouldBe false
    }
}
