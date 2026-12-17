package eu.kanade.tachiyomi.extension.anime.api

import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.service.AnimeExtensionStoreExtensionDto
import mihon.domain.extensionstore.service.ExtensionStoreContentWarningDto
import mihon.domain.extensionstore.service.ExtensionStoreResourcesDto
import mihon.domain.extensionstore.service.ExtensionStoreService
import mihon.domain.extensionstore.service.ExtensionStoreSourceDto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test

class AnimeExtensionApiTest {

    private fun store(
        indexUrl: String,
        signingKey: String,
        isLegacy: Boolean,
    ) = ExtensionStore(
        indexUrl = indexUrl,
        name = "Test Anime Store",
        badgeLabel = "TAS",
        signingKey = signingKey,
        contact = ExtensionStore.Contact(website = "https://anime.example", discord = null),
        isLegacy = isLegacy,
        extensionListUrl = null,
        iconUrl = null,
    )

    @Test
    fun `v2 anime store maps isTorrent sources libVersion range and strips Aniyomi prefix`() = runTest {
        val v2Store = store("https://yuzono.example/index.pb", "key-yuzono", isLegacy = false)
        val service = mockk<ExtensionStoreService>()
        coEvery { service.fetchAnimeExtensions(v2Store) } returns listOf(
            AnimeExtensionStoreExtensionDto(
                name = "Aniyomi: TorrentAnime",
                packageName = "eu.kanade.tachiyomi.animeextension.en.torrent",
                resources = ExtensionStoreResourcesDto(
                    apkUrl = "https://cdn.example/apk/torrent.apk",
                    iconUrl = "https://cdn.example/icon/torrent.png",
                ),
                extensionLib = "16",
                versionCode = 10,
                versionName = "16.10",
                contentWarning = ExtensionStoreContentWarningDto.NSFW,
                isTorrent = true,
                sources = listOf(
                    ExtensionStoreSourceDto(
                        id = 101L,
                        name = "TorrentAnime",
                        language = "en",
                        homeUrl = "https://torrent.example",
                    ),
                ),
            ),
            // Lib version 17 exceeds LIB_VERSION_MAX (16) and must be filtered out
            AnimeExtensionStoreExtensionDto(
                name = "Aniyomi: FutureExt",
                packageName = "eu.kanade.tachiyomi.animeextension.en.future",
                resources = ExtensionStoreResourcesDto(
                    apkUrl = "https://cdn.example/apk/future.apk",
                    iconUrl = "",
                ),
                extensionLib = "17",
                versionCode = 1,
                versionName = "17.1",
            ),
            // Malformed version must not throw NumberFormatException
            AnimeExtensionStoreExtensionDto(
                name = "Aniyomi: BrokenVersion",
                packageName = "eu.kanade.tachiyomi.animeextension.en.broken",
                resources = ExtensionStoreResourcesDto(
                    apkUrl = "https://cdn.example/apk/broken.apk",
                    iconUrl = "",
                ),
                extensionLib = "not-a-number",
                versionCode = 1,
                versionName = "bad",
            ),
        )

        val api = AnimeExtensionApi(
            getExtensionStoreProvider = {
                mockk<GetAnimeExtensionStore> { coEvery { getAll() } returns listOf(v2Store) }
            },
            extensionStoreServiceProvider = { service },
            jsonProvider = { Json { ignoreUnknownKeys = true } },
        )

        val result = api.findExtensions()

        result.failed shouldBe emptyList()
        result.succeeded shouldContainKey v2Store.indexUrl
        val ext = result.succeeded.getValue(v2Store.indexUrl).extensions.single()
        ext.name shouldBe "TorrentAnime"
        ext.pkgName shouldBe "eu.kanade.tachiyomi.animeextension.en.torrent"
        ext.isTorrent shouldBe true
        ext.isNsfw shouldBe true
        ext.libVersion shouldBe 16.0
        ext.lang shouldBe "en"
        ext.apkUrl shouldBe "https://cdn.example/apk/torrent.apk"
        ext.iconUrl shouldBe "https://cdn.example/icon/torrent.png"
        ext.repoUrl shouldBe v2Store.indexUrl
        ext.repoSigningKey shouldBe v2Store.signingKey
        ext.sources.single().id shouldBe 101L
        api.getApkUrl(ext) shouldBe "https://cdn.example/apk/torrent.apk"
    }

    @Test
    fun `legacy anime store fetches index_min_json and separates HTTP 200 empty from errors`() = runTest {
        val legacyStore = store("https://legacy.example/repo/repo.json", "key-legacy", isLegacy = true)
        val emptyStore = store("https://empty.example/index.pb", "key-empty", isLegacy = false)
        val brokenStore = store("https://broken.example/index.pb", "key-broken", isLegacy = false)

        val legacyPayload = """
            [
              {
                "name": "Aniyomi: LegacyStream",
                "pkg": "eu.kanade.tachiyomi.animeextension.es.legacy",
                "apk": "aniyomi-es.legacy-v14.5.apk",
                "lang": "es",
                "code": 5,
                "version": "14.5",
                "nsfw": 0,
                "torrent": 1,
                "sources": [
                  { "id": 55, "lang": "es", "name": "LegacyStream", "baseUrl": "https://legacy.stream" }
                ]
              },
              {
                "name": "Aniyomi: BadVer",
                "pkg": "eu.kanade.tachiyomi.animeextension.es.bad",
                "apk": "bad.apk",
                "lang": "es",
                "code": 1,
                "version": "oops",
                "nsfw": 0,
                "torrent": 0,
                "sources": []
              }
            ]
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url == "https://legacy.example/repo/index.min.json") {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(legacyPayload.toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        val networkHelper = mockk<NetworkHelper> { every { this@mockk.client } returns client }
        val service = mockk<ExtensionStoreService>()
        coEvery { service.fetchAnimeExtensions(emptyStore) } returns emptyList()
        coEvery { service.fetchAnimeExtensions(brokenStore) } throws IllegalStateException("HTTP 404")

        val api = AnimeExtensionApi(
            networkServiceProvider = { networkHelper },
            getExtensionStoreProvider = {
                mockk<GetAnimeExtensionStore> {
                    coEvery { getAll() } returns listOf(legacyStore, emptyStore, brokenStore)
                }
            },
            extensionStoreServiceProvider = { service },
            jsonProvider = { Json { ignoreUnknownKeys = true } },
        )

        val result = api.findExtensions()

        result.configuredStores shouldHaveSize 3
        result.failed shouldBe listOf(brokenStore)
        result.succeeded shouldContainKey emptyStore.indexUrl
        result.succeeded.getValue(emptyStore.indexUrl).extensions shouldBe emptyList()

        val legacyExt = result.succeeded.getValue(legacyStore.indexUrl).extensions.single()
        legacyExt.name shouldBe "LegacyStream"
        legacyExt.isTorrent shouldBe true
        legacyExt.apkUrl shouldBe "https://legacy.example/repo/apk/aniyomi-es.legacy-v14.5.apk"
        legacyExt.iconUrl shouldBe "https://legacy.example/repo/icon/eu.kanade.tachiyomi.animeextension.es.legacy.png"
        legacyExt.repoUrl shouldBe legacyStore.indexUrl
    }
}
