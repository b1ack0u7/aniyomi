package eu.kanade.tachiyomi.extension.sync

import android.content.Context
import android.util.AtomicFile
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object ExtensionInstallQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installation = Mutex()
    private val nextId = AtomicLong(System.currentTimeMillis() * 1_000)
    private val activeBatches = AtomicInteger(0)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val completions = ConcurrentHashMap<Long, CompletableDeferred<InstallStep>>()
    private val active = ConcurrentHashMap<String, Record>()
    private val cancelInstallers = ConcurrentHashMap<String, () -> Unit>()
    private val mutableState = MutableStateFlow<Map<String, InstallStep>>(emptyMap())
    val state = mutableState.asStateFlow()
    private var journal: AtomicFile? = null
    private var context: Context? = null

    @Synchronized
    fun initialize(context: Context) {
        if (journal != null) return
        this.context = context.applicationContext
        journal = AtomicFile(File(context.noBackupFilesDir, "extension-sync-installs.json"))
        runCatching {
            if (checkNotNull(journal).baseFile.exists()) {
                val records = Json.parseToJsonElement(checkNotNull(journal).readFully().decodeToString()) as JsonArray
                records.forEach { raw ->
                    val item = raw.jsonObject
                    val record = Record(
                        item.getValue("package").jsonPrimitive.content,
                        item.getValue("artifact").jsonPrimitive.content,
                        item.getValue("sha256").jsonPrimitive.content,
                        Stack.valueOf(item.getValue("stack").jsonPrimitive.content),
                        item.getValue("id").jsonPrimitive.content.toLong(),
                        item["permission"]?.jsonPrimitive?.content.orEmpty(),
                        -1,
                        item["cloud"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true,
                    )
                    val step = if (matchesInstalled(record)) InstallStep.Installed else InstallStep.Error
                    mutableState.update { it + (record.packageName to step) }
                }
            }
        }
        persist()
        scope.launch {
            combine(ExtensionSyncRegistry.candidates, ExtensionSyncRegistry.authority) { candidates, epoch ->
                candidates to epoch
            }.collect { (candidates, epoch) ->
                active.values.filter { record ->
                    record.cloud &&
                        (
                            record.epoch != epoch ||
                                candidates.none {
                                    it.artifactId == record.artifactId &&
                                        it.permissionGeneration == record.permissionGeneration
                                }
                            )
                }
                    .forEach { cancel(it.packageName) }
            }
        }
    }

    fun hasActiveInstalls(): Boolean = active.isNotEmpty() || activeBatches.get() > 0

    suspend fun <T> withInstallBatch(block: suspend () -> T): T {
        synchronized(this) { activeBatches.incrementAndGet() }
        try {
            return block()
        } finally {
            val drained = synchronized(this) {
                activeBatches.decrementAndGet() == 0 && active.isEmpty()
            }
            if (drained) {
                ExtensionSyncRegistry.requestRefresh?.invoke()
            }
        }
    }

    fun enqueue(
        context: Context,
        candidate: CloudExtensionCandidate,
        stack: Stack,
        validate: (File) -> Boolean,
        install: (Long, File) -> Unit,
        cancelInstaller: (Long) -> Unit,
    ) {
        val authority = ExtensionSyncRegistry.token(candidate)
        enqueueArtifact(
            context, candidate, stack, validate, install, cancelInstaller, authority,
            eligible = { ExtensionSyncRegistry.isCurrent(candidate, authority) },
            fetch = { ExtensionSyncRegistry.download(candidate) },
        )
    }

    suspend fun installLocal(
        context: Context,
        candidate: CloudExtensionCandidate,
        stack: Stack,
        file: File,
        eligible: () -> Boolean,
        validate: (File) -> Boolean,
        install: (Long, File) -> Unit,
        cancelInstaller: (Long) -> Unit,
        onRequested: () -> Unit = {},
    ): InstallStep {
        val handle = enqueueArtifact(
            context, candidate, stack, validate, install, cancelInstaller, null, eligible,
            fetch = {
                val copy = File.createTempFile("extension-backup-install-", ".apk", context.cacheDir)
                try {
                    file.inputStream().use { input -> copy.outputStream().use { output -> input.copyTo(output) } }
                    copy
                } catch (error: Exception) {
                    copy.delete()
                    throw error
                }
            },
            onRequested = onRequested,
        ) ?: throw ExtensionInstallationBusy()
        return try {
            handle.result.await()
        } catch (cancelled: CancellationException) {
            if (active[candidate.packageName]?.id == handle.id) cancel(candidate.packageName)
            throw cancelled
        }
    }

    private fun enqueueArtifact(
        context: Context,
        candidate: CloudExtensionCandidate,
        stack: Stack,
        validate: (File) -> Boolean,
        install: (Long, File) -> Unit,
        cancelInstaller: (Long) -> Unit,
        authority: Long?,
        eligible: () -> Boolean,
        fetch: suspend () -> File,
        onRequested: () -> Unit = {},
    ): Handle? {
        initialize(context)
        synchronized(this) {
            if (jobs[candidate.packageName]?.isCompleted == false) return null
            check(eligible())
            val record = Record(
                candidate.packageName,
                candidate.artifactId,
                candidate.sha256,
                stack,
                nextId.incrementAndGet(),
                candidate.permissionGeneration,
                authority ?: -1,
                authority != null,
            )
            val handle = Handle(record.id, CompletableDeferred())
            active[candidate.packageName] = record
            mutableState.update { it + (candidate.packageName to InstallStep.Pending) }
            persist()
            val job = scope.launch {
                var downloaded: File? = null
                var finalStep = InstallStep.Error
                try {
                    installation.withLock {
                        check(eligible())
                        if (matchesInstalled(record)) {
                            finalStep = InstallStep.Installed
                            return@withLock
                        }
                        mutableState.update { it + (candidate.packageName to InstallStep.Downloading) }
                        downloaded = fetch()
                        check(validate(checkNotNull(downloaded))) { "Extension APK failed verification" }
                        check(eligible())
                        val completion = CompletableDeferred<InstallStep>()
                        completions[record.id] = completion
                        cancelInstallers[candidate.packageName] = { cancelInstaller(record.id) }
                        mutableState.update { it + (candidate.packageName to InstallStep.Installing) }
                        withContext(Dispatchers.Main.immediate) {
                            check(eligible())
                            install(record.id, checkNotNull(downloaded))
                        }
                        onRequested()
                        val result = withTimeout(900_000) {
                            while (!completion.isCompleted) {
                                delay(250)
                                check(eligible())
                            }
                            completion.await()
                        }
                        finalStep = if (result == InstallStep.Installed) {
                            if (matchesInstalled(record)) InstallStep.Installed else InstallStep.Error
                        } else {
                            result
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    finalStep = InstallStep.Error
                } catch (cancelled: CancellationException) {
                    finalStep = InstallStep.Idle
                    throw cancelled
                } catch (_: Exception) {
                    finalStep = InstallStep.Error
                } finally {
                    if (finalStep != InstallStep.Installed) {
                        runCatching { cancelInstallers[record.packageName]?.invoke() }
                    }
                    mutableState.update { it + (candidate.packageName to finalStep) }
                    downloaded?.delete()
                    completions.remove(record.id)
                    cancelInstallers.remove(candidate.packageName)
                    var drained = false
                    try {
                        synchronized(this@ExtensionInstallQueue) {
                            active.remove(candidate.packageName, record)
                            try {
                                persist()
                            } finally {
                                drained = active.isEmpty() && activeBatches.get() == 0
                            }
                        }
                    } finally {
                        handle.result.complete(finalStep)
                        if (drained) {
                            ExtensionSyncRegistry.requestRefresh?.invoke()
                        }
                    }
                }
            }
            jobs[candidate.packageName] = job
            return handle
        }
    }

    fun cancel(packageName: String) {
        cancelInstallers.remove(packageName)?.invoke()
        jobs[packageName]?.cancel()
        mutableState.update { it + (packageName to InstallStep.Idle) }
    }

    fun updateInstallStep(id: Long, step: InstallStep): Boolean {
        val record = active.values.firstOrNull { it.id == id } ?: return false
        if (step.isCompleted()) {
            completions[id]?.complete(step)
        } else {
            mutableState.update { it + (record.packageName to step) }
        }
        return true
    }

    private fun matchesInstalled(record: Record): Boolean {
        val context = context ?: return false
        val file = when (record.stack) {
            Stack.ANIME -> AnimeExtensionLoader.getEffectiveExtensionFile(context, record.packageName)
            Stack.MANGA -> MangaExtensionLoader.getEffectiveExtensionFile(context, record.packageName)
        } ?: return false
        return runCatching { sha256(file) == record.sha256 }.getOrDefault(false)
    }

    @Synchronized
    private fun persist() {
        val journal = journal ?: return
        val encoded = JsonArray(
            active.values.map { record ->
                buildJsonObject {
                    put("package", record.packageName)
                    put("artifact", record.artifactId)
                    put("sha256", record.sha256)
                    put("stack", record.stack.name)
                    put("id", record.id)
                    put("permission", record.permissionGeneration)
                    put("cloud", record.cloud)
                }
            },
        ).toString().encodeToByteArray()
        val output = journal.startWrite()
        try {
            output.write(encoded)
            journal.finishWrite(output)
        } catch (error: Exception) {
            journal.failWrite(output)
            throw error
        }
    }

    private data class Record(
        val packageName: String,
        val artifactId: String,
        val sha256: String,
        val stack: Stack,
        val id: Long,
        val permissionGeneration: String,
        val epoch: Long,
        val cloud: Boolean,
    )

    private data class Handle(val id: Long, val result: CompletableDeferred<InstallStep>)
}

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class ExtensionInstallationBusy : IllegalStateException("An extension installation is already active")
