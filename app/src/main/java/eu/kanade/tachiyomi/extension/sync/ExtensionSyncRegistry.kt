package eu.kanade.tachiyomi.extension.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

object ExtensionSyncRegistry {
    private val mutableCandidates = MutableStateFlow<List<CloudExtensionCandidate>>(emptyList())
    val candidates = mutableCandidates.asStateFlow()
    private var downloader: (suspend (CloudExtensionCandidate) -> File)? = null
    private var epoch = 0L
    private val mutableAuthority = MutableStateFlow(0L)
    val authority = mutableAuthority.asStateFlow()
    var requestRefresh: (() -> Unit)? = null

    @Synchronized
    fun replace(
        candidates: List<CloudExtensionCandidate>,
        download: suspend (CloudExtensionCandidate) -> File,
    ) {
        downloader = download
        mutableCandidates.value = candidates.toList()
    }

    @Synchronized
    fun clear() {
        epoch++
        mutableAuthority.value = epoch
        downloader = null
        mutableCandidates.value = emptyList()
    }

    @Synchronized
    fun isCurrent(candidate: CloudExtensionCandidate): Boolean =
        downloader != null && candidate in mutableCandidates.value

    @Synchronized
    fun token(candidate: CloudExtensionCandidate): Long {
        check(isCurrent(candidate))
        return epoch
    }

    @Synchronized
    fun isCurrent(candidate: CloudExtensionCandidate, token: Long): Boolean = epoch == token && isCurrent(candidate)

    suspend fun download(candidate: CloudExtensionCandidate): File {
        val (generation, read) = synchronized(this) {
            check(isCurrent(candidate)) { "Extension is no longer available" }
            epoch to checkNotNull(downloader)
        }
        val file = read(candidate)
        if (!synchronized(this) { epoch == generation && isCurrent(candidate) }) {
            file.delete()
            error("Extension session changed")
        }
        return file
    }
}
