package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import eu.kanade.domain.sync.LibrarySyncConnection
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LatteSyncAccountForbiddenTest {
    @TempDir
    lateinit var tempDir: File

    private class MemoryCredentialStore(initial: JsonObject?) : LatteCredentialPersistence {
        var current: JsonObject? = initial
        override fun read(): JsonObject? = current
        override fun write(value: JsonObject) {
            current = value
        }
    }

    private fun createAccount(store: MemoryCredentialStore): LatteSyncAccount {
        val context = mockk<Context>(relaxed = true)
        every { context.noBackupFilesDir } returns tempDir
        every { context.cacheDir } returns tempDir
        every { context.packageName } returns "xyz.b1ack0u7.aniyomi.mi.dev"
        val config = LatteSyncConfiguration(
            origin = "https://127.0.0.1:18443",
            issuer = "https://cognito-idp.localhost:18444/local-f0",
            clientId = "localf0client000000000001",
            loginOrigin = "https://127.0.0.1:18444/",
            scopes = setOf("latte-local-sync/sync.read", "latte-local-sync/sync.write", "openid"),
        )
        return LatteSyncAccount(context, config, store)
    }

    @Test
    fun `isolated forbidden failure preserves active connection and saved session while invalidate marks expired`() {
        val store = MemoryCredentialStore(
            buildJsonObject {
                put("installationId", "inst-red07")
                put("accessToken", "access-token-fixture")
                put("refreshToken", "refresh-token-fixture")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                put("bound", true)
            },
        )
        val account = createAccount(store)
        val activeConnection = mockk<LibrarySyncConnection>(relaxed = true)

        @Suppress("UNCHECKED_CAST")
        val connField = LatteSyncAccount::class.java.getDeclaredField("mutableConnection").apply { isAccessible = true }
        val genField = LatteSyncAccount::class.java.getDeclaredField("generation").apply { isAccessible = true }
        (connField.get(account) as MutableStateFlow<LibrarySyncConnection?>).value = activeConnection
        val generationBefore = genField.getLong(account)

        account.reportFailure("forbidden")

        account.status.value shouldBe "forbidden"
        account.connection.value shouldBe activeConnection
        genField.getLong(account) shouldBe generationBefore
        account.hasResumableSession shouldBe true
        store.current?.get("refreshToken")?.toString() shouldBe "\"refresh-token-fixture\""

        account.invalidate()

        account.status.value shouldBe "unauthenticated"
        account.connection.value.shouldBeNull()
        genField.getLong(account) shouldBe generationBefore + 1
        account.hasResumableSession shouldBe false
        store.current?.get("refreshToken").shouldBeNull()
        store.current?.get("accessToken").shouldBeNull()
        store.current?.get("sessionExpired")?.toString() shouldBe "true"
    }

    @Test
    fun `remote revocation codes invalidate tokens clear connection and block auto-reconnect`() = runBlocking<Unit> {
        for (code in listOf("installation-revoked", "session-revoked", "writer-revoked")) {
            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-revoked")
                    put("accessToken", "access-live")
                    put("refreshToken", "refresh-live")
                    put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                    put("bound", true)
                },
            )
            val account = createAccount(store)
            val genField = LatteSyncAccount::class.java.getDeclaredField("generation").apply { isAccessible = true }
            val expectedGen = genField.getLong(account)
            val ownerCurrent = { genField.getLong(account) == expectedGen }
            val activeConnection = mockk<LibrarySyncConnection>(relaxed = true) {
                every { isCurrent() } answers { ownerCurrent() }
            }

            @Suppress("UNCHECKED_CAST")
            val connField = LatteSyncAccount::class.java.getDeclaredField("mutableConnection").apply {
                isAccessible = true
            }
            (connField.get(account) as MutableStateFlow<LibrarySyncConnection?>).value = activeConnection

            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .message("Forbidden")
                    .code(403)
                    .body("""{"code":"$code"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            try {
                val transport = LatteSyncTransport(account.config.origin, account, ownerCurrent, client)
                val failure = runCatching { transport.execute("/v3/session") }.exceptionOrNull() as LatteSyncFailure
                failure.code shouldBe code
                failure.retryable shouldBe false
                account.connection.value.shouldBeNull()
                ownerCurrent() shouldBe false
                account.status.value shouldBe "unauthenticated"
                account.hasResumableSession shouldBe false
                account.canAutomaticallyReconnect shouldBe false
                store.current?.get("accessToken").shouldBeNull()
                store.current?.get("refreshToken").shouldBeNull()
                store.current?.get("sessionExpired")?.toString() shouldBe "true"
            } finally {
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun `direct reportFailure with revocation codes invalidates saved session`() {
        for (code in listOf("installation-revoked", "session-revoked", "writer-revoked")) {
            val store = MemoryCredentialStore(
                buildJsonObject {
                    put("installationId", "inst-direct")
                    put("accessToken", "access-live")
                    put("refreshToken", "refresh-live")
                    put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
                },
            )
            val account = createAccount(store)
            account.reportFailure(code)
            account.status.value shouldBe "unauthenticated"
            account.connection.value.shouldBeNull()
            account.hasResumableSession shouldBe false
            account.canAutomaticallyReconnect shouldBe false
            store.current?.get("refreshToken").shouldBeNull()
        }
    }
}
