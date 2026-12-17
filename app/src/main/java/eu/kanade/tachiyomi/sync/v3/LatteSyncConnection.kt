package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.MigrationTransferPersistence
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncDeliveryCut
import aniyomi.domain.sync.causal.SyncDeliveryPersistence
import aniyomi.domain.sync.causal.SyncDeliveryPrivacy
import aniyomi.domain.sync.causal.SyncDeliveryRecord
import aniyomi.domain.sync.causal.SyncPublicationTitleProgress
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.v3.ServerConfirmation
import aniyomi.domain.sync.v3.ServerDeliveryPersistence
import aniyomi.domain.sync.v3.ServerPrivacyConfirmation
import aniyomi.domain.sync.v3.ServerScope
import eu.kanade.domain.sync.LibrarySyncConnection
import eu.kanade.domain.sync.LibrarySyncEpochReviewRequired
import eu.kanade.domain.sync.LibrarySyncManualServerReviewRequired
import eu.kanade.domain.sync.LibrarySyncPass
import eu.kanade.domain.sync.LibrarySyncPhase
import eu.kanade.domain.sync.LibrarySyncProgressUnit
import eu.kanade.domain.sync.LibrarySyncProgressUpdate
import eu.kanade.domain.sync.LibrarySyncRuntime
import eu.kanade.domain.sync.LibrarySyncStream
import eu.kanade.domain.sync.LibrarySyncWaitCursor
import eu.kanade.domain.sync.LibrarySyncWaitHint
import eu.kanade.domain.sync.LibrarySyncWaitResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID

internal class LatteSyncConnection(
    private val context: Context,
    private val transport: LatteSyncTransport,
    private val admission: LatteServerAdmission,
    private val installationId: String,
    override val collectionId: String,
    initialOpens: Map<Stack, JsonObject> = emptyMap(),
    private val current: () -> Boolean,
) : LibrarySyncConnection {
    private val cachedInitialOpens = initialOpens.toMutableMap()

    override val accountId: String = admission.accountId
    override val receiptVerifier = PrivacyReceiptVerifier.Reject
    override val supportsLongPollWait: Boolean get() = admission.supportsLongPollWait
    override fun isCurrent() = current()
    override fun resetConnections(cancelLongPoll: Boolean) = transport.resetConnections(cancelLongPoll)
    override fun evictIdleConnections() = transport.evictIdleConnections()

    override fun extensions(runtime: LibrarySyncRuntime) = LatteExtensionSyncService(
        context,
        runtime,
        transport,
        admission,
        installationId,
        current,
    )

    override fun cloudBackup(runtime: LibrarySyncRuntime) = LatteCloudBackupService(
        context,
        runtime,
        transport,
        admission,
        installationId,
        collectionId,
        current,
    )

    override suspend fun open(stack: Stack, isCurrent: () -> Boolean): LibrarySyncStream {
        check(current() && isCurrent())
        val response = synchronized(cachedInitialOpens) { cachedInitialOpens.remove(stack) }
            ?: transport.execute(
                "/v3/stacks/${stack.name}/open",
                buildJsonObject {
                    put("requestId", UUID.randomUUID().toString())
                    put("fence", admission.fence())
                    put("installationId", installationId)
                },
            )
        admission.validate(response)
        require(response.string("collectionId") == collectionId)
        val fence = ServerScope(
            admission.environment,
            admission.recoveryGeneration,
            response.string("scopeId"),
            response.string("epoch"),
            stack,
            response.long("privacyGeneration"),
            collectionId,
            response.string("dataEpoch"),
        )
        val scope = SyncScope(collectionId, fence.dataEpoch, response.string("writer"))
        return Stream(
            stack,
            scope,
            fence,
            response.long("head"),
            response.long("floor"),
            response.string("bootstrap") == "manual-review-required",
            response.supportsMigrations(),
            response.supportsMigrationRetirement(),
            response["migrationHead"]?.jsonPrimitive?.content?.toLong() ?: 0L,
        )
    }

    override suspend fun waitForChanges(
        cursors: List<LibrarySyncWaitCursor>,
        timeoutSeconds: Int,
        isCurrent: () -> Boolean,
    ): LibrarySyncWaitResult {
        check(current() && isCurrent())
        require(cursors.isNotEmpty())
        val response = transport.executeLongPoll(
            "/v3/wait",
            buildJsonObject {
                put(
                    "stacks",
                    JsonArray(
                        cursors.map { cursor ->
                            buildJsonObject {
                                put("stack", cursor.stack.name)
                                put("knownRevision", cursor.knownRevision)
                                put("knownPrivacyGeneration", cursor.knownPrivacyGeneration)
                                put("knownMigrationRevision", cursor.knownMigrationRevision)
                                put("knownEpoch", cursor.knownEpoch)
                            }
                        },
                    ),
                )
                put("timeoutSeconds", timeoutSeconds.coerceIn(1, MAX_LONG_POLL_TIMEOUT_SECONDS))
                put("fence", admission.fence())
                put("installationId", installationId)
            },
        )
        admission.validate(response)
        val timedOut = response.getValue("timedOut").jsonPrimitive.let {
            require(!it.isString)
            it.content.toBooleanStrict()
        }
        val stacks = response.getValue("stacks").jsonArray.associate { raw ->
            val item = raw.jsonObject
            val stack = Stack.valueOf(item.string("stack"))
            val changed = item.getValue("changed").jsonPrimitive.let {
                require(!it.isString)
                it.content.toBooleanStrict()
            }
            stack to LibrarySyncWaitHint(
                stack = stack,
                changed = changed,
                scopeId = item.string("scopeId"),
                head = item.long("head"),
                epoch = item.string("epoch"),
                dataEpoch = item.string("dataEpoch"),
                privacyGeneration = item.long("privacyGeneration"),
                migrationRevision = item.long("migrationRevision"),
            )
        }
        return LibrarySyncWaitResult(timedOut = timedOut, stacks = stacks)
    }

    internal fun recentPublishedCountForTest(stream: LibrarySyncStream): Int =
        (stream as Stream).recentPublishedCount()

    private inner class Stream(
        private val stack: Stack,
        override val scope: SyncScope,
        private var fence: ServerScope,
        private var openedHead: Long,
        private var floor: Long,
        private var manualReviewRequired: Boolean,
        private var supportsMigrations: Boolean,
        private var supportsMigrationRetirement: Boolean,
        private var migrationHead: Long,
    ) : LibrarySyncStream {
        private val mutex = Mutex()
        private val recentlyPublished = LinkedHashMap<String, PublishedWireCache>()

        fun recentPublishedCount(): Int = recentlyPublished.size
        private var freshlyOpened = true
        private var lastKnownCaughtUp = false
        private val migrationTransfer by lazy {
            LatteMigrationTransfer(
                transport,
                admission,
                installationId,
                stack,
                scope,
                { supportsMigrationRetirement },
            ) { fence }
        }

        override fun waitCursor(knownRevision: Long): LibrarySyncWaitCursor? {
            if (manualReviewRequired) return null
            return LibrarySyncWaitCursor(
                stack = stack,
                knownRevision = knownRevision,
                knownPrivacyGeneration = fence.privacyGeneration,
                knownMigrationRevision = migrationHead,
                knownEpoch = fence.epoch,
            )
        }

        override suspend fun sync(
            repository: SyncDeliveryPersistence,
            publish: Boolean,
            isCurrent: () -> Boolean,
        ): LibrarySyncPass = sync(repository, publish, isCurrent, null) {}

        override suspend fun sync(
            repository: SyncDeliveryPersistence,
            publish: Boolean,
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): LibrarySyncPass = sync(repository, publish, isCurrent, null, progress)

        override suspend fun sync(
            repository: SyncDeliveryPersistence,
            publish: Boolean,
            isCurrent: () -> Boolean,
            waitHint: LibrarySyncWaitHint?,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): LibrarySyncPass = try {
            mutex.withLock {
                runSyncLocked(repository, publish, isCurrent, waitHint, progress).also { pass ->
                    lastKnownCaughtUp = pass.caughtUp
                }
            }
        } catch (error: LatteSyncFailure) {
            if (error.code == "recovery-review-required") {
                manualReviewRequired = true
                lastKnownCaughtUp = false
                throw LibrarySyncManualServerReviewRequired()
            }
            throw error
        }

        private suspend fun runSyncLocked(
            repository: SyncDeliveryPersistence,
            publish: Boolean,
            isCurrent: () -> Boolean,
            waitHint: LibrarySyncWaitHint?,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): LibrarySyncPass {
            try {
                val eligible = { current() && isCurrent() }
                val report: (LibrarySyncProgressUpdate) -> Unit = { update ->
                    if (eligible()) progress(update)
                }
                check(eligible())
                report(LibrarySyncProgressUpdate(LibrarySyncPhase.CONNECTING))
                val existingRevision = repository.deliveryRevision(eligible)
                val wasFreshlyOpened = freshlyOpened
                freshlyOpened = false
                val waitHintSkip = applyWaitHintIfUsable(waitHint, existingRevision)
                val hasPendingLocalPublish = waitHintSkip == null &&
                    publish &&
                    !manualReviewRequired &&
                    existingRevision != null &&
                    existingRevision >= floor &&
                    repository.nextPublication(eligible) != null &&
                    repository.prepareDeliveryPrivacy(eligible).isEmpty()
                var skippedPreAppendOpen = false
                var canSkipDelivery = when {
                    waitHintSkip != null -> waitHintSkip
                    hasPendingLocalPublish -> {
                        skippedPreAppendOpen = true
                        lastKnownCaughtUp && existingRevision == openedHead
                    }
                    wasFreshlyOpened && canSkipInitialRefresh(existingRevision) -> false
                    else -> refreshFence(existingRevision)
                }
                if (manualReviewRequired) {
                    transport.reportFailure("recovery-review-required")
                    throw LibrarySyncManualServerReviewRequired()
                }
                val trusted = repository as? ServerDeliveryPersistence
                    ?: error("Trusted-server persistence is required")
                var revision = ensureDeliveryBaseline(repository, existingRevision, eligible, report)
                val published = if (publish) {
                    try {
                        if (supportsMigrationRetirement && !syncPrePublishMigrations(repository, eligible)) {
                            return LibrarySyncPass(revision, false)
                        }
                        publishPending(trusted, revision, canSkipDelivery, eligible, report)
                    } catch (error: LatteSyncFailure) {
                        if (!skippedPreAppendOpen || !error.isStaleFenceFailure()) throw error
                        canSkipDelivery = refreshFence(revision)
                        if (manualReviewRequired) {
                            transport.reportFailure("recovery-review-required")
                            throw LibrarySyncManualServerReviewRequired()
                        }
                        revision = ensureDeliveryBaseline(
                            repository,
                            repository.deliveryRevision(eligible),
                            eligible,
                            report,
                        )
                        if (supportsMigrationRetirement && !syncPrePublishMigrations(repository, eligible)) {
                            return LibrarySyncPass(revision, false)
                        }
                        publishPending(trusted, revision, canSkipDelivery, eligible, report)
                    }
                } else {
                    PublishOutcome(
                        drained = true,
                        revision = revision,
                        canSkipDelivery = canSkipDelivery,
                        reconcilePublication = false,
                        privacyConflict = null,
                    )
                }
                revision = published.revision
                canSkipDelivery = published.canSkipDelivery
                if (!published.drained) return LibrarySyncPass(revision, false)
                if (canReturnUnchanged(
                        repository,
                        revision,
                        publish,
                        canSkipDelivery,
                        published.reconcilePublication,
                        eligible,
                    )
                ) {
                    check(eligible())
                    report(
                        latteDeliveryProgress(
                            LibrarySyncPhase.CHECKING,
                            revision,
                            revision,
                            complete = true,
                            quiet = true,
                        ),
                    )
                    return LibrarySyncPass(
                        revision,
                        syncMigrations(repository, publish, eligible) &&
                            (!publish || repository.nextPublication(eligible) == null),
                    )
                }
                return runDeliveryLoop(
                    repository = repository,
                    trusted = trusted,
                    initialRevision = revision,
                    publish = publish,
                    reconcilePublication = published.reconcilePublication,
                    privacyConflict = published.privacyConflict,
                    eligible = eligible,
                    report = report,
                )
            } finally {
                recentlyPublished.clear()
            }
        }

        private suspend fun ensureDeliveryBaseline(
            repository: SyncDeliveryPersistence,
            existingRevision: Long?,
            eligible: () -> Boolean,
            report: (LibrarySyncProgressUpdate) -> Unit,
        ): Long {
            existingRevision?.takeIf { it >= floor }?.let { return it }
            val cut = if (floor > 0) {
                snapshot(eligible, report)
            } else {
                SyncDeliveryCut(
                    "v3-empty-${fence.epoch}",
                    sha256(ByteArray(0)),
                    0,
                    0,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                )
            }
            val review = repository.stageEpochReentry(cut, eligible)
            if (review != null && !review.approved) throw LibrarySyncEpochReviewRequired(review)
            report(LibrarySyncProgressUpdate(LibrarySyncPhase.APPLYING))
            val committed = repository.activateDelivery(cut, eligible)
            if (floor > 0) {
                val activated = transport.execute(
                    "/v3/stacks/${stack.name}/snapshots/${identifier(cut.snapshotId)}:activate",
                    request(sha256("activate:${cut.snapshotId}:${cut.manifestHash}".encodeToByteArray())) {
                        put("manifestHash", cut.manifestHash)
                    },
                )
                admission.validate(activated)
            }
            report(LibrarySyncProgressUpdate(LibrarySyncPhase.CHECKING, advanced = true))
            return committed
        }

        private suspend fun syncPrePublishMigrations(
            repository: SyncDeliveryPersistence,
            eligible: () -> Boolean,
        ): Boolean {
            val migrations = repository as? MigrationTransferPersistence
                ?: error("Migration persistence is required by the negotiated server capability")
            val metadataObserved = migrationTransfer.sync(
                migrations,
                false,
                migrationHead,
                activate = false,
                isCurrent = eligible,
            )
            if (!metadataObserved) return false
            migrationTransfer.retirePending(migrations, isCurrent = eligible)
            return migrations.pendingMigrationRetirements(1, eligible).isEmpty()
        }

        private suspend fun publishPending(
            trusted: ServerDeliveryPersistence,
            initialRevision: Long,
            initialCanSkipDelivery: Boolean,
            eligible: () -> Boolean,
            report: (LibrarySyncProgressUpdate) -> Unit,
        ): PublishOutcome {
            var canSkipDelivery = initialCanSkipDelivery
            var revision = initialRevision
            var reconcilePublication = false
            var privacyConflict: PrivacyControlConflict? = null
            val drained = try {
                val result = publish(
                    repository = trusted,
                    initialRevision = revision,
                    initialCanSkipDelivery = canSkipDelivery,
                    isCurrent = eligible,
                    progress = report,
                )
                revision = result.revision
                canSkipDelivery = result.canSkipDelivery
                result.drained
            } catch (conflict: PrivacyControlConflict) {
                refreshFence()
                revision = trusted.deliveryRevision(eligible) ?: revision
                canSkipDelivery = false
                reconcilePublication = true
                privacyConflict = conflict
                true
            } catch (error: LatteSyncFailure) {
                if (error.code != "privacy-changed") throw error
                refreshFence()
                revision = trusted.deliveryRevision(eligible) ?: revision
                canSkipDelivery = false
                reconcilePublication = true
                true
            }
            return PublishOutcome(
                drained = drained,
                revision = revision,
                canSkipDelivery = canSkipDelivery,
                reconcilePublication = reconcilePublication,
                privacyConflict = privacyConflict,
            )
        }

        private suspend fun canReturnUnchanged(
            repository: SyncDeliveryPersistence,
            revision: Long,
            publish: Boolean,
            canSkipDelivery: Boolean,
            reconcilePublication: Boolean,
            eligible: () -> Boolean,
        ): Boolean = canSkipDelivery &&
            !reconcilePublication &&
            repository.deliveryRevision(eligible) == revision &&
            (
                !publish ||
                    repository.nextPublication(eligible) == null &&
                    repository.prepareDeliveryPrivacy(eligible).isEmpty()
                )

        private suspend fun runDeliveryLoop(
            repository: SyncDeliveryPersistence,
            trusted: ServerDeliveryPersistence,
            initialRevision: Long,
            publish: Boolean,
            reconcilePublication: Boolean,
            privacyConflict: PrivacyControlConflict?,
            eligible: () -> Boolean,
            report: (LibrarySyncProgressUpdate) -> Unit,
        ): LibrarySyncPass {
            val reportDelivery: (LibrarySyncProgressUpdate) -> Unit = { update ->
                if (!reconcilePublication) report(update)
            }
            var revision = initialRevision
            var upper: Long? = null
            try {
                repeat(16) {
                    val outcome = downloadAndApplyDeliveryPage(
                        repository = repository,
                        trusted = trusted,
                        revision = revision,
                        upper = upper,
                        eligible = eligible,
                        reportDelivery = reportDelivery,
                        onRevisionCommitted = { revision = it },
                    )
                    revision = outcome.revision
                    upper = outcome.upper
                    if (outcome.complete) {
                        if (privacyConflict != null &&
                            repository.prepareDeliveryPrivacy(eligible).any { it.digest == privacyConflict.digest }
                        ) {
                            throw privacyConflict.failure
                        }
                        recentlyPublished.clear()
                        return LibrarySyncPass(
                            revision,
                            !reconcilePublication &&
                                syncMigrations(repository, publish, eligible) &&
                                (
                                    !publish ||
                                        (
                                            repository.nextPublication(eligible) == null &&
                                                repository.prepareDeliveryPrivacy(eligible).isEmpty()
                                            )
                                    ),
                        )
                    }
                    require(!outcome.privacyComplete || outcome.hadContent) {
                        "Nonterminal delivery made no progress"
                    }
                }
            } catch (error: LatteSyncFailure) {
                if (error.code != "privacy-changed" && error.code != "ack-out-of-range") throw error
                refreshFence()
                return LibrarySyncPass(revision, false)
            }
            return LibrarySyncPass(revision, false)
        }

        private suspend fun downloadAndApplyDeliveryPage(
            repository: SyncDeliveryPersistence,
            trusted: ServerDeliveryPersistence,
            revision: Long,
            upper: Long?,
            eligible: () -> Boolean,
            reportDelivery: (LibrarySyncProgressUpdate) -> Unit,
            onRevisionCommitted: (Long) -> Unit,
        ): DeliveryPageOutcome {
            reportDelivery(
                latteDeliveryProgress(LibrarySyncPhase.DOWNLOADING, revision, upper ?: openedHead),
            )
            val page = transport.execute(
                "/v3/stacks/${stack.name}/events:read",
                request(UUID.randomUUID().toString()) {
                    put("afterRevision", revision)
                    upper?.let { put("upperRevision", it) }
                    put("limit", 128)
                },
            )
            val decoded = decodeDeliveryPage(page, revision, upper)
            val emptyCheck = decoded.records.isEmpty() &&
                decoded.controls.isEmpty() &&
                decoded.privacyComplete &&
                decoded.through == revision &&
                decoded.fixedUpper == revision
            reportDelivery(
                latteDeliveryProgress(LibrarySyncPhase.APPLYING, revision, decoded.fixedUpper, quiet = emptyCheck),
            )
            val appliedRevision = trusted.applyServerDelivery(
                revision,
                decoded.through,
                decoded.records,
                decoded.controls,
                eligible,
            )
            check(repository.deliveryRevision(eligible) == appliedRevision)
            onRevisionCommitted(appliedRevision)
            val deliveryId = page.string("deliveryId")
            val ackId = withContext(Dispatchers.IO) {
                sha256("$deliveryId\u0000$appliedRevision".encodeToByteArray())
            }
            val ack = transport.execute(
                "/v3/stacks/${stack.name}/acks",
                request(ackId) {
                    put("deliveryId", deliveryId)
                    put("throughRevision", appliedRevision)
                },
            )
            admission.validate(ack)
            val complete = decoded.privacyComplete && appliedRevision == decoded.fixedUpper
            reportDelivery(
                latteDeliveryProgress(
                    LibrarySyncPhase.APPLYING,
                    appliedRevision,
                    decoded.fixedUpper,
                    complete = complete,
                    advanced = appliedRevision > revision,
                    quiet = emptyCheck,
                ),
            )
            return DeliveryPageOutcome(
                revision = appliedRevision,
                upper = decoded.fixedUpper,
                privacyComplete = decoded.privacyComplete,
                complete = complete,
                hadContent = decoded.records.isNotEmpty() || decoded.controls.isNotEmpty(),
            )
        }

        private suspend fun decodeDeliveryPage(
            page: JsonObject,
            revision: Long,
            upper: Long?,
        ): DecodedDeliveryPage = withContext(Dispatchers.IO) {
            admission.scope(page, fence)
            val fixedUpper = page.long("upperRevision")
            require(upper == null || upper == fixedUpper) { "Delivery upper cut changed" }
            val privacyComplete = page.getValue("privacyComplete").jsonPrimitive.let {
                require(!it.isString)
                it.content.toBooleanStrict()
            }
            val through = page.long("throughRevision")
            require(through in revision..fixedUpper)
            val controls = page.getValue("privacy").jsonArray.associate { raw ->
                val value = raw.jsonObject
                val request = PrivacyControlRequest.decode(
                    Base64.getDecoder().decode(value.string("controlWireBase64")),
                )
                val confirmation = admission.privacy(
                    value.getValue("confirmation").jsonObject,
                    fence,
                    request,
                )
                request.marker.operation.operationId to
                    SyncDeliveryPrivacy.fromServer(request, confirmation)
            }
            val records = page.getValue("events").jsonArray.map { raw ->
                decodeDeliveryRecord(raw.jsonObject, controls)
            }
            DecodedDeliveryPage(fixedUpper, through, privacyComplete, records, controls.values.toList())
        }

        private fun decodeDeliveryRecord(
            value: JsonObject,
            controls: Map<String, SyncDeliveryPrivacy>,
        ): SyncDeliveryRecord {
            val metadata = value.getValue("operation").jsonObject
            val operationId = metadata.string("operationId")
            val wireBase64 = metadata.string("wireBase64")
            val privacy = controls[operationId]
            val cached = if (privacy == null) recentlyPublished[operationId] else null
            if (cached != null &&
                cached.wireBase64 == wireBase64 &&
                cached.stored.operation.deviceId == metadata.string("writer") &&
                cached.stored.operation.sequence == metadata.long("sequence") &&
                cached.stored.hash == metadata.string("operationHash")
            ) {
                val confirmation = admission.confirmation(
                    value.getValue("confirmation").jsonObject,
                    fence,
                    cached.stored,
                )
                return SyncDeliveryRecord(confirmation.revision, cached.stored, cached.stored.hash, null)
            }
            val bytes = Base64.getDecoder().decode(wireBase64)
            require(bytes.size <= 65_536)
            val stored = StoredOperation.decode(bytes)
            val operation = stored.operation
            require(operation.operationId == operationId)
            require(operation.deviceId == metadata.string("writer"))
            require(operation.sequence == metadata.long("sequence"))
            val confirmation = admission.confirmation(
                value.getValue("confirmation").jsonObject,
                fence,
                stored,
            )
            val hash = (operation.payload as? RedactedActivity)?.originalHash ?: stored.hash
            require(metadata.string("operationHash") == hash)
            return SyncDeliveryRecord(confirmation.revision, stored, hash, privacy)
        }

        private suspend fun syncMigrations(
            repository: SyncDeliveryPersistence,
            publish: Boolean,
            isCurrent: () -> Boolean,
        ): Boolean {
            if (!supportsMigrations) return true
            if (publish &&
                (
                    repository.nextPublication(isCurrent) != null ||
                        repository.prepareDeliveryPrivacy(isCurrent).isNotEmpty()
                    )
            ) {
                return false
            }
            val persistence = repository as? MigrationTransferPersistence
                ?: error("Migration persistence is required by the negotiated server capability")
            return migrationTransfer.sync(persistence, publish, migrationHead, isCurrent = isCurrent)
        }

        private fun canSkipInitialRefresh(existingRevision: Long?): Boolean =
            manualReviewRequired ||
                !admission.supportsDeliveryStatus ||
                existingRevision == null ||
                existingRevision < floor ||
                openedHead > existingRevision

        private fun applyWaitHintIfUsable(
            waitHint: LibrarySyncWaitHint?,
            existingRevision: Long?,
        ): Boolean? {
            if (waitHint == null || manualReviewRequired) return null
            if (existingRevision == null || existingRevision < floor) return null
            if (waitHint.scopeId != fence.scopeId ||
                waitHint.epoch != fence.epoch ||
                waitHint.dataEpoch != scope.dataEpoch ||
                waitHint.privacyGeneration < fence.privacyGeneration
            ) {
                return null
            }
            val previousPrivacy = fence.privacyGeneration
            val previousMigrationHead = migrationHead
            val eventsOrPrivacyChanged = waitHint.head > existingRevision ||
                waitHint.privacyGeneration > previousPrivacy
            val migrationChanged = waitHint.migrationRevision > previousMigrationHead
            if (waitHint.changed && !eventsOrPrivacyChanged && !migrationChanged) return null
            fence = fence.copy(privacyGeneration = waitHint.privacyGeneration)
            openedHead = maxOf(openedHead, waitHint.head)
            migrationHead = maxOf(migrationHead, waitHint.migrationRevision)
            return !eventsOrPrivacyChanged && lastKnownCaughtUp && existingRevision == waitHint.head
        }

        private suspend fun refreshFence(knownRevision: Long? = null): Boolean {
            val knownFence = fence
            val value = transport.execute(
                "/v3/stacks/${stack.name}/open",
                buildJsonObject {
                    put("requestId", UUID.randomUUID().toString())
                    put("fence", admission.fence())
                    put("installationId", installationId)
                    knownRevision?.takeIf { admission.supportsDeliveryStatus }?.let { revision ->
                        put(
                            "knownDelivery",
                            buildJsonObject {
                                put("scopeId", knownFence.scopeId)
                                put("epoch", knownFence.epoch)
                                put("dataEpoch", scope.dataEpoch)
                                put("writer", scope.deviceId)
                                put("revision", revision)
                                put("privacyGeneration", knownFence.privacyGeneration)
                            },
                        )
                    }
                },
            )
            admission.validate(value)
            manualReviewRequired = value.string("bootstrap") == "manual-review-required"
            if (manualReviewRequired) return false
            require(
                value.string("writer") == scope.deviceId &&
                    value.string("dataEpoch") == scope.dataEpoch &&
                    value.string("epoch") == fence.epoch,
            ) {
                "A new writer or epoch requires reviewed reincorporation"
            }
            require(value.string("scopeId") == fence.scopeId && value.string("collectionId") == collectionId)
            require(value.long("privacyGeneration") >= fence.privacyGeneration) { "Privacy generation rolled back" }
            fence = fence.copy(privacyGeneration = value.long("privacyGeneration"))
            supportsMigrations = value.supportsMigrations()
            supportsMigrationRetirement = value.supportsMigrationRetirement()
            migrationHead = value["migrationHead"]?.jsonPrimitive?.content?.toLong() ?: 0L
            openedHead = value.long("head")
            floor = value.long("floor")
            val caughtUp = value["caughtUp"]?.takeIf { admission.supportsDeliveryStatus }?.jsonPrimitive?.let {
                require(!it.isString)
                it.content.toBooleanStrict()
            } ?: false
            return caughtUp &&
                knownRevision != null &&
                knownFence == fence &&
                openedHead == knownRevision &&
                knownRevision >= floor
        }

        private suspend fun publish(
            repository: ServerDeliveryPersistence,
            initialRevision: Long,
            initialCanSkipDelivery: Boolean,
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): PublishStepResult {
            val publication = LattePublicationProgress()
            val initialProgress = repository.publicationProgress(isCurrent)
            var confirmedSequence = initialProgress?.confirmed
            var titles = repository.publicationTitleProgress(isCurrent)
            progress(publication.update(initialProgress, titles = titles))
            var cachedPrivacy: MutableList<PrivacyControlRequest>? = null
            val deferredPrivacyDigests = HashSet<String>()
            var deferredBarrierSequence: Long? = null
            var privacyTotal = 0L
            var privacyProcessed = 0L
            var appendBatches = 0
            var privacySteps = 0
            var currentRevision = initialRevision
            var canSkipDelivery = initialCanSkipDelivery
            while (appendBatches < 16 && privacySteps < 128) {
                var pending = repository.nextPublications(128, 262_144, isCurrent)
                val privacyQueue = cachedPrivacy ?: repository.prepareDeliveryPrivacy(isCurrent)
                    .sortedBy { it.marker.operation.sequence }
                    .toMutableList()
                    .also { cachedPrivacy = it }
                val pendingFirstSeq = pending.firstOrNull()?.operation?.sequence
                val control = selectNextPrivacyControl(
                    privacyQueue = privacyQueue,
                    pendingFirstSequence = pendingFirstSeq,
                    confirmedSequence = confirmedSequence,
                    deferredDigests = deferredPrivacyDigests,
                )
                if (control != null) {
                    privacyTotal = maxOf(privacyTotal, privacyProcessed + privacyQueue.size.toLong())
                    canSkipDelivery = false
                    val batchCandidates = if (admission.supportsPrivacyReconcileBatch &&
                        !isPendingSelfBarrierCandidate(control, confirmedSequence)
                    ) {
                        collectPrivacyBatchCandidates(
                            privacyQueue = privacyQueue,
                            pendingFirstSequence = pendingFirstSeq,
                            confirmedSequence = confirmedSequence,
                            deferredDigests = deferredPrivacyDigests,
                        )
                    } else {
                        listOf(control)
                    }
                    val batchOutcome = if (batchCandidates.size >= 2) {
                        reconcilePrivacyBatchStep(
                            repository = repository,
                            batch = batchCandidates,
                            privacyProcessed = privacyProcessed,
                            privacyTotal = privacyTotal,
                            isCurrent = isCurrent,
                            progress = progress,
                        )
                    } else {
                        val reconciled = reconcilePrivacyStep(
                            repository = repository,
                            control = control,
                            privacyProcessed = privacyProcessed,
                            privacyTotal = privacyTotal,
                            isCurrent = isCurrent,
                            progress = progress,
                        )
                        PrivacyBatchStepResult(
                            reconciledCount = if (reconciled) 1 else 0,
                            blockedControl = if (reconciled) null else control,
                        )
                    }
                    if (batchOutcome.reconciledCount > 0) {
                        val completed = batchCandidates.take(batchOutcome.reconciledCount)
                        completed.forEach { reconciledControl ->
                            privacyQueue.remove(reconciledControl)
                            if (reconciledControl.marker.operation.deviceId == scope.deviceId) {
                                confirmedSequence = maxOf(
                                    confirmedSequence ?: 0L,
                                    reconciledControl.marker.operation.sequence,
                                )
                            }
                        }
                        privacyProcessed += batchOutcome.reconciledCount
                        privacySteps++
                        if (batchOutcome.blockedControl == null) continue
                    }
                    val blocked = requireNotNull(batchOutcome.blockedControl)
                    deferredPrivacyDigests.add(blocked.digest)
                    val barrierSeq = blocked.barrier.operation.sequence
                    deferredBarrierSequence = deferredBarrierSequence?.let { minOf(it, barrierSeq) } ?: barrierSeq
                    pending = pending.takeWhile { it.operation.sequence <= barrierSeq }
                    if (pending.isEmpty()) {
                        val hasMoreCandidates = selectNextPrivacyControl(
                            privacyQueue = privacyQueue,
                            pendingFirstSequence = pendingFirstSeq,
                            confirmedSequence = confirmedSequence,
                            deferredDigests = deferredPrivacyDigests,
                        ) != null
                        if (hasMoreCandidates) continue
                        throw LatteSyncFailure("pending-dependency")
                    }
                } else if (deferredBarrierSequence != null && pending.isNotEmpty()) {
                    val barrierLimit = deferredBarrierSequence
                    pending = pending.takeWhile { it.operation.sequence <= barrierLimit }
                    if (pending.isEmpty()) throw LatteSyncFailure("pending-dependency")
                }
                if (pending.isEmpty()) {
                    if (privacyQueue.isNotEmpty()) throw LatteSyncFailure("pending-dependency")
                    return PublishStepResult(
                        drained = true,
                        revision = currentRevision,
                        canSkipDelivery = canSkipDelivery,
                    )
                }
                val batch = appendOperationsStep(
                    repository = repository,
                    pending = pending,
                    currentRevision = currentRevision,
                    appendBatches = appendBatches,
                    publication = publication,
                    titles = titles,
                    isCurrent = isCurrent,
                    progress = progress,
                )
                currentRevision = batch.revision
                confirmedSequence = maxOf(confirmedSequence ?: 0L, pending.last().operation.sequence)
                canSkipDelivery = batch.canSkipDelivery && privacySteps == 0
                titles = batch.titles
                cachedPrivacy = null
                deferredPrivacyDigests.clear()
                deferredBarrierSequence = null
                appendBatches++
            }
            val drained = repository.nextPublication(isCurrent) == null &&
                repository.prepareDeliveryPrivacy(isCurrent).isEmpty()
            return PublishStepResult(drained = drained, revision = currentRevision, canSkipDelivery = canSkipDelivery)
        }

        private fun isPendingSelfBarrierCandidate(
            candidate: PrivacyControlRequest,
            confirmedSequence: Long?,
        ): Boolean {
            if (confirmedSequence == null) return false
            val marker = candidate.marker.operation
            val barrier = candidate.barrier.operation
            return marker.deviceId == scope.deviceId &&
                barrier.deviceId == scope.deviceId &&
                marker.sequence > confirmedSequence &&
                barrier.sequence > marker.sequence
        }

        private fun selectNextPrivacyControl(
            privacyQueue: List<PrivacyControlRequest>,
            pendingFirstSequence: Long?,
            confirmedSequence: Long?,
            deferredDigests: Set<String>,
        ): PrivacyControlRequest? {
            var fallback: PrivacyControlRequest? = null
            for (candidate in privacyQueue) {
                if (candidate.digest in deferredDigests) continue
                val marker = candidate.marker.operation
                if (pendingFirstSequence != null && marker.sequence > pendingFirstSequence) continue
                if (isPendingSelfBarrierCandidate(candidate, confirmedSequence)) {
                    return candidate
                }
                if (fallback == null) {
                    fallback = candidate
                }
            }
            return fallback
        }

        private fun collectPrivacyBatchCandidates(
            privacyQueue: List<PrivacyControlRequest>,
            pendingFirstSequence: Long?,
            confirmedSequence: Long?,
            deferredDigests: Set<String>,
        ): List<PrivacyControlRequest> {
            val batch = ArrayList<PrivacyControlRequest>(minOf(privacyQueue.size, MAX_PRIVACY_RECONCILE_BATCH))
            var estimatedBytes = 0
            for (candidate in privacyQueue) {
                if (batch.size >= MAX_PRIVACY_RECONCILE_BATCH) break
                if (candidate.digest in deferredDigests) continue
                val marker = candidate.marker.operation
                if (pendingFirstSequence != null && marker.sequence > pendingFirstSequence) continue
                if (isPendingSelfBarrierCandidate(candidate, confirmedSequence)) continue
                val itemEstimate = ((candidate.bytes().size * 4) / 3) + 192
                if (batch.isNotEmpty() && estimatedBytes + itemEstimate > MAX_PRIVACY_BATCH_WIRE_BYTES) break
                batch += candidate
                estimatedBytes += itemEstimate
            }
            return batch
        }

        private suspend fun reconcilePrivacyBatchStep(
            repository: ServerDeliveryPersistence,
            batch: List<PrivacyControlRequest>,
            privacyProcessed: Long,
            privacyTotal: Long,
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): PrivacyBatchStepResult {
            try {
                progress(
                    LibrarySyncProgressUpdate(
                        phase = LibrarySyncPhase.PREPARING,
                        processed = privacyProcessed,
                        total = privacyTotal,
                        unit = LibrarySyncProgressUnit.CHANGES,
                        pendingChanges = (privacyTotal - privacyProcessed).coerceAtLeast(0L),
                        confirmedChanges = privacyProcessed,
                    ),
                )
                val (requestId, payloadControls) = withContext(Dispatchers.IO) {
                    val id = sha256(
                        (fence.json().toString() + batch.joinToString("\n") { it.digest }).encodeToByteArray(),
                    )
                    val encoded = JsonArray(
                        batch.map { control ->
                            buildJsonObject {
                                put("controlWireBase64", Base64.getEncoder().encodeToString(control.bytes()))
                                put("requestDigest", control.digest)
                            }
                        },
                    )
                    id to encoded
                }
                val result = transport.execute(
                    "/v3/stacks/${stack.name}/privacy:reconcile-batch",
                    request(requestId) {
                        put("controls", payloadControls)
                    },
                )
                admission.validate(result)
                val reconciledArray = result.getValue("reconciled").jsonArray
                require(reconciledArray.size in 1..batch.size) {
                    "Privacy batch reconciliation returned invalid count"
                }
                var runningFence = fence
                val confirmedPairs =
                    ArrayList<Pair<PrivacyControlRequest, ServerPrivacyConfirmation>>(reconciledArray.size)
                for (index in reconciledArray.indices) {
                    val control = batch[index]
                    val proof = admission.privacy(reconciledArray[index].jsonObject, runningFence, control)
                    confirmedPairs += control to proof
                    runningFence = runningFence.copy(
                        privacyGeneration = maxOf(
                            runningFence.privacyGeneration,
                            proof.scope.privacyGeneration,
                        ),
                    )
                }
                repository.reconcileServerPrivacyBatch(confirmedPairs, isCurrent)
                fence = runningFence
                val nextProcessed = privacyProcessed + confirmedPairs.size
                progress(
                    LibrarySyncProgressUpdate(
                        phase = LibrarySyncPhase.PREPARING,
                        processed = nextProcessed,
                        total = privacyTotal,
                        unit = LibrarySyncProgressUnit.CHANGES,
                        pendingChanges = (privacyTotal - nextProcessed).coerceAtLeast(0L),
                        confirmedChanges = nextProcessed,
                        advanced = true,
                    ),
                )
                val remainingError = result["remainingError"]?.takeUnless { it is JsonNull }?.jsonObject
                if (remainingError != null) {
                    val code = remainingError.string("code")
                    val retryAfter = runCatching {
                        remainingError["retryAfterSeconds"]?.jsonPrimitive?.content?.toLongOrNull()
                    }.getOrNull()
                    val blockedControl = batch.getOrNull(confirmedPairs.size)
                    when (code) {
                        "operation-conflict" -> throw PrivacyControlConflict(
                            blockedControl?.digest ?: batch.first().digest,
                            LatteSyncFailure(code, retryAfter, retryable = false, httpStatus = 409),
                        )
                        "pending-dependency" -> return PrivacyBatchStepResult(
                            reconciledCount = confirmedPairs.size,
                            blockedControl = blockedControl,
                        )
                        else -> throw LatteSyncFailure(
                            code,
                            retryAfter,
                            retryable = code in RETRYABLE_REMAINING_ERRORS,
                        )
                    }
                }
                return PrivacyBatchStepResult(
                    reconciledCount = confirmedPairs.size,
                    blockedControl = null,
                )
            } catch (error: LatteSyncFailure) {
                if (error.code == "operation-conflict") {
                    throw PrivacyControlConflict(batch.first().digest, error)
                }
                if (error.code != "pending-dependency") throw error
                return PrivacyBatchStepResult(reconciledCount = 0, blockedControl = batch.first())
            }
        }

        private suspend fun reconcilePrivacyStep(
            repository: ServerDeliveryPersistence,
            control: PrivacyControlRequest,
            privacyProcessed: Long,
            privacyTotal: Long,
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): Boolean {
            try {
                progress(
                    LibrarySyncProgressUpdate(
                        phase = LibrarySyncPhase.PREPARING,
                        processed = privacyProcessed,
                        total = privacyTotal,
                        unit = LibrarySyncProgressUnit.CHANGES,
                        pendingChanges = (privacyTotal - privacyProcessed).coerceAtLeast(0L),
                        confirmedChanges = privacyProcessed,
                    ),
                )
                val (requestId, controlWireBase64) = withContext(Dispatchers.IO) {
                    sha256("${control.digest}:${fence.json()}".encodeToByteArray()) to
                        Base64.getEncoder().encodeToString(control.bytes())
                }
                val result = transport.execute(
                    "/v3/stacks/${stack.name}/privacy:reconcile",
                    request(requestId) {
                        put("controlWireBase64", controlWireBase64)
                        put("requestDigest", control.digest)
                    },
                )
                val proof = admission.privacy(result, fence, control)
                repository.reconcileServerPrivacy(control, proof, isCurrent)
                val nextProcessed = privacyProcessed + 1
                progress(
                    LibrarySyncProgressUpdate(
                        phase = LibrarySyncPhase.PREPARING,
                        processed = nextProcessed,
                        total = privacyTotal,
                        unit = LibrarySyncProgressUnit.CHANGES,
                        pendingChanges = (privacyTotal - nextProcessed).coerceAtLeast(0L),
                        confirmedChanges = nextProcessed,
                        advanced = true,
                    ),
                )
                fence = fence.copy(
                    privacyGeneration = maxOf(
                        fence.privacyGeneration,
                        proof.scope.privacyGeneration,
                    ),
                )
                return true
            } catch (error: LatteSyncFailure) {
                if (error.code == "operation-conflict") {
                    throw PrivacyControlConflict(control.digest, error)
                }
                if (error.code != "pending-dependency") throw error
                return false
            }
        }

        private suspend fun appendOperationsStep(
            repository: ServerDeliveryPersistence,
            pending: List<StoredOperation>,
            currentRevision: Long,
            appendBatches: Int,
            publication: LattePublicationProgress,
            titles: SyncPublicationTitleProgress?,
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): AppendBatchOutcome {
            val (requestId, wirePairs) = withContext(Dispatchers.IO) {
                val id = sha256(
                    (fence.json().toString() + pending.joinToString("\n") { it.hash }).encodeToByteArray(),
                )
                val wires = pending.map { stored ->
                    val encoded = Base64.getEncoder().encodeToString(stored.bytes())
                    stored to (encoded to latteOperationWire(stored, encoded))
                }
                id to wires
            }
            val requestSelfAck = admission.supportsContiguousSelfAck &&
                pending.none { it.operation.payload is RedactedActivity }
            val result = transport.execute(
                "/v3/stacks/${stack.name}/events:append",
                request(requestId) {
                    put("operations", JsonArray(wirePairs.map { it.second.second }))
                    if (requestSelfAck) put("selfAck", true)
                },
            )
            val appendedFence = admission.scope(result, fence, allowPrivacyAdvance = true)
            val receipts = result.getValue("confirmations").jsonArray
            require(result.long("acceptedCount") == receipts.size.toLong() && receipts.size <= pending.size)
            val confirmed = receipts.mapIndexed { index, raw ->
                pending[index] to admission.confirmation(raw.jsonObject, appendedFence, pending[index])
            }
            val selfAckedThrough = result["selfAckedThrough"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.let {
                require(!it.isString)
                it.content.toLong()
            }
            // Advance any contiguous server self-acked prefix atomically with publication confirmation.
            val selfAckedPrefix = if (requestSelfAck && selfAckedThrough != null) {
                buildList {
                    for (index in confirmed.indices) {
                        val (stored, confirmation) = confirmed[index]
                        if (confirmation.revision != currentRevision + index + 1 ||
                            confirmation.revision > selfAckedThrough ||
                            stored.operation.payload is RedactedActivity
                        ) {
                            break
                        }
                        add(SyncDeliveryRecord(confirmation.revision, stored, stored.hash, null))
                    }
                }
            } else {
                emptyList()
            }
            val nextRevision = if (selfAckedPrefix.isNotEmpty()) {
                repository.confirmServerPublicationsAndApplyDelivery(
                    confirmed,
                    currentRevision,
                    selfAckedPrefix.last().revision,
                    selfAckedPrefix,
                    emptyList(),
                    isCurrent,
                )
            } else {
                repository.confirmServerPublications(confirmed, isCurrent)
                currentRevision
            }
            if (selfAckedPrefix.size < confirmed.size) {
                cachePublishedWires(
                    confirmed.subList(selfAckedPrefix.size, confirmed.size),
                    wirePairs.subList(selfAckedPrefix.size, confirmed.size),
                )
            }
            val nextBatchCount = appendBatches + 1
            confirmed.maxOfOrNull { it.second.revision }?.let { openedHead = maxOf(openedHead, it) }
            val remainingError = result["remainingError"]?.takeUnless { it is JsonNull }?.jsonObject
            val nextCanSkipDelivery = selfAckedPrefix.isNotEmpty() &&
                selfAckedPrefix.size == confirmed.size &&
                appendedFence == fence &&
                remainingError == null
            val counts = repository.publicationProgress(isCurrent)
            val nextTitles = if (nextBatchCount % 4 == 0 || counts?.pending == 0L) {
                repository.publicationTitleProgress(isCurrent)
            } else {
                titles
            }
            progress(publication.update(counts, committed = true, titles = nextTitles))
            fence = appendedFence
            remainingError?.let { errorObj ->
                val code = errorObj.string("code")
                val retryAfter = runCatching {
                    errorObj["retryAfterSeconds"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content?.toLongOrNull()
                }.getOrNull()
                throw LatteSyncFailure(code, retryAfter, retryable = code in RETRYABLE_REMAINING_ERRORS)
            }
            require(confirmed.isNotEmpty()) { "Publication made no progress" }
            return AppendBatchOutcome(
                revision = nextRevision,
                canSkipDelivery = nextCanSkipDelivery,
                titles = nextTitles,
            )
        }

        private fun cachePublishedWires(
            confirmed: List<Pair<StoredOperation, ServerConfirmation>>,
            wirePairs: List<Pair<StoredOperation, Pair<String, JsonObject>>>,
        ) {
            confirmed.forEachIndexed { index, (stored, _) ->
                if (recentlyPublished.size >= MAX_RECENT_PUBLISHED) {
                    val oldest = recentlyPublished.entries.firstOrNull()?.key
                    if (oldest != null) recentlyPublished.remove(oldest)
                }
                recentlyPublished[stored.operation.operationId] = PublishedWireCache(
                    stored = stored,
                    wireBase64 = wirePairs[index].second.first,
                )
            }
        }

        private suspend fun snapshot(
            isCurrent: () -> Boolean,
            progress: (LibrarySyncProgressUpdate) -> Unit,
        ): SyncDeliveryCut = LatteSnapshotTransfer(
            context,
            transport,
            admission,
            installationId,
            stack,
            fence,
            openedHead,
            isCurrent,
            progress,
        ).download()

        private fun request(id: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
            buildJsonObject {
                put("requestId", id)
                put("fence", fence.json())
                put("installationId", installationId)
                block()
            }
    }

    internal companion object {
        const val MAX_RECENT_PUBLISHED = 2_048
        const val MAX_LONG_POLL_TIMEOUT_SECONDS = 25
        const val MAX_PRIVACY_RECONCILE_BATCH = 64
        const val MAX_PRIVACY_BATCH_WIRE_BYTES = 350_000
        val RETRYABLE_REMAINING_ERRORS = setOf(
            "retry-later",
            "maintenance",
            "privacy-pending",
            "connection-temporarily-unavailable",
        )
    }
}

private val STALE_FENCE_CODES = setOf(
    "scope-changed",
    "epoch-changed",
    "replay-required",
    "fence-stale",
    "ack-out-of-range",
)
private val NON_FENCE_CONFLICT_CODES = setOf("operation-conflict", "pending-dependency")

private fun LatteSyncFailure.isStaleFenceFailure(): Boolean =
    code in STALE_FENCE_CODES || (httpStatus == 409 && code !in NON_FENCE_CONFLICT_CODES)

private class PublishedWireCache(
    val stored: StoredOperation,
    val wireBase64: String,
)

private class PublishOutcome(
    val drained: Boolean,
    val revision: Long,
    val canSkipDelivery: Boolean,
    val reconcilePublication: Boolean,
    val privacyConflict: PrivacyControlConflict?,
)

private class PublishStepResult(
    val drained: Boolean,
    val revision: Long,
    val canSkipDelivery: Boolean,
)

private class PrivacyBatchStepResult(
    val reconciledCount: Int,
    val blockedControl: PrivacyControlRequest?,
)

private class AppendBatchOutcome(
    val revision: Long,
    val canSkipDelivery: Boolean,
    val titles: SyncPublicationTitleProgress?,
)

private class DecodedDeliveryPage(
    val fixedUpper: Long,
    val through: Long,
    val privacyComplete: Boolean,
    val records: List<SyncDeliveryRecord>,
    val controls: List<SyncDeliveryPrivacy>,
)

private class DeliveryPageOutcome(
    val revision: Long,
    val upper: Long,
    val privacyComplete: Boolean,
    val complete: Boolean,
    val hadContent: Boolean,
)

private class PrivacyControlConflict(
    val digest: String,
    val failure: LatteSyncFailure,
) : Exception(failure)

internal fun latteOperationWire(
    stored: StoredOperation,
    encodedWire: String = Base64.getEncoder().encodeToString(stored.bytes()),
): JsonObject {
    val operation = stored.operation
    return buildJsonObject {
        put("operationId", operation.operationId)
        put("writer", operation.deviceId)
        put("sequence", operation.sequence)
        put("operationHash", stored.hash)
        put("wireBase64", encodedWire)
    }
}

private val IDENTIFIER_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

private fun identifier(value: String): String = value.also {
    require(it.matches(IDENTIFIER_REGEX))
}

private fun JsonObject.supportsMigrations(): Boolean = get("capabilities")?.jsonArray?.any {
    require(it.jsonPrimitive.isString)
    it.jsonPrimitive.content in setOf(MIGRATION_CAPABILITY, MIGRATION_LIFECYCLE_CAPABILITY)
} == true

private fun JsonObject.supportsMigrationRetirement(): Boolean = get("capabilities")?.jsonArray?.any {
    it.jsonPrimitive.content == MIGRATION_LIFECYCLE_CAPABILITY
} == true
