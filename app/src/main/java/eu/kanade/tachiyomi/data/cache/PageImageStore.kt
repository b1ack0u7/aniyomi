package eu.kanade.tachiyomi.data.cache

import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

interface PageImageStore {
    fun isImageInCache(imageUrl: String): Boolean

    @Throws(IOException::class)
    fun putImageToCache(imageUrl: String, response: Response)

    @Throws(IOException::class)
    fun openImageStream(imageUrl: String): InputStream

    fun remove(imageUrl: String) {}

    fun evictAll() {}
}

class InMemoryPageImageStore(
    private val maxSizeBytes: Int = defaultMaxSizeBytes(),
) : PageImageStore {
    private val lock = Any()
    private val entries = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var currentSizeBytes = 0L

    override fun isImageInCache(imageUrl: String): Boolean = synchronized(lock) {
        entries.containsKey(imageUrl)
    }

    @Throws(IOException::class)
    override fun putImageToCache(imageUrl: String, response: Response) {
        val bytes = try {
            readBoundedBytes(response, maxSizeBytes)
        } finally {
            runCatching { response.body.close() }
        }
        synchronized(lock) {
            entries.remove(imageUrl)?.let { currentSizeBytes -= it.size.toLong() }
            entries[imageUrl] = bytes
            currentSizeBytes += bytes.size.toLong()
            trimToSize(maxSizeBytes.toLong())
        }
    }

    @Throws(IOException::class)
    override fun openImageStream(imageUrl: String): InputStream {
        val bytes = synchronized(lock) { entries[imageUrl] }
            ?: throw IOException("Page image evicted from incognito memory cache")
        return ByteArrayInputStream(bytes)
    }

    override fun remove(imageUrl: String) {
        synchronized(lock) {
            entries.remove(imageUrl)?.let { currentSizeBytes -= it.size.toLong() }
        }
    }

    override fun evictAll() {
        synchronized(lock) {
            entries.clear()
            currentSizeBytes = 0L
        }
    }

    private fun trimToSize(targetSize: Long) {
        val iterator = entries.entries.iterator()
        while (currentSizeBytes > targetSize && iterator.hasNext()) {
            val eldest = iterator.next()
            currentSizeBytes -= eldest.value.size.toLong()
            iterator.remove()
        }
    }

    private fun readBoundedBytes(response: Response, maxBytes: Int): ByteArray {
        val source = response.body.source()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = source.read(buffer, 0, buffer.size)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Image size exceeds incognito memory cache limit ($maxBytes)")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    companion object {
        private const val MAX_CACHE_BYTES = 32L * 1024 * 1024

        fun defaultMaxSizeBytes(maxMemoryBytes: Long = Runtime.getRuntime().maxMemory()): Int {
            return minOf(MAX_CACHE_BYTES, maxMemoryBytes / 8).toInt().coerceAtLeast(1)
        }
    }
}
