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
}
