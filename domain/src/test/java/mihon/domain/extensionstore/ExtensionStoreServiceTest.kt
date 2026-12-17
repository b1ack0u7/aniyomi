package mihon.domain.extensionstore

import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.result.shouldBeFailure
import io.kotest.matchers.result.shouldBeSuccess
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extensionstore.model.ExtensionStore
import mihon.domain.extensionstore.service.AnimeExtensionStoreDto
import mihon.domain.extensionstore.service.AnimeExtensionStoreExtensionDto
import mihon.domain.extensionstore.service.AnimeExtensionStoreListDto
import mihon.domain.extensionstore.service.ExtensionStoreContactDto
import mihon.domain.extensionstore.service.ExtensionStoreContentWarningDto
import mihon.domain.extensionstore.service.ExtensionStoreDto
import mihon.domain.extensionstore.service.ExtensionStoreExtensionDto
import mihon.domain.extensionstore.service.ExtensionStoreListDto
import mihon.domain.extensionstore.service.ExtensionStoreResourcesDto
import mihon.domain.extensionstore.service.ExtensionStoreService
import mihon.domain.extensionstore.service.ExtensionStoreSourceDto
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.jupiter.api.Test

class ExtensionStoreServiceTest {

    @Test
    fun `fetchStore and fetchMangaExtensions decode Keiyoushi protobuf with inline and external lists`() = runTest {
        val inlinePayload = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Keiyoushi",
                badgeLabel = "Keiyoushi",
                signingKey = "aa11bb22",
                contact = ExtensionStoreContactDto(
                    website = "https://keiyoushi.github.io",
                    discord = "https://discord.gg/keiyoushi",
                ),
                iconUrl = "https://keiyoushi.github.io/icon.png",
                extensionList = ExtensionStoreListDto(
                    extensions = listOf(
                        ExtensionStoreExtensionDto(
                            name = "MangaDex",
                            packageName = "eu.kanade.tachiyomi.extension.all.mangadex",
                            resources = ExtensionStoreResourcesDto(
                                apkUrl = "https://keiyoushi.github.io/apk/mangadex.apk",
                                iconUrl = "https://keiyoushi.github.io/icon/mangadex.png",
                            ),
                            extensionLib = "1.4",
                            versionCode = 42L,
                            versionName = "1.4.42",
                            contentWarning = ExtensionStoreContentWarningDto.SAFE,
                            sources = listOf(
                                ExtensionStoreSourceDto(
                                    id = 2499283573021220255L,
                                    name = "MangaDex",
                                    language = "en",
                                    homeUrl = "https://mangadex.org",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val externalListPayload = ProtoBuf.encodeToByteArray(
            ExtensionStoreListDto(
                extensions = listOf(
                    ExtensionStoreExtensionDto(
                        name = "External Manga",
                        packageName = "eu.kanade.tachiyomi.extension.en.external",
                        resources = ExtensionStoreResourcesDto(
                            apkUrl = "https://keiyoushi.github.io/apk/ext.apk",
                            iconUrl = "https://keiyoushi.github.io/icon/ext.png",
                        ),
                        extensionLib = "1.4",
                        versionCode = 7L,
                        versionName = "1.4.7",
                        contentWarning = ExtensionStoreContentWarningDto.NSFW,
                    ),
                ),
            ),
        )
        val externalStorePayload = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Keiyoushi Split",
                badgeLabel = "Split",
                signingKey = "aa11bb22",
                contact = ExtensionStoreContactDto(website = "https://keiyoushi.github.io"),
                extensionListUrl = "https://keiyoushi.github.io/extensions.pb",
            ),
        )

        val service = createService(
            mapOf(
                "https://keiyoushi.github.io/index.pb" to BinaryResponse(inlinePayload),
                "https://keiyoushi.github.io/split.pb" to BinaryResponse(gzipCompress(externalStorePayload)),
                "https://keiyoushi.github.io/extensions.pb" to BinaryResponse(gzipCompress(externalListPayload)),
            ),
        )

        val inlineStore = service.fetchStore("https://keiyoushi.github.io/index.pb").shouldBeSuccess()
        inlineStore shouldBe ExtensionStore(
            indexUrl = "https://keiyoushi.github.io/index.pb",
            name = "Keiyoushi",
            badgeLabel = "Keiyoushi",
            signingKey = "aa11bb22",
            contact = ExtensionStore.Contact(
                website = "https://keiyoushi.github.io",
                discord = "https://discord.gg/keiyoushi",
            ),
            isLegacy = false,
            extensionListUrl = null,
            iconUrl = "https://keiyoushi.github.io/icon.png",
        )

        val inlineExtensions = service.fetchMangaExtensions(inlineStore)
        inlineExtensions shouldHaveSize 1
        inlineExtensions.single().packageName shouldBe "eu.kanade.tachiyomi.extension.all.mangadex"
        inlineExtensions.single().sources.single().id shouldBe 2499283573021220255L

        val splitStore = service.fetchStore("https://keiyoushi.github.io/split.pb").shouldBeSuccess()
        splitStore.extensionListUrl shouldBe "https://keiyoushi.github.io/extensions.pb"
        val splitExtensions = service.fetchMangaExtensions(splitStore)
        splitExtensions shouldHaveSize 1
        splitExtensions.single().contentWarning shouldBe ExtensionStoreContentWarningDto.NSFW
    }

    @Test
    fun `fetchStore and fetchAnimeExtensions decode Yuzono and Secozzi protobuf tag 8 isTorrent and tag 9 sources`() =
        runTest {
            val animeStorePayload = ProtoBuf.encodeToByteArray(
                AnimeExtensionStoreDto(
                    name = "Yuzono Anime",
                    badgeLabel = "Yuzono",
                    signingKey = "cc33dd44",
                    contact = ExtensionStoreContactDto(
                        website = "https://yuzono.github.io",
                        discord = "https://discord.gg/yuzono",
                    ),
                    iconUrl = "https://yuzono.github.io/icon.png",
                    extensionList = AnimeExtensionStoreListDto(
                        extensions = listOf(
                            AnimeExtensionStoreExtensionDto(
                                name = "Nyaa",
                                packageName = "eu.kanade.tachiyomi.animeextension.all.nyaa",
                                resources = ExtensionStoreResourcesDto(
                                    apkUrl = "https://yuzono.github.io/apk/nyaa.apk",
                                    iconUrl = "https://yuzono.github.io/icon/nyaa.png",
                                ),
                                extensionLib = "16",
                                versionCode = 19L,
                                versionName = "16.19",
                                contentWarning = ExtensionStoreContentWarningDto.SAFE,
                                isTorrent = true,
                                sources = listOf(
                                    ExtensionStoreSourceDto(
                                        id = 9876543210123456L,
                                        name = "Nyaa",
                                        language = "en",
                                        homeUrl = "https://nyaa.si",
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val animeJson = """
                {
                  "name": "Secozzi Anime",
                  "badgeLabel": "Secozzi",
                  "signingKey": "ee55ff66",
                  "contact": { "website": "https://secozzi.github.io" },
                  "extensionList": {
                    "extensions": [
                      {
                        "name": "TorrentSource",
                        "packageName": "eu.kanade.tachiyomi.animeextension.en.torrent",
                        "resources": {
                          "apkUrl": "https://secozzi.github.io/apk/t.apk",
                          "iconUrl": "https://secozzi.github.io/icon/t.png"
                        },
                        "extensionLib": "15",
                        "versionCode": "101",
                        "versionName": "15.101",
                        "contentWarning": "CONTENT_WARNING_MIXED",
                        "isTorrent": true,
                        "sources": [
                          {
                            "id": "5555555555555555",
                            "name": "TorrentSource",
                            "language": "en",
                            "homeUrl": "https://torrent.example"
                          }
                        ]
                      }
                    ]
                  }
                }
            """.trimIndent()

            val service = createService(
                mapOf(
                    "https://yuzono.github.io/index.pb" to BinaryResponse(animeStorePayload),
                    "https://secozzi.github.io/index.json" to BinaryResponse(
                        byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "\n  $animeJson".toByteArray(),
                    ),
                ),
            )

            // Must not throw a protobuf wire-type mismatch when skipping inline Anime extensionList (tag 101).
            val pbStore = service.fetchStore("https://yuzono.github.io/index.pb").shouldBeSuccess()
            pbStore.name shouldBe "Yuzono Anime"
            pbStore.isLegacy shouldBe false

            val pbExtensions = service.fetchAnimeExtensions(pbStore)
            pbExtensions shouldHaveSize 1
            pbExtensions.single().isTorrent shouldBe true
            pbExtensions.single().sources.single().name shouldBe "Nyaa"
            pbExtensions.single().sources.single().id shouldBe 9876543210123456L

            // Must not mis-parse v2 JSON as legacy repo.json; handles BOM + whitespace + string Longs.
            val jsonStore = service.fetchStore("https://secozzi.github.io/index.json").shouldBeSuccess()
            jsonStore.name shouldBe "Secozzi Anime"
            jsonStore.isLegacy shouldBe false

            val jsonExtensions = service.fetchAnimeExtensions(jsonStore)
            jsonExtensions shouldHaveSize 1
            jsonExtensions.single().versionCode shouldBe 101L
            jsonExtensions.single().isTorrent shouldBe true
            jsonExtensions.single().contentWarning shouldBe ExtensionStoreContentWarningDto.MIXED
            jsonExtensions.single().sources.single().id shouldBe 5555555555555555L
        }

    @Test
    fun `protobuf payload starting with 0x0A 0x7B is not misclassified as JSON`() = runTest {
        // 123-byte name -> tag 1 (0x0A) followed by length 123 (0x7B = '{').
        val name123 = "A".repeat(123)
        val payload = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = name123,
                badgeLabel = "Badge",
                signingKey = "deadbeef",
                contact = ExtensionStoreContactDto(website = "https://proto.example"),
            ),
        )
        payload[0] shouldBe 0x0A.toByte()
        payload[1] shouldBe '{'.code.toByte()

        val service = createService(
            mapOf("https://proto.example/index.pb" to BinaryResponse(payload)),
        )

        val store = service.fetchStore("https://proto.example/index.pb").shouldBeSuccess()
        store.name shouldBe name123
        store.signingKey shouldBe "deadbeef"
    }

    @Test
    fun `fetchStore follows index_v2 with max 1 hop and handles index_min_json redirect`() = runTest {
        val v2Bytes = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Migrated Store",
                badgeLabel = "Migrated",
                signingKey = "112233",
                contact = ExtensionStoreContactDto(website = "https://migrated.example"),
            ),
        )
        val repoWithV2 = """
            {
              "index_v2": "https://migrated.example/index.pb",
              "meta": {
                "name": "Legacy",
                "shortName": "Leg",
                "website": "https://migrated.example",
                "signingKeyFingerprint": "112233"
              }
            }
        """.trimIndent()
        val repoLoop1 = """
            {
              "index_v2": "https://loop.example/repo2.json",
              "meta": { "name": "L1", "website": "https://loop.example", "signingKeyFingerprint": "aaa" }
            }
        """.trimIndent()
        val repoLoop2 = """
            {
              "index_v2": "https://loop.example/index.pb",
              "meta": { "name": "L2", "website": "https://loop.example", "signingKeyFingerprint": "aaa" }
            }
        """.trimIndent()

        val service = createService(
            mapOf(
                "https://migrated.example/index.min.json" to BinaryResponse("[]".toByteArray()),
                "https://migrated.example/repo.json" to BinaryResponse(repoWithV2.toByteArray()),
                "https://migrated.example/index.pb" to BinaryResponse(v2Bytes),
                "https://loop.example/repo.json" to BinaryResponse(repoLoop1.toByteArray()),
                "https://loop.example/repo2.json" to BinaryResponse(repoLoop2.toByteArray()),
            ),
        )

        val migrated = service.fetchStore("https://migrated.example/index.min.json").shouldBeSuccess()
        migrated.indexUrl shouldBe "https://migrated.example/index.pb"
        migrated.isLegacy shouldBe false
        migrated.name shouldBe "Migrated Store"

        // Second index_v2 hop must fail.
        service.fetchStore("https://loop.example/repo.json").shouldBeFailure()
    }

    @Test
    fun `legacy 404 fallback probes index_pb then index_json and enforces signing key pinning`() = runTest {
        val matchingPb = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Keiyoushi",
                badgeLabel = "Keiyoushi",
                signingKey = "aabbccdd",
                contact = ExtensionStoreContactDto(website = "https://keiyoushi.github.io"),
            ),
        )
        val mismatchedPb = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Spoofed",
                badgeLabel = "Spoofed",
                signingKey = "99999999",
                contact = ExtensionStoreContactDto(website = "https://spoofed.example"),
            ),
        )
        val matchingJson = """
            {
              "name": "Json Fallback",
              "badgeLabel": "JF",
              "signingKey": "DDEEFF00",
              "contact": { "website": "https://jsonfallback.example" }
            }
        """.trimIndent().toByteArray()

        val service = createService(
            mapOf(
                "https://match.example/repo.json" to BinaryResponse(byteArrayOf(), code = 404),
                "https://match.example/index.pb" to BinaryResponse(matchingPb),
                "https://mismatch.example/repo.json" to BinaryResponse(byteArrayOf(), code = 404),
                "https://mismatch.example/index.pb" to BinaryResponse(mismatchedPb),
                "https://json.example/repo.json" to BinaryResponse(byteArrayOf(), code = 404),
                "https://json.example/index.pb" to BinaryResponse(byteArrayOf(), code = 404),
                "https://json.example/index.json" to BinaryResponse(matchingJson),
            ),
        )

        // Matching signingKey (case-insensitive) migrates 404 repo.json -> index.pb.
        val migratedPb = service.fetchStore(
            indexUrl = "https://match.example/repo.json",
            existingSigningKey = "  AABBCCDD ",
            allowLegacy404Fallback = true,
        ).shouldBeSuccess()
        migratedPb.indexUrl shouldBe "https://match.example/index.pb"
        migratedPb.isLegacy shouldBe false

        // Falls through to index.json when index.pb returns 404.
        val migratedJson = service.fetchStore(
            indexUrl = "https://json.example/repo.json",
            existingSigningKey = "ddeeff00",
            allowLegacy404Fallback = true,
        ).shouldBeSuccess()
        migratedJson.indexUrl shouldBe "https://json.example/index.json"
        migratedJson.isLegacy shouldBe false

        // Different signingKey MUST be rejected.
        service.fetchStore(
            indexUrl = "https://mismatch.example/repo.json",
            existingSigningKey = "aabbccdd",
            allowLegacy404Fallback = true,
        ).shouldBeFailure()

        // Placeholder signing keys MUST NEVER auto-migrate on 404.
        service.fetchStore(
            indexUrl = "https://match.example/repo.json",
            existingSigningKey = ExtensionStore.NO_SIGNING_KEY,
            allowLegacy404Fallback = true,
        ).shouldBeFailure()
        service.fetchStore(
            indexUrl = "https://match.example/repo.json",
            existingSigningKey = "NOFINGERPRINT-1",
            allowLegacy404Fallback = true,
        ).shouldBeFailure()
    }

    @Test
    fun `manual add probes bare URLs for index_pb then repo_json and rejects unsafe URLs or blank fields`() = runTest {
        val pbStore = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "Bare PB",
                badgeLabel = "PB",
                signingKey = "1234",
                contact = ExtensionStoreContactDto(website = "https://barepb.example"),
            ),
        )
        val legacyRepo = """
            {
              "meta": {
                "name": "Bare Legacy",
                "shortName": "Legacy",
                "website": "https://barelegacy.example",
                "signingKeyFingerprint": "5678"
              }
            }
        """.trimIndent().toByteArray()
        val blankKeyStore = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "No Key",
                badgeLabel = "NK",
                signingKey = "   ",
            ),
        )
        val blankNameStore = ProtoBuf.encodeToByteArray(
            ExtensionStoreDto(
                name = "   ",
                badgeLabel = "NN",
                signingKey = "abcd",
            ),
        )

        val service = createService(
            mapOf(
                "https://barepb.example/repo" to BinaryResponse(byteArrayOf(), code = 404),
                "https://barepb.example/repo/index.pb" to BinaryResponse(pbStore),
                "https://barelegacy.example/repo/" to BinaryResponse(byteArrayOf(), code = 404),
                "https://barelegacy.example/repo/index.pb" to BinaryResponse(byteArrayOf(), code = 404),
                "https://barelegacy.example/repo/repo.json" to BinaryResponse(legacyRepo),
                "https://blank.example/nokey.pb" to BinaryResponse(blankKeyStore),
                "https://blank.example/noname.pb" to BinaryResponse(blankNameStore),
            ),
        )

        val fromBarePb = service.fetchStore("https://barepb.example/repo").shouldBeSuccess()
        fromBarePb.indexUrl shouldBe "https://barepb.example/repo/index.pb"
        fromBarePb.isLegacy shouldBe false

        val fromBareLegacy = service.fetchStore("https://barelegacy.example/repo/").shouldBeSuccess()
        fromBareLegacy.indexUrl shouldBe "https://barelegacy.example/repo/repo.json"
        fromBareLegacy.isLegacy shouldBe true

        // Non-HTTPS and credentialed URLs must fail.
        service.fetchStore("http://barepb.example/repo/index.pb").shouldBeFailure()
        service.fetchStore("https://user:pass@barepb.example/repo/index.pb").shouldBeFailure()

        // Blank name or blank signingKey must fail.
        service.fetchStore("https://blank.example/nokey.pb").shouldBeFailure()
        service.fetchStore("https://blank.example/noname.pb").shouldBeFailure()
    }

    private data class BinaryResponse(
        val bytes: ByteArray,
        val code: Int = 200,
    )

    private fun createService(routes: Map<String, BinaryResponse>): ExtensionStoreService {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val route = routes[request.url.toString()] ?: BinaryResponse(byteArrayOf(), code = 404)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(route.code)
                    .message(if (route.code == 200) "OK" else "Not Found")
                    .body(route.bytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        val networkHelper = mockk<NetworkHelper>()
        every { networkHelper.client } returns client
        return ExtensionStoreService(networkHelper)
    }

    private fun gzipCompress(data: ByteArray): ByteArray {
        val output = Buffer()
        GzipSink(output).buffer().use { sink ->
            sink.write(data)
        }
        return output.readByteArray()
    }
}
