package eu.kanade.tachiyomi.sync.v3

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LatteRecoveryVolumeTest {
    @TempDir
    lateinit var tempDir: File

    private class MemoryVolumeStore(var bytes: ByteArray? = null) : LatteRecoveryVolumeStore {
        var failWrite = false

        override fun read(): ByteArray? = bytes?.copyOf()

        override fun write(bytes: ByteArray) {
            if (failWrite) throw IllegalStateException("disk full")
            this.bytes = bytes.copyOf()
        }
    }

    @Test
    fun `archiveAndSelect creates pending file before writer runs and switches volume`() = runBlocking<Unit> {
        val namespace = "latte-v3-test"
        val targetDir = File(tempDir, "nested/no-backup")
        val target = LatteRecoveryTarget("prod", "gen-2", "acct-1")
        val store = MemoryVolumeStore()
        val payload = "backup-payload-v1".encodeToByteArray()
        var existedBeforeWrite = false
        var lengthBeforeWrite = -1L
        var validatedFile: File? = null

        val volume = LatteRecoveryVolume(
            directory = targetDir,
            namespace = namespace,
            store = store,
            writeBackup = { pending ->
                existedBeforeWrite = pending.isFile
                lengthBeforeWrite = pending.length()
                pending.writeBytes(payload)
            },
            validateBackup = { file ->
                validatedFile = file
                require(file.isFile && file.readBytes().contentEquals(payload))
            },
        )

        volume.archiveAndSelect(target)

        val expectedKey = sha256("$namespace:prod:gen-2:acct-1".encodeToByteArray())
        existedBeforeWrite shouldBe true
        lengthBeforeWrite shouldBe 0L
        validatedFile?.name shouldBe "$namespace-recovery-pending.tachibk"
        File(targetDir, "$namespace-recovery-pending.tachibk").exists() shouldBe false
        File(targetDir, "$namespace-recovery-$expectedKey.tachibk").isFile shouldBe true
        volume.suffix shouldBe expectedKey
        volume.hasImport shouldBe true
        volume.readImport().contentEquals(payload) shouldBe true

        val reloaded = LatteRecoveryVolume(
            directory = targetDir,
            namespace = namespace,
            store = store,
            writeBackup = { error("Should not recreate already selected backup") },
            validateBackup = { error("Should not revalidate on readImport") },
        )
        reloaded.suffix shouldBe expectedKey
        reloaded.hasImport shouldBe true
        reloaded.readImport().contentEquals(payload) shouldBe true
    }

    @Test
    fun `archiveAndSelect replaces stale pending file before calling backup writer`() = runBlocking<Unit> {
        val namespace = "latte-v3-test"
        val pending = File(tempDir, "$namespace-recovery-pending.tachibk")
        pending.writeText("stale-partial-data")
        val store = MemoryVolumeStore()
        val payload = "fresh-backup-bytes".encodeToByteArray()
        var lengthWhenWriterStarted = -1L

        val volume = LatteRecoveryVolume(
            directory = tempDir,
            namespace = namespace,
            store = store,
            writeBackup = { file ->
                file.isFile shouldBe true
                lengthWhenWriterStarted = file.length()
                file.writeBytes(payload)
            },
            validateBackup = {},
        )

        volume.archiveAndSelect(LatteRecoveryTarget("prod", "gen-3", "acct-1"))

        lengthWhenWriterStarted shouldBe 0L
        pending.exists() shouldBe false
        volume.readImport().contentEquals(payload) shouldBe true
    }

    @Test
    fun `archiveAndSelect deletes pending file and keeps volume unchanged on failure`() = runBlocking<Unit> {
        val namespace = "latte-v3-test"
        val target = LatteRecoveryTarget("prod", "gen-fail", "acct-1")
        val store = MemoryVolumeStore()

        val volume = LatteRecoveryVolume(
            directory = tempDir,
            namespace = namespace,
            store = store,
            writeBackup = { pending ->
                pending.isFile shouldBe true
                pending.writeText("partial-bytes")
                throw IllegalStateException("backup failed")
            },
            validateBackup = {},
        )

        val failure = runCatching { volume.archiveAndSelect(target) }.exceptionOrNull()

        (failure is IllegalStateException) shouldBe true
        File(tempDir, "$namespace-recovery-pending.tachibk").exists() shouldBe false
        val expectedKey = sha256("$namespace:prod:gen-fail:acct-1".encodeToByteArray())
        File(tempDir, "$namespace-recovery-$expectedKey.tachibk").exists() shouldBe false
        store.bytes.shouldBeNull()
        volume.suffix.shouldBeNull()
        volume.hasImport shouldBe false
    }

    @Test
    fun `archiveAndSelect deletes pending file on empty write or validation error`() = runBlocking<Unit> {
        val namespace = "latte-v3-test"
        val store = MemoryVolumeStore()
        val target = LatteRecoveryTarget("prod", "gen-empty", "acct-1")

        val emptyWriterVolume = LatteRecoveryVolume(
            directory = tempDir,
            namespace = namespace,
            store = store,
            writeBackup = { pending -> pending.isFile shouldBe true },
            validateBackup = {},
        )

        val emptyFailure = runCatching { emptyWriterVolume.archiveAndSelect(target) }.exceptionOrNull()
        (emptyFailure is IllegalArgumentException) shouldBe true
        File(tempDir, "$namespace-recovery-pending.tachibk").exists() shouldBe false
        store.bytes.shouldBeNull()

        val invalidVolume = LatteRecoveryVolume(
            directory = tempDir,
            namespace = namespace,
            store = store,
            writeBackup = { pending -> pending.writeText("corrupt") },
            validateBackup = { throw IllegalStateException("invalid protobuf") },
        )

        val validationFailure = runCatching { invalidVolume.archiveAndSelect(target) }.exceptionOrNull()
        (validationFailure is IllegalStateException) shouldBe true
        File(tempDir, "$namespace-recovery-pending.tachibk").exists() shouldBe false
        val expectedKey = sha256("$namespace:prod:gen-empty:acct-1".encodeToByteArray())
        File(tempDir, "$namespace-recovery-$expectedKey.tachibk").exists() shouldBe false
        store.bytes.shouldBeNull()
    }

    @Test
    fun `archiveAndSelect replaces corrupt existing archive and reuses valid archive on retry`() = runBlocking<Unit> {
        val namespace = "latte-v3-test"
        val target = LatteRecoveryTarget("prod", "gen-retry", "acct-1")
        val expectedKey = sha256("$namespace:prod:gen-retry:acct-1".encodeToByteArray())
        val archive = File(tempDir, "$namespace-recovery-$expectedKey.tachibk")
        archive.writeBytes(ByteArray(0))

        val store = MemoryVolumeStore().apply { failWrite = true }
        val payload = "valid-archive-bytes".encodeToByteArray()
        var writerCalls = 0

        val volume = LatteRecoveryVolume(
            directory = tempDir,
            namespace = namespace,
            store = store,
            writeBackup = { pending ->
                writerCalls++
                pending.isFile shouldBe true
                pending.writeBytes(payload)
            },
            validateBackup = { file ->
                if (!file.readBytes().contentEquals(payload)) {
                    throw IllegalStateException("corrupt archive")
                }
            },
        )

        val firstFailure = runCatching { volume.archiveAndSelect(target) }.exceptionOrNull()
        (firstFailure is IllegalStateException) shouldBe true
        writerCalls shouldBe 1
        archive.readBytes().contentEquals(payload) shouldBe true
        volume.suffix.shouldBeNull()

        store.failWrite = false
        volume.archiveAndSelect(target)

        writerCalls shouldBe 1
        volume.suffix shouldBe expectedKey
        volume.hasImport shouldBe true
        volume.readImport().contentEquals(payload) shouldBe true
    }
}
