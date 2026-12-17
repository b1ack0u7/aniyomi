package eu.kanade.tachiyomi.ui.sync

import aniyomi.domain.sync.causal.HistoryClearPreview
import aniyomi.domain.sync.causal.Stack
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
enum class HistoryClearLocalState { PENDING, LOCAL_COMMITTED, REVIEW_REQUIRED }

@Serializable
data class HistoryClearPart(
    val preview: HistoryClearPreview,
    val operationId: String,
    val owner: String,
    val state: HistoryClearLocalState = HistoryClearLocalState.PENDING,
)

@Serializable
data class HistoryClearIntent(val id: String, val parts: Map<Stack, HistoryClearPart>)

/** The journal is written before either independent database transaction. It contains technical identity only. */
open class HistoryClearJournal(private val file: File) {
    open fun read(): List<HistoryClearIntent> = if (file.exists()) {
        Json.decodeFromString(
            file.readText(),
        )
    } else {
        emptyList()
    }

    open fun write(intents: List<HistoryClearIntent>) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val pending = File(file.parentFile, "${file.name}.pending")
        FileOutputStream(pending).use {
            it.write(Json.encodeToString(intents).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        Files.move(
            pending.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        // Android's internal filesystem supports directory fsync via a read-only channel on Linux.
        java.nio.channels.FileChannel.open(file.parentFile!!.toPath(), java.nio.file.StandardOpenOption.READ).use {
            it.force(true)
        }
    }
}
