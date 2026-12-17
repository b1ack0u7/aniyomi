package aniyomi.data.sync.causal

import aniyomi.domain.sync.causal.ActivityValidation
import aniyomi.domain.sync.causal.DurableReceipt
import aniyomi.domain.sync.causal.ImportDecision
import aniyomi.domain.sync.causal.PrivacyControlOutcome
import aniyomi.domain.sync.causal.PrivacyControlReceipt
import aniyomi.domain.sync.causal.PrivacyControlRequest
import aniyomi.domain.sync.causal.PrivacyReceiptVerifier
import aniyomi.domain.sync.causal.RecordActivity
import aniyomi.domain.sync.causal.RedactedActivity
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.StoredOperation
import aniyomi.domain.sync.causal.SyncReducer
import aniyomi.domain.sync.causal.SyncScope
import aniyomi.domain.sync.causal.SyncWire
import aniyomi.domain.sync.causal.validateSuppression
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A test-only authority journal. Its principal is supplied by the authenticated test transport. */
internal class ControlledPrivacyAuthority(
    val path: Path = Files.createTempFile("sync-control-authority", ".db"),
) : AutoCloseable {
    private val db = DriverManager.getConnection("jdbc:sqlite:$path")
    private val authorityId = "controlled-authority"
    private val secret: ByteArray
    val publishedAttempts = mutableListOf<ByteArray>()

    init {
        db.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("PRAGMA synchronous=FULL")
            statement.execute("PRAGMA busy_timeout=5000")
            statement.execute(
                "CREATE TABLE IF NOT EXISTS enrollment (account TEXT, collection TEXT, epoch TEXT, stack TEXT, " +
                    "device TEXT, PRIMARY KEY(collection,epoch,stack,device))",
            )
            statement.execute(
                "CREATE TABLE IF NOT EXISTS journal (collection TEXT, epoch TEXT, stack TEXT, id TEXT, " +
                    "device TEXT, seq INTEGER, hash TEXT, projection BLOB, terminal TEXT, " +
                    "PRIMARY KEY(collection,epoch,stack,id), UNIQUE(collection,epoch,stack,device,seq))",
            )
            statement.execute(
                "CREATE TABLE IF NOT EXISTS control (digest TEXT PRIMARY KEY, request BLOB, receipt BLOB)",
            )
            statement.execute("CREATE TABLE IF NOT EXISTS signing_key (secret BLOB)")
        }
        secret = db.prepareStatement("SELECT secret FROM signing_key").use { statement ->
            statement.executeQuery().use { result ->
                if (result.next()) result.getBytes(1) else null
            }
        } ?: ByteArray(32).also { key ->
            SecureRandom().nextBytes(key)
            db.prepareStatement("INSERT INTO signing_key VALUES (?)").use { statement ->
                statement.setBytes(1, key)
                statement.executeUpdate()
            }
        }
    }

    fun enroll(account: String, scope: SyncScope, stack: Stack) {
        val owner = db.prepareStatement("SELECT account FROM enrollment WHERE collection=? LIMIT 1").use { statement ->
            statement.setString(1, scope.collectionId)
            statement.executeQuery().use { result -> if (result.next()) result.getString(1) else null }
        }
        require(owner == null || owner == account) { "Collection belongs to another principal" }
        db.prepareStatement("INSERT INTO enrollment VALUES (?,?,?,?,?)").use { statement ->
            statement.setString(1, account)
            statement.setString(2, scope.collectionId)
            statement.setString(3, scope.dataEpoch)
            statement.setString(4, stack.name)
            statement.setString(5, scope.deviceId)
            statement.executeUpdate()
        }
    }

    private fun authorize(account: String, device: String, stored: StoredOperation) {
        val operation = stored.operation
        require(operation.deviceId == device) { "Transport principal does not own stream" }
        val enrolled = db.prepareStatement(
            "SELECT account FROM enrollment WHERE collection=? AND epoch=? AND stack=? AND device=?",
        ).use { statement ->
            statement.setString(1, operation.collectionId)
            statement.setString(2, operation.dataEpoch)
            statement.setString(3, operation.stack.name)
            statement.setString(4, device)
            statement.executeQuery().use { result -> if (result.next()) result.getString(1) else null }
        }
        require(enrolled == account) { "Unenrolled account or stream" }
    }

    @Synchronized
    fun publish(account: String, device: String, bytes: ByteArray): DurableReceipt? = transaction {
        val stored = StoredOperation.decode(bytes)
        require(stored.operation.payload !is RedactedActivity)
        authorize(account, device, stored)
        publishedAttempts += bytes.copyOf()
        val prior = row(stored)
        if (prior != null) {
            require(prior.hash == stored.hash && prior.stored.operation.dot == stored.operation.dot)
            require(prior.terminal == null) { "Original payload is terminally suppressed" }
            require(prior.stored.bytes().contentEquals(bytes))
        } else {
            insert(stored, stored.hash, null)
        }
        val state = SyncReducer.reduce(rows(stored).map { it.stored.operation }, cancelledIds(stored))
        require(stored.operation.operationId !in state.rejected) { "Rejected publication" }
        if (stored.operation.operationId in state.appliedOperationIds) stored.receipt() else null
    }

    @Synchronized
    fun reconcile(
        account: String,
        device: String,
        request: PrivacyControlRequest,
    ): PrivacyControlReceipt = transaction {
        require(request.accountId == account)
        authorize(account, device, request.marker)
        val barrier = request.barrier
        if (barrier.operation.deviceId == device) {
            authorize(account, device, barrier)
        } else {
            val trustedBarrier = requireNotNull(row(barrier)) { "Foreign barrier was never authenticated" }
            require(trustedBarrier.hash == barrier.hash && trustedBarrier.stored == barrier)
        }
        val oldControl = controls().find { it.first.digest == request.digest }
        if (oldControl != null) return@transaction oldControl.second
        val marker = request.marker
        val originalHash = (marker.operation.payload as RedactedActivity).originalHash
        val prior = row(marker)
        if (prior != null) {
            require(prior.stored.operation.dot == marker.operation.dot && prior.hash == originalHash)
            require(prior.terminal == null) { "Different control already owns terminal dot" }
            val original = prior.stored.operation
            val imported = original.payload as? ImportDecision
            val activity = original.payload as? RecordActivity ?: imported?.activity
                ?: throw IllegalArgumentException("Only activity can be suppressed")
            val expected = RedactedActivity(
                original.operationId, prior.hash, original.dot, activity.activityId,
                imported?.importSourceId, imported?.decisionId, imported?.let(SyncWire::payloadHash),
                activity.item.editionId, activity.item.id, false, activity.item.urlHash,
                ActivityValidation(
                    activity.cycle,
                    activity.checkpoint,
                    activity.observedBarriers,
                    activity.startOperationId,
                ),
            )
            require(marker.operation == original.copy(payload = expected)) {
                "Control changed original technical metadata"
            }
        }
        val barrierRow = row(barrier)
        if (barrierRow == null) {
            insert(barrier, barrier.hash, null)
        } else {
            require(barrierRow.hash == barrier.hash && barrierRow.stored == barrier)
        }
        val outcome = if (prior == null) PrivacyControlOutcome.CANCELLED else PrivacyControlOutcome.SUPPRESSED
        if (prior == null) {
            insert(marker, originalHash, request.digest)
        } else {
            db.prepareStatement(
                "UPDATE journal SET projection=?,terminal=? WHERE collection=? AND epoch=? AND stack=? AND id=?",
            ).use { statement ->
                statement.setBytes(1, marker.bytes())
                statement.setString(2, request.digest)
                bindScope(statement, 3, marker)
                statement.setString(6, marker.operation.operationId)
                statement.executeUpdate()
            }
        }
        val currentCancellation = if (outcome ==
            PrivacyControlOutcome.CANCELLED
        ) {
            setOf(marker.operation.operationId)
        } else {
            emptySet()
        }
        val state = SyncReducer.reduce(
            rows(marker).map { it.stored.operation },
            cancelledIds(marker) + currentCancellation,
        )
        request.validateSuppression(state)
        require(marker.operation.operationId !in state.rejected)
        require(barrier.operation.operationId !in state.rejected)
        val unsigned = PrivacyControlReceipt(request.digest, account, authorityId, outcome, "")
        val receipt = unsigned.copy(proof = sign(unsigned.signedBytes()))
        db.prepareStatement("INSERT INTO control VALUES (?,?,?)").use { statement ->
            statement.setString(1, request.digest)
            statement.setBytes(2, request.bytes())
            statement.setBytes(3, receipt.bytes())
            statement.executeUpdate()
        }
        receipt
    }

    fun verifier(account: String) = PrivacyReceiptVerifier { request, receipt ->
        runCatching {
            receipt.validateAgainst(request)
            receipt.accountId == account &&
                receipt.authorityId == authorityId &&
                MessageDigest.isEqual(sign(receipt.signedBytes()).toByteArray(), receipt.proof.toByteArray())
        }.getOrDefault(false)
    }

    fun controls(): List<Pair<PrivacyControlRequest, PrivacyControlReceipt>> =
        db.prepareStatement("SELECT request,receipt FROM control ORDER BY digest").use { statement ->
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) {
                        add(
                            PrivacyControlRequest.decode(result.getBytes(1)) to
                                PrivacyControlReceipt.decode(result.getBytes(2)),
                        )
                    }
                }
            }
        }

    fun downloads(scope: SyncScope, stack: Stack): List<StoredOperation> =
        rows(scope.collectionId, scope.dataEpoch, stack).filter { it.terminal == null }.map { it.stored }

    fun snapshotText(scope: SyncScope, stack: Stack): String =
        rows(scope.collectionId, scope.dataEpoch, stack).joinToString("\n") {
            it.stored.bytes().toString(Charsets.UTF_8)
        }

    private fun cancelledIds(stored: StoredOperation): Set<String> = controls().filter { (request, receipt) ->
        val marker = request.marker.operation
        val scope = stored.operation
        receipt.outcome == PrivacyControlOutcome.CANCELLED &&
            marker.collectionId == scope.collectionId &&
            marker.dataEpoch == scope.dataEpoch &&
            marker.stack == scope.stack
    }.map { it.first.marker.operation.operationId }.toSet()

    private data class Row(val stored: StoredOperation, val hash: String, val terminal: String?)

    private fun row(stored: StoredOperation): Row? = rows(stored).find {
        it.stored.operation.operationId == stored.operation.operationId ||
            it.stored.operation.dot == stored.operation.dot
    }?.also { require(it.stored.operation.operationId == stored.operation.operationId) { "Dot collision" } }

    private fun rows(stored: StoredOperation) =
        rows(stored.operation.collectionId, stored.operation.dataEpoch, stored.operation.stack)

    private fun rows(collection: String, epoch: String, stack: Stack): List<Row> = db.prepareStatement(
        "SELECT projection,hash,terminal FROM journal WHERE collection=? AND epoch=? AND stack=? ORDER BY device,seq",
    ).use { statement ->
        statement.setString(1, collection)
        statement.setString(2, epoch)
        statement.setString(3, stack.name)
        statement.executeQuery().use { result ->
            buildList {
                while (result.next()) {
                    add(
                        Row(StoredOperation.decode(result.getBytes(1)), result.getString(2), result.getString(3)),
                    )
                }
            }
        }
    }

    private fun insert(stored: StoredOperation, hash: String, terminal: String?) {
        val op = stored.operation
        db.prepareStatement("INSERT INTO journal VALUES (?,?,?,?,?,?,?,?,?)").use { statement ->
            bindScope(statement, 1, stored)
            statement.setString(4, op.operationId)
            statement.setString(5, op.deviceId)
            statement.setLong(6, op.sequence)
            statement.setString(7, hash)
            statement.setBytes(8, stored.bytes())
            statement.setString(9, terminal)
            statement.executeUpdate()
        }
    }

    private fun bindScope(statement: java.sql.PreparedStatement, start: Int, stored: StoredOperation) {
        statement.setString(start, stored.operation.collectionId)
        statement.setString(start + 1, stored.operation.dataEpoch)
        statement.setString(start + 2, stored.operation.stack.name)
    }

    private fun sign(bytes: ByteArray): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret, "HmacSHA256"))
        doFinal(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun <T> transaction(block: Connection.() -> T): T {
        check(db.autoCommit)
        db.autoCommit = false
        try {
            val result = db.block()
            db.commit()
            return result
        } catch (error: Throwable) {
            db.rollback()
            throw error
        } finally {
            db.autoCommit = true
        }
    }

    override fun close() = db.close()
}
