package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.CloudExtensionSource
import eu.kanade.tachiyomi.extension.sync.ExtensionInstallQueue
import eu.kanade.tachiyomi.extension.sync.ExtensionSyncRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipFile

internal data class ExtensionCatalogStatus(
    val supported: Boolean = false,
    val publishing: Boolean = false,
    val enabled: Boolean = false,
    val busy: Boolean = false,
    val shared: Int = 0,
    val failed: Boolean = false,
    val packages: List<SharedExtensionPackage> = emptyList(),
)

internal data class SharedExtensionPackage(val packageName: String, val name: String, val retired: Boolean)

internal class LatteExtensionSyncService(
    private val context: Context,
    private val runtime: LibrarySyncRuntime,
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val sessionCurrent: () -> Boolean,
    private val isForeground: () -> Boolean = { runtime.isForeground() },
    private val isOnline: () -> Boolean = { runtime.isOnline() },
    private val pollIntervalMs: Long = EXTENSION_SYNC_INTERVAL_MS,
    private val refreshDebounceMs: Long = EXTENSION_REFRESH_DEBOUNCE_MS,
    private val preferences: BasePreferences = Injekt.get(),
    private val sources: SourcePreferences = Injekt.get(),
    private val anime: AnimeExtensionManager = Injekt.get(),
    private val manga: MangaExtensionManager = Injekt.get(),
    private val hasActiveInstalls: () -> Boolean = { ExtensionInstallQueue.hasActiveInstalls() },
    private val bootstrapIncognitoExtensions: suspend () -> Boolean = {
        runtime.ensureIncognitoExtensionsBootstrapped()
    },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val namespace =
        sha256("${admission.environment}:${admission.recoveryGeneration}:${admission.accountId}".encodeToByteArray())
    private val local = context.getSharedPreferences("extension-sync-$namespace", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(ExtensionCatalogStatus(supported = admission.supportsExtensionCatalog))
    val state = mutableState.asStateFlow()

    @Volatile
    private var generation: String? = null

    @Volatile
    private var closed = false

    @Volatile
    private var permissionToPublish: String? = local.getString("publish-generation", null)
    private val digests = mutableMapOf<String, String>()

    private fun eligible(): Boolean {
        val status = runtime.state.value
        return !closed &&
            sessionCurrent() &&
            runtime.ownsExtensions(this) &&
            admission.supportsExtensionCatalog &&
            status.ready &&
            status.authenticated &&
            status.enabled &&
            !status.differentProfileOwner &&
            !status.profileReadFailed &&
            !status.switchingProfile &&
            !ContentPrivacyBoundary.isChanging
    }

    fun start() {
        ExtensionSyncRegistry.requestRefresh = ::refresh
        scope.launch {
            runtime.state.map { eligible() }.distinctUntilChanged().collectLatest { available ->
                if (!available) {
                    ExtensionSyncRegistry.clear()
                    mutableState.value = ExtensionCatalogStatus(supported = admission.supportsExtensionCatalog)
                }
                refresh()
            }
        }
        scope.launch {
            var maintenanceBackoffMs = 0L
            while (!closed) {
                val waitMs = if (maintenanceBackoffMs > 0L) maintenanceBackoffMs else pollIntervalMs
                val signaled = withTimeoutOrNull(waitMs) { wake.receive() } != null
                if (signaled && refreshDebounceMs > 0L) {
                    while (!closed && withTimeoutOrNull(refreshDebounceMs) { wake.receive() } != null) {
                        // Coalesce burst refresh signals (e.g. bulk extension installs).
                    }
                }
                if (closed || !eligible() || !isForeground() || !isOnline() || hasActiveInstalls()) continue
                try {
                    synchronize()
                    maintenanceBackoffMs = 0L
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is LatteSyncFailure && error.code in setOf("forbidden", "privacy-changed")) {
                        ExtensionSyncRegistry.clear()
                    }
                    if (error is LatteSyncFailure && error.httpStatus == 503 && error.code == "maintenance") {
                        val retryMs = error.retryAfterSeconds?.times(1_000L)?.coerceIn(
                            MAINTENANCE_BACKOFF_INITIAL_MS,
                            MAINTENANCE_BACKOFF_MAX_MS,
                        )
                        maintenanceBackoffMs = retryMs ?: if (maintenanceBackoffMs == 0L) {
                            MAINTENANCE_BACKOFF_INITIAL_MS
                        } else {
                            (maintenanceBackoffMs * 2).coerceAtMost(MAINTENANCE_BACKOFF_MAX_MS)
                        }
                        mutableState.value = mutableState.value.copy(busy = false)
                    } else {
                        maintenanceBackoffMs = 0L
                        mutableState.value = mutableState.value.copy(busy = false, failed = true)
                    }
                    logcat(LogPriority.WARN, error) { "Extension catalog sync failed" }
                }
            }
        }
        refresh()
    }

    fun refresh() {
        wake.trySend(Unit)
    }

    fun close() {
        closed = true
        scope.cancel()
        ExtensionSyncRegistry.clear()
        ExtensionSyncRegistry.requestRefresh = null
    }

    suspend fun setPublishing(enabled: Boolean) {
        if (!enabled) {
            permissionToPublish = null
            check(local.edit().remove("publish-generation").commit())
            mutableState.value = mutableState.value.copy(publishing = false)
            return
        }
        lock.withLock {
            check(eligible())
            val snapshot = readCatalog()
            if (!snapshot.enabled) {
                val response = transport.execute(
                    "/v3/backup-components:control",
                    request {
                        put("kind", CloudBackupKind.EXTENSION_APKS.name)
                        put("expectedGeneration", snapshot.generation)
                        put("enabled", true)
                    },
                )
                admission.validate(response)
            }
            val accepted = readCatalog()
            check(accepted.enabled && eligible())
            permissionToPublish = accepted.generation
            check(local.edit().putString("publish-generation", accepted.generation).commit())
            mutableState.value = mutableState.value.copy(publishing = true, enabled = true)
        }
        refresh()
    }

    suspend fun revoke() = lock.withLock {
        check(eligible())
        val snapshot = readCatalog()
        val response = transport.execute(
            "/v3/backup-components:control",
            request {
                put("kind", CloudBackupKind.EXTENSION_APKS.name)
                put("expectedGeneration", snapshot.generation)
                put("enabled", false)
            },
        )
        admission.validate(response)
        permissionToPublish = null
        check(local.edit().remove("publish-generation").commit())
        ExtensionSyncRegistry.clear()
        mutableState.value = mutableState.value.copy(publishing = false, enabled = false, shared = 0)
        refresh()
    }

    suspend fun retire(packageName: String, retired: Boolean) = lock.withLock {
        check(eligible())
        val snapshot = readCatalog()
        val response = transport.execute(
            "/v3/extensions:retire",
            request {
                put("packageName", packageName)
                put("permissionGeneration", snapshot.generation)
                put("expectedRetirementGeneration", snapshot.retirements[packageName]?.first ?: "0")
                put("retired", retired)
            },
        )
        admission.validate(response)
        ExtensionSyncRegistry.clear()
        refresh()
    }

    private suspend fun synchronize() = lock.withLock {
        check(eligible())
        mutableState.value = mutableState.value.copy(busy = true, failed = false)
        check(bootstrapIncognitoExtensions()) { "Incognito extension bootstrap incomplete" }
        var snapshot = readCatalog()
        if (permissionToPublish != null && permissionToPublish != snapshot.generation) {
            permissionToPublish = null
            check(local.edit().remove("publish-generation").commit())
        }
        generation = snapshot.generation
        ExtensionSyncRegistry.replace(
            snapshot.entries.map { it.candidate },
            ::download,
        )
        var failed = false
        if (snapshot.enabled && permissionToPublish == snapshot.generation) {
            failed = publishInstalled(snapshot)
            snapshot = readCatalog()
        }
        check(eligible())
        generation = snapshot.generation
        val visible = snapshot.entries.map { it.candidate }
        ExtensionSyncRegistry.replace(visible, ::download)
        mutableState.value = ExtensionCatalogStatus(
            supported = true,
            enabled = snapshot.enabled,
            publishing = snapshot.enabled && permissionToPublish == snapshot.generation,
            shared = visible.map { it.packageName }.distinct().size,
            failed = failed,
            packages = (
                visible.groupBy { it.packageName }.map { (pkg, versions) ->
                    SharedExtensionPackage(pkg, versions.maxBy { it.versionCode }.name, false)
                } + snapshot.retirements.filter { (_, value) ->
                    value.second
                }.map { (pkg, _) ->
                    SharedExtensionPackage(pkg, pkg, true)
                }
                ).sortedBy { it.name.lowercase() },
        )
    }

    private suspend fun readCatalog(): CatalogSnapshot {
        var revision: String? = null
        var after: String? = null
        var permission: JsonObject? = null
        val found = mutableListOf<CatalogEntry>()
        val retired = mutableMapOf<String, Pair<String, Boolean>>()
        do {
            check(eligible())
            val response = transport.execute(
                "/v3/extensions:read",
                request {
                    put("limit", 64)
                    revision?.let { put("revision", it) }
                    after?.let { put("afterKey", it) }
                },
            )
            admission.validate(response)
            val receivedRevision = response.string("revision")
            require(revision == null || revision == receivedRevision)
            revision = receivedRevision
            val receivedPermission = response.getValue("permission").jsonObject
            require(permission == null || permission == receivedPermission)
            permission = receivedPermission
            response.getValue("retirements").jsonArray.forEach { raw ->
                val item = raw.jsonObject
                retired[item.string("packageName")] = item.string("generation") to item.flag("retired")
            }
            response.getValue("entries").jsonArray.forEach { raw ->
                val item = raw.jsonObject
                val candidate = item.getValue("metadata").jsonObject.candidate(receivedPermission.string("generation"))
                require(item.string("artifactId") == candidate.artifactId)
                require(candidate.size in 1..MAX_APK_SIZE && candidate.artifactId.matches(ARTIFACT_ID_REGEX))
                require(candidate.versionCode >= 0 && candidate.signatureHashes.isNotEmpty())
                val hashes = item.getValue("hashes").jsonArray.map { it.jsonPrimitive.content }
                require(hashes.isNotEmpty() && hashes.size <= 4096)
                found += CatalogEntry(candidate, hashes)
            }
            val next = response["nextKey"]?.jsonPrimitive?.content?.takeUnless { it == "null" }
            require(next == null || next != after)
            after = next
        } while (after != null)
        val control = checkNotNull(permission)
        require(found.map { it.candidate.artifactId }.distinct().size == found.size)
        return CatalogSnapshot(control.flag("enabled"), control.string("generation"), found, retired)
    }

    private suspend fun publishInstalled(snapshot: CatalogSnapshot): Boolean {
        var failed = false
        val installed = mutableListOf<LocalExtension>()
        manga.getInstalledExtensions().filter { it.loadError == null }.forEach { extension ->
            val file = MangaExtensionLoader.getExportableExtensionFile(context, extension.pkgName) ?: return@forEach
            installed += LocalExtension(
                extension.pkgName, extension.versionCode, extension.versionName, extension.name,
                extension.libVersion, extension.lang, extension.isNsfw, Stack.MANGA, extension.signatureHashes, file,
                extension.sources.map { source ->
                    CloudExtensionSource(
                        source.id,
                        source.name,
                        source.lang,
                        (source as? eu.kanade.tachiyomi.source.online.HttpSource)?.baseUrl.orEmpty(),
                    )
                },
            )
        }
        anime.getInstalledExtensions().filter { it.loadError == null }.forEach { extension ->
            val file = AnimeExtensionLoader.getExportableExtensionFile(context, extension.pkgName) ?: return@forEach
            installed += LocalExtension(
                extension.pkgName, extension.versionCode, extension.versionName, extension.name,
                extension.libVersion, extension.lang, extension.isNsfw, Stack.ANIME, extension.signatureHashes, file,
                extension.sources.map { source ->
                    CloudExtensionSource(
                        source.id,
                        source.name,
                        source.lang,
                        (source as? eu.kanade.tachiyomi.animesource.online.AnimeHttpSource)?.baseUrl.orEmpty(),
                    )
                },
                extension.isTorrent,
            )
        }
        val publishedArtifactIds = snapshot.entries.mapTo(HashSet(snapshot.entries.size)) { it.candidate.artifactId }
        installed.mapNotNull { local ->
            runCatching {
                require(local.file.length() in 1..MAX_APK_SIZE)
                val identity = listOf(
                    local.file.absolutePath,
                    local.file.length(),
                    local.file.lastModified(),
                    local.versionCode,
                ).joinToString(":")
                digests.getOrPut(identity) { local.file.digest() } to local
            }.getOrElse {
                failed = true
                null
            }
        }.groupBy { it.first }.forEach { (hash, matches) ->
            val group = matches.map { it.second }
            val pkg = group.first().packageName
            fun current() = eligible() && permissionToPublish == snapshot.generation
            if (!current() || snapshot.retirements[pkg]?.second == true) return@forEach
            val chosen = group.maxBy { it.versionCode }
            if (hash in publishedArtifactIds) return@forEach
            if (chosen.file.length() !in 1..MAX_APK_SIZE) {
                failed = true
                return@forEach
            }
            val staged = File.createTempFile("latte-extension-publish-", ".apk", context.cacheDir)
            try {
                chosen.file.inputStream().use { input -> staged.outputStream().use { output -> input.copyTo(output) } }
                require(staged.digest() == hash)
                val candidate = chosen.candidate(staged, hash, group.map { it.stack }.toSet(), snapshot.generation)
                    .copy(
                        sources = group.flatMap { it.sources }.distinctBy { it.id },
                        libVersions = group.associate { it.stack to it.libVersion },
                    )
                val valid = candidate.stacks.all { stack ->
                    when (stack) {
                        Stack.ANIME -> AnimeExtensionLoader.isValidCloudApk(
                            context,
                            staged,
                            candidate,
                            checkInstalledVersion = false,
                        )
                        Stack.MANGA -> MangaExtensionLoader.isValidCloudApk(
                            context,
                            staged,
                            candidate,
                            checkInstalledVersion = false,
                        )
                    }
                }
                require(valid) { "Installed extension changed during capture" }
                val hashes = uploadExtensionBlocks(staged, snapshot.generation, ::current)
                check(current())
                val body = request {
                    put("metadata", candidate.metadata())
                    put("hashes", JsonArray(hashes.map(::JsonPrimitive)))
                    put("permissionGeneration", snapshot.generation)
                    put("expectedRetirementGeneration", snapshot.retirements[pkg]?.first ?: "0")
                }
                val stable = JsonObject(body - "requestId")
                val response = transport.execute(
                    "/v3/extensions:publish",
                    JsonObject(stable + ("requestId" to JsonPrimitive(sha256(stable.toString().encodeToByteArray())))),
                )
                admission.validate(response)
                require(response.string("artifactId") == hash)
                check(current())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!current()) throw error
                failed = true
                logcat(LogPriority.WARN, error) { "Could not share extension $pkg" }
            } finally {
                staged.delete()
            }
        }
        return failed
    }

    private suspend fun download(candidate: CloudExtensionCandidate): File {
        fun current() = eligible() && generation == candidate.permissionGeneration
        check(current())
        val latest = readCatalog()
        val entry = latest.entries.single { it.candidate == candidate }
        require(latest.enabled && latest.generation == candidate.permissionGeneration)
        val file = File.createTempFile("latte-extension-download-", ".apk", context.cacheDir)
        try {
            file.outputStream().use { output ->
                entry.hashes.forEachIndexed { index, hash ->
                    check(current())
                    val bytes = transport.documentBytes(
                        "/v3/extensions:block",
                        request {
                            put("artifactId", candidate.artifactId)
                            put("index", index)
                            put("permissionGeneration", candidate.permissionGeneration)
                        },
                        65_536,
                    )
                    require(sha256(bytes) == hash)
                    output.write(bytes)
                    require(file.length() <= candidate.size && file.length() <= MAX_APK_SIZE)
                }
            }
            require(file.length() == candidate.size && file.digest() == candidate.sha256)
            val confirmed = readCatalog()
            require(
                confirmed.enabled &&
                    confirmed.generation == candidate.permissionGeneration &&
                    confirmed.entries.any { it.candidate == candidate },
            )
            check(current())
            return file
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    internal suspend fun uploadExtensionBlocks(
        staged: File,
        permissionGeneration: String,
        current: () -> Boolean,
    ): List<String> {
        val hashes = mutableListOf<String>()
        val seenDigests = mutableSetOf<String>()
        val overhead = uploadBatchRequest(emptyList()).encodedSize()
        var batchBytes = overhead
        var batchDecoded = 0
        var batch = mutableListOf<JsonObject>()
        suspend fun flushBatch() {
            if (batch.isEmpty()) return
            check(current())
            val body = uploadBatchRequest(batch)
            val response = transport.execute("/v3/backup-components:upload-batch", body)
            admission.validate(response)
            require(response.string("requestId") == body.string("requestId")) { "Component request mismatch" }
            val expected = batch.map { it.extensionUploadIdentity() }
            val confirmed = response.getValue("confirmations").jsonArray.map {
                it.jsonObject.extensionUploadIdentity()
            }
            require(confirmed == expected) { "Component upload confirmation mismatch" }
            check(current())
            batch = mutableListOf()
            batchBytes = overhead
            batchDecoded = 0
        }
        staged.inputStream().use { input ->
            val buffer = ByteArray(BLOCK_SIZE)
            while (true) {
                var size = 0
                while (size < buffer.size) {
                    val read = input.read(buffer, size, buffer.size - size)
                    if (read < 0) break
                    size += read
                }
                if (size == 0) break
                check(current())
                val bytes = buffer.copyOf(size)
                val digest = sha256(bytes)
                hashes += digest
                if (!seenDigests.add(digest)) continue
                val encoded = buildJsonObject {
                    put("kind", CloudBackupKind.EXTENSION_APKS.name)
                    put("permissionGeneration", permissionGeneration)
                    put("sha256", digest)
                    put("bytesBase64", Base64.getEncoder().encodeToString(bytes))
                }
                if (!admission.supportsComponentBatchUploads) {
                    val response = transport.execute(
                        "/v3/backup-components:upload",
                        request { encoded.forEach { (key, value) -> put(key, value) } },
                    )
                    admission.validate(response)
                } else {
                    val added = encoded.encodedSize() + if (batch.isEmpty()) 0 else 1
                    if (batch.isNotEmpty() &&
                        (
                            batch.size == LatteBackupComponents.MAX_CHANGES ||
                                batchBytes + added > LatteBackupComponents.MAX_REQUEST_BYTES ||
                                batchDecoded + size > MAX_BATCH_UPLOAD_BYTES
                            )
                    ) {
                        flushBatch()
                    }
                    batchBytes += encoded.encodedSize() + if (batch.isEmpty()) 0 else 1
                    batchDecoded += size
                    batch += encoded
                }
            }
        }
        flushBatch()
        return hashes
    }

    private fun uploadBatchRequest(uploads: List<JsonObject>): JsonObject = request {
        put("uploads", JsonArray(uploads))
    }

    private fun JsonObject.extensionUploadIdentity() = Triple(
        string("kind"),
        get("permissionGeneration")?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
        string("sha256"),
    )

    private fun request(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("fence", admission.fence())
        put("installationId", installationId)
        put("requestId", UUID.randomUUID().toString())
        block()
    }

    private data class CatalogEntry(val candidate: CloudExtensionCandidate, val hashes: List<String>)
    private data class CatalogSnapshot(
        val enabled: Boolean,
        val generation: String,
        val entries: List<CatalogEntry>,
        val retirements: Map<String, Pair<String, Boolean>>,
    )

    private data class LocalExtension(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val name: String,
        val libVersion: Double,
        val lang: String,
        val isNsfw: Boolean,
        val stack: Stack,
        val signatures: Set<String>,
        val file: File,
        val sources: List<CloudExtensionSource>,
        val isTorrent: Boolean = false,
    ) {
        fun candidate(file: File, hash: String, stacks: Set<Stack>, generation: String): CloudExtensionCandidate {
            val info =
                checkNotNull(
                    Injekt.get<android.app.Application>().packageManager.getPackageArchiveInfo(file.absolutePath, 0),
                )
            val abis = ZipFile(file).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                    .map { it.substringAfter("lib/").substringBefore('/') }.toSet()
            }
            return CloudExtensionCandidate(
                hash, packageName, versionCode, versionName, name, libVersion, lang, isNsfw,
                stacks, signatures, hash, file.length(), generation, info.applicationInfo?.minSdkVersion ?: 26,
                abis, sources, isTorrent,
            )
        }
    }

    companion object {
        internal const val EXTENSION_SYNC_INTERVAL_MS = 5 * 60_000L
        internal const val EXTENSION_REFRESH_DEBOUNCE_MS = 1_500L
        private const val MAINTENANCE_BACKOFF_INITIAL_MS = 1_000L
        private const val MAINTENANCE_BACKOFF_MAX_MS = 15_000L
        private const val BLOCK_SIZE = 65_536
        private const val MAX_BATCH_UPLOAD_BYTES = 393_216
        private const val MAX_APK_SIZE = 67_108_864L
        private val ARTIFACT_ID_REGEX = Regex("[a-f0-9]{64}")
    }
}

internal fun File.digest(): String = inputStream().use { input ->
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65_536)
    while (true) {
        val size = input.read(buffer)
        if (size < 0) break
        digest.update(buffer, 0, size)
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.content.toBooleanStrict()

internal fun CloudExtensionCandidate.metadata() = buildJsonObject {
    put("packageName", packageName)
    put("versionCode", versionCode)
    put("versionName", versionName)
    put("name", name)
    put("libVersion", libVersion)
    put("libVersions", JsonObject(libVersions.mapKeys { it.key.name }.mapValues { JsonPrimitive(it.value) }))
    put("lang", lang)
    put("isNsfw", isNsfw)
    put("isTorrent", isTorrent)
    put("stacks", JsonArray(stacks.sortedBy { it.name }.map { JsonPrimitive(it.name) }))
    put("signatureHashes", JsonArray(signatureHashes.sorted().map(::JsonPrimitive)))
    put("sha256", sha256)
    put("size", size)
    put("minSdk", minSdk)
    put("abis", JsonArray(abis.sorted().map(::JsonPrimitive)))
    put(
        "sources",
        JsonArray(
            sources.map { source ->
                buildJsonObject {
                    put("id", source.id)
                    put("name", source.name)
                    put("lang", source.lang)
                    put("baseUrl", source.baseUrl)
                }
            },
        ),
    )
}

internal fun JsonObject.candidate(generation: String): CloudExtensionCandidate = CloudExtensionCandidate(
    artifactId = string("sha256"),
    packageName = string("packageName"),
    versionCode = long("versionCode"),
    versionName = string("versionName"),
    name = string("name"),
    libVersion = getValue("libVersion").jsonPrimitive.content.toDouble(),
    libVersions = get("libVersions")?.jsonObject?.map { (stack, version) ->
        Stack.valueOf(stack) to version.jsonPrimitive.content.toDouble()
    }?.toMap().orEmpty(),
    lang = string("lang"),
    isNsfw = flag("isNsfw"),
    isTorrent = get("isTorrent")?.jsonPrimitive?.content?.toBooleanStrict() ?: false,
    stacks = getValue("stacks").jsonArray.map { Stack.valueOf(it.jsonPrimitive.content) }.toSet(),
    signatureHashes = getValue("signatureHashes").jsonArray.map { it.jsonPrimitive.content }.toSet(),
    sha256 = string("sha256"),
    size = long("size"),
    permissionGeneration = generation,
    minSdk = long("minSdk").toInt(),
    abis = getValue("abis").jsonArray.map { it.jsonPrimitive.content }.toSet(),
    sources = getValue("sources").jsonArray.map { raw ->
        raw.jsonObject.let {
            CloudExtensionSource(it.long("id"), it.string("name"), it.string("lang"), it.string("baseUrl"))
        }
    },
)
