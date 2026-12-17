package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.ContentSyncProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PlayerNativePrivacyTest {
    @AfterEach
    fun detach() {
        ContentSessions.provider = null
    }

    @Test
    fun `a private extension must not make another resolved public source lose customization`() = runBlocking<Unit> {
        val queried = mutableListOf<Long>()
        val selected = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 42, null, { identity.copy(sourceId = 22) }) { source ->
                queried += source
                source == 11L
            },
        )
        selected.isPrivate shouldBe false
        selected.isCurrent shouldBe true
        queried.all { it == 22L } shouldBe true
        val context = MpvPlaybackContexts.begin(selected.isPrivate) { selected.isCurrent }
        try {
            var customizations = 0
            context.customize { customizations++ } shouldBe true
            customizations shouldBe 1
        } finally {
            context.close()
        }
    }

    @ParameterizedTest
    @CsvSource("false,true", "true,false", "true,true")
    fun `global or selected source privacy prevents public native configuration`(
        globalPrivate: Boolean,
        selectedSourcePrivate: Boolean,
    ) = runBlocking<Unit> {
        val selected = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 42, null, { identity }) { source ->
                globalPrivate || selectedSourcePrivate && source == identity.sourceId
            },
        )
        selected.isPrivate shouldBe true
        var publicFiles = 0
        val options = mutableMapOf<String, String>()
        TemporaryMpvConfiguration.configure(selected.isPrivate, { publicFiles++ }) { key, value ->
            options[key] = value
        }
        publicFiles shouldBe 0
        options["config"] shouldBe "no"
        options["load-scripts"] shouldBe "no"
        options["scripts"] shouldBe ""
        options["resume-playback"] shouldBe "no"
        options["watch-later-directory"] shouldBe "/dev/null"
        options["screenshot-directory"] shouldBe "/dev/null"
    }

    @Test
    fun `temporary launch remains private without reading persistent title or source policy`() = runBlocking<Unit> {
        val selected = requireNotNull(
            PlayerNativeLaunchSelection.resolve(
                true,
                -1,
                false,
                { error("Temporary identity is RAM only") },
                { error("Temporary launch must not depend on public source policy") },
            ),
        )
        selected.isPrivate shouldBe true
        selected.isCurrent shouldBe true
        val ambiguousTemporary = requireNotNull(
            PlayerNativeLaunchSelection.resolve(
                true,
                -1,
                null,
                { error("Temporary restore must not read a persistent identity") },
                { error("Temporary restore must remain private independently of source policy") },
                ambiguousRestoredState = true,
            ),
        )
        ambiguousTemporary.isPrivate shouldBe true
    }

    @Test
    fun `unknown restored origin cannot initialize public playback before legacy private state is understood`() =
        runBlocking<Unit> {
            PlayerNativeLaunchSelection.resolve(
                false,
                42,
                null,
                { error("Ambiguous restore must stop before reading catalog") },
                { error("Ambiguous restore must not fall back to current public policy") },
                ambiguousRestoredState = true,
            ) shouldBe null
        }

    @Test
    fun `retained private origin cannot downgrade and current privacy cannot be overridden by retained public flag`() =
        runBlocking<Unit> {
            val retainedPrivate = requireNotNull(
                PlayerNativeLaunchSelection.resolve(false, 42, true, { identity }) { false },
            )
            retainedPrivate.isPrivate shouldBe true
            val privacyUpgrade = requireNotNull(
                PlayerNativeLaunchSelection.resolve(false, 42, false, { identity }) { true },
            )
            privacyUpgrade.isPrivate shouldBe true
        }

    @Test
    fun `provider ABA during a suspended title read cannot bootstrap native playback`() = runBlocking<Unit> {
        val provider = ContentSyncProvider { _, _, _ -> null }
        ContentSessions.provider = provider
        val read = CompletableDeferred<PlayerNativeLaunchSelection.Identity?>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            PlayerNativeLaunchSelection.resolve(false, 42, null, { read.await() }) { false }
        }
        ContentSessions.provider = null
        ContentSessions.provider = provider
        read.complete(identity)
        pending.await() shouldBe null
    }

    @Test
    fun `cancelled bootstrap cannot initialize native playback when its pending database read completes`() =
        runBlocking<Unit> {
            val read = CompletableDeferred<PlayerNativeLaunchSelection.Identity?>()
            var nativeInitializations = 0
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                val selected = PlayerNativeLaunchSelection.resolve(false, 42, null, { read.await() }) { false }
                if (selected?.isCurrent == true) nativeInitializations++
            }
            pending.cancel()
            read.complete(identity)
            pending.join()
            pending.isCancelled shouldBe true
            nativeInitializations shouldBe 0
        }

    @Test
    fun `privacy ABA during a suspended title read cannot bootstrap public playback`() = runBlocking<Unit> {
        val read = CompletableDeferred<PlayerNativeLaunchSelection.Identity?>()
        var privateFlag = false
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            PlayerNativeLaunchSelection.resolve(false, 42, null, { read.await() }) { privateFlag }
        }
        ContentPrivacyBoundary.change { privateFlag = true }
        ContentPrivacyBoundary.change { privateFlag = false }
        read.complete(identity)
        pending.await() shouldBe null
    }

    @Test
    fun `identity recheck rejects a missing or different title source or url`() = runBlocking<Unit> {
        for (replacement in listOf(
            null,
            identity.copy(titleId = 43),
            identity.copy(sourceId = 22),
            identity.copy(url = "/replacement"),
        )) {
            var reads = 0
            PlayerNativeLaunchSelection.resolve(false, 42, null, {
                if (reads++ == 0) identity else replacement
            }) { false } shouldBe null
        }
    }

    @Test
    fun `observed source policy upgrade permanently expires both selection and native callbacks`() = runBlocking<Unit> {
        var privateFlag = false
        val selected = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 42, null, { identity }) { privateFlag },
        )
        val context = MpvPlaybackContexts.begin(selected.isPrivate) { selected.isCurrent }
        try {
            privateFlag = true
            selected.isCurrent shouldBe false
            context.customize { error("Expired source must not configure native playback") } shouldBe false
            context.loadFile(
                { error("Expired source must not evaluate native options") },
                { error("Expired source must not load a media path") },
            ) shouldBe false
            privateFlag = false
            selected.isCurrent shouldBe false
            context.permitsCustomization shouldBe false
        } finally {
            context.close()
        }
    }

    @Test
    fun `old public callbacks cannot configure or load a private replacement`() = runBlocking<Unit> {
        val publicSelection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 42, null, { identity }) { false },
        )
        val previous = MpvPlaybackContexts.begin(publicSelection.isPrivate) { publicSelection.isCurrent }
        val privateSelection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 42, null, { identity }) { true },
        )
        val replacement = MpvPlaybackContexts.begin(privateSelection.isPrivate) { privateSelection.isCurrent }
        try {
            previous.customize { error("Old activity must not configure replacement") } shouldBe false
            previous.loadFile(
                { error("Old activity must not evaluate options") },
                { error("Old activity must not load replacement content") },
            ) shouldBe false
            var extraOptions: String? = null
            replacement.loadFile(
                { error("Private replacement must not evaluate public options") },
                { extraOptions = it },
            ) shouldBe true
            extraOptions shouldBe ""
        } finally {
            previous.close()
            replacement.close()
        }
    }

    @Test
    fun `a selected title cannot authorize metadata for a different title source or url`() = runBlocking<Unit> {
        val selected = requireNotNull(PlayerNativeLaunchSelection.resolve(false, 42, null, { identity }) { false })
        selected.matches(42, 11, "/original") shouldBe true
        selected.matches(43, 11, "/original") shouldBe false
        selected.matches(42, 22, "/original") shouldBe false
        selected.matches(42, 11, "/replacement") shouldBe false
    }

    private val identity = PlayerNativeLaunchSelection.Identity(42, 11, "/original")
}
