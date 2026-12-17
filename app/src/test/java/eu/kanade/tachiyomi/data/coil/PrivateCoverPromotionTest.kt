package eu.kanade.tachiyomi.data.coil

import android.content.Context
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.ContentSessions
import aniyomi.domain.sync.causal.Stack
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.Options
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.FileSystem
import okio.ForwardingSource
import okio.Path.Companion.toOkioPath
import okio.buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.nio.file.Path
import java.util.Base64

class PrivateCoverPromotionTest {
    @TempDir
    lateinit var directory: Path

    @AfterEach
    fun cleanup() {
        ContentSessions.provider = null
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a projected favorite without public authority cannot promote or remove an existing Coil snapshot`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(directory).use { f ->
            f.seedSnapshot()
            f.fetch(
                stack,
                projectedFavorite = true,
                eligible = { false },
                diskAllowed = { false },
            ) shouldBe f.payload
            f.cover.exists() shouldBe false
            f.snapshotBytes() shouldBe f.payload
            f.networkCalls shouldBe 0
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `public favorite authority can promote exact bytes even when the rendered favorite hint is false`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(directory).use { f ->
            f.seedSnapshot()
            f.fetch(stack, projectedFavorite = false, eligible = { true }, diskAllowed = { true }) shouldBe f.payload
            f.cover.readBytes().toList() shouldBe f.payload
            f.snapshotBytes() shouldBe null
            f.networkCalls shouldBe 0
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `read only image policy cannot promote or delete a cached image even with public favorite authority`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(directory).use { f ->
            f.seedSnapshot()
            f.fetch(
                stack,
                projectedFavorite = true,
                eligible = { true },
                diskAllowed = { true },
                cachePolicy = CachePolicy.READ_ONLY,
            ) shouldBe f.payload
            f.cover.exists() shouldBe false
            f.snapshotBytes() shouldBe f.payload
            f.networkCalls shouldBe 0
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `revocation during snapshot staging leaves the Coil source and removes only its own temporary file`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(directory).use { f ->
            f.seedSnapshot()
            f.fetch(
                stack,
                projectedFavorite = true,
                eligible = { f.stagingFiles().isEmpty() },
                diskAllowed = { true },
            ) shouldBe f.payload
            f.cover.exists() shouldBe false
            f.snapshotBytes() shouldBe f.payload
            f.networkCalls shouldBe 0
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a private cache miss returns the image stream without durable cover or Coil payload`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(directory).use { f ->
                f.fetch(
                    stack,
                    projectedFavorite = true,
                    eligible = { false },
                    diskAllowed = { false },
                ) shouldBe f.payload
                f.cover.exists() shouldBe false
                f.snapshotBytes() shouldBe null
                f.networkCalls shouldBe 1
                f.stagingFiles() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `a public cache miss still supports real cover promotion with the authoritative permit`(stack: Stack) =
        runBlocking<Unit> {
            Fixture(directory).use { f ->
                f.fetch(stack, projectedFavorite = true, eligible = { true }, diskAllowed = { true }) shouldBe f.payload
                f.cover.readBytes().toList() shouldBe f.payload
                f.snapshotBytes() shouldBe null
                f.networkCalls shouldBe 1
                f.stagingFiles() shouldBe emptyList()
            }
        }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `revocation while reading a network body preserves the original stream and cannot commit cache bytes`(
        stack: Stack,
    ) = runBlocking<Unit> {
        Fixture(directory).use { f ->
            var permitted = true
            f.onBodyRead = { permitted = false }
            f.fetch(
                stack,
                projectedFavorite = true,
                eligible = { permitted },
                diskAllowed = { permitted },
            ) shouldBe f.payload
            f.cover.exists() shouldBe false
            f.snapshotBytes() shouldBe null
            f.networkCalls shouldBe 1
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @Test
    fun `revocation at final replacement preserves a preexisting public cover byte for byte`() = runBlocking<Unit> {
        Fixture(directory).use { f ->
            val previous = "preexisting-public-cover".toByteArray()
            f.cover.parentFile.mkdirs()
            f.cover.writeBytes(previous)
            writePublicCover(Buffer().write(f.payload.toByteArray()), f.cover) {
                f.stagingFiles().isEmpty()
            } shouldBe false
            f.cover.readBytes().toList() shouldBe previous.toList()
            f.stagingFiles() shouldBe emptyList()
        }
    }

    @Test
    fun `an authority stays expired after a privacy ABA`() = runBlocking<Unit> {
        var reads = 0
        val identity = PublicCoverAuthority.Identity("/edition", 4, emptySet())
        val authority = PublicCoverAuthority({ false }) {
            reads++
            PublicCoverAuthority.Observation(identity, true)
        }
        authority.eligible() shouldBe true
        ContentPrivacyBoundary.change { Unit }
        authority.eligible() shouldBe false
        authority.diskWritesAllowed() shouldBe false
        authority.eligible() shouldBe false
        reads shouldBe 1
    }

    @Test
    fun `physical replacement cannot be adopted by an old image authority even with identical displayed metadata`() =
        runBlocking<Unit> {
            val original = PublicCoverAuthority.Identity("/edition", 4, setOf("binding-original"))
            var current = original
            val authority = PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(current, true) }
            authority.eligible() shouldBe true
            current = original.copy(generation = 5, bindings = setOf("binding-replacement"))
            authority.eligible() shouldBe false
            current = original
            authority.eligible() shouldBe false
            PublicCoverAuthority({ false }) { PublicCoverAuthority.Observation(current, true) }.eligible() shouldBe true
        }

    private class Fixture(directory: Path) : AutoCloseable {
        val payload = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aD1sAAAAASUVORK5CYII=",
        ).toList()
        val cover = directory.resolve("favorites/public-cover.png").toFile()
        private val cache = DiskCache.Builder()
            .directory(directory.resolve("coil").toFile().toOkioPath())
            .fileSystem(FileSystem.SYSTEM)
            .maxSizeBytes(1024 * 1024)
            .build()
        private val imageLoader = mockk<ImageLoader> { every { diskCache } returns cache }
        var networkCalls = 0
        var onBodyRead: () -> Unit = {}
        private val client = Call.Factory { request ->
            networkCalls++
            val call = mockk<Call>(relaxed = true)
            val input = object : ForwardingSource(Buffer().write(payload.toByteArray())) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    onBodyRead()
                    return super.read(sink, byteCount)
                }
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = "image/png".toMediaType()
                override fun contentLength() = payload.size.toLong()
                override fun source() = input
            }
            every { call.enqueue(any()) } answers {
                firstArg<Callback>().onResponse(
                    call,
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(body).build(),
                )
            }
            call
        }

        fun seedSnapshot() {
            val editor = requireNotNull(cache.openEditor("public-cover-key"))
            cache.fileSystem.write(editor.data) { write(payload.toByteArray()) }
            editor.commit()
        }

        fun snapshotBytes(): List<Byte>? = cache.openSnapshot("public-cover-key")?.use {
            cache.fileSystem.read(it.data) { readByteArray().toList() }
        }

        fun stagingFiles(): List<String> = cover.parentFile.listFiles().orEmpty()
            .filter { it.name.startsWith(".cover-") }.map { it.name }.sorted()

        suspend fun fetch(
            stack: Stack,
            projectedFavorite: Boolean,
            eligible: suspend () -> Boolean,
            diskAllowed: () -> Boolean,
            cachePolicy: CachePolicy = CachePolicy.ENABLED,
        ): List<Byte> {
            val options = Options(
                context = mockk<Context>(relaxed = true),
                memoryCachePolicy = CachePolicy.DISABLED,
                diskCachePolicy = cachePolicy,
            )
            val fetcher: Fetcher = when (stack) {
                Stack.MANGA -> MangaCoverFetcher(
                    url = "https://public-fixture.invalid/cover.png",
                    isLibraryManga = projectedFavorite,
                    options = options,
                    coverFileLazy = lazy { cover },
                    customCoverFileLazy = lazy { File(cover.parentFile, "no-custom-cover") },
                    diskCacheKeyLazy = lazy { "public-cover-key" },
                    sourceLazy = lazy { null },
                    callFactoryLazy = lazy { client },
                    imageLoader = imageLoader,
                    awaitSource = {},
                    publicCoverEligible = eligible,
                    publicDiskWritesAllowed = diskAllowed,
                )
                Stack.ANIME -> AnimeImageFetcher(
                    url = "https://public-fixture.invalid/cover.png",
                    isLibraryAnime = projectedFavorite,
                    options = options,
                    coverFileLazy = lazy { cover },
                    customCoverFileLazy = lazy { File(cover.parentFile, "no-custom-cover") },
                    diskCacheKeyLazy = lazy { "public-cover-key" },
                    sourceLazy = lazy { null },
                    callFactoryLazy = lazy { client },
                    imageLoader = imageLoader,
                    awaitSource = {},
                    publicCoverEligible = eligible,
                    publicDiskWritesAllowed = diskAllowed,
                )
            }
            val result = fetcher.fetch() as SourceFetchResult
            return result.source.use { it.source().readByteArray().toList() }
        }

        override fun close() {
            cache.shutdown()
        }
    }
}
