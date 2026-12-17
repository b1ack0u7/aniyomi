package mihon.domain.extensionstore.service

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.domain.extensionstore.model.ExtensionStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import okio.BufferedSource
import okio.GzipSource
import okio.buffer
import okio.gzip
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import kotlin.coroutines.cancellation.CancellationException

class ExtensionStoreService(
    private val networkHelper: NetworkHelper,
) {
    /**
     * Dedicated [Json] for store payloads: proto3 JSON encodes 64-bit integers as strings.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        isLenient = true
    }

    private val protoBuf = ProtoBuf

    suspend fun fetchStore(
        indexUrl: String,
        existingSigningKey: String? = null,
        allowLegacy404Fallback: Boolean = false,
    ): Result<ExtensionStore> = withIOContext {
        val parsedUrl = parseValidHttpsUrl(indexUrl)
            ?: return@withIOContext Result.failure(IllegalArgumentException("Invalid store URL"))
        val normalizedUrl = parsedUrl.toString()

        try {
            Result.success(fetchSingleStore(normalizedUrl, remainingHops = MAX_INDEX_V2_HOPS))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (
                allowLegacy404Fallback &&
                e is HttpException &&
                e.code == HTTP_NOT_FOUND &&
                normalizedUrl.endsWith(LEGACY_REPO_SUFFIX) &&
                existingSigningKey != null &&
                !ExtensionStore.isPlaceholderSigningKey(existingSigningKey)
            ) {
                probeLegacy404Fallback(normalizedUrl, existingSigningKey)
                    ?.let { return@withIOContext Result.success(it) }
            }

            if (!allowLegacy404Fallback && isBareStoreUrl(parsedUrl)) {
                probeBareStoreUrl(normalizedUrl)
                    ?.let { return@withIOContext Result.success(it) }
            }

            logcat(LogPriority.ERROR, e) { "Failed to fetch extension store '$normalizedUrl'" }
            Result.failure(e)
        }
    }

    suspend fun fetchMangaExtensions(store: ExtensionStore): List<ExtensionStoreExtensionDto> = withIOContext {
        require(!store.isLegacy) { "Legacy store '${store.indexUrl}' does not use v2 extension list" }

        val listUrl = store.extensionListUrl
        if (listUrl != null) {
            val validListUrl = requireValidHttpsUrl(listUrl)
            return@withIOContext decodeMangaExtensionList(fetchBytes(validListUrl)).extensions
        }

        val validIndexUrl = requireValidHttpsUrl(store.indexUrl)
        val decodedStore = decodeMangaStore(fetchBytes(validIndexUrl))
        decodedStore.extensionList?.let { return@withIOContext it.extensions }

        val fallbackListUrl = decodedStore.extensionListUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withIOContext emptyList()
        decodeMangaExtensionList(fetchBytes(requireValidHttpsUrl(fallbackListUrl))).extensions
    }

    suspend fun fetchAnimeExtensions(store: ExtensionStore): List<AnimeExtensionStoreExtensionDto> = withIOContext {
        require(!store.isLegacy) { "Legacy store '${store.indexUrl}' does not use v2 extension list" }

        val listUrl = store.extensionListUrl
        if (listUrl != null) {
            val validListUrl = requireValidHttpsUrl(listUrl)
            return@withIOContext decodeAnimeExtensionList(fetchBytes(validListUrl)).extensions
        }

        val validIndexUrl = requireValidHttpsUrl(store.indexUrl)
        val decodedStore = decodeAnimeStore(fetchBytes(validIndexUrl))
        decodedStore.extensionList?.let { return@withIOContext it.extensions }

        val fallbackListUrl = decodedStore.extensionListUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withIOContext emptyList()
        decodeAnimeExtensionList(fetchBytes(requireValidHttpsUrl(fallbackListUrl))).extensions
    }

    fun decodeMangaStore(bytes: ByteArray): ExtensionStoreDto =
        decodeJsonOrProto(decompressIfGzipped(bytes), ExtensionStoreDto.serializer())

    fun decodeAnimeStore(bytes: ByteArray): AnimeExtensionStoreDto =
        decodeJsonOrProto(decompressIfGzipped(bytes), AnimeExtensionStoreDto.serializer())

    fun decodeMangaExtensionList(bytes: ByteArray): ExtensionStoreListDto =
        decodeJsonOrProto(decompressIfGzipped(bytes), ExtensionStoreListDto.serializer())

    fun decodeAnimeExtensionList(bytes: ByteArray): AnimeExtensionStoreListDto =
        decodeJsonOrProto(decompressIfGzipped(bytes), AnimeExtensionStoreListDto.serializer())

    fun decodeStoreMetadata(bytes: ByteArray): ExtensionStoreMetadataDto =
        decodeJsonOrProto(decompressIfGzipped(bytes), ExtensionStoreMetadataDto.serializer())

    private suspend fun fetchSingleStore(url: String, remainingHops: Int): ExtensionStore {
        val bytes = fetchBytes(url)
        if (bytes.isEmpty()) {
            throw IllegalArgumentException("Empty extension store response")
        }

        val bomOffset = if (hasUtf8Bom(bytes)) UTF8_BOM_SIZE else 0
        val firstNonWsIndex = findFirstNonWhitespaceIndex(bytes, bomOffset)
        val firstByte = bytes.getOrNull(firstNonWsIndex)
        val couldBeProtoTag1 = bomOffset == 0 && bytes.firstOrNull() == PROTO_FIELD_1_LEN_TAG

        if (firstByte == JSON_ARRAY_START && (!couldBeProtoTag1 || isJsonArray(bytes, bomOffset))) {
            if (!url.endsWith(LEGACY_INDEX_SUFFIX)) {
                throw IllegalArgumentException("Provided legacy store URL is not valid")
            }
            val repoJsonUrl = url.removeSuffix(LEGACY_INDEX_SUFFIX) + LEGACY_REPO_SUFFIX
            val repoBytes = fetchBytes(repoJsonUrl)
            val repoBomOffset = if (hasUtf8Bom(repoBytes)) UTF8_BOM_SIZE else 0
            val legacy = decodeJson(repoBytes, repoBomOffset, NetworkLegacyExtensionRepo.serializer())
            return resolveLegacyRepo(legacy, repoJsonUrl, remainingHops)
        }

        if (firstByte == JSON_OBJECT_START) {
            val legacy = try {
                decodeJson(bytes, bomOffset, NetworkLegacyExtensionRepo.serializer())
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (legacy != null) {
                return resolveLegacyRepo(legacy, url, remainingHops)
            }

            try {
                val metadata = decodeJson(bytes, bomOffset, ExtensionStoreMetadataDto.serializer())
                return validateStore(metadata.toExtensionStore(url))
            } catch (e: SerializationException) {
                if (!couldBeProtoTag1) throw e
            } catch (e: IllegalArgumentException) {
                if (!couldBeProtoTag1) throw e
            }
        }

        val metadata = protoBuf.decodeFromByteArray(ExtensionStoreMetadataDto.serializer(), bytes)
        return validateStore(metadata.toExtensionStore(url))
    }

    private suspend fun resolveLegacyRepo(
        legacy: NetworkLegacyExtensionRepo,
        repoJsonUrl: String,
        remainingHops: Int,
    ): ExtensionStore {
        val nextIndexV2 = legacy.indexV2?.trim()?.takeIf { it.isNotEmpty() }
        if (nextIndexV2 != null) {
            if (remainingHops <= 0) {
                throw IllegalStateException("Exceeded maximum index_v2 redirects")
            }
            val validatedV2Url = requireValidHttpsUrl(nextIndexV2)
            return fetchSingleStore(validatedV2Url, remainingHops - 1)
        }
        return validateStore(legacy.toExtensionStore(repoJsonUrl))
    }

    private suspend fun probeLegacy404Fallback(
        repoJsonUrl: String,
        existingSigningKey: String,
    ): ExtensionStore? {
        val baseUrl = repoJsonUrl.removeSuffix(LEGACY_REPO_SUFFIX)
        val candidates = listOf("$baseUrl/index.pb", "$baseUrl/index.json")
        for (candidateUrl in candidates) {
            val store = try {
                fetchSingleStore(candidateUrl, remainingHops = 0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }

            if (!store.isLegacy && ExtensionStore.signingKeysMatch(store.signingKey, existingSigningKey)) {
                return store
            }
            logcat(LogPriority.WARN) {
                "Rejected 404 fallback candidate '$candidateUrl': signing key mismatch or legacy response"
            }
        }
        return null
    }

    private suspend fun probeBareStoreUrl(normalizedUrl: String): ExtensionStore? {
        val trimmed = normalizedUrl.trimEnd('/')
        val candidates = listOf("$trimmed/index.pb", "$trimmed/repo.json")
        for (candidateUrl in candidates) {
            try {
                return fetchSingleStore(candidateUrl, remainingHops = MAX_INDEX_V2_HOPS)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    private suspend fun fetchBytes(url: String): ByteArray {
        val response = networkHelper.client.newCall(GET(url)).awaitSuccess()
        return response.body.source().decompressIfGzipped().use { it.readByteArray() }
    }

    private fun <T> decodeJsonOrProto(
        bytes: ByteArray,
        deserializer: DeserializationStrategy<T>,
    ): T {
        if (bytes.isEmpty()) {
            throw IllegalArgumentException("Empty extension store payload")
        }
        val bomOffset = if (hasUtf8Bom(bytes)) UTF8_BOM_SIZE else 0
        val firstNonWsIndex = findFirstNonWhitespaceIndex(bytes, bomOffset)
        val firstByte = bytes.getOrNull(firstNonWsIndex)
        if (firstByte == JSON_OBJECT_START) {
            val couldBeProtoTag1 = bomOffset == 0 && bytes.firstOrNull() == PROTO_FIELD_1_LEN_TAG
            try {
                return decodeJson(bytes, bomOffset, deserializer)
            } catch (e: SerializationException) {
                if (!couldBeProtoTag1) throw e
            } catch (e: IllegalArgumentException) {
                if (!couldBeProtoTag1) throw e
            }
        }
        return protoBuf.decodeFromByteArray(deserializer, bytes)
    }

    private fun <T> decodeJson(
        bytes: ByteArray,
        offset: Int,
        deserializer: DeserializationStrategy<T>,
    ): T {
        return Buffer().use { buffer ->
            buffer.write(bytes, offset, bytes.size - offset)
            json.decodeFromBufferedSource(deserializer, buffer)
        }
    }

    private fun isJsonArray(bytes: ByteArray, offset: Int): Boolean {
        return try {
            val text = bytes.decodeToString(startIndex = offset)
            json.parseToJsonElement(text) is JsonArray
        } catch (_: Exception) {
            false
        }
    }

    private fun validateStore(store: ExtensionStore): ExtensionStore {
        if (store.name.isBlank()) {
            throw IllegalArgumentException("Extension store name is blank")
        }
        if (store.signingKey.isBlank()) {
            throw IllegalArgumentException("Extension store signing key is blank")
        }
        store.extensionListUrl?.let { requireValidHttpsUrl(it) }
        return store
    }

    companion object {
        private const val GZIP_MAGIC = 0x1F8B
        private const val HTTP_NOT_FOUND = 404
        private const val MAX_INDEX_V2_HOPS = 1
        private const val UTF8_BOM_SIZE = 3
        private const val JSON_ARRAY_START = '['.code.toByte()
        private const val JSON_OBJECT_START = '{'.code.toByte()
        private const val PROTO_FIELD_1_LEN_TAG = 0x0A.toByte()
        private const val LEGACY_INDEX_SUFFIX = "/index.min.json"
        private const val LEGACY_REPO_SUFFIX = "/repo.json"

        fun isValidStoreUrl(rawUrl: String): Boolean = parseValidHttpsUrl(rawUrl) != null

        fun parseValidHttpsUrl(rawUrl: String): HttpUrl? {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return null
            if (!parsed.isHttps) return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return parsed
        }

        private fun requireValidHttpsUrl(rawUrl: String): String {
            return parseValidHttpsUrl(rawUrl)?.toString()
                ?: throw IllegalArgumentException("Invalid store URL: must be HTTPS without credentials")
        }

        private fun isBareStoreUrl(url: HttpUrl): Boolean {
            if (url.query != null || url.fragment != null) return false
            val lastSegment = url.pathSegments.lastOrNull { it.isNotEmpty() }
            return lastSegment == null || !lastSegment.contains('.')
        }

        fun BufferedSource.decompressIfGzipped(): BufferedSource {
            val isGzipped = peek().use { peeked ->
                try {
                    (peeked.readShort().toInt() and 0xFFFF) == GZIP_MAGIC
                } catch (_: Exception) {
                    false
                }
            }
            return if (isGzipped) gzip().buffer() else this
        }

        fun decompressIfGzipped(bytes: ByteArray): ByteArray {
            if (bytes.size < 2) return bytes
            val magic = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
            if (magic != GZIP_MAGIC) return bytes
            return GzipSource(Buffer().write(bytes)).buffer().use { it.readByteArray() }
        }

        private fun hasUtf8Bom(bytes: ByteArray): Boolean {
            return bytes.size >= UTF8_BOM_SIZE &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
        }

        private fun findFirstNonWhitespaceIndex(bytes: ByteArray, startIndex: Int): Int {
            var index = startIndex
            while (index < bytes.size) {
                when (bytes[index].toInt()) {
                    0x20, 0x09, 0x0A, 0x0D -> index++
                    else -> return index
                }
            }
            return index
        }
    }
}
