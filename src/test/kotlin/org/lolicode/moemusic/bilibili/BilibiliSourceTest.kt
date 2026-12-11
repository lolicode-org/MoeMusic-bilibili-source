package org.lolicode.moemusic.bilibili

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.model.SearchQuery
import org.lolicode.moemusic.api.model.SearchResult
import org.lolicode.moemusic.api.model.TrackInfo
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BilibiliSourceTest {

    private fun withMockServer(
        handler: (path: String, query: String, cookieHeader: String?, originHeader: String?) -> Pair<Int, String>,
        config: BilibiliConfig = BilibiliConfig(),
        block: suspend (source: BilibiliSource, nowMs: AtomicLong) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val query = exchange.requestURI.rawQuery.orEmpty()
            val cookie = exchange.requestHeaders.getFirst("Cookie")
            val origin = exchange.requestHeaders.getFirst("Origin")
            val (status, body) = handler(path, query, cookie, origin)
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val cookieManager = CookieManager().apply { setCookiePolicy(CookiePolicy.ACCEPT_ALL) }
            val http = HttpClient.newBuilder().cookieHandler(cookieManager).build()
            val nowMs = AtomicLong(1_700_000_000_000L)
            val source = BilibiliSource(
                initialConfig = config,
                http = http,
                cookieManager = cookieManager,
                apiBase = "http://127.0.0.1:${server.address.port}",
                clockMs = { nowMs.get() },
                searchMinIntervalMs = 0L,
                favoritePageDelayMs = 0L,
            )
            runBlocking {
                block(source, nowMs)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `track ids retain bvid and cid`() {
        val key = parseTrackId("BV16JKGegE8t:28346943818")

        assertEquals(BilibiliTrackKey("BV16JKGegE8t", 28346943818L), key)
        assertEquals("BV16JKGegE8t:28346943818", canonicalTrackId(key!!.bvid, key.cid))
    }

    @Test
    fun `identifiers carry the selected part`() {
        assertEquals(
            BilibiliVideoReference("BV16JKGegE8t", page = 2),
            parseBilibiliIdentifier("https://www.bilibili.com/video/BV16JKGegE8t?p=2"),
        )
        assertEquals(
            BilibiliVideoReference(aid = 12345),
            parseBilibiliIdentifier("bilibili:av12345"),
        )
        assertEquals(
            BilibiliVideoReference("BV18D3x6WEb2"),
            parseBilibiliIdentifier(
                "分享视频：TV动画「バンドリ！ ゆめ∞みた（BanG Dream! YUME∞MITA）」#7 插入曲「TearJerker」 " +
                    "https://www.bilibili.com/video/BV18D3x6WEb2/",
            ),
        )
    }

    @Test
    fun `text durations and deadline are normalized`() {
        assertEquals("A & B", cleanBilibiliText("<em class=\"keyword\">A</em> &amp; B"))
        assertEquals(3723000L, parseDurationMillis("1:02:03"))
        assertEquals(-1L, parseDurationMillis("unknown"))
        assertNull(parseTrackId("BV16JKGegE8t"))
        assertEquals(
            1_700_007_200_000L,
            extractDeadlineEpochMs("https://xy.bilivideo.com/upgcxcode/a.m4s?deadline=1700007200&gen=playurlv2"),
        )
        assertNull(extractDeadlineEpochMs("https://xy.bilivideo.com/upgcxcode/a.m4s"))
    }

    @Test
    fun `wbi signer filters disallowed characters and appends signature`() {
        val signed = BilibiliWbiSigner.sign(
            params = mapOf("keyword" to "a!b'c(d)e*f"),
            imgKey = "7cd08494f3384850ae186e309954e806",
            subKey = "4932caff0ff746eab6f01bf08b70ac45",
            timestampSeconds = 1_700_000_000L,
        )
        assertEquals("abcdef", signed["keyword"])
        assertEquals("1700000000", signed["wts"])
        assertEquals(32, signed["w_rid"]?.length)
    }

    @Test
    fun `source disables deferred metadata refresh`() {
        assertFalse(BilibiliSource().supportsDeferredMetadataRefresh)
    }

    @Test
    fun `voice balance lufs is retained`() {
        val result = BilibiliSource().loudnessFrom(
            Json.parseToJsonElement("{\"volume\":{\"measured_i\":-8.9,\"measured_tp\":6.3,\"target_i\":-14}}").jsonObject,
        )

        assertEquals(-8.9, result?.integratedLufs)
    }

    @Test
    fun `favorite page contributes public videos using first cid`() {
        val tracks = BilibiliSource().autoplayTracksFromFavoritePage(
            Json.parseToJsonElement(
                """{"medias":[
                    {"type":2,"attr":0,"bvid":"BV18D3x6WEb2","title":"TearJerker","page":1,"duration":144,"cover":"https://i0.hdslb.com/a.jpg","upper":{"mid":1,"name":"Artist"},"ugc":{"first_cid":40429357668}},
                    {"type":2,"attr":0,"bvid":"BV1pm411f7JY","title":"Multi-part","page":2,"duration":999,"ugc":{"first_cid":2}},
                    {"type":12,"attr":0,"bvid":"BV18D3x6WEb2","ugc":{"first_cid":1}},
                    {"type":2,"attr":9,"bvid":"BV1xF3467Etw","ugc":{"first_cid":3}}
                ]}""",
            ).jsonObject,
        )

        assertEquals(2, tracks.size)
        assertEquals(144000L, tracks.first { it.id == "BV18D3x6WEb2:40429357668" }.durationMs)
        assertEquals(-1L, tracks.first { it.id == "BV1pm411f7JY:2" }.durationMs)
    }

    @Test
    fun `anonymous wbi buvid3 metadata cache and deadline work end to end`() {
        val spiCalls = AtomicInteger(0)
        val navCalls = AtomicInteger(0)
        val viewCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)
        val playurlCalls = AtomicInteger(0)
        val capturedCookies = mutableListOf<String>()
        val capturedPlayQuery = mutableListOf<String>()
        val capturedOrigins = mutableListOf<String>()

        withMockServer({ path, query, cookie, origin ->
            origin?.let { capturedOrigins += it }
            when (path) {
                "/x/frontend/finger/spi" -> {
                    spiCalls.incrementAndGet()
                    200 to """{"code":0,"data":{"b_3":"ANON-BUVID3","b_4":"ANON-BUVID4"}}"""
                }
                "/x/web-interface/nav" -> {
                    navCalls.incrementAndGet()
                    200 to """{"code":-101,"message":"未登录","data":{"wbi_img":{
                        "img_url":"https://i0.hdslb.com/bfs/wbi/7cd08494f3384850ae186e309954e806.png",
                        "sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                    }}}"""
                }
                "/x/web-interface/wbi/search/type" -> {
                    searchCalls.incrementAndGet()
                    capturedCookies += cookie.orEmpty()
                    assertTrue(query.contains("w_rid=") && query.contains("wts="))
                    200 to """{"code":0,"data":{"numResults":1,"result":[{"bvid":"BV18D3x6WEb2","title":"Song","author":"Artist","mid":1,"duration":"2:24"}]}}"""
                }
                "/x/web-interface/view" -> {
                    viewCalls.incrementAndGet()
                    capturedCookies += cookie.orEmpty()
                    200 to """{"code":0,"data":{
                        "bvid":"BV18D3x6WEb2","title":"Song","pic":"https://i0.hdslb.com/a.jpg",
                        "owner":{"mid":1,"name":"Artist"},"rights":{"pay":0},
                        "pages":[{"cid":40429357668,"page":1,"part":"P1","duration":144}]
                    }}"""
                }
                "/x/player/wbi/playurl" -> {
                    playurlCalls.incrementAndGet()
                    capturedPlayQuery += query
                    capturedCookies += cookie.orEmpty()
                    200 to """{"code":0,"data":{
                        "is_preview":0,
                        "volume":{"measured_i":-9.5},
                        "dash":{"audio":[{"id":30280,"bandwidth":192000,"baseUrl":"https://upos.bilivideo.com/audio.m4s?deadline=1700007200"}]}
                    }}"""
                }
                else -> 404 to """{"code":-404}"""
            }
        }) { source, _ ->
            // 1. Search signs with WBI, initializes buvid3 once, and caches repeat query.
            val search1 = assertIs<UserResult.Success<*>>(source.search(SearchQuery("Song", sourceId = source.id)))
            val search2 = assertIs<UserResult.Success<*>>(source.search(SearchQuery("Song", sourceId = source.id)))
            assertEquals(1, searchCalls.get(), "identical search within cache TTL should reuse cached page")
            assertEquals(1, spiCalls.get())
            assertEquals(1, navCalls.get())
            assertTrue(search1.value != null && search2.value != null)

            // 2. Submit via identifier populates bvid cache -> resolve() makes 0 extra /view calls.
            val resolvedId = assertIs<IdentifierResolutionResult.Resolved>(
                source.resolveIdentifier("BV18D3x6WEb2", null)
            )
            assertEquals(1, viewCalls.get())

            val playback = source.resolve(resolvedId.track)
            assertEquals(1, viewCalls.get(), "resolve() must reuse cached video metadata without calling /view again")
            assertEquals(1, playurlCalls.get())
            assertEquals(1_700_007_200_000L, playback.playback.expiresAtEpochMs)
            assertTrue(capturedPlayQuery.single().contains("w_rid=") && capturedPlayQuery.single().contains("fnval=16"))
            assertTrue(capturedCookies.all { it.contains("buvid3=ANON-BUVID3") })
            assertTrue(capturedOrigins.all { it == "https://www.bilibili.com" })
        }
    }

    @Test
    fun `http 412 and preview streams are classified properly`() {
        val mode = AtomicInteger(0)
        withMockServer({ path, _, _, _ ->
            when (path) {
                "/x/frontend/finger/spi" -> 200 to """{"code":0,"data":{"b_3":"B3"}}"""
                "/x/web-interface/nav" -> 200 to """{"code":-101,"data":{"wbi_img":{
                    "img_url":"https://i0.hdslb.com/bfs/wbi/7cd08494f3384850ae186e309954e806.png",
                    "sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
                }}}"""
                "/x/web-interface/wbi/search/type" -> 412 to """{"code":-412,"message":"blocked"}"""
                "/x/web-interface/view" -> 200 to """{"code":0,"data":{
                    "bvid":"BV18D3x6WEb2","title":"Preview","owner":{"mid":1,"name":"Artist"},
                    "pages":[{"cid":123,"page":1,"part":"P1","duration":60}]
                }}"""
                "/x/player/wbi/playurl" -> when (mode.get()) {
                    0 -> 200 to """{"code":0,"data":{"is_preview":1,"dash":{"audio":[{"id":30280,"bandwidth":192000,"baseUrl":"https://upos.bilivideo.com/preview.m4s"}]}}}"""
                    else -> 412 to """{"code":-412,"message":"blocked"}"""
                }
                else -> 404 to "{}"
            }
        }) { source, _ ->
            val searchError = assertIs<UserResult.Error>(source.search(SearchQuery("blocked")))
            assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), searchError.message)

            val track = TrackInfo("BV18D3x6WEb2:123", "Preview", emptyList(), 60_000L) { sourceId = source.id }
            assertFailsWith<TrackUnavailableException> {
                source.resolve(track)
            }

            mode.set(1)
            val httpRl = assertFailsWith<SourceRateLimitException> {
                source.resolve(track)
            }
            assertTrue(httpRl.cause?.message.orEmpty().contains("412"), "got: ${httpRl.cause?.message}")
        }
    }

    @Test
    fun `autoplay json minus 412 throws SourceRateLimitException and force WBI refresh is debounced`() {
        val navCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)
        val seenQueries = mutableListOf<String>()

        withMockServer(
            config = BilibiliConfig(autoplayFavoriteCollectionId = 999L),
            handler = { path, query, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> 200 to """{"code":0,"data":{"b_3":"B3"}}"""
                    "/x/web-interface/nav" -> {
                        val call = navCalls.incrementAndGet()
                        val ch = if (call == 1) "a" else "b"
                        200 to """{"code":-101,"data":{"wbi_img":{
                            "img_url":"https://i0.hdslb.com/bfs/wbi/${ch.repeat(32)}.png",
                            "sub_url":"https://i0.hdslb.com/bfs/wbi/${"1".repeat(32)}.png"
                        }}}"""
                    }
                    "/x/v3/fav/resource/list" -> 200 to """{"code":-412,"message":"request was banned"}"""
                    "/x/web-interface/wbi/search/type" -> {
                        seenQueries += query
                        searchCalls.incrementAndGet()
                        200 to """{"code":-403,"message":"forbidden"}"""
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, now ->
            val autoplayRl = assertFailsWith<SourceRateLimitException> {
                source.getAutoplayTracks()
            }
            assertTrue(autoplayRl.cause?.message.orEmpty().contains("-412"), "got: ${autoplayRl.cause?.message}")

            // First -403 force-refreshes /nav once and retries once.
            assertIs<UserResult.Error>(source.search(SearchQuery("bad apple ~mix")))
            assertEquals(2, navCalls.get())
            assertEquals(2, searchCalls.get())
            assertTrue(seenQueries.first().contains("keyword=bad%20apple%20~mix"), "got: ${seenQueries.first()}")

            // Second -403 within cooldown must not hammer /nav or retry.
            now.addAndGet(1_000L)
            assertIs<UserResult.Error>(source.search(SearchQuery("another query")))
            assertEquals(2, navCalls.get())
            assertEquals(3, searchCalls.get())
        }
    }

    @Test
    fun reportsSupportsAutoplayDynamicallyAndFailsFastOnSpiOrNavRateLimit() {
        val spiCalls = AtomicInteger(0)
        val navCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)

        withMockServer(
            config = BilibiliConfig(autoplayFavoriteCollectionId = 0L),
            handler = { path, _, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> {
                        spiCalls.incrementAndGet()
                        412 to "blocked"
                    }
                    "/x/web-interface/nav" -> {
                        navCalls.incrementAndGet()
                        200 to "{}"
                    }
                    "/x/web-interface/wbi/search/type" -> {
                        searchCalls.incrementAndGet()
                        200 to "{}"
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, _ ->
            assertFalse(source.supportsAutoplay)
            source.updateConfig(BilibiliConfig(autoplayFavoriteCollectionId = 999L))
            assertTrue(source.supportsAutoplay)

            val err = assertIs<UserResult.Error>(source.search(SearchQuery("test")))
            assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), err.message)
            assertEquals(1, spiCalls.get())
            assertEquals(0, navCalls.get(), "412 on /spi must fail fast before /nav")
            assertEquals(0, searchCalls.get(), "412 on /spi must fail fast before target search")
        }
    }

    @Test
    fun emptySearchPageReportsHasMoreFalseAndAutoplayPreservesEarlierPagesOnTransientFailure() {
        withMockServer(
            config = BilibiliConfig(autoplayFavoriteCollectionId = 777L),
            handler = { path, query, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> 200 to """{"code":0,"data":{"b_3":"B3","b_4":"B4"}}"""
                    "/x/web-interface/nav" -> 200 to """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/${"a".repeat(32)}.png","sub_url":"https://i0.hdslb.com/bfs/wbi/${"b".repeat(32)}.png"}}}"""
                    "/x/web-interface/wbi/search/type" -> 200 to """{"code":0,"data":{"numResults":1000,"result":[]}}"""
                    "/x/v3/fav/resource/list" -> if (query.contains("pn=1")) {
                        200 to """{"code":0,"data":{"has_more":true,"medias":[{"type":2,"bvid":"BV16JKGegE8t","title":"Fav 1","duration":120,"attr":0,"upper":{"mid":1,"name":"Up"},"ugc":{"first_cid":12345}}]}}"""
                    } else {
                        500 to "server error"
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, _ ->
            val emptySearch = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("empty", offset = 200)))
            val searchResult = emptySearch.value
            assertTrue(searchResult.entries.isEmpty())
            assertFalse(searchResult.hasMore, "empty upstream search page must not claim hasMore=true")
            assertEquals(200, searchResult.total, "empty page must clamp total to offset so core sees hasMore=false")

            val tracks = source.getAutoplayTracks()
            assertEquals(1, tracks.size, "transient error on page 2 should preserve page 1 tracks")
            assertEquals("BV16JKGegE8t:12345", tracks.single().id)
        }
    }

    @Test
    fun spiBackoffFailsFastAndSearchSlicesFixed20ItemPagesWithoutSkipping() {
        val spiCalls = AtomicInteger(0)
        val navCalls = AtomicInteger(0)
        val searchCalls = AtomicInteger(0)

        withMockServer(
            handler = { path, _, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> {
                        spiCalls.incrementAndGet()
                        412 to "blocked"
                    }
                    "/x/web-interface/nav" -> {
                        navCalls.incrementAndGet()
                        200 to "{}"
                    }
                    "/x/web-interface/wbi/search/type" -> {
                        searchCalls.incrementAndGet()
                        200 to "{}"
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, _ ->
            val first = assertIs<UserResult.Error>(source.search(SearchQuery("a")))
            val second = assertIs<UserResult.Error>(source.search(SearchQuery("b")))
            assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), first.message)
            assertEquals(LocalizedText.key("error.moemusic.source.rate_limit"), second.message)
            assertEquals(1, spiCalls.get())
            assertEquals(0, navCalls.get())
            assertEquals(0, searchCalls.get(), "follow-up search during /spi 412 backoff must fail fast")
        }

        // Fixed 20-item page slicing: limit=10 offset=0 and offset=10 must share page 1 without skipping 11..20.
        searchCalls.set(0)
        val page1Json = (1..20).joinToString(",") { idx ->
            """{"bvid":"BV16JKGegA%02d","title":"Item $idx","author":"Up","mid":1,"duration":"3:00"}""".format(idx)
        }
        withMockServer(
            handler = { path, query, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> 200 to """{"code":0,"data":{"b_3":"B3","b_4":"B4"}}"""
                    "/x/web-interface/nav" -> 200 to """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/${"a".repeat(32)}.png","sub_url":"https://i0.hdslb.com/bfs/wbi/${"b".repeat(32)}.png"}}}"""
                    "/x/web-interface/wbi/search/type" -> {
                        searchCalls.incrementAndGet()
                        assertTrue(query.contains("page=1"))
                        200 to """{"code":0,"data":{"numResults":40,"numPages":2,"result":[$page1Json]}}"""
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, _ ->
            val first = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("slice", limit = 10, offset = 0))).value
            val second = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("slice", limit = 10, offset = 10))).value
            assertEquals(1, searchCalls.get(), "both 10-item slices should come from cached 20-item page 1")
            assertEquals("Item 1", first.entries.first().title)
            assertEquals("Item 10", first.entries.last().title)
            assertEquals("Item 11", second.entries.first().title)
            assertEquals("Item 20", second.entries.last().title)
        }
    }

    @Test
    fun immutablePageCacheHandlesShortPage1JumpWithoutBackfillAndReportsErrorsAfterDuplicatePage() {
        val requestedPages = CopyOnWriteArrayList<Int>()
        val page1Json = (1..19).joinToString(",") { idx ->
            """{"bvid":"BV16JKGegA%02d","title":"Short $idx","author":"Up","mid":1,"duration":"3:00"}""".format(idx)
        }
        val page3Json = (41..60).joinToString(",") { idx ->
            """{"bvid":"BV16JKGegC%02d","title":"Jump $idx","author":"Up","mid":1,"duration":"3:00"}""".format(idx)
        }
        withMockServer(
            handler = { path, query, _, _ ->
                when (path) {
                    "/x/frontend/finger/spi" -> 200 to """{"code":0,"data":{"b_3":"B3","b_4":"B4"}}"""
                    "/x/web-interface/nav" -> 200 to """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/${"a".repeat(32)}.png","sub_url":"https://i0.hdslb.com/bfs/wbi/${"b".repeat(32)}.png"}}}"""
                    "/x/web-interface/wbi/search/type" -> {
                        val page = Regex("page=(\\d+)").find(query)?.groupValues?.get(1)?.toInt() ?: 1
                        requestedPages += page
                        when (page) {
                            1 -> 200 to """{"code":0,"data":{"numResults":100,"numPages":5,"result":[$page1Json]}}"""
                            // Return duplicate page 1 entries on page 2, then 500 on page 3 when testing duplicate+error.
                            2 -> if (query.contains("keyword=duperr")) {
                                200 to """{"code":0,"data":{"numResults":100,"numPages":5,"result":[$page1Json]}}"""
                            } else {
                                200 to """{"code":0,"data":{"numResults":100,"numPages":5,"result":[$page3Json]}}"""
                            }
                            3 -> if (query.contains("keyword=duperr")) {
                                500 to "boom"
                            } else {
                                200 to """{"code":0,"data":{"numResults":100,"numPages":5,"result":[$page3Json]}}"""
                            }
                            else -> 200 to """{"code":0,"data":{"numResults":100,"numPages":5,"result":[]}}"""
                        }
                    }
                    else -> 404 to "{}"
                }
            },
        ) { source, _ ->
            // Page 1 returns 19 entries; jumping directly to offset=40 must fetch page 3 without back-filling page 2,
            // and must keep cached page 1 intact.
            val p1 = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("jump", limit = 20, offset = 0))).value
            assertEquals(19, p1.entries.size)
            val pJump = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("jump", limit = 20, offset = 40))).value
            assertEquals(20, pJump.entries.size)
            assertEquals(listOf(1, 3), requestedPages.toList(), "jump to offset=40 must not back-fill missing page 2")
            // Re-reading offset=0 still hits cached page 1 without fetching upstream again.
            val p1Again = assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("jump", limit = 20, offset = 0))).value
            assertEquals(19, p1Again.entries.size)
            assertEquals(listOf(1, 3), requestedPages.toList())

            // Duplicate page 2 followed by HTTP 500 on page 3 must surface UserResult.Error instead of empty hasMore=false.
            assertIs<UserResult.Success<SearchResult>>(source.search(SearchQuery("duperr", limit = 20, offset = 0)))
            val err = source.search(SearchQuery("duperr", limit = 20, offset = 19))
            assertIs<UserResult.Error>(err)
        }
    }
}
