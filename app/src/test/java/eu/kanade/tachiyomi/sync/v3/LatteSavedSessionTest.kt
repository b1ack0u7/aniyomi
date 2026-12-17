package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test

class LatteSavedSessionTest {
    @Test
    fun `offline retry preserves a lost binding response intent and its exact request id`() {
        val fence = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "generation")
        }
        val pending = LatteBindingIntents.select(null, fence, "installation", "enroll", 0) { "original-intent" }
        val saved = buildJsonObject {
            put("refreshToken", "fixture-not-a-token")
            put("bindingIntent", pending)
        }
        LatteSavedSession.canResume(saved, 100) shouldBe true
        LatteSavedSession.needsBindingRetry(saved) shouldBe true
        val retried = LatteBindingIntents.select(pending, fence, "installation", "reconnect", 1) {
            error("Saved binding retry must reuse its original intent")
        }
        retried shouldBe pending
        saved["bindingIntent"] shouldBe pending
    }

    @Test
    fun `new login interrupted before creating a bind request still resumes binding`() {
        val saved = buildJsonObject {
            put("refreshToken", "saved-new-family")
            put("bound", true)
            put("oauthBindPending", true)
        }
        LatteSavedSession.canResume(saved, 100) shouldBe true
        LatteSavedSession.needsBindingRetry(saved) shouldBe true
    }

    @Test
    fun `legacy login without a completed enrollment still resumes binding`() {
        val saved = buildJsonObject { put("refreshToken", "legacy-new-family") }
        LatteSavedSession.canResume(saved, 100) shouldBe true
        LatteSavedSession.needsBindingRetry(saved) shouldBe true
    }

    @Test
    fun `bound offline session retries without inventing another installation bind`() {
        val saved = buildJsonObject {
            put("refreshToken", "fixture-not-a-token")
            put("bound", true)
        }
        LatteSavedSession.canResume(saved, 100) shouldBe true
        LatteSavedSession.needsBindingRetry(saved) shouldBe false
    }

    @Test
    fun `saved account cannot race an active new OAuth owner challenge`() {
        val saved = buildJsonObject {
            put("refreshToken", "old-owner-fixture")
            put("state", "new-owner-challenge")
            put("attemptExpiresAt", 200)
        }
        LatteSavedSession.canResume(saved, 100) shouldBe false
        LatteSavedSession.canResume(saved, 200) shouldBe false
        LatteSavedSession.canResume(saved, 201) shouldBe true
    }

    @Test
    fun `access token alone and disconnected records cannot offer saved retry`() {
        LatteSavedSession.canResume(buildJsonObject { put("accessToken", "expired-fixture") }, 100) shouldBe false
        LatteSavedSession.canResume(buildJsonObject { put("refreshToken", " ") }, 100) shouldBe false
        LatteSavedSession.canResume(buildJsonObject {}, 100) shouldBe false
    }

    @Test
    fun `refresh only session renews even when its previous expiry is still in the future`() {
        val saved = buildJsonObject {
            put("refreshToken", "saved-fixture")
            put("expiresAt", 1_000)
        }
        LatteSavedSession.canResume(saved, 100) shouldBe true
        LatteSavedSession.needsAccessTokenRefresh(saved, refresh = false, nowSeconds = 100) shouldBe true
        val withAccess = buildJsonObject {
            saved.forEach { (key, value) -> put(key, value) }
            put("accessToken", "current-fixture")
        }
        LatteSavedSession.needsAccessTokenRefresh(withAccess, refresh = false, nowSeconds = 100) shouldBe false
        LatteSavedSession.needsAccessTokenRefresh(withAccess, refresh = true, nowSeconds = 100) shouldBe true
    }
}
