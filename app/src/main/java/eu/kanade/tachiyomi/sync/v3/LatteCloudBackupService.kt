package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import android.util.AtomicFile
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.domain.sync.RestorePublicationInvalidated
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import eu.kanade.tachiyomi.data.backup.BackupEntryType
import eu.kanade.tachiyomi.data.backup.BackupWriter
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCopy
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupOverview
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRead
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupRestoredReview
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupService
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupV1
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsResolution
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncException
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncPhase
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.data.backup.cloud.SettingsTransfer
import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import eu.kanade.tachiyomi.data.backup.cloud.forAutomaticSharedSettings
import eu.kanade.tachiyomi.data.backup.cloud.hasDevicePlaybackSettings
import eu.kanade.tachiyomi.data.backup.cloud.localizeCloudSetting
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.cloud.settingsTransfer
import eu.kanade.tachiyomi.data.backup.cloud.withSharedCategorySettings
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupChoice
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntryId
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPlan
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublication
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupPublicationSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import okio.buffer
import okio.gzip
import okio.sink
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.Instant

internal class LatteCloudBackupService(
    private val context: Context,
    private val runtime: LibrarySyncRuntime,
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    private val collectionId: String,
    private val isCurrentSession: () -> Boolean,
) : CloudBackupService {
    override val supportsExtensionStore: Boolean
        get() = admission.supportsExtensionStore

    private val metrics = LatteBackupMetrics()
    private val codec = CloudBackupCodec(
        Injekt.get<ProtoBuf>(),
        onEncodedComponent = metrics::encoded,
        supportsExtensionStore = admission.supportsExtensionStore,
    )
    private val components = LatteBackupComponents(transport, admission, installationId, metrics, ::current)
    private val transfer = LatteBackupTransfer(transport, admission, installationId, ::current)
    private val namespace = "latte-backup-v3-" + sha256(
        "${admission.environment}\u0000${admission.recoveryGeneration}\u0000${admission.accountId}".encodeToByteArray(),
    )
    private val baseline = LatteComponentBaseline(
        context.noBackupFilesDir,
        namespace,
        "components",
        onPersistence = metrics::persistence,
    )
    private val publicationStore = LatteAtomicComponentPublicationStore(
        context.noBackupFilesDir,
        namespace,
        metrics::persistence,
    )
    private val settingsBaseline = LatteComponentBaseline(context.noBackupFilesDir, namespace, "settings")
    private val settings = CloudSettingsLocal(context, codec)
    private val mutex = Mutex()
    private var operationPrivacyGeneration = -1L

    private fun current(): Boolean = isCurrentSession() &&
        runtime.ownsCloudBackup(this) &&
        ContentPrivacyBoundary.generation == operationPrivacyGeneration &&
        !ContentPrivacyBoundary.isChanging

    private suspend fun <T> operation(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            operationPrivacyGeneration = ContentPrivacyBoundary.generation
            check(current())
            block().also { check(current()) }
        }
    }

    private suspend fun <T> measuredPublication(block: suspend () -> T): T {
        val queued = System.nanoTime()
        return operation {
            metrics.begin()
            metrics.add("operationWaitNanos", System.nanoTime() - queued)
            var success = false
            try {
                block().also { success = true }
            } finally {
                val summary = metrics.finish(success)
                logcat(LogPriority.INFO) { "CloudBackupPerformance operation=restorePublication $summary" }
            }
        }
    }

    internal suspend fun bootstrapIncognitoExtensions(
        isCurrent: () -> Boolean = { true },
    ): Boolean = operation {
        val result = retryCloudSettingsSync({ current() && isCurrent() }) {
            bootstrapIncognitoExtensionsOnce(
                codec = codec,
                settings = settings,
                components = components,
                settingsBaseline = settingsBaseline,
                eligible = { current() && isCurrent() },
                onSelfPrivacyWrite = ::reanchorSelfPrivacyWrite,
            )
        }
        !result.retryPending && !result.failed
    }

    private fun reanchorSelfPrivacyWrite(before: Long, after: Long) {
        if (after == before + 2L &&
            operationPrivacyGeneration == before &&
            ContentPrivacyBoundary.generation == after &&
            !ContentPrivacyBoundary.isChanging
        ) {
            operationPrivacyGeneration = after
        }
    }

    override suspend fun syncSettings(
        isCurrent: () -> Boolean,
        resolution: CloudSettingsResolution?,
    ): CloudSettingsSyncStatus = operation {
        retryCloudSettingsSync({ current() && isCurrent() }) { syncSettingsOnce(isCurrent, resolution) }
    }

    private suspend fun syncSettingsOnce(
        isCurrent: () -> Boolean,
        resolution: CloudSettingsResolution?,
    ): CloudSettingsSyncStatus = syncCloudSettingsOnce(
        codec = codec,
        settings = settings,
        components = components,
        settingsBaseline = settingsBaseline,
        namespace = namespace,
        settingsKinds = if (admission.supportsExtensionStore) SETTINGS_KINDS else LEGACY_SETTINGS_KINDS,
        discardStalePending = ::discardStalePending,
        eligible = { current() && isCurrent() },
        resolution = resolution,
        onSelfPrivacyWrite = ::reanchorSelfPrivacyWrite,
    )

    override suspend fun create(options: BackupOptions): CloudBackupCopy {
        val waiting = System.nanoTime()
        runtime.awaitCloudBackupSync()
        val waitNanos = System.nanoTime() - waiting
        val queued = System.nanoTime()
        return operation {
            metrics.begin()
            metrics.add("awaitSyncNanos", waitNanos)
            metrics.add("operationWaitNanos", System.nanoTime() - queued)
            var success = false
            try {
                check(current())
                val file = File(context.noBackupFilesDir, "$namespace-pending.tachibk")
                val pending = AtomicFile(File(context.noBackupFilesDir, "$namespace-pending-upload"))
                if (pending.baseFile.exists()) {
                    val containsDeviceSettings = BackupDecoder(context)
                        .openReader(file.inputStream(), false, true, 268_435_456)
                        .use { it.readMetadata().hasDevicePlaybackSettings() }
                    if (containsDeviceSettings) {
                        pending.delete()
                        file.delete()
                    } else {
                        val intent = Json.parseToJsonElement(pending.readFully().decodeToString()).jsonObject
                        val resumed = uploadPending(
                            file,
                            intent.getValue("cuts").jsonArray,
                            intent.getValue("permissions").jsonObject,
                            pending,
                        )
                        file.delete()
                        success = true
                        return@operation copy(resumed)
                    }
                }
                metrics.timed("recoverPublication") { componentPublication().recover() }
                var state = metrics.timed("componentInventory") { components.state(codec.kinds(options)) }
                for (kind in codec.kinds(options).intersect(LatteComponentState.OPT_INS)) {
                    if (!state.enabled(kind)) {
                        components.control(state, kind, true)
                        state = components.state(codec.kinds(options))
                    }
                }
                runtime.confirmCloudBackupCut(state.heads())
                val model = metrics.timed("projection") { projection(state, codec.kinds(options)) }
                val captured = metrics.timed("localCapture") {
                    BackupCreator(context, isAutoBackup = false).captureForCloud(options)
                }
                val supplemental = metrics.timed("supplemental") { model.supplemental(captured) }
                val encoded = metrics.timed("encodeComponents") { codec.encode(supplemental, options) }
                metrics.timed("publishComponents") { publish(encoded, state) }
                val fresh = metrics.timed("verifyCut") { components.state(codec.kinds(options)) }
                require(fresh.cuts == state.cuts) { "Sync cut changed during backup capture" }
                runtime.confirmCloudBackupCut(fresh.heads())
                val assembled = metrics.timed("reconstruct") { model.reconstruct(supplemental) }
                metrics.timed("encodeFile") {
                    file.sink().gzip().buffer().use { output ->
                        val writer = BackupWriter(output, Injekt.get())
                        assembled.backupManga.forEach(writer::writeEntry)
                        assembled.backupAnime.forEach(writer::writeAnimeEntry)
                        writer.writeMetadata(assembled.copy(backupManga = emptyList(), backupAnime = emptyList()))
                        check(!writer.isEmpty)
                    }
                }
                metrics.add("backupFileBytes", file.length())
                val permissions = JsonObject(
                    LatteComponentState.OPT_INS.filter { it in codec.kinds(options) }
                        .associate { it.name to JsonPrimitive(requireNotNull(fresh.permission(it))) },
                )
                val backupCuts = kotlinx.serialization.json.JsonArray(
                    fresh.cuts.map { raw ->
                        val cut = raw.jsonObject
                        buildJsonObject {
                            put("scopeId", cut.string("scopeId"))
                            put("epoch", cut.string("epoch"))
                            put("privacyGeneration", cut.long("privacyGeneration"))
                            put("cutRevision", cut.long("cutRevision"))
                        }
                    },
                )
                val result = metrics.timed("transferFile") { uploadPending(file, backupCuts, permissions, pending) }
                file.delete()
                success = true
                copy(result)
            } finally {
                val summary = metrics.finish(success)
                logcat(LogPriority.INFO) { "CloudBackupPerformance operation=create $summary" }
            }
        }.also { LatteDailyBackupWorker.completed(context) }
    }

    override suspend fun list(): CloudBackupOverview = operation {
        val state = components.state(emptySet())
        discardStalePending(state)
        LatteDailyBackupWorker.schedule(context, state.daily)
        CloudBackupOverview(
            transfer.list().map(::copy),
            state.daily,
            state.enabled(CloudBackupKind.PRIVATE_SETTINGS),
            state.enabled(CloudBackupKind.EXTENSION_APKS),
        )
    }

    override suspend fun read(
        copyId: String?,
        privateSettings: Boolean,
        extensions: Boolean,
    ): CloudBackupRead = operation {
        val options = BackupOptions(
            sourceSettings = privateSettings,
            privateSettings = privateSettings,
            extensions = extensions,
        )
        val kinds = codec.kinds(options)
        val state = components.state(kinds)
        val backup: Backup
        val identity: String
        if (copyId == null) {
            val liveDescriptors = state.descriptors.values.filter {
                it.hashes.isNotEmpty() && state.enabled(it.ref.kind)
            }
            val legacyPayloads = if (
                admission.supportsExtensionStore &&
                options.extensionRepoSettings &&
                liveDescriptors.none { it.ref.kind == CloudBackupKind.EXTENSION_STORE }
            ) {
                val legacyKinds = setOf(CloudBackupKind.EXTENSION_REPOSITORY)
                val legacyState = components.state(legacyKinds)
                val legacyDescriptors = legacyState.descriptors.values.filter {
                    it.ref.kind == CloudBackupKind.EXTENSION_REPOSITORY && it.hashes.isNotEmpty()
                }
                if (legacyDescriptors.isEmpty()) {
                    emptyList()
                } else {
                    val loaded = components.readAll(legacyState, legacyDescriptors)
                    require(components.state(legacyKinds).value == legacyState.value) { "Current backup cut changed" }
                    loaded
                }
            } else {
                emptyList()
            }
            val payloads = components.readAll(state, liveDescriptors) + legacyPayloads
            backup = projection(state, kinds).reconstruct(codec.decode(payloads.asSequence()))
            require(components.state(kinds).value == state.value) { "Current backup cut changed" }
            identity = identity(state.value, privateSettings, extensions)
        } else {
            LibrarySyncV3Platform.awaitStartupCacheCleanup()
            val file = File.createTempFile("latte-backup-read-", ".tachibk", context.cacheDir)
            try {
                val manifest = transfer.download(copyId, file)
                val parsed = parse(file)
                val localCodec = CloudBackupCodec(Injekt.get<ProtoBuf>(), supportsExtensionStore = true)
                backup = localCodec.decode(localCodec.encode(parsed, options).asSequence())
                identity = identity(manifest, privateSettings, extensions)
            } finally {
                file.delete()
            }
        }
        check(current())
        CloudBackupRead(
            backup,
            copyId,
            identity,
            privateSettings,
            extensions,
            state.descriptors.map { it.key.kind to it.key.key to it.value.hashes }.toMap(),
            LatteComponentState.OPT_INS.filter { state.enabled(it) }.associateWith {
                requireNotNull(state.permission(it))
            },
        )
    }

    override suspend fun validate(read: CloudBackupRead) = operation {
        check(current())
        val value = if (read.id == null) {
            components.state(
                codec.kinds(
                    BackupOptions(
                        sourceSettings = read.includePrivateSettings,
                        privateSettings = read.includePrivateSettings,
                        extensions = read.includeExtensions,
                    ),
                ),
            ).value
        } else {
            transfer.open(read.id)
        }
        require(
            identity(
                value,
                read.includePrivateSettings,
                read.includeExtensions,
            ) == read.identity,
        ) { "Backup review expired" }
    }

    override suspend fun publishRestored(
        plan: ReviewedBackupPlan,
        accepted: Set<ReviewedBackupEntryId>,
        read: CloudBackupRead?,
    ) {
        if (accepted.isEmpty()) return
        runtime.awaitCloudBackupSync()
        measuredPublication {
            componentPublication().recover()
            val selected = ReviewedBackupPublicationSelection.forRestore(plan, accepted, read)
            val state = components.state(codec.kinds(selected.options))
            runtime.confirmCloudBackupCut(state.heads())
            val capture = metrics.timed("localCapture") { selected.capture(context) }
            val supplemental = projection(state, codec.kinds(selected.options)).supplemental(capture)
            publish(codec.encodeRestored(supplemental, selected.options, accepted), state, read?.observed.orEmpty())
        }
    }

    override suspend fun publishRestored(
        publication: ReviewedBackupPublication,
        isCurrent: () -> Boolean,
    ): Set<CloudBackupComponentRef> = measuredPublication {
        val eligible = { current() && isCurrent() }
        check(eligible())
        if (!ownsRestore(publication)) throw RestorePublicationInvalidated()
        componentPublication(eligible).recover()
        val selected = requireNotNull(publication.selection)
        val state = components.state(codec.kinds(selected.options))
        runtime.confirmCloudBackupCut(state.heads(), publication.cut)
        val capture = metrics.timed("localCapture") { selected.capture(context) }
        val local = codec.encodeRestored(capture, selected.options, selected.entries).associateBy { it.ref }
        val review = mutableSetOf<CloudBackupComponentRef>()
        val safe = selected.components.filter { version ->
            val ref = version.ref
            val unchanged = local[ref]?.payload?.let(::sha256) == version.localHash
            val permitted = state.enabled(ref.kind) &&
                (
                    ref.kind !in LatteComponentState.OPT_INS ||
                        state.permission(ref.kind) == selected.permissionGenerations[ref.kind]
                    )
            if (!unchanged || !permitted) review += ref
            unchanged && permitted
        }.associateBy { it.ref }
        if (safe.isEmpty()) return@measuredPublication review
        val supplemental = projection(state, codec.kinds(selected.options)).supplemental(capture)
        val payloads = codec.encodeRestored(supplemental, selected.options, selected.entries).filter { it.ref in safe }
        publish(payloads, state, eligible = eligible, pinned = safe, onConflict = { review += it })
        review
    }

    override fun ownsRestore(publication: ReviewedBackupPublication): Boolean = isCurrentSession() &&
        runtime.ownsCloudBackup(this) &&
        !ContentPrivacyBoundary.isChanging &&
        publication.cut.accountId == admission.accountId &&
        publication.cut.collectionId == collectionId

    override suspend fun reviewRestored(
        publication: ReviewedBackupPublication,
    ): List<CloudBackupRestoredReview> = operation {
        if (!ownsRestore(publication)) throw RestorePublicationInvalidated()
        val selected = requireNotNull(publication.selection)
        val state = components.state(codec.kinds(selected.options))
        require(publication.cut.stacks.all { (stack, writer) -> state.scope(stack).dataEpoch == writer.epoch })
        val local = codec.encodeRestored(
            selected.capture(context),
            selected.options,
            selected.entries,
        ).associateBy { it.ref }
        selected.components.filter { it.ref in publication.requiresReview }.map { previous ->
            val ref = previous.ref
            val component = local[ref]
            val localHash = component?.payload?.let(::sha256)
            val cloud = state.descriptors[ref]?.hashes
            CloudBackupRestoredReview(
                ref,
                component?.let(codec::label).orEmpty(),
                localHash != previous.localHash,
                !previous.cloudReviewed || cloud != previous.reviewedCloudBlocks,
                localHash?.takeIf { state.enabled(ref.kind) }?.let {
                    previous.copy(localHash = it, reviewedCloudBlocks = cloud, cloudReviewed = true)
                },
                state.permission(ref.kind).takeIf { state.enabled(ref.kind) },
            )
        }
    }

    override suspend fun setDaily(enabled: Boolean) = operation {
        components.daily(enabled)
        LatteDailyBackupWorker.schedule(context, enabled)
    }
    override suspend fun revokePrivateSettings() = revoke(CloudBackupKind.PRIVATE_SETTINGS)
    override suspend fun revokeExtensions() = revoke(CloudBackupKind.EXTENSION_APKS)

    private suspend fun revoke(kind: CloudBackupKind) = operation {
        val state = components.state(setOf(kind))
        components.control(state, kind, false)
        publicationStore.clear()
        val shared = baseline.read().filterKeys { it.kind != kind }
        baseline.write(shared)
        baseline.compact()
        File(context.noBackupFilesDir, "$namespace-pending.tachibk").delete()
        AtomicFile(File(context.noBackupFilesDir, "$namespace-pending-upload")).delete()
    }

    private fun componentPublication(eligible: () -> Boolean = ::current) = LatteComponentPublication(
        components,
        publicationStore,
        { changes ->
            val started = System.nanoTime()
            try {
                baseline.update(changes)
            } finally {
                metrics.add("checkpointNanos", System.nanoTime() - started)
            }
        },
        { eligible() && current() },
        metrics,
    )

    private suspend fun publish(
        payloads: List<CloudBackupComponent>,
        state: LatteComponentState,
        observed: Map<Pair<CloudBackupKind, String>, List<String>> = emptyMap(),
        eligible: () -> Boolean = ::current,
        pinned: Map<CloudBackupComponentRef, ReviewedBackupPublicationSelection.Version> = emptyMap(),
        onConflict: ((CloudBackupComponentRef) -> Unit)? = null,
    ) {
        componentPublication(eligible).publishSelected(
            state,
            payloads.asSequence(),
            baseline,
            reviewed = { ref ->
                val version = pinned[ref]
                if (version?.cloudReviewed == true) version.reviewedCloudBlocks else observed[ref.kind to ref.key]
            },
            onConflict = onConflict,
        )
    }

    private suspend fun uploadPending(
        file: File,
        cuts: kotlinx.serialization.json.JsonArray,
        permissions: JsonObject,
        pending: AtomicFile,
    ): JsonObject = try {
        transfer.upload(file, cuts, permissions, pending)
    } catch (error: Throwable) {
        val rejected = (error as? LatteSyncFailure)?.code in setOf(
            "privacy-changed",
            "generation-changed",
            "epoch-changed",
            "forbidden",
            "not-found",
            "recovery-review-required",
            "artifact-unavailable",
        )
        if (!current() || rejected) {
            file.delete()
            pending.delete()
        }
        throw error
    }

    private fun discardStalePending(state: LatteComponentState) {
        val pending = AtomicFile(File(context.noBackupFilesDir, "$namespace-pending-upload"))
        if (!pending.baseFile.exists()) return
        val intent = Json.parseToJsonElement(pending.readFully().decodeToString()).jsonObject
        val cuts = state.cuts.map { it.jsonObject }.associateBy { it.string("scopeId") }
        val staleCut = intent.getValue("cuts").jsonArray.any { raw ->
            val prior = raw.jsonObject
            val current = cuts[prior.string("scopeId")]
            current == null ||
                current.string("epoch") != prior.string("epoch") ||
                current.long("privacyGeneration") != prior.long("privacyGeneration")
        }
        val stalePermission = intent.getValue("permissions").jsonObject.any { (kind, generation) ->
            val permission = CloudBackupKind.valueOf(kind)
            !state.enabled(permission) || state.permission(permission) != generation.jsonPrimitive.content
        }
        if (staleCut || stalePermission) {
            File(context.noBackupFilesDir, "$namespace-pending.tachibk").delete()
            pending.delete()
        }
    }

    private suspend fun projection(state: LatteComponentState, kinds: Set<CloudBackupKind>): CloudBackupV1 {
        val operations = mutableListOf<aniyomi.domain.sync.causal.Operation>()
        val cancelled = mutableSetOf<String>()
        Stack.entries.forEach { stack ->
            if (state.head(stack) > 0) {
                val cut = LatteSnapshotTransfer(
                    context,
                    transport,
                    admission,
                    installationId,
                    stack,
                    state.scope(stack),
                    state.head(stack),
                    ::current,
                ).download()
                operations += cut.snapshot.map { it.operation }
                cancelled += cut.snapshotControls.filter { it.receipt.outcome == PrivacyControlOutcome.CANCELLED }
                    .map { it.request.marker.operation.operationId }
            }
        }
        return CloudBackupV1(operations, cancelled, kinds)
    }

    private fun identity(value: JsonObject, privateSettings: Boolean, extensions: Boolean): String = sha256(
        "$namespace:$privateSettings:$extensions:$value".encodeToByteArray(),
    )

    private fun copy(value: JsonObject) = CloudBackupCopy(
        value.string("backupId"),
        Instant.parse(value.string("createdAt")),
    )

    private fun parse(file: File): Backup {
        val manga = mutableListOf<BackupManga>()
        val anime = mutableListOf<BackupAnime>()
        return BackupDecoder(context).openReader(file.inputStream(), false, true, 268_435_456).use { reader ->
            while (true) {
                when (reader.nextEntry()) {
                    BackupEntryType.MANGA -> manga += reader.readMangaEntry()
                    BackupEntryType.ANIME -> anime += reader.readAnimeEntry()
                    null -> break
                }
            }
            reader.readMetadata().copy(backupManga = manga, backupAnime = anime)
        }
    }

    companion object {
        fun clearPendingCaches(context: Context) {
            context.noBackupFilesDir.listFiles()?.filter { isPendingBackupCacheFile(it.name) }
                ?.forEach { it.delete() }
        }

        private val SETTINGS_KINDS = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE)
        private val LEGACY_SETTINGS_KINDS = setOf(CloudBackupKind.APP_SETTING)
    }
}

private fun CloudBackupComponent.hashes(): List<String> = componentBlockHashes(payload)

private val PENDING_BACKUP_CACHE_FILE_REGEX =
    Regex("""latte-backup-v3-[0-9a-f]{64}-pending(?:\.tachibk|-(?:upload|components)(?:\.bak|\.new)?)""")

internal fun isPendingBackupCacheFile(name: String): Boolean = PENDING_BACKUP_CACHE_FILE_REGEX.matches(name)

private data class PendingPublishSetting(
    val ref: CloudBackupComponentRef,
    val mine: CloudBackupComponent?,
    val mineHashes: List<String>,
)

private data class PendingRemoteSetting(
    val ref: CloudBackupComponentRef,
    val mine: CloudBackupComponent?,
    val descriptor: LatteComponentDescriptor?,
    val theirs: List<String>,
    val token: String,
    val action: SettingsTransfer,
)

private data class PendingApplySetting(
    val ref: CloudBackupComponentRef,
    val previous: Backup?,
    val incoming: Backup?,
    val theirs: List<String>,
    val token: String,
)

private val INCOGNITO_EXTENSION_KEYS = setOf(
    SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
    SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
)

private fun Backup?.incognitoExtensionSet(key: String): Set<String> =
    (this?.backupPreferences?.singleOrNull { it.key == key }?.value as? StringSetPreferenceValue)
        ?.value
        .orEmpty()

private fun changesIncognitoExtensionSet(previous: Backup?, incoming: Backup?): Boolean {
    val keys = (
        previous?.backupPreferences.orEmpty().map { it.key } +
            incoming?.backupPreferences.orEmpty().map { it.key }
        ).filter { it in INCOGNITO_EXTENSION_KEYS }.distinct()
    return keys.any { key -> previous.incognitoExtensionSet(key) != incoming.incognitoExtensionSet(key) }
}

internal suspend fun bootstrapIncognitoExtensionsOnce(
    codec: CloudBackupCodec,
    settings: CloudSettingsLocal,
    components: LatteBackupComponents,
    settingsBaseline: LatteComponentBaseline,
    eligible: () -> Boolean,
    onSelfPrivacyWrite: (Long, Long) -> Unit = { _, _ -> },
): CloudSettingsSyncStatus {
    check(eligible())
    val kinds = setOf(CloudBackupKind.APP_SETTING)
    try {
        val remote = components.state(kinds)
        val refs = INCOGNITO_EXTENSION_KEYS.map { key ->
            key to CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(key))
        }
        val descriptorsToRead = refs.mapNotNull { (_, ref) ->
            remote.descriptors[ref]?.takeIf { it.hashes.isNotEmpty() }
        }
        if (descriptorsToRead.isEmpty()) return CloudSettingsSyncStatus()
        val downloaded = components.readAll(remote, descriptorsToRead).associateBy { it.ref }
        val latest = components.state(kinds)
        descriptorsToRead.forEach { requireStableSettingsComponent(it.ref, remote, latest) }
        val snapshot = settings.captureIncognitoExtensionsSnapshot()
        val local = settings.encode(snapshot).associateBy { it.ref }
        val shared = settingsBaseline.read()
        var baselineDirty = false
        for ((key, ref) in refs) {
            check(eligible())
            val descriptor = remote.descriptors[ref]?.takeIf { it.hashes.isNotEmpty() } ?: continue
            val incoming = downloaded[ref]?.let { codec.decode(sequenceOf(it)) } ?: continue
            val incomingPref = incoming.backupPreferences.singleOrNull { it.key == key } ?: continue
            val incomingSet = (incomingPref.value as? StringSetPreferenceValue)?.value ?: continue
            val mine = local[ref]
            val mineHashes = mine?.hashes().orEmpty()
            val theirs = descriptor.hashes
            val localPref = snapshot.backupPreferences.singleOrNull { it.key == key }
            val localSet = (localPref?.value as? StringSetPreferenceValue)?.value.orEmpty()
            if (mineHashes == theirs) {
                if (shared.put(ref, mineHashes) != mineHashes) baselineDirty = true
                continue
            }
            val transfer = settingsTransfer(mineHashes, theirs, shared[ref], remoteDeleted = false)
            val previous = mine?.let { codec.decode(sequenceOf(it)) }
            if (transfer == SettingsTransfer.APPLY || (localSet.isEmpty() && shared[ref] == null)) {
                val willBumpPrivacy = localSet != incomingSet
                val beforePrivacy = ContentPrivacyBoundary.generation
                val applied = settings.apply(snapshot, previous, incoming, eligible)
                if (applied && willBumpPrivacy) {
                    onSelfPrivacyWrite(beforePrivacy, beforePrivacy + 2L)
                }
                if (!applied) throw CloudSettingsReadChanged()
                shared[ref] = theirs
                baselineDirty = true
            } else if (!incomingSet.all { it in localSet }) {
                // Protect cloud incognito extensions before exposing shared APKs; leave full merge for settings sync.
                val merged = Backup(
                    backupPreferences = listOf(
                        BackupPreference(key, StringSetPreferenceValue((localSet + incomingSet).toSortedSet())),
                    ),
                )
                val beforePrivacy = ContentPrivacyBoundary.generation
                val applied = settings.apply(snapshot, previous, merged, eligible)
                if (applied) {
                    onSelfPrivacyWrite(beforePrivacy, beforePrivacy + 2L)
                }
                if (!applied) throw CloudSettingsReadChanged()
            }
        }
        if (baselineDirty) {
            check(eligible())
            settingsBaseline.write(shared)
            settingsBaseline.compact()
        }
        return CloudSettingsSyncStatus()
    } catch (error: CancellationException) {
        throw error
    } catch (error: CloudSettingsReadChanged) {
        throw error
    } catch (error: LatteSyncFailure) {
        if (error.code == "privacy-changed") throw CloudSettingsReadChanged()
        throw error
    }
}

internal suspend fun syncCloudSettingsOnce(
    codec: CloudBackupCodec,
    settings: CloudSettingsLocal,
    components: LatteBackupComponents,
    settingsBaseline: LatteComponentBaseline,
    namespace: String,
    settingsKinds: Set<CloudBackupKind>,
    discardStalePending: (LatteComponentState) -> Unit,
    eligible: () -> Boolean,
    resolution: CloudSettingsResolution?,
    onSelfPrivacyWrite: (Long, Long) -> Unit = { _, _ -> },
): CloudSettingsSyncStatus {
    check(eligible())
    var phase = CloudSettingsSyncPhase.INVENTORY
    try {
        val remote = components.state(settingsKinds)
        discardStalePending(remote)
        phase = CloudSettingsSyncPhase.CAPTURE
        var snapshot = settings.capture()
        if (
            CloudBackupKind.EXTENSION_STORE in settingsKinds &&
            snapshot.backupMangaExtensionRepo.isEmpty() &&
            snapshot.backupAnimeExtensionRepo.isEmpty() &&
            remote.descriptors.keys.none { it.kind == CloudBackupKind.EXTENSION_STORE }
        ) {
            val bootstrapped = bootstrapLegacyExtensionStores(
                codec = codec,
                settings = settings,
                components = components,
                eligible = eligible,
            )
            if (bootstrapped) {
                snapshot = settings.capture()
            }
        }
        val local = settings.encode(snapshot).associateBy { it.ref }
        val shared = settingsBaseline.read()
        var baselineDirty = false
        if (CloudBackupKind.EXTENSION_STORE in settingsKinds) {
            if (shared.keys.removeAll { it.kind == CloudBackupKind.EXTENSION_REPOSITORY }) {
                baselineDirty = true
            }
        }
        val deviceLocal = SharedSettingsPolicy.excludedReferences(codec)
        val appSettingKeysByRef = snapshot.backupPreferences.associate {
            CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(it.key)) to it.key
        }
        val storeTargetsByRef = buildMap {
            snapshot.backupMangaExtensionRepo.forEach { raw ->
                val store = raw.normalized()
                put(
                    CloudBackupComponentRef(
                        CloudBackupKind.EXTENSION_STORE,
                        codec.extensionStoreKey(Stack.MANGA, store.indexUrl),
                    ),
                    Stack.MANGA to store.indexUrl,
                )
            }
            snapshot.backupAnimeExtensionRepo.forEach { raw ->
                val store = raw.normalized()
                put(
                    CloudBackupComponentRef(
                        CloudBackupKind.EXTENSION_STORE,
                        codec.extensionStoreKey(Stack.ANIME, store.indexUrl),
                    ),
                    Stack.ANIME to store.indexUrl,
                )
            }
        }
        val encodedPrefsByRef = snapshot.forAutomaticSharedSettings().withSharedCategorySettings()
            .backupPreferences
            .filter { isPortableBackupPreference(it.key) }
            .associateBy { CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(it.key)) }
        val unmapped = snapshot.backupPreferences.mapNotNull { setting ->
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(setting.key))
            val portable = encodedPrefsByRef[ref] ?: return@mapNotNull ref
            ref.takeUnless { snapshot.localizeCloudSetting(portable) == setting }
        }.toSet()
        val orderedRefs = (local.keys + remote.descriptors.keys + shared.keys)
            .filter { it.kind in settingsKinds }
        val conflictsByRef = linkedMapOf<CloudBackupComponentRef, CloudSettingsConflict>()
        val toPublish = mutableListOf<PendingPublishSetting>()
        val toDownload = mutableListOf<PendingRemoteSetting>()
        var wroteBaseline = false
        fun checkpointBaseline() {
            check(eligible())
            phase = CloudSettingsSyncPhase.CHECKPOINT
            settingsBaseline.write(shared)
            baselineDirty = false
            wroteBaseline = true
        }
        for (ref in orderedRefs) {
            if (ref in deviceLocal) {
                if (shared.remove(ref) != null) baselineDirty = true
                continue
            }
            if (ref in unmapped) continue
            check(eligible())
            phase = CloudSettingsSyncPhase.COMPARE
            val mine = local[ref]
            val descriptor = remote.descriptors[ref]
            val mineHashes = mine?.hashes().orEmpty()
            val theirs = descriptor?.hashes.orEmpty()
            val token = sha256("$namespace:$ref:$mineHashes:${descriptor?.revision}:$theirs".encodeToByteArray())
            var action = settingsTransfer(mineHashes, theirs, shared[ref], descriptor != null && theirs.isEmpty())
            if (resolution?.token == token && action == SettingsTransfer.REVIEW) {
                action = when (resolution.choice) {
                    ReviewedBackupChoice.KEEP_DEVICE -> SettingsTransfer.PUBLISH
                    ReviewedBackupChoice.USE_BACKUP -> SettingsTransfer.APPLY
                    ReviewedBackupChoice.SKIP -> SettingsTransfer.REVIEW
                }
            }
            when (action) {
                SettingsTransfer.AGREE -> {
                    if (shared.put(ref, mineHashes) != mineHashes) baselineDirty = true
                }
                SettingsTransfer.PUBLISH -> {
                    toPublish += PendingPublishSetting(ref, mine, mineHashes)
                }
                SettingsTransfer.APPLY, SettingsTransfer.REVIEW -> {
                    toDownload += PendingRemoteSetting(ref, mine, descriptor, theirs, token, action)
                }
            }
        }
        if (baselineDirty) checkpointBaseline()
        if (toPublish.isNotEmpty()) {
            phase = CloudSettingsSyncPhase.CAPTURE
            val captureSnapshot = settings.snapshotForCapture()
            for (item in toPublish) {
                check(eligible())
                val latest = settings.captureComponent(
                    item.ref,
                    appSettingKeysByRef[item.ref],
                    storeTargetsByRef[item.ref],
                    captureSnapshot,
                )
                if (latest?.hashes().orEmpty() != item.mineHashes) throw CloudSettingsReadChanged()
            }
            var publishState = remote
            var remaining = toPublish.toList()
            var publishedBatchCount = 0
            while (remaining.isNotEmpty()) {
                check(eligible())
                phase = CloudSettingsSyncPhase.PUBLISH
                if (publishedBatchCount > 0) {
                    publishState = components.state(settingsKinds)
                    remaining.forEach { requireStableSettingsComponent(it.ref, remote, publishState) }
                }
                val prepared = remaining.asSequence().map { item ->
                    components.prepare(publishState, item.mine, item.ref)
                }
                val batch = components.batches(publishState, prepared).first()
                try {
                    components.upload(batch, eligible)
                    components.commit(components.publicationRequest(publishState, batch), eligible)
                } catch (error: LatteSyncFailure) {
                    if (error.code == "component-conflict" || error.code == "privacy-changed") {
                        throw CloudSettingsReadChanged()
                    }
                    throw error
                }
                batch.forEach { change -> shared[change.ref] = change.hashes }
                checkpointBaseline()
                publishedBatchCount++
                remaining = remaining.drop(batch.size)
            }
        }
        if (toDownload.isNotEmpty()) {
            phase = CloudSettingsSyncPhase.DOWNLOAD
            val descriptorsToRead = toDownload.mapNotNull { item -> item.descriptor?.takeIf { it.hashes.isNotEmpty() } }
            val downloaded = if (descriptorsToRead.isEmpty()) {
                emptyMap()
            } else {
                components.readAll(remote, descriptorsToRead).associateBy { it.ref }
            }
            val pendingApplies = mutableListOf<PendingApplySetting>()
            for (item in toDownload) {
                check(eligible())
                val previous = item.mine?.let { codec.decode(sequenceOf(it)) }
                val incoming = downloaded[item.ref]?.let { codec.decode(sequenceOf(it)) }
                if (incoming?.backupPreferences?.any { !SharedSettingsPolicy.allows(it.key) } == true) {
                    if (shared.remove(item.ref) != null) baselineDirty = true
                    continue
                }
                if (item.action == SettingsTransfer.APPLY) {
                    pendingApplies += PendingApplySetting(item.ref, previous, incoming, item.theirs, item.token)
                } else {
                    val left = previous?.let(settings::describe)
                    val right = incoming?.let(settings::describe)
                    conflictsByRef[item.ref] = CloudSettingsConflict(
                        token = item.token,
                        label = requireNotNull(left ?: right).first,
                        device = left?.second,
                        cloud = right?.second,
                        isExtensionStore = item.ref.kind.isExtensionStoreKind(),
                    )
                }
            }
            if (baselineDirty) checkpointBaseline()
            if (pendingApplies.isNotEmpty()) {
                check(eligible())
                phase = CloudSettingsSyncPhase.REVALIDATE
                val latest = components.state(settingsKinds)
                pendingApplies.forEach { requireStableSettingsComponent(it.ref, remote, latest) }
                var appliedAny = false
                var appliedPreference = false
                var loopFailure: Throwable? = null
                try {
                    for (item in pendingApplies) {
                        check(eligible())
                        phase = CloudSettingsSyncPhase.APPLY
                        val willBumpPrivacy = changesIncognitoExtensionSet(item.previous, item.incoming)
                        val beforePrivacy = ContentPrivacyBoundary.generation
                        val applied = settings.apply(
                            snapshot,
                            item.previous,
                            item.incoming,
                            eligible,
                            scheduleTasks = false,
                        )
                        if (applied && willBumpPrivacy) {
                            onSelfPrivacyWrite(beforePrivacy, beforePrivacy + 2L)
                        }
                        if (applied) {
                            shared[item.ref] = item.theirs
                            appliedAny = true
                            if ((item.incoming ?: item.previous)?.backupPreferences?.isNotEmpty() == true) {
                                appliedPreference = true
                            }
                        } else {
                            val left = item.previous?.let(settings::describe)
                            val right = item.incoming?.let(settings::describe)
                            conflictsByRef[item.ref] = CloudSettingsConflict(
                                token = item.token,
                                label = requireNotNull(left ?: right).first,
                                device = left?.second,
                                cloud = right?.second,
                                isExtensionStore = item.ref.kind.isExtensionStoreKind(),
                            )
                        }
                    }
                } catch (error: Throwable) {
                    loopFailure = error
                    if (appliedAny && runCatching { eligible() }.getOrDefault(false)) {
                        runCatching { settingsBaseline.write(shared) }
                    }
                    throw error
                } finally {
                    if (appliedPreference) {
                        if (loopFailure != null) {
                            runCatching { settings.scheduleTasks() }
                        } else {
                            settings.scheduleTasks()
                        }
                    }
                }
                if (appliedAny) checkpointBaseline()
            }
        }
        if (!wroteBaseline || baselineDirty) {
            checkpointBaseline()
        }
        settingsBaseline.compact()
        return CloudSettingsSyncStatus(orderedRefs.mapNotNull(conflictsByRef::get))
    } catch (error: CancellationException) {
        throw error
    } catch (error: CloudSettingsReadChanged) {
        throw error
    } catch (error: LatteSyncFailure) {
        if (error.code == "privacy-changed") throw CloudSettingsReadChanged()
        throw CloudSettingsSyncException(phase, error)
    } catch (error: Exception) {
        throw CloudSettingsSyncException(phase, error)
    }
}

private fun CloudBackupKind.isExtensionStoreKind(): Boolean =
    this == CloudBackupKind.EXTENSION_STORE || this == CloudBackupKind.EXTENSION_REPOSITORY

private suspend fun bootstrapLegacyExtensionStores(
    codec: CloudBackupCodec,
    settings: CloudSettingsLocal,
    components: LatteBackupComponents,
    eligible: () -> Boolean,
): Boolean {
    check(eligible())
    val legacyKinds = setOf(CloudBackupKind.EXTENSION_REPOSITORY)
    val legacyState = components.state(legacyKinds)
    val legacyDescriptors = legacyState.descriptors.values.filter {
        it.ref.kind == CloudBackupKind.EXTENSION_REPOSITORY && it.hashes.isNotEmpty()
    }
    if (legacyDescriptors.isEmpty()) return false
    val downloaded = components.readAll(legacyState, legacyDescriptors)
    val latestLegacy = components.state(legacyKinds)
    legacyDescriptors.forEach { requireStableSettingsComponent(it.ref, legacyState, latestLegacy) }
    val seen = mutableSetOf<Pair<Stack, String>>()
    var appliedAny = false
    for (component in downloaded) {
        check(eligible())
        val decoded = runCatching { codec.decode(sequenceOf(component)) }.getOrNull() ?: continue
        for (rawStore in decoded.backupMangaExtensionRepo) {
            val store = rawStore.normalized()
            if (!store.validForSync(previous = null)) continue
            if (!seen.add(Stack.MANGA to store.indexUrl)) continue
            val applied = settings.apply(
                snapshot = Backup(),
                previous = null,
                incoming = Backup(backupMangaExtensionRepo = listOf(store)),
                isCurrent = eligible,
                scheduleTasks = false,
            )
            if (applied) appliedAny = true
        }
        for (rawStore in decoded.backupAnimeExtensionRepo) {
            val store = rawStore.normalized()
            if (!store.validForSync(previous = null)) continue
            if (!seen.add(Stack.ANIME to store.indexUrl)) continue
            val applied = settings.apply(
                snapshot = Backup(),
                previous = null,
                incoming = Backup(backupAnimeExtensionRepo = listOf(store)),
                isCurrent = eligible,
                scheduleTasks = false,
            )
            if (applied) appliedAny = true
        }
    }
    return appliedAny
}
