package eu.kanade.tachiyomi.sync.v3

import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.v3.AuthenticatedServerChannel
import aniyomi.domain.sync.v3.ServerScope
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

internal data class LatteAccessTokenLease(
    val token: String,
    val freshlyMinted: Boolean = false,
)

internal interface LatteAccessTokens {
    suspend fun accessToken(refresh: Boolean): String
    suspend fun accessToken(refreshAfterToken: String?): String = accessToken(refresh = refreshAfterToken != null)
    suspend fun accessTokenLease(refreshAfterToken: String?): LatteAccessTokenLease =
        LatteAccessTokenLease(
            token = accessToken(refreshAfterToken = refreshAfterToken),
            freshlyMinted = refreshAfterToken != null,
        )
    fun invalidate()
    fun invalidateAccessToken() = invalidate()
    fun reportFailure(code: String)
}

internal class LatteSyncFailure(
    val code: String,
    val retryAfterSeconds: Long? = null,
    val retryable: Boolean = false,
    val httpStatus: Int? = null,
) : IOException(code)

internal class LatteSyncTransport(
    origin: String,
    private val tokens: LatteAccessTokens,
    private val current: () -> Boolean,
    client: OkHttpClient = defaultClient(),
) {
    private data class ClientGeneration(
        val generation: Long,
        val standard: OkHttpClient,
        val longPoll: OkHttpClient,
    )

    private val baseClient: OkHttpClient = client
    private val clientLock = Any()

    @Volatile
    private var activeClients: ClientGeneration = ClientGeneration(
        generation = 0L,
        standard = baseClient,
        longPoll = buildLongPollClient(baseClient),
    )
    private var consecutiveTimeouts = 0

    val origin: HttpUrl = origin.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty())
        require(it.encodedPath == "/" && it.query == null && it.fragment == null)
    }
    private fun parseErrorBody(response: Response, rawBody: ByteArray? = null): JsonObject? {
        val text = if (rawBody != null) {
            if (rawBody.size > 65_536) return null
            rawBody.decodeToString()
        } else {
            val source = response.body.source()
            if (source.request(65_537)) return null
            source.readUtf8()
        }
        return runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun handleUnauthorized(response: Response): Nothing {
        val code = parseErrorBody(response)?.let { runCatching { it.string("code") }.getOrNull() }
        if (code in REVOKED_SESSION_CODES) {
            tokens.invalidate()
        } else {
            tokens.invalidateAccessToken()
        }
        throw LatteSyncFailure(code ?: "unauthenticated", httpStatus = response.code)
    }

    private fun serverFailure(response: Response, rawBody: ByteArray? = null): LatteSyncFailure {
        val body = parseErrorBody(response, rawBody)
        val transientStatus = response.code == 408 || response.code == 429 || response.code in 500..599
        val code = runCatching { body?.string("code") }.getOrNull()
            ?: if (transientStatus) "connection-temporarily-unavailable" else "unexpected-response"
        val retryAfter = response.header("Retry-After")?.toLongOrNull()
            ?: runCatching { body?.get("retryAfterSeconds")?.jsonPrimitive?.content?.toLongOrNull() }.getOrNull()
        if (code in REVOKED_SESSION_CODES) {
            tokens.invalidate()
        } else {
            tokens.reportFailure(code)
            if (code == "unauthenticated") {
                tokens.invalidateAccessToken()
            }
        }
        val retryable = if (transientStatus) {
            code !in TERMINAL_ERROR_CODES
        } else {
            code in RETRYABLE_CLIENT_ERROR_CODES
        }
        return LatteSyncFailure(code, retryAfter, retryable = retryable, httpStatus = response.code)
    }

    private fun buildLongPollClient(standard: OkHttpClient): OkHttpClient {
        val readOk = standard.readTimeoutMillis == 0 || standard.readTimeoutMillis >= LONG_POLL_MIN_READ_TIMEOUT_MS
        val callOk = standard.callTimeoutMillis == 0 || standard.callTimeoutMillis >= LONG_POLL_MIN_CALL_TIMEOUT_MS
        return if (readOk && callOk) {
            standard
        } else {
            standard.newBuilder()
                .apply {
                    if (!readOk) readTimeout(LONG_POLL_MIN_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (!callOk) callTimeout(LONG_POLL_MIN_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                .build()
        }
    }

    internal fun currentConnectionPool(): ConnectionPool = activeClients.standard.connectionPool

    internal fun currentLongPollConnectionPool(): ConnectionPool = activeClients.longPoll.connectionPool

    internal fun clientGeneration(): Long = activeClients.generation

    fun resetConnections(cancelLongPoll: Boolean = true) {
        val previous = synchronized(clientLock) {
            rotateClientsLocked()
        }
        dispatchCleanup { cleanupPreviousClients(previous, cancelLongPoll) }
    }

    fun evictIdleConnections() {
        val currentClients = activeClients
        dispatchCleanup {
            currentClients.standard.connectionPool.evictAll()
            if (currentClients.longPoll.connectionPool !== currentClients.standard.connectionPool) {
                currentClients.longPoll.connectionPool.evictAll()
            }
        }
    }

    private fun dispatchCleanup(block: () -> Unit) {
        Dispatchers.IO.dispatch(
            EmptyCoroutineContext,
            Runnable { runCatching(block) },
        )
    }

    private fun rotateClientsLocked(): ClientGeneration {
        val previous = activeClients
        val freshStandard = baseClient.newBuilder()
            .connectionPool(newConnectionPool())
            .build()
        activeClients = ClientGeneration(
            generation = previous.generation + 1L,
            standard = freshStandard,
            longPoll = buildLongPollClient(freshStandard),
        )
        consecutiveTimeouts = 0
        return previous
    }

    private fun cleanupPreviousClients(previous: ClientGeneration, cancelLongPoll: Boolean) {
        if (cancelLongPoll) {
            cancelTaggedCalls(previous.longPoll, LONG_POLL_TAG)
        }
        previous.standard.connectionPool.evictAll()
        if (previous.longPoll.connectionPool !== previous.standard.connectionPool) {
            previous.longPoll.connectionPool.evictAll()
        }
    }

    private fun cancelTaggedCalls(httpClient: OkHttpClient, tag: String) {
        val dispatcher = httpClient.dispatcher
        for (call in dispatcher.queuedCalls()) {
            if (call.request().tag(String::class.java) == tag) call.cancel()
        }
        for (call in dispatcher.runningCalls()) {
            if (call.request().tag(String::class.java) == tag) call.cancel()
        }
    }

    private fun onRequestSucceeded(generation: Long) {
        synchronized(clientLock) {
            if (activeClients.generation == generation) {
                consecutiveTimeouts = 0
            }
        }
    }

    private fun onTimeoutFailure(generation: Long) {
        val previous = synchronized(clientLock) {
            if (activeClients.generation != generation) return
            consecutiveTimeouts++
            if (consecutiveTimeouts < TIMEOUT_ROTATION_THRESHOLD) return
            rotateClientsLocked()
        }
        dispatchCleanup { cleanupPreviousClients(previous, cancelLongPoll = true) }
    }

    private suspend inline fun <T> executeTracked(
        useLongPoll: Boolean = false,
        crossinline block: suspend (OkHttpClient) -> T,
    ): T {
        val snapshot = activeClients
        val httpClient = if (useLongPoll) snapshot.longPoll else snapshot.standard
        return try {
            val value = block(httpClient)
            onRequestSucceeded(snapshot.generation)
            value
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedIOException) {
            if (currentCoroutineContext().isActive && current()) {
                onTimeoutFailure(snapshot.generation)
            }
            throw error
        }
    }

    suspend fun execute(
        path: String,
        body: JsonObject? = null,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
    ): JsonObject = executeWithClient(useLongPoll = false, path = path, body = body, headers = headers, query = query)

    suspend fun executeLongPoll(
        path: String,
        body: JsonObject,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
    ): JsonObject = executeWithClient(
        useLongPoll = true,
        path = path,
        body = body,
        headers = headers,
        query = query,
        tag = LONG_POLL_TAG,
    )

    private suspend fun executeWithClient(
        useLongPoll: Boolean,
        path: String,
        body: JsonObject? = null,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
        tag: String? = null,
    ): JsonObject {
        require(path.startsWith("/v3/") && '?' !in path && '#' !in path)
        val bytes = body?.toString()?.encodeToByteArray()
        require(bytes == null || bytes.size <= 524_288)
        var failedToken: String? = null
        repeat(2) { attempt ->
            check(current()) { "Sync owner changed" }
            val lease = if (attempt == 0) {
                tokens.accessTokenLease(refreshAfterToken = null)
            } else {
                tokens.accessTokenLease(refreshAfterToken = failedToken)
            }
            val token = lease.token
            require(token.isNotEmpty() && token.none { it.isWhitespace() })
            check(current()) { "Sync owner changed" }
            val result = withContext(Dispatchers.IO) {
                val url = origin.newBuilder().encodedPath(path).apply {
                    query.forEach { (name, value) -> addQueryParameter(name, value) }
                }.build()
                val request = Request.Builder().url(url)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .apply { headers.forEach { (key, value) -> header(key, value) } }
                    .apply { if (bytes != null) post(bytes.toRequestBody(JSON_MEDIA)) }
                    .apply { if (tag != null) tag(String::class.java, tag) }
                    .build()
                executeTracked(useLongPoll = useLongPoll) { httpClient ->
                    httpClient.newCall(request).await().use { response ->
                        check(current()) { "Sync owner changed" }
                        if (response.code == 401 && attempt == 0 && !lease.freshlyMinted) {
                            failedToken = token
                            return@executeTracked null
                        }
                        if (response.code == 401) handleUnauthorized(response)
                        if (!response.isSuccessful) throw serverFailure(response)
                        val source = response.body.source()
                        require(!source.request(MAX_RESPONSE + 1)) { "Sync response exceeds limit" }
                        val content = source.readByteArray()
                        Json.parseToJsonElement(content.decodeToString()).jsonObject
                    }
                }
            }
            if (result != null) {
                check(current()) { "Sync owner changed" }
                return result
            }
        }
        tokens.invalidateAccessToken()
        throw LatteSyncFailure("unauthenticated", httpStatus = 401)
    }

    suspend fun documentBytes(path: String, body: JsonObject, limit: Long): ByteArray {
        require(path.startsWith("/v3/") && '?' !in path && '#' !in path)
        val content = body.toString().encodeToByteArray()
        require(content.size <= 524_288)
        var failedToken: String? = null
        repeat(2) { attempt ->
            check(current())
            val lease = if (attempt == 0) {
                tokens.accessTokenLease(refreshAfterToken = null)
            } else {
                tokens.accessTokenLease(refreshAfterToken = failedToken)
            }
            val token = lease.token
            val result = withContext(Dispatchers.IO) {
                check(current())
                val request = Request.Builder().url(origin.newBuilder().encodedPath(path).build())
                    .header("Authorization", "Bearer $token").post(content.toRequestBody(JSON_MEDIA)).build()
                executeTracked { httpClient ->
                    httpClient.newCall(request).await().use { response ->
                        check(current())
                        if (response.code == 401 && attempt == 0 && !lease.freshlyMinted) {
                            failedToken = token
                            return@executeTracked null
                        }
                        if (response.code == 401) handleUnauthorized(response)
                        if (!response.isSuccessful) throw serverFailure(response)
                        val source = response.body.source()
                        require(!source.request(limit + 1)) { "Artifact block exceeds limit" }
                        source.readByteArray()
                    }
                }
            }
            if (result != null) {
                check(current())
                return result
            }
        }
        tokens.invalidateAccessToken()
        throw LatteSyncFailure("unauthenticated", httpStatus = 401)
    }

    suspend fun bytes(
        path: String,
        headers: Map<String, String>,
        limit: Long,
        upload: ByteArray? = null,
    ): ByteArray {
        require(path.startsWith("/v3/") && '?' !in path && '#' !in path)
        var failedToken: String? = null
        repeat(2) { attempt ->
            check(current()) { "Sync owner changed" }
            val lease = if (attempt == 0) {
                tokens.accessTokenLease(refreshAfterToken = null)
            } else {
                tokens.accessTokenLease(refreshAfterToken = failedToken)
            }
            val token = lease.token
            val result = withContext(Dispatchers.IO) {
                check(current()) { "Sync owner changed" }
                val request = Request.Builder().url(origin.newBuilder().encodedPath(path).build())
                    .header("Authorization", "Bearer $token")
                    .apply { headers.forEach { (key, value) -> header(key, value) } }
                    .apply { upload?.let { put(it.toRequestBody("application/octet-stream".toMediaType())) } }
                    .build()
                executeTracked { httpClient ->
                    httpClient.newCall(request).await().use { response ->
                        check(current()) { "Sync owner changed" }
                        if (response.code == 401 && attempt == 0 && !lease.freshlyMinted) {
                            failedToken = token
                            return@executeTracked null
                        }
                        if (response.code == 401) handleUnauthorized(response)
                        if (!response.isSuccessful) throw serverFailure(response)
                        val source = response.body.source()
                        require(!source.request(limit + 1)) { "Artifact block exceeds limit" }
                        source.readByteArray()
                    }
                }
            }
            if (result != null) {
                check(current()) { "Sync owner changed" }
                return result
            }
        }
        tokens.invalidateAccessToken()
        throw LatteSyncFailure("unauthenticated", httpStatus = 401)
    }

    fun reportFailure(code: String) = tokens.reportFailure(code)

    companion object {
        internal fun newConnectionPool(): ConnectionPool = ConnectionPool(5, 60, TimeUnit.SECONDS)

        internal fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .connectionPool(newConnectionPool())
            .build()

        private val JSON_MEDIA = "application/json".toMediaType()
        private const val MAX_RESPONSE = 1_048_576L
        private const val TIMEOUT_ROTATION_THRESHOLD = 2
        private const val LONG_POLL_TAG = "latte-long-poll"
        internal const val LONG_POLL_MIN_READ_TIMEOUT_MS = 35_000L
        internal const val LONG_POLL_MIN_CALL_TIMEOUT_MS = 40_000L
        internal val REVOKED_SESSION_CODES = setOf(
            "installation-revoked",
            "session-revoked",
            "writer-revoked",
            "invalid_grant",
        )
        private val RETRYABLE_CLIENT_ERROR_CODES = setOf(
            "retry-later",
            "maintenance",
            "privacy-pending",
            "connection-temporarily-unavailable",
        )
        internal val TERMINAL_ERROR_CODES = setOf(
            "unauthenticated",
            "installation-revoked",
            "session-revoked",
            "writer-revoked",
            "forbidden",
            "recovery-review-required",
            "reviewed-reincorporation-required",
            "generation-changed",
            "epoch-changed",
            "installation-replacement-required",
            "installation-limit",
            "protected-drafts-pending",
            "recent-auth-required",
            "fresh-auth-required",
        )
    }
}

internal class LatteServerAdmission(
    private val transport: LatteSyncTransport,
    val environment: String,
    val recoveryGeneration: String,
    val issuer: String,
    val subject: String,
    private val current: () -> Boolean,
    val supportsDeliveryStatus: Boolean = false,
    val supportsExtensionCatalog: Boolean = false,
    val supportsComponentBatchUploads: Boolean = false,
    val supportsComponentReadPages: Boolean = false,
    val supportsContiguousSelfAck: Boolean = false,
    val supportsLongPollWait: Boolean = false,
    val supportsComponentBatchReads: Boolean = false,
    val supportsPrivacyReconcileBatch: Boolean = false,
    val supportsExtensionStore: Boolean = false,
) {
    val accountId = sha256("$issuer\u0000$subject".encodeToByteArray())
    private val snapshotIntents = LatteSnapshotIntents()

    fun snapshotRequestId(scope: ServerScope, cutRevision: Long): String = snapshotIntents.request(scope, cutRevision)

    fun snapshotFailed(scope: ServerScope, cutRevision: Long, requestId: String) =
        snapshotIntents.failed(scope, cutRevision, requestId)

    private val channel = AuthenticatedServerChannel(
        transport.origin.toString(),
        environment,
        recoveryGeneration,
        accountId,
        current,
    )

    fun validate(value: JsonObject) {
        channel.checkCurrent()
        if (value.string("environment") != environment || value.string("recoveryGeneration") != recoveryGeneration) {
            transport.reportFailure("generation-changed")
            throw LatteSyncFailure("generation-changed")
        }
    }

    fun scope(value: JsonObject, expected: ServerScope, allowPrivacyAdvance: Boolean = false): ServerScope {
        validate(value)
        val result = expected.copy(
            scopeId = value.string("scopeId"),
            epoch = value.string("epoch"),
            privacyGeneration = value.long("privacyGeneration"),
        )
        val compatible = if (allowPrivacyAdvance) {
            result.copy(privacyGeneration = expected.privacyGeneration) == expected &&
                result.privacyGeneration >= expected.privacyGeneration
        } else {
            result == expected
        }
        if (!compatible) throw LatteSyncFailure("scope-changed")
        return result
    }

    fun confirmation(value: JsonObject, fence: ServerScope, operation: StoredOperation) = channel.accept(
        fence,
        fence,
        operation,
        value.string("operationId"),
        value.string("writer"),
        value.long("sequence"),
        value.string("operationHash"),
        value.long("revision"),
        value.string("commitId"),
    ).also { require(value.string("scopeId") == fence.scopeId) }

    fun privacy(
        value: JsonObject,
        expected: ServerScope,
        request: PrivacyControlRequest,
    ): aniyomi.domain.sync.v3.ServerPrivacyConfirmation {
        validate(value)
        require(value.string("scopeId") == expected.scopeId && value.string("epoch") == expected.epoch)
        val generation = value.long("privacyGeneration")
        require(generation in 0..Math.addExact(expected.privacyGeneration, 1))
        val terminal = expected.copy(privacyGeneration = generation)
        return channel.acceptPrivacy(
            terminal,
            terminal,
            request,
            value.string("requestDigest"),
            PrivacyControlOutcome.valueOf(value.string("outcome")),
            value.string("commitId"),
        )
    }

    fun snapshot(
        scope: ServerScope,
        snapshotId: String,
        manifestHash: String,
        cutRevision: Long,
        eventIds: Set<String>,
        controlDigests: Set<String>,
        operations: List<StoredOperation>,
    ) = channel.acceptSnapshot(scope, snapshotId, manifestHash, cutRevision, eventIds, controlDigests, operations)

    fun fence() = buildJsonObject {
        put("environment", environment)
        put("recoveryGeneration", recoveryGeneration)
    }

    companion object {
        suspend fun open(transport: LatteSyncTransport, issuer: String, current: () -> Boolean): LatteServerAdmission {
            val session = transport.execute("/v3/session")
            require(session.string("issuer") == issuer) { "Wrong authenticated issuer" }
            return LatteServerAdmission(
                transport,
                session.string("environment"),
                session.string("recoveryGeneration"),
                issuer,
                session.string("subject"),
                current,
                supportsDeliveryStatus = session["capabilities"]?.jsonArray?.any {
                    require(it.jsonPrimitive.isString)
                    it.jsonPrimitive.content == "delivery-status-v1"
                } == true,
                supportsExtensionCatalog = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "extension-catalog-v1"
                } == true,
                supportsComponentBatchUploads = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "backup-component-upload-batch-v1"
                } == true,
                supportsComponentReadPages = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "backup-component-read-pages-v1"
                } == true,
                supportsContiguousSelfAck = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "contiguous-self-ack-v1"
                } == true,
                supportsLongPollWait = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "long-poll-wait-v1"
                } == true,
                supportsComponentBatchReads = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "backup-component-blocks-batch-v1"
                } == true,
                supportsPrivacyReconcileBatch = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "privacy-reconcile-batch-v1"
                } == true,
                supportsExtensionStore = session["capabilities"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "extension-store-v1"
                } == true,
            ).also { admission ->
                session["accountId"]?.let { require(it.jsonPrimitive.content == admission.accountId) }
            }
        }
    }
}

internal fun ServerScope.json() = buildJsonObject {
    put("environment", environment)
    put("recoveryGeneration", recoveryGeneration)
    put("scopeId", scopeId)
    put("epoch", epoch)
    put("privacyGeneration", privacyGeneration)
}

internal fun JsonObject.string(key: String): String = requireNotNull(get(key)) { "Missing $key" }
    .jsonPrimitive.let {
        require(it.isString)
        it.content
    }

internal fun JsonObject.long(key: String): Long = requireNotNull(get(key)) { "Missing $key" }.jsonPrimitive.let {
    require(!it.isString)
    it.long
}

internal fun sha256(bytes: ByteArray): String = sha256(bytes, 0, bytes.size)

internal fun sha256(bytes: ByteArray, offset: Int, count: Int): String =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, offset, count) }.digest().toByteString().hex()

internal fun ServerScope.headers(): Map<String, String> = mapOf(
    "X-Latte-Environment" to environment,
    "X-Latte-Recovery-Generation" to recoveryGeneration,
    "X-Latte-Epoch" to epoch,
    "X-Latte-Privacy-Generation" to privacyGeneration.toString(),
)
