package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.InnerTubeHealthBlockDto
import com.example.data.contract.StreamKindDto
import com.example.data.contract.StreamQuality
import com.example.data.contract.YtdlpResolvedStreamDto
import com.example.data.contract.YtdlpSearchItemDto
import com.example.data.contract.YtdlpSearchResponseDto
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.playback.MediaResolutionState
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.StreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
class InnerTubeIntegrationTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `health dto decodes optional innertube block`() {
        val raw = """
            {
              "status": "ok",
              "service": "cadence-backend",
              "version": "0.2.0",
              "contract_version": "1.0.0",
              "music_filter_active": true,
              "database_configured": false,
              "redis_configured": false,
              "innertube": {
                "enabled": true,
                "library_available": true,
                "version": "2.2.0",
                "client_name": "WEB_REMIX",
                "cache_hits": 4
              }
            }
        """.trimIndent()
        val parsed = json.decodeFromString<HealthResponseDto>(raw)
        assertNotNull(parsed.innertube)
        assertEquals(InnerTubeHealthBlockDto(enabled = true, libraryAvailable = true, version = "2.2.0", cacheHits = 4), parsed.innertube)
    }

    @Test
    fun `buildInnerTubeProxyUri targets innertube stream endpoint`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val resolver = StreamResolver(context = context)
        val uri = resolver.buildInnerTubeProxyUri(
            baseUrl = "https://10.0.2.2:8443/",
            videoId = "YE7VzlLtp-4",
            kind = "music",
            quality = "high",
            acceptCodecs = "opus,aac",
        )
        assertEquals(
            "https://10.0.2.2:8443/v1/innertube/stream/YE7VzlLtp-4?kind=music&quality=high&accept_codecs=opus%2Caac",
            uri,
        )
    }

    @Test
    fun `hasAlternativeResolver allows fallback from innertube to ytdlp`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val resolver = StreamResolver(context = context)
        assertTrue(resolver.hasAlternativeResolver("yt:YE7VzlLtp-4", StreamResolver.RESOLVER_INNERTUBE))
        assertFalse(resolver.hasAlternativeResolver("yt:YE7VzlLtp-4", StreamResolver.RESOLVER_YTDLP))
    }

    @Test
    fun `searchInnerTube propagates CancellationException instead of swallowing it`() = runTest {
        val throwingService = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, method, _ ->
            if (method.name == "searchInnerTube") {
                throw CancellationException("job cancelled")
            }
            error("Unexpected call: ${method.name}")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = null,
            preferDirectInnerTubeProvider = { false },
            serviceProvider = { throwingService },
        )

        var caughtCancellation = false
        try {
            repo.searchInnerTube(baseUrl = "https://10.0.2.2:8443", query = "test")
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must propagate per kotlin-footguns", caughtCancellation)
    }

    @Test
    fun `stream resolver prefers innertube before ytdlp for youtube tracks`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlaybackPreferencesStore.setOfflineModeEnabled(false)
        PlaybackPreferencesStore.setPreferInnerTubeResolver(true)
        PlaybackPreferencesStore.setPreferDirectInnerTube(false)

        try {
            val calls = mutableListOf<String>()
            val fakeService = Proxy.newProxyInstance(
                CadenceApiService::class.java.classLoader,
                arrayOf(CadenceApiService::class.java),
            ) { _, method, _ ->
                calls.add(method.name)
                when (method.name) {
                    "resolveInnerTubeMetadata" -> YtdlpResolvedStreamDto(
                        videoId = "YE7VzlLtp-4",
                        kind = StreamKindDto.MUSIC,
                        codec = "opus",
                        container = "webm",
                        bitrateKbps = 160,
                        sampleRate = 48000,
                        channels = 2,
                        durationS = 225f,
                        contentLength = 4_200_000L,
                        expiresAt = "2099-01-01T00:00:00Z",
                        resolverVersion = "innertube/2.2.0",
                        resolvedAt = "2026-12-24T00:00:00Z",
                        quality = StreamQuality.HIGH,
                        mimeType = "audio/webm",
                    )
                    "searchInnerTube" -> YtdlpSearchResponseDto(
                        query = "bunny",
                        items = listOf(
                            YtdlpSearchItemDto(
                                videoId = "YE7VzlLtp-4",
                                title = "Big Buck Bunny",
                                durationS = 225f,
                            ),
                        ),
                        resolverVersion = "innertube/2.2.0",
                    )
                    else -> error("Unexpected call: ${method.name}")
                }
            } as CadenceApiService

            val repo = CatalogRepository(
                podcastRssClient = null,
                serviceProvider = { fakeService },
            )
            val resolver = StreamResolver(
                context = context,
                catalogRepository = repo,
                allowedHostsProvider = { setOf("10.0.2.2") },
                transportProvider = { com.example.playback.NetworkTransport.WIFI_UNMETERED },
                authorizationTokenProvider = { null },
            )
            val state = resolver.resolveTyped(trackId = "yt:YE7VzlLtp-4", forceRefresh = true)
            assertTrue("Expected Ready but got $state", state is MediaResolutionState.Ready)
            val entry = (state as MediaResolutionState.Ready).entry
            assertEquals(StreamResolver.RESOLVER_INNERTUBE, entry.resolverName)
            assertTrue(entry.uri.toString().contains("/v1/innertube/stream/YE7VzlLtp-4"))
            assertEquals(listOf("resolveInnerTubeMetadata"), calls)
        } finally {
            PlaybackPreferencesStore.setPreferDirectInnerTube(true)
        }
    }

    @Test
    fun `catalog search falls back to direct innertube when backend is unreachable`() = runTest {
        val sampleInnerTubeSearchJson = """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicShelfRenderer": {
                              "contents": [{
                                "musicResponsiveListItemRenderer": {
                                  "overlay": {
                                    "musicItemThumbnailOverlayRenderer": {
                                      "content": {
                                        "musicPlayButtonRenderer": {
                                          "playNavigationEndpoint": {
                                            "watchEndpoint": { "videoId": "dQw4w9WgXcQ" }
                                          }
                                        }
                                      }
                                    }
                                  },
                                  "flexColumns": [
                                    {
                                      "musicResponsiveListItemFlexColumnRenderer": {
                                        "text": { "runs": [{ "text": "Tera Mera Rishta" }] }
                                      }
                                    },
                                    {
                                      "musicResponsiveListItemFlexColumnRenderer": {
                                        "text": {
                                          "runs": [
                                            { "text": "Song" },
                                            { "text": " • " },
                                            { "text": "Mustafa Zahid", "navigationEndpoint": { "browseEndpoint": { "browseId": "UC1234567890" } } }
                                          ]
                                        }
                                      }
                                    }
                                  ],
                                  "fixedColumns": [
                                    {
                                      "musicResponsiveListItemFixedColumnRenderer": {
                                        "text": { "runs": [{ "text": "4:27" }] }
                                      }
                                    }
                                  ],
                                  "thumbnail": {
                                    "musicThumbnailRenderer": {
                                      "thumbnail": {
                                        "thumbnails": [
                                          { "url": "//lh3.googleusercontent.com/art=w544-h544", "width": 544, "height": 544 }
                                        ]
                                      }
                                    }
                                  }
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
        """.trimIndent()

        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        sampleInnerTubeSearchJson.toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            }
            .build()

        val offlineBackend = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, _, _ ->
            throw java.io.IOException("Failed to connect to /10.0.2.2:8443")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp),
            serviceProvider = { offlineBackend },
        )

        val result = repo.search(
            baseUrl = "https://10.0.2.2:8443",
            query = "Tera Mera Rishta",
            category = com.example.ui.model.SearchCategory.SONGS,
            includeMusicVideos = false,
        )

        assertTrue(result.status is com.example.data.repository.CatalogSyncStatus.LiveBackend)
        assertEquals(1, result.tracks.size)
        assertEquals("yt:dQw4w9WgXcQ", result.tracks[0].id)
        assertEquals("Tera Mera Rishta", result.tracks[0].title)
        assertEquals("Mustafa Zahid", result.tracks[0].artistName)
        assertEquals(267, result.tracks[0].durationSeconds)
        assertEquals("https://lh3.googleusercontent.com/art=w544-h544", result.tracks[0].artworkUrl)
    }

    @Test
    fun `direct innertube player rejects cipher-only streams without circumvention`() = runTest {
        val cipherOnlyJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "dQw4w9WgXcQ", "lengthSeconds": "213" },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 160000,
                    "signatureCipher": "s=abc&url=https://example.com"
                  }
                ]
              }
            }
        """.trimIndent()

        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        cipherOnlyJson.toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            }
            .build()

        val client = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp)
        val result = client.resolveDirectAudioStream(videoId = "dQw4w9WgXcQ")
        assertTrue(result is com.example.data.remote.DirectInnerTubePlayerResult.CipherProtected)
    }

    @Test
    fun `browse parser extracts suggestions featured sections and album artist playlist details`() {
        val suggestionsJson = json.parseToJsonElement(
            """
            {
              "contents": [{
                "searchSuggestionsSectionRenderer": {
                  "contents": [
                    { "searchSuggestionRenderer": { "suggestion": { "runs": [{ "text": "tera mera rishta" }] } } },
                    { "historySuggestionRenderer": { "navigationEndpoint": { "searchEndpoint": { "query": "Tera Mera Rishta" } } } },
                    { "searchSuggestionRenderer": { "suggestion": { "runs": [{ "text": "mustafa zahid" }] } } }
                  ]
                }
              }]
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val suggestions = com.example.data.remote.InnerTubeBrowseParser.parseSearchSuggestions(suggestionsJson)
        assertEquals(listOf("tera mera rishta", "mustafa zahid"), suggestions)

        val homeJson = json.parseToJsonElement(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicCarouselShelfRenderer": {
                              "header": {
                                "musicCarouselShelfBasicHeaderRenderer": {
                                  "title": { "runs": [{ "text": "Quick picks" }] }
                                }
                              },
                              "contents": [{
                                "musicResponsiveListItemRenderer": {
                                  "overlay": {
                                    "musicItemThumbnailOverlayRenderer": {
                                      "content": {
                                        "musicPlayButtonRenderer": {
                                          "playNavigationEndpoint": { "watchEndpoint": { "videoId": "abc123def45" } }
                                        }
                                      }
                                    }
                                  },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Skyline" }] } } },
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Nova" }] } } }
                                  ]
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val sections = com.example.data.remote.InnerTubeBrowseParser.parseFeaturedSections(homeJson)
        assertEquals(1, sections.size)
        assertEquals("Quick picks", sections[0].title)
        assertEquals("yt:abc123def45", sections[0].tracks.first().id)

        val albumJson = json.parseToJsonElement(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicResponsiveHeaderRenderer": {
                              "title": { "runs": [{ "text": "Echoes" }] },
                              "subtitle": { "runs": [{ "text": "Album • Nadia Thorne • 2023" }] }
                            }
                          }]
                        }
                      }
                    }
                  }],
                  "secondaryContents": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicShelfRenderer": {
                          "contents": [{
                            "musicResponsiveListItemRenderer": {
                              "overlay": {
                                "musicItemThumbnailOverlayRenderer": {
                                  "content": {
                                    "musicPlayButtonRenderer": {
                                      "playNavigationEndpoint": { "watchEndpoint": { "videoId": "trk00000001" } }
                                    }
                                  }
                                }
                              },
                              "flexColumns": [
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Track One" }] } } },
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "3:15" }] } } }
                              ]
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val album = com.example.data.remote.InnerTubeBrowseParser.parseAlbumDetail(albumJson, "MPREb_test1")
        assertNotNull(album)
        assertEquals("ytm:MPREb_test1", album?.id)
        assertEquals("Nadia Thorne", album?.artistName)
        assertEquals(2023, album?.year)
        assertEquals(1, album?.tracks?.size)

        val artistJson = json.parseToJsonElement(
            """
            {
              "header": {
                "musicImmersiveHeaderRenderer": {
                  "title": { "runs": [{ "text": "Nadia Thorne" }] },
                  "subscriptionButton": {
                    "subscribeButtonRenderer": {
                      "subscriberCountText": { "runs": [{ "text": "1.2M subscribers" }] }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val artistPair = com.example.data.remote.InnerTubeBrowseParser.parseArtistDetail(artistJson, "UCtestartist")
        assertNotNull(artistPair)
        assertEquals("ytm:UCtestartist", artistPair?.first?.id)
        assertEquals("1.2M subscribers", artistPair?.first?.monthlyListenersLabel)

        val playlistJson = json.parseToJsonElement(
            """
            {
              "header": {
                "musicDetailHeaderRenderer": {
                  "title": { "runs": [{ "text": "Late Night Mix" }] },
                  "subtitle": { "runs": [{ "text": "Playlist • 2025" }] }
                }
              }
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val playlist = com.example.data.remote.InnerTubeBrowseParser.parsePlaylistDetail(playlistJson, "VLPLtest123")
        assertNotNull(playlist)
        assertEquals("yt:playlist:PLtest123", playlist?.id)
        assertEquals("Late Night Mix", playlist?.title)
    }

    @Test
    fun `direct first catalog repository skips backend when direct innertube succeeds`() = runTest {
        val sampleHomeJson = """
            {
              "contents": {
                "musicCarouselShelfRenderer": {
                  "header": {
                    "musicCarouselShelfBasicHeaderRenderer": {
                      "title": { "runs": [{ "text": "Quick picks" }] }
                    }
                  },
                  "contents": [{
                    "musicResponsiveListItemRenderer": {
                      "overlay": {
                        "musicItemThumbnailOverlayRenderer": {
                          "content": {
                            "musicPlayButtonRenderer": {
                              "playNavigationEndpoint": { "watchEndpoint": { "videoId": "qp000000001" } }
                            }
                          }
                        }
                      },
                      "flexColumns": [
                        { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Midnight Pulse" }] } } },
                        { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Kestrel" }] } } }
                      ]
                    }
                  }]
                }
              }
            }
        """.trimIndent()

        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sampleHomeJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        var backendCalls = 0
        val backend = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, method, _ ->
            backendCalls++
            error("Backend should not be called when direct InnerTube succeeds: ${method.name}")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp),
            preferDirectInnerTubeProvider = { true },
            serviceProvider = { backend },
        )

        val (tracks, status) = repo.fetchQuickPicks("https://10.0.2.2:8443")
        assertTrue(status is com.example.data.repository.CatalogSyncStatus.LiveBackend)
        assertEquals(1, tracks.size)
        assertEquals("yt:qp000000001", tracks[0].id)
        assertEquals(0, backendCalls)
    }

    @Test
    fun `sanitizeStoredBaseUrl rejects direct youtube urls and preserves valid self hosted urls`() {
        val fallback = "https://10.0.2.2:8443"
        assertEquals(
            fallback,
            com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl("https://music.youtube.com", fallback),
        )
        assertEquals(
            fallback,
            com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl("https://www.youtube.com", fallback),
        )
        assertEquals(
            fallback,
            com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl("ftp://invalid.example.com", fallback),
        )
        assertEquals(
            "https://cadence.myhome.example",
            com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl("https://cadence.myhome.example/", fallback),
        )
    }

    @Test
    fun `direct innertube player falls back across clients to unencrypted url with matched userAgent`() = runTest {
        val cipherOnlyJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "dQw4w9WgXcQ", "lengthSeconds": "213" },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 160000,
                    "signatureCipher": "s=abc&url=https://example.com"
                  }
                ]
              }
            }
        """.trimIndent()
        val directIosJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "dQw4w9WgXcQ", "lengthSeconds": "213" },
              "streamingData": {
                "expiresInSeconds": "3600",
                "adaptiveFormats": [
                  {
                    "url": "https://rr1---sn-4g5e6nsz.googlevideo.com/videoplayback?expire=4102444800",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "bitrate": 128000,
                    "contentLength": "3400000"
                  }
                ]
              }
            }
        """.trimIndent()

        val seenClients = mutableListOf<String>()
        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                val bodyStr = buf.readUtf8()
                val clientName = when {
                    "\"VISIONOS\"" in bodyStr -> "VISIONOS"
                    "\"IOS_PRODUCER\"" in bodyStr -> "IOS_PRODUCER"
                    "\"TVHTML5\"" in bodyStr -> "TVHTML5"
                    "\"WEB_EMBEDDED_PLAYER\"" in bodyStr -> "WEB_EMBEDDED_PLAYER"
                    else -> "WEB_REMIX"
                }
                seenClients += clientName
                val respJson = if (clientName == "IOS_PRODUCER") directIosJson else cipherOnlyJson
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(respJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp)
        val result = client.resolveDirectAudioStream(videoId = "dQw4w9WgXcQ")
        assertTrue("Expected Ready but got $result", result is com.example.data.remote.DirectInnerTubePlayerResult.Ready)
        val stream = (result as com.example.data.remote.DirectInnerTubePlayerResult.Ready).stream
        assertEquals(listOf("VISIONOS", "IOS_PRODUCER"), seenClients)
        assertTrue(stream.url.startsWith("https://rr1---sn-4g5e6nsz.googlevideo.com/"))
        assertTrue(stream.userAgent?.contains("com.google.ios.youtubeproducer") == true)
    }

    @Test
    fun `stream resolver preserves cipher_protected instead of overwriting with default backend connection error`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlaybackPreferencesStore.setOfflineModeEnabled(false)
        PlaybackPreferencesStore.setPreferInnerTubeResolver(true)
        PlaybackPreferencesStore.setPreferDirectInnerTube(true)
        PlaybackPreferencesStore.setBackendBaseUrl(BuildConfig.BACKEND_BASE_URL)

        val cipherOnlyJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "dQw4w9WgXcQ", "lengthSeconds": "213" },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 160000,
                    "signatureCipher": "s=abc&url=https://example.com"
                  }
                ]
              }
            }
        """.trimIndent()
        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(cipherOnlyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val offlineBackend = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, _, _ ->
            throw java.io.IOException("Failed to connect to /10.0.2.2:8443")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp),
            directPodcastClient = null,
            serviceProvider = { offlineBackend },
        )
        val resolver = StreamResolver(
            context = context,
            catalogRepository = repo,
            transportProvider = { com.example.playback.NetworkTransport.WIFI_UNMETERED },
            authorizationTokenProvider = { null },
        )
        val state = resolver.resolveTyped(trackId = "yt:dQw4w9WgXcQ", forceRefresh = true)
        assertTrue("Expected UnsupportedSource but got $state", state is MediaResolutionState.UnsupportedSource)
        assertEquals("cipher_protected", (state as MediaResolutionState.UnsupportedSource).errorCode)
    }

    @Test
    fun `direct podcast discovery and yt playlist podcasts work standalone without backend`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlaybackPreferencesStore.setOfflineModeEnabled(false)

        val itunesShowJson = """
            {
              "resultCount": 1,
              "results": [
                {
                  "collectionName": "Syntax FM",
                  "artistName": "Wes Bos & Scott Tolinski",
                  "feedUrl": "https://feed.syntax.fm/rss",
                  "artworkUrl600": "https://syntax.fm/art600.jpg",
                  "primaryGenreName": "Technology",
                  "trackCount": 800
                }
              ]
            }
        """.trimIndent()
        val itunesEpJson = """
            {
              "resultCount": 1,
              "results": [
                {
                  "trackName": "Audio APIs on Android",
                  "collectionName": "Syntax FM",
                  "feedUrl": "https://feed.syntax.fm/rss",
                  "episodeUrl": "https://media.syntax.fm/ep800.mp3",
                  "episodeFileExtension": "mp3",
                  "trackTimeMillis": 2400000,
                  "releaseDate": "2026-12-01T10:00:00Z",
                  "artworkUrl600": "https://syntax.fm/ep800.jpg",
                  "episodeGuid": "syntax-800"
                }
              ]
            }
        """.trimIndent()

        val mockPodcastHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = if ("entity=podcastEpisode" in url) itunesEpJson else itunesShowJson
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val playlistJson = """
            {
              "header": {
                "musicDetailHeaderRenderer": {
                  "title": { "runs": [{ "text": "Tech Talks Podcast" }] },
                  "subtitle": { "runs": [{ "text": "Playlist • 2026" }] }
                }
              },
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicPlaylistShelfRenderer": {
                              "contents": [{
                                "musicResponsiveListItemRenderer": {
                                  "overlay": {
                                    "musicItemThumbnailOverlayRenderer": {
                                      "content": {
                                        "musicPlayButtonRenderer": {
                                          "playNavigationEndpoint": { "watchEndpoint": { "videoId": "pod12345678" } }
                                        }
                                      }
                                    }
                                  },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Episode One" }] } } },
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "45:00" }] } } }
                                  ]
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
        """.trimIndent()
        val mockInnerTubeHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(playlistJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val offlineBackend = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, _, _ ->
            throw java.io.IOException("Failed to connect to /10.0.2.2:8443")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = com.example.data.remote.DirectInnerTubeClient(httpClient = mockInnerTubeHttp),
            directPodcastClient = com.example.data.remote.DirectPodcastClient(httpClient = mockPodcastHttp),
            preferDirectInnerTubeProvider = { true },
            serviceProvider = { offlineBackend },
        )

        val searchResult = repo.searchPodcasts("https://10.0.2.2:8443", "syntax")
        assertTrue(searchResult.status is com.example.data.repository.CatalogSyncStatus.LiveBackend)
        assertEquals(1, searchResult.shows.size)
        assertEquals("Syntax FM", searchResult.shows[0].title)
        assertEquals(1, searchResult.episodes.size)
        assertEquals("https://media.syntax.fm/ep800.mp3", searchResult.episodes[0].enclosureUrl)

        val resolver = StreamResolver(
            context = context,
            catalogRepository = repo,
            transportProvider = { com.example.playback.NetworkTransport.WIFI_UNMETERED },
            authorizationTokenProvider = { null },
        )
        val epState = resolver.resolveTyped(trackId = searchResult.episodes[0].id, forceRefresh = true)
        assertTrue("Expected Ready RSS episode but got $epState", epState is MediaResolutionState.Ready)
        assertEquals("https://media.syntax.fm/ep800.mp3", (epState as MediaResolutionState.Ready).entry.uri.toString())

        val ytPlResult = repo.fetchYtdlpPodcastEpisodes("https://10.0.2.2:8443", "PLpodtest1")
        assertTrue(ytPlResult.isSuccess)
        val (ytShow, ytEps) = ytPlResult.getOrThrow()
        assertEquals("yt:playlist:PLpodtest1", ytShow.id)
        assertEquals("Tech Talks Podcast", ytShow.title)
        assertEquals(1, ytEps.size)
        assertEquals("yt:pod12345678", ytEps[0].id)
    }

    @Test
    fun `direct innertube player fetches visitor_id on login_required and retries with X-Goog-Visitor-Id`() = runTest {
        val loginRequiredJson = """
            {
              "playabilityStatus": {
                "status": "LOGIN_REQUIRED",
                "reason": "Sign in to confirm you’re not a bot"
              }
            }
        """.trimIndent()
        val visitorIdJson = """
            {
              "responseContext": {
                "visitorData": "Cgtabcdef12345visitor"
              }
            }
        """.trimIndent()
        val readyJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "f0i95p5l67Y", "lengthSeconds": "240" },
              "streamingData": {
                "expiresInSeconds": "3600",
                "adaptiveFormats": [
                  {
                    "url": "https://rr2---sn-4g5e6nsz.googlevideo.com/videoplayback?expire=4102444800",
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 160000,
                    "contentLength": "4800000"
                  }
                ]
              }
            }
        """.trimIndent()

        val seenVisitorHeaders = mutableListOf<String?>()
        val seenUrls = mutableListOf<String>()
        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val visitorHeader = req.header("X-Goog-Visitor-Id")
                seenUrls += url
                seenVisitorHeaders += visitorHeader
                val body = when {
                    "visitor_id" in url -> visitorIdJson
                    visitorHeader == "Cgtabcdef12345visitor" -> readyJson
                    else -> loginRequiredJson
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp)
        val result = client.resolveDirectAudioStream(videoId = "f0i95p5l67Y")
        assertTrue("Expected Ready after visitor_id retry but got $result", result is com.example.data.remote.DirectInnerTubePlayerResult.Ready)
        assertTrue(seenUrls.any { "visitor_id" in it })
        assertTrue(seenVisitorHeaders.contains("Cgtabcdef12345visitor"))
        assertTrue(
            (result as com.example.data.remote.DirectInnerTubePlayerResult.Ready)
                .stream.url.startsWith("https://rr2---sn-4g5e6nsz.googlevideo.com/"),
        )
    }

    @Test
    fun `playbackErrorMapper classifies login_required bot challenge as non-retryable policy block`() {
        val state = MediaResolutionState.Unavailable(
            trackId = "yt:f0i95p5l67Y",
            errorCode = "login_required",
            message = "Sign in to confirm you’re not a bot",
        )
        assertTrue(
            com.example.playback.PlaybackErrorMapper.isPolicyOrBlockCause(
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                com.example.playback.MediaResolutionException(state),
            ),
        )
        assertFalse(
            com.example.playback.PlaybackErrorMapper.isRecoverableCause(
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                com.example.playback.MediaResolutionException(state),
            ),
        )
        val mapped = com.example.playback.PlaybackErrorMapper.fromResolutionState(state)
        assertTrue(mapped is com.example.playback.PlaybackError.SourceUnavailable)
        assertFalse(mapped!!.canRetry)
        assertTrue(mapped.userMessage.contains("bot check", ignoreCase = true))
    }

    @Test
    fun `streamResolver preserves login_required instead of unreachable default backend error`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlaybackPreferencesStore.setOfflineModeEnabled(false)
        PlaybackPreferencesStore.setPreferInnerTubeResolver(true)
        PlaybackPreferencesStore.setPreferDirectInnerTube(true)
        PlaybackPreferencesStore.setBackendBaseUrl(BuildConfig.BACKEND_BASE_URL)

        val loginRequiredJson = """
            {
              "playabilityStatus": {
                "status": "LOGIN_REQUIRED",
                "reason": "Sign in to confirm you’re not a bot"
              }
            }
        """.trimIndent()
        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = if ("visitor_id" in url) "{}" else loginRequiredJson
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val offlineBackend = Proxy.newProxyInstance(
            CadenceApiService::class.java.classLoader,
            arrayOf(CadenceApiService::class.java),
        ) { _, _, _ ->
            throw java.io.IOException("Failed to connect to /10.0.2.2:8443")
        } as CadenceApiService

        val repo = CatalogRepository(
            podcastRssClient = null,
            directInnerTubeClient = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp),
            directPodcastClient = null,
            serviceProvider = { offlineBackend },
        )
        val resolver = StreamResolver(
            context = context,
            catalogRepository = repo,
            transportProvider = { com.example.playback.NetworkTransport.WIFI_UNMETERED },
            authorizationTokenProvider = { null },
        )
        val state = resolver.resolveTyped(trackId = "yt:f0i95p5l67Y", forceRefresh = true)
        assertTrue("Expected Unavailable but got $state", state is MediaResolutionState.Unavailable)
        assertEquals("login_required", (state as MediaResolutionState.Unavailable).errorCode)
    }

    @Test
    fun `direct innertube player falls back to progressive format with audio when adaptiveFormats has no url`() = runTest {
        val progressiveJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "videoDetails": { "videoId": "f0i95p5l67Y", "lengthSeconds": "205" },
              "streamingData": {
                "formats": [
                  {
                    "url": "https://rr3---sn-4g5e6nsz.googlevideo.com/videoplayback?itag=18&expire=1999999999",
                    "mimeType": "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"",
                    "bitrate": 520000,
                    "audioChannels": 2,
                    "audioSampleRate": "44100",
                    "contentLength": "12400000"
                  }
                ],
                "adaptiveFormats": []
              }
            }
        """.trimIndent()

        val mockHttp = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(progressiveJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = com.example.data.remote.DirectInnerTubeClient(httpClient = mockHttp)
        val result = client.resolveDirectAudioStream(videoId = "f0i95p5l67Y")
        assertTrue("Expected Ready from progressive audio-bearing format but got $result", result is com.example.data.remote.DirectInnerTubePlayerResult.Ready)
        val stream = (result as com.example.data.remote.DirectInnerTubePlayerResult.Ready).stream
        assertEquals("aac", stream.codec)
        assertTrue(stream.url.startsWith("https://rr3---sn-4g5e6nsz.googlevideo.com/"))
    }
}
