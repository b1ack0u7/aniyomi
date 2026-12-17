package eu.kanade.tachiyomi.ui.player

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PlayerNativeLaunchSelectionTest {
    @ParameterizedTest
    @CsvSource(
        "true,public.pkg,true",
        "false,private.pkg,true",
        "false,public.pkg,false",
    )
    fun `actual source policy selects native mode before custom files are read`(
        global: Boolean,
        sourcePackage: String,
        expectedPrivate: Boolean,
    ) = runBlocking<Unit> {
        val base = mockk<BasePreferences>()
        val sources = mockk<SourcePreferences>()
        val extensions = mockk<AnimeExtensionManager>()
        every { base.incognitoMode().get() } returns global
        every { sources.incognitoAnimeExtensions().get() } returns setOf("private.pkg")
        every { extensions.getExtensionPackage(9) } returns sourcePackage
        val privacy = GetAnimeIncognitoState(base, sources, extensions)
        val selection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 7, null, { identity }, privacy::await),
        )
        selection.isPrivate shouldBe expectedPrivate
        var customFiles = 0
        val options = mutableMapOf<String, String>()
        TemporaryMpvConfiguration.configure(selection.isPrivate, { customFiles++ }) { key, value ->
            options[key] = value
        }
        customFiles shouldBe if (expectedPrivate) 0 else 1
        if (expectedPrivate) {
            options["load-scripts"] shouldBe "no"
            options["save-position-on-quit"] shouldBe "no"
            options["icc-cache-dir"] shouldBe "/dev/null"
        } else {
            options shouldBe emptyMap()
        }
    }

    @Test
    fun `temporary empty intent selects private native mode without querying catalog`() = runBlocking<Unit> {
        val selection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(true, -1, null, { error("Temporary RAM intent has no ID") }) {
                error("No source is needed before RAM request validation")
            },
        )
        selection.isPrivate shouldBe true
        selection.identity shouldBe null
    }

    @Test
    fun `configuration restoration keeps private native origin after flags change`() = runBlocking<Unit> {
        val selection = requireNotNull(PlayerNativeLaunchSelection.resolve(false, 7, true, { identity }) { false })
        selection.isPrivate shouldBe true
        selection.matches(7, 9, "/original") shouldBe true
        selection.matches(7, 10, "/original") shouldBe false
    }

    @Test
    fun `public retained origin upgrades to private native mode when source becomes private`() = runBlocking<Unit> {
        val selection = requireNotNull(PlayerNativeLaunchSelection.resolve(false, 7, false, { identity }) { true })
        selection.isPrivate shouldBe true
    }

    @Test
    fun `changed catalog identity prevents native initialization`() = runBlocking<Unit> {
        var reads = 0
        PlayerNativeLaunchSelection.resolve(false, 7, null, {
            if (reads++ == 0) identity else identity.copy(sourceId = 10)
        }) { false } shouldBe null
    }

    @Test
    fun `provider ABA during suspended resolution prevents native selection`() = runBlocking<Unit> {
        val resume = CompletableDeferred<Unit>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            PlayerNativeLaunchSelection.resolve(false, 7, null, {
                resume.await()
                identity
            }) { false }
        }
        val provider = ContentSessions.provider
        ContentSessions.provider = null
        ContentSessions.provider = provider
        resume.complete(Unit)
        pending.await() shouldBe null
    }

    @Test
    fun `unrelated privacy boundary bumps preserve selection while effective privacy flips invalidate permanently`() =
        runBlocking<Unit> {
            var privateSource = false
            val selection = requireNotNull(
                PlayerNativeLaunchSelection.resolve(false, 7, null, { identity }) { privateSource },
            )
            // Cross-stack sync or unrelated boundary bump does not close when effective policy is unchanged.
            ContentPrivacyBoundary.invalidate()
            ContentPrivacyBoundary.invalidate()
            selection.isCurrent shouldBe true
            selection.matches(7, 9, "/original") shouldBe true

            // Effective flip for this source invalidates permanently even if flipped back.
            privateSource = true
            selection.isCurrent shouldBe false
            selection.matches(7, 9, "/original") shouldBe false
            privateSource = false
            selection.isCurrent shouldBe false
        }

    @Test
    fun `private selection stays current on unrelated boundary bumps and invalidates on true to false flip`() =
        runBlocking<Unit> {
            var privateSource = true
            val selection = requireNotNull(
                PlayerNativeLaunchSelection.resolve(false, 7, null, { identity }) { privateSource },
            )
            ContentPrivacyBoundary.invalidate()
            selection.isCurrent shouldBe true

            privateSource = false
            selection.isCurrent shouldBe false
            selection.matches(7, 9, "/original") shouldBe false
        }

    @Test
    fun `extension privacy resolution changing after selection blocks queued native callbacks`() = runBlocking<Unit> {
        var privateSource = false
        val selection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(false, 7, null, { identity }) { privateSource },
        )
        val context = MpvPlaybackContexts.begin(selection.isPrivate) { selection.isCurrent }
        context.customize {} shouldBe true
        privateSource = true
        selection.isCurrent shouldBe false
        context.loadFile({ error("Stale native options") }) { error("Stale native load") } shouldBe false
        privateSource = false
        selection.isCurrent shouldBe false
        selection.matches(7, 9, "/original") shouldBe false
        context.customize { error("Invalidated context cannot revive") } shouldBe false
    }

    @Test
    fun `legacy restored state without native privacy marker rejects before catalog or policy`() = runBlocking<Unit> {
        PlayerNativeLaunchSelection.resolve(
            temporary = false,
            titleId = 7,
            retainedPrivate = null,
            readIdentity = { error("Unknown restored origin must not read catalog") },
            isPrivate = { error("Current flags cannot promote unknown historical origin") },
            ambiguousRestoredState = true,
        ) shouldBe null
    }

    @Test
    fun `explicit temporary restoration remains private even without ordinary native marker`() = runBlocking<Unit> {
        val selection = requireNotNull(
            PlayerNativeLaunchSelection.resolve(
                temporary = true,
                titleId = -1,
                retainedPrivate = null,
                readIdentity = { error("Temporary identity must remain in RAM") },
                isPrivate = { false },
                ambiguousRestoredState = true,
            ),
        )
        selection.isPrivate shouldBe true
    }

    @Test
    fun `replacement marker treats framework state as fresh and still applies current source privacy`() =
        runBlocking<Unit> {
            val origin = PlayerNativeLaunchSelection.restoreOrigin(true, true, true)
            origin.privateOrigin shouldBe null
            origin.ambiguous shouldBe false
            val public = requireNotNull(
                PlayerNativeLaunchSelection.resolve(
                    false,
                    7,
                    origin.privateOrigin,
                    { identity },
                    { false },
                    origin.ambiguous,
                ),
            )
            public.isPrivate shouldBe false
            val privateSelection = requireNotNull(
                PlayerNativeLaunchSelection.resolve(
                    false,
                    7,
                    origin.privateOrigin,
                    { identity },
                    { true },
                    origin.ambiguous,
                ),
            )
            privateSelection.isPrivate shouldBe true
        }

    @Test
    fun `unmarked framework state stays unknown and modern private restoration stays private`() {
        PlayerNativeLaunchSelection.restoreOrigin(true, null, false) shouldBe
            PlayerNativeLaunchSelection.RestoredOrigin(null, true)
        PlayerNativeLaunchSelection.restoreOrigin(true, true, false) shouldBe
            PlayerNativeLaunchSelection.RestoredOrigin(true, false)
        PlayerNativeLaunchSelection.restoreOrigin(true, false, false) shouldBe
            PlayerNativeLaunchSelection.RestoredOrigin(false, false)
        PlayerNativeLaunchSelection.restoreOrigin(false, null, false) shouldBe
            PlayerNativeLaunchSelection.RestoredOrigin(null, false)
    }

    private val identity = PlayerNativeLaunchSelection.Identity(7, 9, "/original")
}
