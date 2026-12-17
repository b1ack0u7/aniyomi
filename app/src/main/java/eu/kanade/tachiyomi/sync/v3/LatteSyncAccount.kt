package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.sync.LibrarySyncConnection
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.EmptyCoroutineContext

internal data class LatteSyncConfiguration(
    val origin: String,
    val issuer: String,
    val clientId: String,
    val loginOrigin: String,
    val scopes: Set<String>,
) {
    init {
        listOf(origin, loginOrigin).forEach { value ->
            val uri = value.toHttpUrl()
            require(uri.isHttps && uri.encodedPath == "/" && uri.query == null && uri.fragment == null)
            require(uri.username.isEmpty() && uri.password.isEmpty())
        }
        val issuerUrl = issuer.toHttpUrl()
        require(issuerUrl.isHttps && issuerUrl.host.startsWith("cognito-idp."))
        require(issuerUrl.username.isEmpty() && issuerUrl.password.isEmpty() && issuerUrl.query == null)
        require(clientId.matches(Regex("[a-z0-9]{1,128}")))
        require(scopes.isNotEmpty() && scopes.all { it.matches(Regex("[A-Za-z0-9._:/-]+")) })
    }

    val namespace: String get() = "latte-v3-${sha256("$origin\u0000$issuer\u0000$clientId".encodeToByteArray())}"

    companion object {
        fun parse(encoded: String): LatteSyncConfiguration? {
            if (encoded.isBlank()) return null
            val json = Json.parseToJsonElement(Base64.getDecoder().decode(encoded).decodeToString()).jsonObject
            return LatteSyncConfiguration(
                json.string("origin"),
                json.string("issuer"),
                json.string("clientId"),
                json.string("loginOrigin"),
                json.getValue("scopes").jsonArray.map { it.jsonPrimitive.content }.toSet(),
            )
        }
    }
}

internal data class LatteInstallation(
    val id: String,
    val bindingVersion: Long,
    val revoked: Boolean,
    val thisDevice: Boolean,
    val deviceLabel: String? = null,
    val lastSeenAt: String? = null,
)

internal fun currentDeviceLabel(model: String? = Build.MODEL): String? =
    model?.filterNot { it.isISOControl() }?.trim()?.take(80)?.takeIf { it.isNotEmpty() }

internal fun parseLatteInstallation(value: JsonObject, currentInstallationId: String): LatteInstallation {
    val id = value.string("installationId")
    return LatteInstallation(
        id = id,
        bindingVersion = value.long("bindingVersion"),
        revoked = value.getValue("revoked").jsonPrimitive.content.toBooleanStrict(),
        thisDevice = id == currentInstallationId,
        deviceLabel = value.optionalString("deviceLabel"),
        lastSeenAt = value.optionalString("lastSeenAt"),
    )
}

internal object LatteSavedSession {
    fun canResume(record: JsonObject, nowSeconds: Long): Boolean {
        val refreshToken = (record["refreshToken"] as? JsonPrimitive)?.content.orEmpty()
        val challengeExpiresAt = (record["attemptExpiresAt"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
        return refreshToken.isNotBlank() && !(record["state"] != null && challengeExpiresAt >= nowSeconds)
    }

    fun needsBindingRetry(record: JsonObject): Boolean =
        record["bindingIntent"] is JsonObject ||
            record["oauthBindPending"]?.jsonPrimitive?.content == "true" ||
            record["bound"]?.jsonPrimitive?.content != "true"

    fun needsAccessTokenRefresh(record: JsonObject, refresh: Boolean, nowSeconds: Long): Boolean =
        refresh || record["accessToken"] == null || record.longOrZero("expiresAt") <= nowSeconds + 30
}

internal interface LatteCredentialPersistence {
    fun read(): JsonObject?
    fun write(value: JsonObject)
}

internal class LatteSyncAccount(
    private val context: Context,
    val config: LatteSyncConfiguration,
    private val store: LatteCredentialPersistence = LatteCredentialStore(context, config.namespace),
    private val client: OkHttpClient = defaultOAuthClient(),
    private val deviceLabelProvider: () -> String? = { currentDeviceLabel() },
) : LatteAccessTokens {
    private val mutex = Mutex()
    private val admissionMutex = Mutex()
    private val reconnectMutex = Mutex()
    private val oauthClientLock = Any()

    @Volatile
    private var oauthClientGeneration = 0L

    @Volatile
    private var activeOAuthClient: OkHttpClient = client

    @Volatile
    private var activeTransport: LatteSyncTransport? = null
    private val mutableConnection = MutableStateFlow<LibrarySyncConnection?>(null)
    val connection = mutableConnection.asStateFlow()
    private val mutableStatus = MutableStateFlow("")
    val status = mutableStatus.asStateFlow()
    private val mutableInstallations = MutableStateFlow<List<LatteInstallation>>(emptyList())
    val installations = mutableInstallations.asStateFlow()
    private val mutableHasResumableSession = MutableStateFlow(false)
    val hasResumableSessionState: StateFlow<Boolean> = mutableHasResumableSession.asStateFlow()
    private var management: Pair<LatteSyncTransport, LatteServerAdmission>? = null

    @Volatile
    private var generation = 0L

    @Volatile
    private var loadedRecord: JsonObject? = null
    private val record: JsonObject
        get() = loadedRecord ?: loadRecord()

    var recoveryTarget: LatteRecoveryTarget? = null
        private set
    private val callback = "${context.packageName}.sync.v3://oauth/callback"

    @Synchronized
    private fun loadRecord(): JsonObject {
        loadedRecord?.let { existing ->
            mutableHasResumableSession.value = LatteSavedSession.canResume(existing, System.currentTimeMillis() / 1000)
            return existing
        }
        return (store.read() ?: buildJsonObject { put("installationId", UUID.randomUUID().toString()) }).also {
            loadedRecord = it
            val resumable = LatteSavedSession.canResume(it, System.currentTimeMillis() / 1000)
            mutableHasResumableSession.value = resumable
            if (mutableStatus.value.isEmpty() &&
                it.isSessionExpired() &&
                !resumable
            ) {
                mutableStatus.value = "unauthenticated"
            }
        }
    }

    suspend fun preload() {
        withContext(Dispatchers.IO) { loadRecord() }
    }

    val hasResumableSession: Boolean
        get() = LatteSavedSession.canResume(record, System.currentTimeMillis() / 1000).also {
            mutableHasResumableSession.value = it
        }

    val canAutomaticallyReconnect: Boolean
        get() = hasResumableSession &&
            connection.value == null &&
            status.value in setOf("", "connection-failed", "connection-temporarily-unavailable", "reconnecting")

    suspend fun reconnectAutomatically() = reconnectMutex.withLock {
        if (!canAutomaticallyReconnect) return@withLock
        mutableStatus.value = "reconnecting"
        try {
            retrySavedConnection()
        } finally {
            synchronized(this) {
                if (mutableStatus.value == "reconnecting" && mutableConnection.value == null) {
                    mutableStatus.value = when {
                        hasResumableSession -> ""
                        record.isSessionExpired() -> "unauthenticated"
                        else -> "disconnected"
                    }
                }
            }
        }
    }

    suspend fun retrySavedConnection() {
        val (selected, bind) = synchronized(this) {
            check(hasResumableSession) { "No saved Sync session can be resumed" }
            generation to LatteSavedSession.needsBindingRetry(record)
        }
        resume(bind = bind, expectedGeneration = selected)
    }

    @Synchronized
    fun beginSignIn(): Uri {
        generation++
        mutableConnection.value = null
        management = null
        mutableInstallations.value = emptyList()
        val verifier = random()
        val state = random()
        update {
            LatteBindingIntents.beginOAuth(this)
            remove("sessionExpired")
            put("verifier", verifier)
            put("state", state)
            put("attemptExpiresAt", System.currentTimeMillis() / 1000 + 600)
        }
        return Uri.parse(config.loginOrigin).buildUpon().path("/oauth2/authorize")
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", config.clientId)
            .appendQueryParameter("redirect_uri", callback)
            .appendQueryParameter("scope", (config.scopes + "openid").sorted().joinToString(" "))
            .appendQueryParameter("state", state)
            .appendQueryParameter(
                "code_challenge",
                url64(
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(verifier.encodeToByteArray()),
                ),
            )
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("prompt", "login")
            .build()
    }

    suspend fun finishSignIn(uri: Uri) {
        require(uri.scheme == Uri.parse(callback).scheme && uri.host == "oauth" && uri.path == "/callback")
        val state = uri.getQueryParameters("state").singleOrNull()
        require(state != null && state == record.string("state")) { "OAuth state changed" }
        require(record.long("attemptExpiresAt") >= System.currentTimeMillis() / 1000) { "OAuth attempt expired" }
        val code = requireNotNull(uri.getQueryParameters("code").singleOrNull())
        val verifier = record.string("verifier")
        val loginGeneration = mutex.withLock {
            val selected = withContext(Dispatchers.IO) {
                synchronized(this@LatteSyncAccount) {
                    require(record.string("state") == state)
                    generation++
                    mutableConnection.value = null
                    update {
                        remove("state")
                        remove("verifier")
                        remove("attemptExpiresAt")
                        remove("sessionExpired")
                    }
                    generation
                }
            }
            exchange(
                FormBody.Builder().add("grant_type", "authorization_code").add("client_id", config.clientId)
                    .add("redirect_uri", callback).add("code", code).add("code_verifier", verifier).build(),
                selected,
                requireRefreshToken = true,
            )
            selected
        }
        resume(bind = true, expectedGeneration = loginGeneration)
    }

    internal fun currentOAuthConnectionPool(): ConnectionPool = activeOAuthClient.connectionPool

    fun resetConnections(includeActiveConnection: Boolean = true, cancelLongPoll: Boolean = true) {
        val previous = synchronized(oauthClientLock) {
            rotateOAuthClientLocked()
        }
        dispatchCleanup { previous.connectionPool.evictAll() }
        if (includeActiveConnection || mutableConnection.value == null) {
            activeTransport?.resetConnections(cancelLongPoll)
        }
    }

    fun evictIdleConnections(includeActiveConnection: Boolean = true) {
        val currentPool = activeOAuthClient.connectionPool
        dispatchCleanup { currentPool.evictAll() }
        if (includeActiveConnection || mutableConnection.value == null) {
            activeTransport?.evictIdleConnections()
        }
    }

    private fun dispatchCleanup(block: () -> Unit) {
        Dispatchers.IO.dispatch(
            EmptyCoroutineContext,
            Runnable { runCatching(block) },
        )
    }

    private fun rotateOAuthClientLocked(): OkHttpClient {
        val previous = activeOAuthClient
        activeOAuthClient = client.newBuilder()
            .connectionPool(newOAuthConnectionPool())
            .build()
        oauthClientGeneration++
        return previous
    }

    private fun onOAuthTimeout(generation: Long) {
        val previous = synchronized(oauthClientLock) {
            if (oauthClientGeneration != generation) return
            rotateOAuthClientLocked()
        }
        dispatchCleanup { previous.connectionPool.evictAll() }
    }

    override suspend fun accessToken(refresh: Boolean): String = accessToken(
        refreshAfterToken = if (refresh) {
            withContext(Dispatchers.IO) { record["accessToken"]?.jsonPrimitive?.content.orEmpty() }
        } else {
            null
        },
    )

    override suspend fun accessToken(refreshAfterToken: String?): String =
        accessTokenLease(refreshAfterToken).token

    override suspend fun accessTokenLease(refreshAfterToken: String?): LatteAccessTokenLease = mutex.withLock {
        val current = withContext(Dispatchers.IO) { record }
        val nowSeconds = System.currentTimeMillis() / 1000
        val currentAccess = current["accessToken"]?.jsonPrimitive?.content
        val forceRefresh = refreshAfterToken != null &&
            (currentAccess == null || currentAccess == refreshAfterToken)
        val needsRefresh = LatteSavedSession.needsAccessTokenRefresh(current, forceRefresh, nowSeconds)
        if (needsRefresh) {
            val token = current.optionalToken("refreshToken")
                ?: throw LatteSyncFailure("unauthenticated")
            exchange(
                FormBody.Builder().add("grant_type", "refresh_token").add("client_id", config.clientId)
                    .add("refresh_token", token).build(),
            )
        }
        val token = record.optionalToken("accessToken") ?: throw LatteSyncFailure("unauthenticated")
        LatteAccessTokenLease(token = token, freshlyMinted = needsRefresh)
    }

    private suspend fun exchange(
        body: FormBody,
        expectedGeneration: Long = generation,
        requireRefreshToken: Boolean = false,
    ) {
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(
                config.loginOrigin.toHttpUrl().newBuilder()
                    .encodedPath("/oauth2/token").build(),
            ).post(body).build()
            val (httpClient, clientGen) = synchronized(oauthClientLock) {
                activeOAuthClient to oauthClientGeneration
            }
            val response = try {
                httpClient.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        val source = response.body.source()
                        val error = if (!source.request(65_537)) {
                            runCatching {
                                Json.parseToJsonElement(source.readUtf8()).jsonObject["error"]?.jsonPrimitive?.content
                            }.getOrNull()
                        } else {
                            null
                        }
                        val code = latteOAuthFailure(response.code, error)
                        if (code == "unauthenticated") {
                            synchronized(this@LatteSyncAccount) {
                                if (generation == expectedGeneration) invalidate()
                            }
                        }
                        throw LatteSyncFailure(
                            code = code,
                            retryAfterSeconds = response.header("Retry-After")?.toLongOrNull(),
                            retryable = latteOAuthFailureRetryable(response.code),
                            httpStatus = response.code,
                        )
                    }
                    val source = response.body.source()
                    require(!source.request(65_537)) { "OAuth response exceeds limit" }
                    Json.parseToJsonElement(source.readUtf8()).jsonObject
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: InterruptedIOException) {
                if (currentCoroutineContext().isActive) {
                    onOAuthTimeout(clientGen)
                }
                throw error
            }
            require(response.string("token_type").equals("Bearer", ignoreCase = true))
            val access = response.string("access_token")
            require(access.isNotBlank() && access.none { it.isWhitespace() })
            if (requireRefreshToken) require(response["refresh_token"] != null) { "Missing Cognito refresh token" }
            val duration = response.long("expires_in")
            require(duration in 1..86_400)
            update {
                check(generation == expectedGeneration) { "OAuth owner changed during token exchange" }
                put("accessToken", access)
                remove("sessionExpired")
                if (requireRefreshToken) put("oauthBindPending", true)
                response["refresh_token"]?.let { put("refreshToken", it) }
                put("expiresAt", System.currentTimeMillis() / 1000 + duration)
            }
        }
    }

    suspend fun resume(bind: Boolean = false, expectedGeneration: Long? = null) = admissionMutex.withLock {
        resumeLocked(bind, expectedGeneration)
    }

    private suspend fun resumeLocked(bind: Boolean, expectedGeneration: Long?) {
        val currentRecord = withContext(Dispatchers.IO) { record }
        if (currentRecord["accessToken"] == null && currentRecord["refreshToken"] == null) {
            clearStuckReconnecting()
            return
        }
        val selected = synchronized(this) {
            expectedGeneration?.let { check(generation == it) { "OAuth attempt was superseded" } }
            generation++
            mutableConnection.value = null
            generation
        }
        val current = { generation == selected }
        try {
            val transport = LatteSyncTransport(config.origin, this, current)
            activeTransport = transport
            val admission = LatteServerAdmission.open(transport, config.issuer, current)
            val previousGeneration = record["recoveryGeneration"]?.jsonPrimitive?.content
            val previousEnvironment = record["environment"]?.jsonPrimitive?.content
            val previousOwner = record["accountId"]?.jsonPrimitive?.content
            if (previousGeneration != null &&
                (
                    previousGeneration != admission.recoveryGeneration ||
                        previousEnvironment != admission.environment ||
                        previousOwner != admission.accountId
                    )
            ) {
                withContext(Dispatchers.IO) { LatteCloudBackupService.clearPendingCaches(context) }
                recoveryTarget = LatteRecoveryTarget(
                    admission.environment,
                    admission.recoveryGeneration,
                    admission.accountId,
                )
                throw LatteSyncFailure("reviewed-reincorporation-required")
            }
            val installationId = record.string("installationId")
            management = transport to admission
            refreshInstallations()
            if (bind || record["needsBind"]?.jsonPrimitive?.content == "true") {
                val installed = mutableInstallations.value.singleOrNull { it.id == installationId }
                if (installed?.revoked == true && record["needsBind"]?.jsonPrimitive?.content != "true") {
                    throw LatteSyncFailure("installation-replacement-required")
                }
                val mode = when {
                    installed == null -> "enroll"
                    record["needsBind"]?.jsonPrimitive?.content == "true" -> "replace"
                    else -> "reconnect"
                }
                val intent = LatteBindingIntents.select(
                    record["bindingIntent"] as? JsonObject,
                    admission.fence(),
                    installationId,
                    mode,
                    installed?.bindingVersion ?: 0,
                ) { UUID.randomUUID().toString() }.also { saved ->
                    updateIo {
                        check(current()) { "Sync owner changed during binding" }
                        put("bindingIntent", saved)
                    }
                }
                val bindPayload = deviceLabelProvider()?.let { label ->
                    JsonObject(intent + ("deviceLabel" to JsonPrimitive(label)))
                } ?: intent
                val response = transport.execute("/v3/installations:bind", bindPayload)
                admission.validate(response)
                updateIo {
                    check(current()) { "Sync owner changed during binding" }
                    remove("bindingIntent")
                    remove("oauthBindPending")
                    remove("needsBind")
                    put("bound", true)
                }
                refreshInstallations()
            }
            if (record["bound"]?.jsonPrimitive?.content != "true") {
                clearStuckReconnecting(current)
                return
            }
            val opened = transport.execute(
                "/v3/stacks/MANGA/open",
                buildJsonObject {
                    put("requestId", UUID.randomUUID().toString())
                    put("fence", admission.fence())
                    put("installationId", installationId)
                },
            )
            admission.validate(opened)
            updateIo {
                check(current()) { "Sync owner changed" }
                put("environment", admission.environment)
                put("recoveryGeneration", admission.recoveryGeneration)
                put("accountId", admission.accountId)
            }
            synchronized(this) {
                check(current())
                mutableConnection.value = LatteSyncConnection(
                    context,
                    transport,
                    admission,
                    installationId,
                    opened.string("collectionId"),
                    initialOpens = mapOf(Stack.MANGA to opened),
                    current = current,
                )
                mutableStatus.value = if (opened.string("bootstrap") == "manual-review-required") {
                    "recovery-review-required"
                } else {
                    "connected"
                }
            }
        } catch (error: CancellationException) {
            clearStuckReconnecting(current)
            throw error
        } catch (error: Exception) {
            synchronized(this) {
                if (current()) {
                    mutableStatus.value = when {
                        error is LatteSyncFailure && error.retryable -> "connection-temporarily-unavailable"
                        error is LatteSyncFailure -> error.code
                        else -> "connection-failed"
                    }
                }
            }
            throw error
        }
    }

    suspend fun refreshInstallations() {
        val (transport, admission) = management ?: return
        val result = transport.execute("/v3/installations")
        admission.validate(result)
        val currentInstallationId = record.string("installationId")
        mutableInstallations.value = result.getValue("installations").jsonArray.map { raw ->
            parseLatteInstallation(raw.jsonObject, currentInstallationId)
        }
    }

    suspend fun replaceInstallation() {
        updateIo {
            put("needsBind", true)
            remove("bindingIntent")
        }
        resume(bind = true)
    }

    suspend fun revokeInstallation(installation: LatteInstallation) {
        val (transport, admission) = requireNotNull(management)
        require(installation.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")))
        val result = transport.execute(
            "/v3/installations/${installation.id}:revoke",
            buildJsonObject {
                put("requestId", UUID.randomUUID().toString())
                put("fence", admission.fence())
                put("expectedBindingVersion", installation.bindingVersion)
            },
        )
        admission.validate(result)
        if (installation.thisDevice) {
            withContext(Dispatchers.IO) { disconnect() }
        } else {
            refreshInstallations()
        }
    }

    fun actionFailed(error: Throwable) {
        if (error is CancellationException) throw error
        mutableStatus.value = when {
            error is LatteSyncFailure && error.retryable -> "connection-temporarily-unavailable"
            error is LatteSyncFailure -> error.code
            else -> "connection-failed"
        }
    }

    @Synchronized
    fun acceptRecovery(target: LatteRecoveryTarget) {
        require(recoveryTarget == target)
        generation++
        mutableConnection.value = null
        update {
            put("environment", target.environment)
            put("recoveryGeneration", target.generation)
            put("accountId", target.accountId)
            put("needsBind", true)
            put("bound", false)
            remove("bindingIntent")
        }
    }

    @Synchronized
    override fun reportFailure(code: String) {
        if (code in setOf("installation-revoked", "session-revoked", "writer-revoked")) {
            invalidate()
            return
        }
        if (code in setOf("forbidden", "recent-auth-required", "fresh-auth-required", "recovery-review-required")) {
            mutableStatus.value = code
            return
        }
        if (code in setOf("generation-changed", "epoch-changed")) {
            generation++
            LatteCloudBackupService.clearPendingCaches(context)
            mutableConnection.value = null
            mutableStatus.value = code
        }
    }

    @Synchronized
    override fun invalidate() {
        generation++
        LatteCloudBackupService.clearPendingCaches(context)
        mutableConnection.value = null
        activeTransport = null
        update {
            remove("accessToken")
            remove("refreshToken")
            remove("expiresAt")
            put("sessionExpired", true)
        }
        management = null
        mutableInstallations.value = emptyList()
        mutableStatus.value = "unauthenticated"
    }

    // Drops the rejected access token without wiping refreshToken so transient 401s can recover.
    @Synchronized
    override fun invalidateAccessToken() {
        generation++
        LatteCloudBackupService.clearPendingCaches(context)
        mutableConnection.value = null
        activeTransport = null
        update {
            remove("accessToken")
            remove("expiresAt")
        }
        management = null
        mutableInstallations.value = emptyList()
        mutableStatus.value = if (hasResumableSession) {
            "connection-temporarily-unavailable"
        } else {
            "unauthenticated"
        }
    }

    @Synchronized
    fun disconnect() {
        generation++
        LatteCloudBackupService.clearPendingCaches(context)
        mutableConnection.value = null
        activeTransport = null
        update {
            remove("accessToken")
            remove("refreshToken")
            remove("expiresAt")
            remove("sessionExpired")
        }
        management = null
        mutableInstallations.value = emptyList()
        mutableStatus.value = "disconnected"
    }

    @Synchronized
    private fun clearStuckReconnecting(guard: () -> Boolean = { true }) {
        if (guard() && mutableStatus.value == "reconnecting" && mutableConnection.value == null) {
            mutableStatus.value = when {
                hasResumableSession -> ""
                record.isSessionExpired() -> "unauthenticated"
                else -> "disconnected"
            }
        }
    }

    private suspend fun updateIo(block: MutableMap<String, JsonElement>.() -> Unit) =
        withContext(Dispatchers.IO) { update(block) }

    @Synchronized
    private fun update(block: MutableMap<String, kotlinx.serialization.json.JsonElement>.() -> Unit) {
        val next = JsonObject(record.toMutableMap().apply(block))
        store.write(next)
        loadedRecord = next
        mutableHasResumableSession.value = LatteSavedSession.canResume(next, System.currentTimeMillis() / 1000)
    }

    private fun random(): String = url64(ByteArray(32).also(SecureRandom()::nextBytes))
    private fun url64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        internal fun newOAuthConnectionPool(): ConnectionPool = ConnectionPool(5, 60, TimeUnit.SECONDS)

        internal fun defaultOAuthClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .connectionPool(newOAuthConnectionPool())
            .build()
    }
}

private class LatteCredentialStore(context: Context, namespace: String) : LatteCredentialPersistence {
    private val file = AtomicFile(File(context.noBackupFilesDir, "$namespace-credentials"))
    private val alias = "aniyomi.$namespace.credentials"

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
            )
        }.generateKey()
    }

    override fun read(): JsonObject? {
        val bytes = try {
            file.readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        require(bytes.size in 29..65_536)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(alias.encodeToByteArray())
        return Json.parseToJsonElement(cipher.doFinal(bytes.copyOfRange(12, bytes.size)).decodeToString()).jsonObject
    }

    override fun write(value: JsonObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(alias.encodeToByteArray())
        val bytes = cipher.iv + cipher.doFinal(value.toString().encodeToByteArray())
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }
}

private fun JsonObject.longOrZero(key: String): Long = get(key)?.jsonPrimitive?.content?.toLongOrNull() ?: 0

private fun JsonObject.optionalString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.optionalToken(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.isSessionExpired(): Boolean = get("sessionExpired")?.jsonPrimitive?.content == "true"

private fun MutableMap<String, JsonElement>.put(key: String, value: String) {
    this[key] = JsonPrimitive(value)
}
private fun MutableMap<String, JsonElement>.put(key: String, value: Long) {
    this[key] = JsonPrimitive(value)
}
private fun MutableMap<String, JsonElement>.put(key: String, value: Boolean) {
    this[key] = JsonPrimitive(value)
}
