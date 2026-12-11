package org.lolicode.moemusic.bilibili

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.lolicode.moemusic.api.IdentifierResolvableMusicSource
import org.lolicode.moemusic.api.IdentifierResolutionResult
import org.lolicode.moemusic.api.LocalizedText
import org.lolicode.moemusic.api.MoeMusicUser
import org.lolicode.moemusic.api.SearchableMusicSource
import org.lolicode.moemusic.api.SourceException
import org.lolicode.moemusic.api.SourceFormatException
import org.lolicode.moemusic.api.SourceNetworkException
import org.lolicode.moemusic.api.SourceRateLimitException
import org.lolicode.moemusic.api.SourceTimeoutException
import org.lolicode.moemusic.api.TrackUnavailableException
import org.lolicode.moemusic.api.UserFacingException
import org.lolicode.moemusic.api.UserResult
import org.lolicode.moemusic.api.model.ArtistInfo
import org.lolicode.moemusic.api.model.LoudnessInfo
import org.lolicode.moemusic.api.model.PlaybackResolution
import org.lolicode.moemusic.api.model.PlaybackResource
import org.lolicode.moemusic.api.model.ResolvedTrackPatch
import org.lolicode.moemusic.api.model.SearchQuery
import org.lolicode.moemusic.api.model.SearchResult
import org.lolicode.moemusic.api.model.SelectionEntry
import org.lolicode.moemusic.api.model.SelectionEntryKind
import org.lolicode.moemusic.api.model.SelectionResolveResult
import org.slf4j.LoggerFactory
import org.lolicode.moemusic.api.model.TrackInfo
import java.io.Closeable
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val DEFAULT_API_BASE = "https://api.bilibili.com"
private const val BILIBILI_WEB_BASE = "https://www.bilibili.com"
private const val SEARCH_PAGE_SIZE = 20
private const val MAX_UPSTREAM_PAGES_PER_SEARCH_CALL = 2
private const val FAVORITE_PAGE_SIZE = 20
private const val MAX_FAVORITE_PAGES = 50
private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
private const val TRACK_SEPARATOR = ":"
private const val SELECTION_PREFIX = "video:"
private const val BILIBILI_IDENTIFIER_PREFIX = "bilibili:"

private const val WBI_KEY_TTL_MS = 6L * 60L * 60L * 1000L
private const val WBI_FORCE_REFRESH_MIN_INTERVAL_MS = 10_000L
private const val INIT_FAILURE_BACKOFF_MS = 30_000L
private const val CST_OFFSET_MS = 8L * 60L * 60L * 1000L
private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
private const val VIDEO_CACHE_MAX_ENTRIES = 256
private const val VIDEO_CACHE_TTL_MS = 30L * 60L * 1000L
private const val SEARCH_CACHE_MAX_ENTRIES = 128
private const val SEARCH_CACHE_TTL_MS = 3L * 60L * 1000L
private const val DEFAULT_SEARCH_MIN_INTERVAL_MS = 1_500L
private const val DEFAULT_FAVORITE_PAGE_DELAY_MS = 400L

private val WBI_RETRY_ERROR_CODES = setOf(-352, -403)
private val RATE_LIMIT_API_CODES = setOf(-412, -509, -799)
private val JSON = Json { isLenient = true }
private val BVID_PATTERN = Regex("BV[0-9A-Za-z]{10}")
private val TRACK_ID_PATTERN = Regex("(BV[0-9A-Za-z]{10}):([1-9][0-9]*)")
private val AV_ID_PATTERN = Regex("av([1-9][0-9]*)", RegexOption.IGNORE_CASE)
private val AV_PATH_PATTERN = Regex("(?:^|/)av([1-9][0-9]*)(?:/|$)", RegexOption.IGNORE_CASE)
private val HTML_TAG_PATTERN = Regex("<[^>]*>")
private val HTML_ENTITY_PATTERN = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|quot|apos|lt|gt|nbsp);")
private val HTTP_URL_PATTERN = Regex(
    """https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""",
    RegexOption.IGNORE_CASE,
)
private val URL_TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')

internal data class BilibiliTrackKey(val bvid: String, val cid: Long)

internal data class BilibiliVideoReference(
    val bvid: String? = null,
    val aid: Long? = null,
    val page: Int? = null,
    val cid: Long? = null,
    val shortUrl: URI? = null,
)

internal fun canonicalTrackId(bvid: String, cid: Long): String = "$bvid$TRACK_SEPARATOR$cid"

internal fun parseTrackId(value: String): BilibiliTrackKey? {
    val match = TRACK_ID_PATTERN.matchEntire(value.trim()) ?: return null
    return match.groupValues[2].toLongOrNull()?.let { cid -> BilibiliTrackKey(match.groupValues[1], cid) }
}

internal fun extractDeadlineEpochMs(url: String): Long? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val query = parseQuery(uri.rawQuery)
    val deadlineSeconds = query["deadline"]?.toLongOrNull()?.takeIf { it > 0L } ?: return null
    return runCatching { Math.multiplyExact(deadlineSeconds, 1_000L) }.getOrNull()
}

internal fun parseDurationMillis(value: String?): Long {
    val parts = value.orEmpty().trim().split(':')
    val values = parts.map { it.toLongOrNull() ?: return -1L }
    if (values.any { it < 0 }) return -1
    return runCatching {
        val seconds = values.fold(0L) { total, part ->
            Math.addExact(Math.multiplyExact(total, 60L), part)
        }
        Math.multiplyExact(seconds, 1000L)
    }.getOrDefault(-1L)
}

internal fun cleanBilibiliText(value: String): String = HTML_ENTITY_PATTERN.replace(
    HTML_TAG_PATTERN.replace(value, ""),
) { match ->
    when (val entity = match.groupValues[1].lowercase(Locale.ROOT)) {
        "amp" -> "&"
        "quot" -> "\""
        "apos" -> "'"
        "lt" -> "<"
        "gt" -> ">"
        "nbsp" -> " "
        else -> when {
            entity.startsWith("#x") -> entity.removePrefix("#x").toIntOrNull(16)?.let { it.toChar().toString() }
            entity.startsWith("#") -> entity.removePrefix("#").toIntOrNull()?.let { it.toChar().toString() }
            else -> null
        } ?: match.value
    }
}

internal fun parseBilibiliIdentifier(raw: String): BilibiliVideoReference? {
    var value = raw.trim()
    if (value.startsWith(BILIBILI_IDENTIFIER_PREFIX, ignoreCase = true)) {
        value = value.substring(BILIBILI_IDENTIFIER_PREFIX.length).trim()
    }

    BVID_PATTERN.matchEntire(value)?.let { return BilibiliVideoReference(bvid = it.value) }
    AV_ID_PATTERN.matchEntire(value)?.let {
        it.groupValues[1].toLongOrNull()?.let { aid ->
            return BilibiliVideoReference(aid = aid)
        }
    }
    parseTrackId(value)?.let { return BilibiliVideoReference(bvid = it.bvid, cid = it.cid) }

    parseBilibiliUrl(value)?.let { return it }
    return HTTP_URL_PATTERN.findAll(value)
        .map { it.value.trimEnd(*URL_TRAILING_PUNCTUATION) }
        .mapNotNull(::parseBilibiliUrl)
        .firstOrNull()
}

private fun parseBilibiliUrl(value: String): BilibiliVideoReference? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (!isBilibiliHost(host) && host != "b23.tv") return null
    val query = parseQuery(uri.rawQuery)
    BVID_PATTERN.find(uri.path.orEmpty())?.let {
        return BilibiliVideoReference(
            bvid = it.value,
            page = query["p"]?.toIntOrNull()?.takeIf { page -> page > 0 },
            cid = query["cid"]?.toLongOrNull()?.takeIf { cid -> cid > 0 },
        )
    }
    AV_PATH_PATTERN.find(uri.path.orEmpty())?.let {
        it.groupValues[1].toLongOrNull()?.let { aid ->
            return BilibiliVideoReference(
                aid = aid,
                page = query["p"]?.toIntOrNull()?.takeIf { page -> page > 0 },
                cid = query["cid"]?.toLongOrNull()?.takeIf { cid -> cid > 0 },
            )
        }
    }
    if (host == "b23.tv") return BilibiliVideoReference(shortUrl = uri)
    return null
}

private fun parseQuery(rawQuery: String?): Map<String, String> = rawQuery.orEmpty()
    .split('&')
    .mapNotNull { item ->
        val separator = item.indexOf('=')
        if (separator <= 0) return@mapNotNull null
        val key = runCatching { URLDecoder.decode(item.substring(0, separator), StandardCharsets.UTF_8) }.getOrNull()
        val value = runCatching { URLDecoder.decode(item.substring(separator + 1), StandardCharsets.UTF_8) }.getOrNull()
        if (key.isNullOrBlank() || value == null) null else key.lowercase(Locale.ROOT) to value
    }
    .toMap()

private fun isBilibiliHost(host: String): Boolean =
    host == "bilibili.com" || host.endsWith(".bilibili.com")

private data class BilibiliPage(
    val cid: Long,
    val page: Int,
    val part: String,
    val durationSeconds: Long,
)

private data class BilibiliVideo(
    val bvid: String,
    val title: String,
    val coverUrl: String?,
    val ownerId: Long?,
    val ownerName: String,
    val paid: Boolean,
    val pages: List<BilibiliPage>,
)

private data class CachedVideoEntry(
    val video: BilibiliVideo,
    val expiresAtMs: Long,
)

private data class SearchPageKey(
    val keyword: String,
    val page: Int,
)

private data class CachedSearchPage(
    val entries: List<SelectionEntry>,
    val effectiveTotal: Int,
    val pageCount: Int?,
    val expiresAtMs: Long,
)

private class SearchPageSingleflight {
    private val inFlight = ConcurrentHashMap<SearchPageKey, CompletableDeferred<CachedSearchPage>>()

    suspend fun execute(key: SearchPageKey, block: suspend () -> CachedSearchPage): CachedSearchPage {
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                return try {
                    existing.await()
                } catch (e: CancellationException) {
                    if (currentCoroutineContext().isActive) continue
                    throw e
                }
            }
            val created = CompletableDeferred<CachedSearchPage>()
            if (inFlight.putIfAbsent(key, created) != null) continue
            return try {
                val value = block()
                created.complete(value)
                value
            } catch (t: Throwable) {
                inFlight.remove(key, created)
                created.completeExceptionally(t)
                throw t
            } finally {
                inFlight.remove(key, created)
            }
        }
    }
}

private sealed interface ApiAttempt {
    data class Success(val data: JsonObject) : ApiAttempt
    data class ApiError(
        val error: BilibiliApiException,
        val signedKeyGeneration: Long?,
    ) : ApiAttempt
}

private data class WbiKeyState(
    val imgKey: String,
    val subKey: String,
    val fetchedAtMs: Long,
    val fetchedDayCst: Long,
    val generation: Long,
)

private class BilibiliApiException(
    val code: Int,
    val detail: String,
) : RuntimeException("Bilibili API error $code: $detail")

private class BilibiliBadResponseException(cause: Throwable) : RuntimeException(cause)

private class BilibiliUpstreamException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Anonymous Bilibili source. It intentionally has no login, account cookie, paid-video, or DRM path;
 * it uses only ephemeral anonymous session cookies (`buvid3`/`b_nut`) and anonymous WBI keys.
 */
class BilibiliSource internal constructor(
    initialConfig: BilibiliConfig,
    private val http: HttpClient,
    private val cookieManager: CookieManager?,
    private val apiBase: String,
    private val clockMs: () -> Long,
    private val searchMinIntervalMs: Long,
    private val favoritePageDelayMs: Long,
) : SearchableMusicSource, IdentifierResolvableMusicSource {

    constructor(initialConfig: BilibiliConfig = BilibiliConfig()) : this(
        initialConfig = initialConfig,
        cookieManager = newCookieManager(),
    )

    private constructor(
        initialConfig: BilibiliConfig,
        cookieManager: CookieManager,
    ) : this(
        initialConfig = initialConfig,
        http = defaultHttpClient(cookieManager),
        cookieManager = cookieManager,
        apiBase = DEFAULT_API_BASE,
        clockMs = System::currentTimeMillis,
        searchMinIntervalMs = DEFAULT_SEARCH_MIN_INTERVAL_MS,
        favoritePageDelayMs = DEFAULT_FAVORITE_PAGE_DELAY_MS,
    )

    constructor(
        initialConfig: BilibiliConfig = BilibiliConfig(),
        http: HttpClient,
    ) : this(
        initialConfig = initialConfig,
        http = http,
        cookieManager = http.cookieHandler().orElse(null) as? CookieManager,
        apiBase = DEFAULT_API_BASE,
        clockMs = System::currentTimeMillis,
        searchMinIntervalMs = DEFAULT_SEARCH_MIN_INTERVAL_MS,
        favoritePageDelayMs = DEFAULT_FAVORITE_PAGE_DELAY_MS,
    )

    @Volatile
    private var config: BilibiliConfig = initialConfig

    private val cookieBaseUri: URI = URI.create(apiBase)
    private val cookieDomain: String = cookieBaseUri.host.let { host ->
        if (host.equals("bilibili.com", ignoreCase = true) || host.endsWith(".bilibili.com", ignoreCase = true)) {
            ".bilibili.com"
        } else {
            host
        }
    }

    @Volatile
    private var spiInitialized: Boolean = false

    @Volatile
    private var spiLastFailAtMs: Long = 0L

    @Volatile
    private var spiLastFailWasRateLimit: Boolean = false

    @Volatile
    private var spiLastFailDetail: String? = null

    @Volatile
    private var wbiState: WbiKeyState? = null

    @Volatile
    private var wbiLastFailAtMs: Long = 0L

    @Volatile
    private var wbiLastFailWasRateLimit: Boolean = false

    @Volatile
    private var wbiLastFailDetail: String? = null

    @Volatile
    private var wbiLastForceRefreshAtMs: Long = Long.MIN_VALUE

    private val spiMutex = Mutex()
    private val wbiMutex = Mutex()
    private val searchPaceMutex = Mutex()
    private var nextAllowedSearchAtNanos: Long = 0L
    private var hasSearchPaceDeadline: Boolean = false

    private val videoCacheLock = Any()
    private val videoCache = object : LinkedHashMap<String, CachedVideoEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedVideoEntry>?): Boolean =
            size > VIDEO_CACHE_MAX_ENTRIES
    }

    private val searchCacheLock = Any()
    private val searchPageCache = object : LinkedHashMap<SearchPageKey, CachedSearchPage>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SearchPageKey, CachedSearchPage>?): Boolean =
            size > SEARCH_CACHE_MAX_ENTRIES
    }
    private val searchPageSingleflight = SearchPageSingleflight()

    override val id: String = BilibiliPlugin.SOURCE_ID
    override val displayName: LocalizedText = LocalizedText.key("source.moemusic.bilibili")
    override val supportsDeferredMetadataRefresh: Boolean = false
    override val supportsAutoplay: Boolean
        get() = config.autoplayFavoriteCollectionId > 0L

    fun updateConfig(config: BilibiliConfig) {
        this.config = config
    }

    override suspend fun search(query: SearchQuery, submitter: MoeMusicUser?): UserResult<SearchResult> {
        val text = query.query.trim().take(200)
        if (text.isBlank()) {
            return UserResult.Success(SearchResult(emptyList(), id, 0))
        }
        val limit = (query.limit.takeIf { it > 0 } ?: SEARCH_PAGE_SIZE).coerceIn(1, SEARCH_PAGE_SIZE)
        val offset = query.offset.coerceAtLeast(0)
        val cacheKey = text.lowercase(Locale.ROOT)

        // Attempt contiguous read-only prefix projection from page 1 using immutable cached pages.
        // Only use prefix projection when all pages covering [0, offset) are present (or already exhausted),
        // so an expired/evicted prefix page never triggers back-filling old pages.
        val prefixEntries = mutableListOf<SelectionEntry>()
        val prefixSeenIds = HashSet<String>()
        var prefixPage = 1
        var prefixLastPage = 0
        var prefixPageCount: Int? = null
        var prefixReportedTotal = 0
        var prefixExhausted = false
        while (prefixEntries.size < offset) {
            val cached = getCachedSearchPage(cacheKey, prefixPage) ?: break
            prefixLastPage = prefixPage
            cached.pageCount?.let { prefixPageCount = it }
            if (cached.effectiveTotal > prefixReportedTotal) {
                prefixReportedTotal = cached.effectiveTotal
            }
            if (cached.entries.isEmpty()) {
                prefixExhausted = true
                break
            }
            for (entry in cached.entries) {
                if (prefixSeenIds.add(entry.selectionId)) {
                    prefixEntries.add(entry)
                }
            }
            val knownCount = prefixPageCount
            if (knownCount != null) {
                if (prefixPage >= knownCount) {
                    prefixExhausted = true
                    break
                }
            } else if (prefixEntries.size >= prefixReportedTotal) {
                prefixExhausted = true
                break
            }
            prefixPage += 1
        }

        val usePrefixProjection = offset == 0 || prefixEntries.size >= offset || prefixExhausted
        val baseOffset: Int
        val assembled: MutableList<SelectionEntry>
        val seenIds: MutableSet<String>
        var nextPage: Int
        var lastFetchedPage: Int
        var knownPageCount: Int?
        var reportedTotal: Int
        var exhausted: Boolean
        if (usePrefixProjection) {
            baseOffset = 0
            assembled = prefixEntries
            seenIds = prefixSeenIds
            nextPage = prefixLastPage + 1
            lastFetchedPage = prefixLastPage
            knownPageCount = prefixPageCount
            reportedTotal = prefixReportedTotal
            exhausted = prefixExhausted
        } else {
            val jumpStartPage = (offset / SEARCH_PAGE_SIZE) + 1
            baseOffset = (jumpStartPage - 1) * SEARCH_PAGE_SIZE
            assembled = mutableListOf()
            seenIds = HashSet()
            nextPage = jumpStartPage
            lastFetchedPage = jumpStartPage - 1
            knownPageCount = null
            reportedTotal = 0
            exhausted = false
        }

        val targetEnd = offset + limit
        var fetchesThisCall = 0
        try {
            while (!exhausted && baseOffset + assembled.size < targetEnd) {
                val cachedPage = getCachedSearchPage(cacheKey, nextPage)
                val pageData = if (cachedPage != null) {
                    cachedPage
                } else {
                    if (fetchesThisCall >= MAX_UPSTREAM_PAGES_PER_SEARCH_CALL) break
                    // Avoid eagerly fetching the next upstream page on a full-size page request when
                    // entries starting at `offset` are already available (e.g. page 1 had 19 videos).
                    if (baseOffset + assembled.size > offset && limit >= SEARCH_PAGE_SIZE) break
                    val fetched = fetchAndCacheSearchPage(cacheKey, text, nextPage)
                    fetchesThisCall += 1
                    fetched
                }

                lastFetchedPage = nextPage
                pageData.pageCount?.let { knownPageCount = it }
                if (pageData.effectiveTotal > reportedTotal) {
                    reportedTotal = pageData.effectiveTotal
                }
                if (pageData.entries.isEmpty()) {
                    exhausted = true
                } else {
                    for (row in pageData.entries) {
                        if (seenIds.add(row.selectionId)) {
                            assembled.add(row)
                        }
                    }
                    val pageLimit = knownPageCount
                    if (pageLimit != null) {
                        if (nextPage >= pageLimit) {
                            exhausted = true
                        }
                    } else if (baseOffset + assembled.size >= reportedTotal) {
                        exhausted = true
                    }
                }
                nextPage += 1
            }
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            if (baseOffset + assembled.size <= offset || playbackException(failure) is SourceRateLimitException) {
                logUpstreamFailure("search(keyword='$text')", failure)
                return UserResult.Error(userMessage(failure, "error.moemusic.bilibili.search_failed"))
            }
        }

        val localOffset = (offset - baseOffset).coerceAtLeast(0)
        val rows = assembled.drop(localOffset).take(limit)
        val hasMoreCached = localOffset + rows.size < assembled.size
        val hasMoreUpstream = !exhausted && (
            (knownPageCount != null && lastFetchedPage < knownPageCount) ||
                (offset + rows.size < reportedTotal)
            )
        val more = rows.isNotEmpty() && (hasMoreCached || hasMoreUpstream)
        // Core SearchServiceImpl derives hasMore strictly from `offset + entries.size < total`,
        // so clamp total to `offset + rows.size` whenever this page exhausts results.
        val effectiveTotal = if (!more) {
            offset + rows.size
        } else {
            val pageCountEstimate = knownPageCount?.let { it * SEARCH_PAGE_SIZE } ?: 0
            maxOf(reportedTotal, pageCountEstimate, offset + rows.size + 1)
        }
        return UserResult.Success(
            SearchResult(rows, id, effectiveTotal) {
                hasMore = more
            }
        )
    }

    private suspend fun fetchAndCacheSearchPage(
        cacheKey: String,
        keyword: String,
        page: Int,
    ): CachedSearchPage {
        val pageKey = SearchPageKey(cacheKey, page)
        return searchPageSingleflight.execute(pageKey) {
            getCachedSearchPage(cacheKey, page)?.let { return@execute it }
            paceSearchRequest()
            val data = requestApi(
                path = "/x/web-interface/wbi/search/type",
                params = mapOf(
                    "search_type" to "video",
                    "keyword" to keyword,
                    "page" to page.toString(),
                ),
                referer = BILIBILI_WEB_BASE,
                useWbi = true,
            )
            val pageRows = (data["result"] as? JsonArray).orEmpty().mapNotNull(::searchEntry)
            val reportedTotal = data.long("numResults")?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()
            val pageCount = data.int("numPages")?.takeIf { it > 0 }
            val pageBaseOffset = (page - 1) * SEARCH_PAGE_SIZE
            val effectivePageTotal = reportedTotal ?: if (pageCount != null && pageCount > page) {
                maxOf(pageBaseOffset + pageRows.size, SEARCH_PAGE_SIZE * pageCount)
            } else {
                pageBaseOffset + pageRows.size
            }
            val cached = CachedSearchPage(
                entries = pageRows,
                effectiveTotal = effectivePageTotal,
                pageCount = pageCount,
                expiresAtMs = clockMs() + SEARCH_CACHE_TTL_MS,
            )
            synchronized(searchCacheLock) {
                searchPageCache[pageKey] = cached
            }
            cached
        }
    }

    override suspend fun resolveIdentifier(
        identifier: String,
        submitter: MoeMusicUser?,
    ): IdentifierResolutionResult {
        val input = identifier.trim()
        val owned = input.startsWith(BILIBILI_IDENTIFIER_PREFIX, ignoreCase = true)
        parseTrackId(input.removePrefixIgnoreCase(BILIBILI_IDENTIFIER_PREFIX))?.let { key ->
            return try {
                val video = fetchVideoByBvid(key.bvid)
                video.page(key.cid)?.let { page ->
                    IdentifierResolutionResult.Resolved(toTrack(video, page))
                } ?: IdentifierResolutionResult.Blocked(trackNotFoundMessage())
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                logUpstreamFailure("resolveIdentifier($input)", failure)
                IdentifierResolutionResult.Blocked(userMessage(failure, "error.moemusic.bilibili.track_not_found"))
            }
        }

        var reference = parseBilibiliIdentifier(input) ?: return if (owned) {
            IdentifierResolutionResult.Blocked(invalidIdentifierMessage())
        } else {
            IdentifierResolutionResult.Pass
        }
        if (reference.shortUrl != null) {
            reference = followShortUrl(reference.shortUrl) ?: return IdentifierResolutionResult.Blocked(invalidIdentifierMessage())
        }
        return try {
            val video = fetchVideo(reference)
            selectVideo(video, reference.page, reference.cid)
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            logUpstreamFailure("resolveIdentifier($input)", failure)
            IdentifierResolutionResult.Blocked(userMessage(failure, "error.moemusic.bilibili.track_not_found"))
        }
    }

    override suspend fun resolveSelection(
        selectionId: String,
        submitter: MoeMusicUser?,
    ): UserResult<SelectionResolveResult?> {
        parseTrackId(selectionId)?.let { key ->
            return when (val result = getTrackInfo(canonicalTrackId(key.bvid, key.cid), submitter)) {
                is UserResult.Success -> UserResult.Success(result.value?.let(SelectionResolveResult::Track))
                is UserResult.Error -> result
            }
        }
        val bvid = selectionId.removePrefix(SELECTION_PREFIX).takeIf { it != selectionId }
            ?.takeIf { BVID_PATTERN.matches(it) }
            ?: return UserResult.Error(invalidIdentifierMessage())
        return try {
            val video = fetchVideoByBvid(bvid)
            when (val selected = selectVideo(video, null, null)) {
                is IdentifierResolutionResult.Resolved -> UserResult.Success(SelectionResolveResult.Track(selected.track))
                is IdentifierResolutionResult.Choices -> UserResult.Success(SelectionResolveResult.Choices(selected.entries))
                is IdentifierResolutionResult.Blocked -> UserResult.Error(selected.message)
                IdentifierResolutionResult.Pass -> UserResult.Success(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            logUpstreamFailure("resolveSelection($selectionId)", failure)
            UserResult.Error(userMessage(failure, "error.moemusic.bilibili.track_not_found"))
        }
    }

    override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
        val key = parseTrackId(trackId) ?: return UserResult.Error(invalidIdentifierMessage())
        return try {
            val video = fetchVideoByBvid(key.bvid)
            UserResult.Success(video.page(key.cid)?.let { toTrack(video, it) })
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            logUpstreamFailure("getTrackInfo($trackId)", failure)
            UserResult.Error(userMessage(failure, "error.moemusic.bilibili.track_not_found"))
        }
    }

    override suspend fun getAutoplayTracks(): List<TrackInfo> {
        val collectionId = config.autoplayFavoriteCollectionId.takeIf { it > 0 } ?: return emptyList()
        val tracks = linkedMapOf<String, TrackInfo>()
        var page = 1
        do {
            if (page > 1 && favoritePageDelayMs > 0L) {
                delay(favoritePageDelayMs)
            }
            val data = try {
                requestApi(
                    path = "/x/v3/fav/resource/list",
                    params = mapOf(
                        "media_id" to collectionId.toString(),
                        "pn" to page.toString(),
                        "ps" to FAVORITE_PAGE_SIZE.toString(),
                        "platform" to "web",
                    ),
                    referer = BILIBILI_WEB_BASE,
                    useWbi = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                val mapped = playbackException(failure)
                if (mapped is SourceRateLimitException || tracks.isEmpty()) {
                    throw mapped
                }
                break
            }
            val rawMedias = data["medias"] as? JsonArray
            if (rawMedias == null || rawMedias.isEmpty()) break
            autoplayTracksFromFavoritePage(data).forEach { tracks.putIfAbsent(it.id, it) }
            page += 1
        } while (data.flag("has_more") && page <= MAX_FAVORITE_PAGES)
        return tracks.values.toList()
    }

    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
        val key = parseTrackId(track.id) ?: throw SourceFormatException()
        // Reuse cached metadata from recent submit/lookup; only hit /view on cache miss
        // (e.g. autoplay favorite items) so paid/charging videos stay strictly filtered.
        val video = try {
            fetchVideoByBvid(key.bvid)
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            throw playbackException(failure)
        }
        val page = video.page(key.cid) ?: throw TrackUnavailableException(trackNotFoundMessage())
        if (video.paid) throw TrackUnavailableException(paidMessage())

        val playData = try {
            requestApi(
                path = "/x/player/wbi/playurl",
                params = mapOf(
                    "bvid" to key.bvid,
                    "cid" to key.cid.toString(),
                    "qn" to "80",
                    "fnval" to "16",
                    "fnver" to "0",
                    "otype" to "json",
                    "platform" to "web",
                    "try_look" to "1",
                    "voice_balance" to "1",
                ),
                referer = pageUrl(key.bvid, page.page),
                useWbi = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            throw playbackException(failure)
        }
        if (playData.flag("is_preview")) {
            throw TrackUnavailableException(paidMessage())
        }
        val audioUrl = selectAudio(playData)?.let(::mediaUrl)
            ?: selectDurlMediaUrl(playData)
            ?: throw TrackUnavailableException(noStreamMessage())
        val loudness = loudnessFrom(playData)
        val deadlineEpochMs = extractDeadlineEpochMs(audioUrl)
        return PlaybackResolution(
            PlaybackResource(audioUrl) {
                headers = playbackHeaders(pageUrl(key.bvid, page.page))
                expiresAtEpochMs = deadlineEpochMs
            }
        ) {
            loudness?.let { value ->
                this.trackPatch = ResolvedTrackPatch { this.loudness = value }
            }
        }
    }

    private fun searchEntry(element: JsonElement): SelectionEntry? {
        val item = element as? JsonObject ?: return null
        val bvid = item.string("bvid")?.takeIf { BVID_PATTERN.matches(it) } ?: return null
        val title = cleanBilibiliText(item.string("title").orEmpty()).ifBlank { bvid }
        val author = item.string("author").orEmpty().ifBlank { "Bilibili" }
        val artistId = item.long("mid")?.toString() ?: author
        return SelectionEntry(
            selectionId = "$SELECTION_PREFIX$bvid",
            title = title,
            artists = listOf(ArtistInfo(artistId, author)),
            durationMs = parseDurationMillis(item.string("duration")),
        ) {
            sourceId = this@BilibiliSource.id
            kind = SelectionEntryKind.CONTAINER
            unavailableReason = if (item.flag("is_pay", "badgepay")) paidMessage() else null
        }
    }

    private fun selectVideo(
        video: BilibiliVideo,
        requestedPage: Int?,
        requestedCid: Long?,
    ): IdentifierResolutionResult {
        val page = requestedCid?.let { video.page(it) } ?: requestedPage?.let { video.pageNumber(it) }
        if (requestedCid != null || requestedPage != null) {
            return page?.let { IdentifierResolutionResult.Resolved(toTrack(video, it)) }
                ?: IdentifierResolutionResult.Blocked(trackNotFoundMessage())
        }
        if (video.pages.size == 1) return IdentifierResolutionResult.Resolved(toTrack(video, video.pages.single()))
        val entries = video.pages.map { pageInfo ->
            SelectionEntry(
                selectionId = canonicalTrackId(video.bvid, pageInfo.cid),
                title = pageTitle(video, pageInfo),
                artists = listOf(ArtistInfo(video.ownerId?.toString() ?: video.ownerName, video.ownerName)),
                durationMs = pageInfo.durationMillis(),
            ) {
                sourceId = this@BilibiliSource.id
                kind = SelectionEntryKind.TRACK
                unavailableReason = if (video.paid) paidMessage() else null
            }
        }
        return if (entries.isEmpty()) IdentifierResolutionResult.Blocked(trackNotFoundMessage())
        else IdentifierResolutionResult.Choices(entries)
    }

    private fun toTrack(video: BilibiliVideo, page: BilibiliPage): TrackInfo = TrackInfo(
        id = canonicalTrackId(video.bvid, page.cid),
        title = pageTitle(video, page),
        artists = listOf(ArtistInfo(video.ownerId?.toString() ?: video.ownerName, video.ownerName)),
        durationMs = page.durationMillis(),
    ) {
        sourceId = this@BilibiliSource.id
        coverUrl = video.coverUrl
        unavailableReason = if (video.paid) paidMessage() else null
    }

    internal fun autoplayTracksFromFavoritePage(data: JsonObject): List<TrackInfo> =
        (data["medias"] as? JsonArray).orEmpty().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            if (item.int("type") != 2 || (item.int("attr") ?: 0) != 0) return@mapNotNull null
            val bvid = item.string("bvid", "bv_id")?.takeIf(BVID_PATTERN::matches) ?: return@mapNotNull null
            val cid = (item["ugc"] as? JsonObject)?.long("first_cid")?.takeIf { it > 0 }
                ?: return@mapNotNull null
            val upper = item["upper"] as? JsonObject
            val ownerName = cleanBilibiliText(upper?.string("name").orEmpty()).ifBlank { "Bilibili" }
            val pageCount = item.int("page")?.takeIf { it > 0 } ?: 1
            TrackInfo(
                id = canonicalTrackId(bvid, cid),
                title = cleanBilibiliText(item.string("title").orEmpty()).ifBlank { bvid },
                artists = listOf(ArtistInfo(upper?.long("mid")?.toString() ?: ownerName, ownerName)),
                durationMs = if (pageCount == 1) durationMillis(item.long("duration")) else -1L,
            ) {
                sourceId = this@BilibiliSource.id
                coverUrl = normalizeCoverUrl(item.string("cover"))
            }
        }

    private fun pageTitle(video: BilibiliVideo, page: BilibiliPage): String {
        val part = cleanBilibiliText(page.part).trim()
        return if (video.pages.size > 1 && part.isNotBlank() && !part.equals(video.title, ignoreCase = true)) {
            "${video.title} - $part"
        } else {
            video.title
        }
    }

    private suspend fun fetchVideo(reference: BilibiliVideoReference): BilibiliVideo = when {
        reference.bvid != null -> fetchVideoByBvid(reference.bvid)
        reference.aid != null -> fetchVideoByAid(reference.aid)
        else -> throw BilibiliBadResponseException(IllegalArgumentException("missing video id"))
    }

    private suspend fun fetchVideoByBvid(bvid: String): BilibiliVideo {
        getCachedVideo(bvid)?.let { return it }
        val video = parseVideo(
            requestApi("/x/web-interface/view", mapOf("bvid" to bvid), BILIBILI_WEB_BASE, useWbi = false)
        )
        cacheVideo(video)
        return video
    }

    private suspend fun fetchVideoByAid(aid: Long): BilibiliVideo {
        val video = parseVideo(
            requestApi("/x/web-interface/view", mapOf("aid" to aid.toString()), BILIBILI_WEB_BASE, useWbi = false)
        )
        cacheVideo(video)
        return video
    }

    private fun getCachedVideo(bvid: String): BilibiliVideo? {
        val now = clockMs()
        synchronized(videoCacheLock) {
            val cached = videoCache[bvid] ?: return null
            if (now >= cached.expiresAtMs) {
                videoCache.remove(bvid)
                return null
            }
            return cached.video
        }
    }

    private fun cacheVideo(video: BilibiliVideo) {
        val expiresAtMs = clockMs() + VIDEO_CACHE_TTL_MS
        synchronized(videoCacheLock) {
            videoCache[video.bvid] = CachedVideoEntry(video, expiresAtMs)
        }
    }

    private fun getCachedSearchPage(cacheKey: String, page: Int): CachedSearchPage? {
        val now = clockMs()
        val key = SearchPageKey(cacheKey, page)
        synchronized(searchCacheLock) {
            val cached = searchPageCache[key] ?: return null
            if (now >= cached.expiresAtMs) {
                searchPageCache.remove(key)
                return null
            }
            return cached
        }
    }

    private suspend fun paceSearchRequest() {
        val minIntervalMs = searchMinIntervalMs
        if (minIntervalMs <= 0L) return
        val minIntervalNanos = minIntervalMs * 1_000_000L
        val waitMs = searchPaceMutex.withLock {
            val nowNanos = System.nanoTime()
            val delayNanos = if (hasSearchPaceDeadline) {
                (nextAllowedSearchAtNanos - nowNanos).coerceAtLeast(0L)
            } else {
                0L
            }
            nextAllowedSearchAtNanos = nowNanos + delayNanos + minIntervalNanos
            hasSearchPaceDeadline = true
            (delayNanos + 999_999L) / 1_000_000L
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    private fun parseVideo(data: JsonObject): BilibiliVideo {
        val bvid = data.string("bvid")?.takeIf { BVID_PATTERN.matches(it) }
            ?: throw BilibiliBadResponseException(IllegalArgumentException("missing bvid"))
        val title = cleanBilibiliText(data.string("title").orEmpty()).ifBlank { bvid }
        val owner = data["owner"] as? JsonObject
        val pages = (data["pages"] as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
            val page = element as? JsonObject ?: return@mapIndexedNotNull null
            val cid = page.long("cid")?.takeIf { it > 0 } ?: return@mapIndexedNotNull null
            BilibiliPage(
                cid = cid,
                page = page.int("page")?.takeIf { it > 0 } ?: index + 1,
                part = cleanBilibiliText(page.string("part").orEmpty()),
                durationSeconds = page.long("duration")?.takeIf { it >= 0 } ?: 0,
            )
        }.ifEmpty {
            data.long("cid")?.takeIf { it > 0 }?.let {
                listOf(BilibiliPage(it, 1, title, data.long("duration")?.takeIf { duration -> duration >= 0 } ?: 0))
            }
                ?: emptyList()
        }
        val rights = data["rights"] as? JsonObject
        val paid = rights?.flag("pay", "arc_pay", "ugc_pay", "vip") == true ||
            data.flag("is_upower_exclusive", "is_upower_preview", "is_chargeable_season", "need_login", "is_login_required")
        return BilibiliVideo(
            bvid = bvid,
            title = title,
            coverUrl = normalizeCoverUrl(data.string("pic")),
            ownerId = owner?.long("mid"),
            ownerName = cleanBilibiliText(owner?.string("name").orEmpty()).ifBlank { "Bilibili" },
            paid = paid,
            pages = pages,
        )
    }

    private suspend fun <T> sendAsyncCancellable(
        request: HttpRequest,
        bodyHandler: HttpResponse.BodyHandler<T>,
    ): HttpResponse<T> = suspendCancellableCoroutine { cont ->
        val future = http.sendAsync(request, bodyHandler)
        cont.invokeOnCancellation {
            future.cancel(true)
        }
        future.whenComplete { response, error ->
            if (!cont.isActive) {
                (response?.body() as? Closeable)?.let { body -> runCatching { body.close() } }
                return@whenComplete
            }
            if (error != null) {
                val unwrapped = when (error) {
                    is CompletionException, is ExecutionException -> error.cause ?: error
                    else -> error
                }
                cont.resumeWithException(unwrapped)
            } else {
                cont.resume(response)
            }
        }
    }

    private suspend fun requestApi(
        path: String,
        params: Map<String, String>,
        referer: String,
        useWbi: Boolean,
    ): JsonObject {
        ensureAnonymousCookies()
        return when (val first = requestApiOnce(path, params, referer, useWbi)) {
            is ApiAttempt.Success -> first.data
            is ApiAttempt.ApiError -> {
                if (useWbi &&
                    first.signedKeyGeneration != null &&
                    first.error.code in WBI_RETRY_ERROR_CODES &&
                    refreshWbiKeys(force = true, failedKeyGeneration = first.signedKeyGeneration)
                ) {
                    when (val retry = requestApiOnce(path, params, referer, useWbi = true)) {
                        is ApiAttempt.Success -> retry.data
                        is ApiAttempt.ApiError -> throw retry.error
                    }
                } else {
                    throw first.error
                }
            }
        }
    }

    private suspend fun requestApiOnce(
        path: String,
        params: Map<String, String>,
        referer: String,
        useWbi: Boolean,
    ): ApiAttempt {
        var signedGeneration: Long? = null
        val effectiveParams = if (useWbi) {
            val now = clockMs()
            var currentWbi = wbiState
            if (!isWbiKeyValid(currentWbi, now)) {
                refreshWbiKeys(force = false)
                currentWbi = wbiState
            }
            if (currentWbi == null) {
                return ApiAttempt.ApiError(BilibiliApiException(-352, "WBI keys unavailable"), null)
            }
            signedGeneration = currentWbi.generation
            BilibiliWbiSigner.sign(params, currentWbi.imgKey, currentWbi.subKey, clockMs() / 1_000L)
        } else {
            params
        }
        val root = sendJsonGet(path, effectiveParams, referer)
        val code = root.int("code") ?: throw SourceException(badResponseMessage())
        if (code != 0) {
            return ApiAttempt.ApiError(
                BilibiliApiException(code, root.string("message").orEmpty()),
                signedGeneration,
            )
        }
        val data = root["data"] as? JsonObject ?: throw SourceException(badResponseMessage())
        return ApiAttempt.Success(data)
    }

    private suspend fun sendJsonGet(
        path: String,
        params: Map<String, String>,
        referer: String,
    ): JsonObject = withContext(Dispatchers.IO) {
        val querySuffix = if (params.isEmpty()) {
            ""
        } else {
            "?" + params.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        }
        val uri = URI.create("$apiBase$path$querySuffix")
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("Origin", BILIBILI_WEB_BASE)
            .header("Referer", referer)
            .header("User-Agent", USER_AGENT)
            .GET()
            .build()
        val response = try {
            sendAsyncCancellable(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: CancellationException) {
            throw e
        } catch (timeout: HttpTimeoutException) {
            throw SourceTimeoutException(timeout)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SourceTimeoutException(interrupted)
        } catch (network: IOException) {
            throw SourceNetworkException(network)
        }
        val statusCode = response.statusCode()
        if (statusCode !in 200..299) {
            runCatching { response.body().close() }
            if (statusCode == 412 || statusCode == 429) {
                throw SourceRateLimitException(BilibiliUpstreamException("Bilibili HTTP $statusCode on $path"))
            }
            throw SourceNetworkException(BilibiliUpstreamException("Bilibili HTTP $statusCode on $path"))
        }
        val body = try {
            response.body().use { it.readNBytes(MAX_RESPONSE_BYTES + 1) }
        } catch (read: IOException) {
            throw SourceNetworkException(read)
        }
        if (body.size > MAX_RESPONSE_BYTES) throw SourceException(badResponseMessage())
        try {
            JSON.parseToJsonElement(body.toString(StandardCharsets.UTF_8)).jsonObject
        } catch (parse: Exception) {
            throw BilibiliBadResponseException(parse)
        }
    }

    private suspend fun ensureAnonymousCookies() {
        val manager = cookieManager ?: return
        if (spiInitialized || hasCookie(manager, "buvid3")) {
            spiInitialized = true
            return
        }
        val now = clockMs()
        if (spiLastFailAtMs != 0L && now - spiLastFailAtMs < INIT_FAILURE_BACKOFF_MS) {
            if (spiLastFailWasRateLimit) {
                throw SourceRateLimitException(
                    BilibiliUpstreamException("Bilibili /spi backoff active: ${spiLastFailDetail ?: "rate-limited"}"),
                )
            }
            return
        }

        spiMutex.withLock {
            if (spiInitialized || hasCookie(manager, "buvid3")) {
                spiInitialized = true
                return
            }
            val lockedNow = clockMs()
            if (spiLastFailAtMs != 0L && lockedNow - spiLastFailAtMs < INIT_FAILURE_BACKOFF_MS) {
                if (spiLastFailWasRateLimit) {
                    throw SourceRateLimitException(
                        BilibiliUpstreamException("Bilibili /spi backoff active: ${spiLastFailDetail ?: "rate-limited"}"),
                    )
                }
                return
            }

            try {
                val root = sendJsonGet("/x/frontend/finger/spi", emptyMap(), BILIBILI_WEB_BASE)
                val code = root.int("code")
                if (code != null && code in RATE_LIMIT_API_CODES) {
                    val detail = "Bilibili /x/frontend/finger/spi business code=$code msg='${root.string("message").orEmpty()}'"
                    spiLastFailAtMs = clockMs()
                    spiLastFailWasRateLimit = true
                    spiLastFailDetail = detail
                    throw SourceRateLimitException(BilibiliUpstreamException(detail))
                }
                val data = root["data"] as? JsonObject
                val b3 = data?.string("b_3").orEmpty()
                val b4 = data?.string("b_4").orEmpty()
                if (b3.isNotBlank()) {
                    addCookie(manager, "buvid3", b3)
                    if (b4.isNotBlank()) {
                        addCookie(manager, "buvid4", b4)
                    }
                    if (!hasCookie(manager, "b_nut")) {
                        addCookie(manager, "b_nut", (lockedNow / 1_000L).toString())
                    }
                    spiInitialized = true
                    spiLastFailAtMs = 0L
                    spiLastFailWasRateLimit = false
                    spiLastFailDetail = null
                } else {
                    spiLastFailAtMs = clockMs()
                    spiLastFailWasRateLimit = false
                    spiLastFailDetail = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceRateLimitException) {
                spiLastFailAtMs = clockMs()
                spiLastFailWasRateLimit = true
                spiLastFailDetail = e.cause?.message ?: e.message
                throw e
            } catch (_: Exception) {
                spiLastFailAtMs = clockMs()
                spiLastFailWasRateLimit = false
                spiLastFailDetail = null
            }
        }
    }

    private suspend fun refreshWbiKeys(
        force: Boolean,
        failedKeyGeneration: Long? = null,
    ): Boolean = wbiMutex.withLock {
        val now = clockMs()
        val existing = wbiState
        if (force && failedKeyGeneration != null && existing != null && existing.generation != failedKeyGeneration && isWbiKeyValid(existing, now)) {
            return@withLock true
        }
        if (!force && isWbiKeyValid(existing, now)) return@withLock true
        if (force && wbiLastForceRefreshAtMs != Long.MIN_VALUE && now - wbiLastForceRefreshAtMs < WBI_FORCE_REFRESH_MIN_INTERVAL_MS) {
            return@withLock false
        }
        if (wbiLastFailAtMs != 0L && now - wbiLastFailAtMs < INIT_FAILURE_BACKOFF_MS) {
            if (wbiLastFailWasRateLimit) {
                throw SourceRateLimitException(
                    BilibiliUpstreamException("Bilibili /nav WBI backoff active: ${wbiLastFailDetail ?: "rate-limited"}"),
                )
            }
            return@withLock false
        }
        return@withLock try {
            // Anonymous /x/web-interface/nav returns code=-101 while still providing valid data.wbi_img keys.
            val root = sendJsonGet("/x/web-interface/nav", emptyMap(), BILIBILI_WEB_BASE)
            val code = root.int("code")
            if (code != null && code in RATE_LIMIT_API_CODES) {
                val detail = "Bilibili /x/web-interface/nav business code=$code msg='${root.string("message").orEmpty()}'"
                wbiLastFailAtMs = clockMs()
                wbiLastFailWasRateLimit = true
                wbiLastFailDetail = detail
                throw SourceRateLimitException(BilibiliUpstreamException(detail))
            }
            val wbiImg = (root["data"] as? JsonObject)?.get("wbi_img") as? JsonObject
            val imgKey = wbiImg?.string("img_url")?.substringAfterLast('/')?.substringBefore('?')?.substringBefore('.').orEmpty()
            val subKey = wbiImg?.string("sub_url")?.substringAfterLast('/')?.substringBefore('?')?.substringBefore('.').orEmpty()
            if (imgKey.length >= 32 && subKey.length >= 32) {
                val fetchedAt = clockMs()
                val nextGeneration = (existing?.generation ?: 0L) + 1L
                wbiState = WbiKeyState(
                    imgKey = imgKey,
                    subKey = subKey,
                    fetchedAtMs = fetchedAt,
                    fetchedDayCst = cstEpochDay(fetchedAt),
                    generation = nextGeneration,
                )
                wbiLastFailAtMs = 0L
                wbiLastFailWasRateLimit = false
                wbiLastFailDetail = null
                if (force) {
                    wbiLastForceRefreshAtMs = fetchedAt
                }
                true
            } else {
                wbiLastFailAtMs = clockMs()
                wbiLastFailWasRateLimit = false
                wbiLastFailDetail = null
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceRateLimitException) {
            wbiLastFailAtMs = clockMs()
            wbiLastFailWasRateLimit = true
            wbiLastFailDetail = e.cause?.message ?: e.message
            throw e
        } catch (_: Exception) {
            wbiLastFailAtMs = clockMs()
            wbiLastFailWasRateLimit = false
            wbiLastFailDetail = null
            false
        }
    }

    private fun isWbiKeyValid(state: WbiKeyState?, nowMs: Long): Boolean {
        if (state == null) return false
        if (nowMs - state.fetchedAtMs >= WBI_KEY_TTL_MS) return false
        return cstEpochDay(nowMs) == state.fetchedDayCst
    }

    private fun cstEpochDay(epochMs: Long): Long = (epochMs + CST_OFFSET_MS) / MILLIS_PER_DAY

    private fun addCookie(manager: CookieManager, name: String, value: String) {
        manager.cookieStore.add(
            cookieBaseUri,
            HttpCookie(name, value).apply {
                path = "/"
                domain = cookieDomain
                version = 0
            },
        )
    }

    private fun hasCookie(manager: CookieManager, name: String): Boolean =
        manager.cookieStore.get(cookieBaseUri).any {
            it.name.equals(name, ignoreCase = true) && it.value.isNotBlank()
        }

    private suspend fun followShortUrl(uri: URI): BilibiliVideoReference? = withContext(Dispatchers.IO) {
        var current = uri
        repeat(5) {
            val request = runCatching {
                HttpRequest.newBuilder(current)
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build()
            }.getOrNull() ?: return@withContext null
            val response = try {
                sendAsyncCancellable(request, HttpResponse.BodyHandlers.discarding())
            } catch (e: CancellationException) {
                throw e
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withContext null
            } catch (_: IOException) {
                return@withContext null
            }
            val status = response.statusCode()
            if (status == 412 || status == 429) {
                throw SourceRateLimitException(
                    BilibiliUpstreamException("Bilibili HTTP $status expanding short URL ${current.host}${current.path}"),
                )
            }
            if (status !in 300..399) {
                return@withContext parseBilibiliIdentifier(current.toString())?.takeUnless { it.shortUrl == current }
            }
            val location = response.headers().firstValue("location").orElse(null) ?: return@withContext null
            val next = runCatching { current.resolve(location) }.getOrNull() ?: return@withContext null
            val host = next.host?.lowercase(Locale.ROOT) ?: return@withContext null
            if (next.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return@withContext null
            if (host != "b23.tv" && !isBilibiliHost(host)) return@withContext null
            current = next
        }
        null
    }

    private fun selectAudio(playData: JsonObject): JsonObject? {
        val dash = playData["dash"] as? JsonObject ?: return null
        val candidates = mutableListOf<Pair<JsonObject, Int>>()
        fun add(value: JsonElement?, tier: Int) {
            when (value) {
                is JsonArray -> value.mapNotNull { it as? JsonObject }.forEach { candidates += it to tier }
                is JsonObject -> candidates += value to tier
                else -> Unit
            }
        }
        add(dash["audio"], 1)
        add((dash["dolby"] as? JsonObject)?.get("audio"), 2)
        add((dash["flac"] as? JsonObject)?.get("audio"), 3)
        return candidates.asSequence()
            .filter { mediaUrl(it.first) != null }
            .maxWithOrNull(compareBy<Pair<JsonObject, Int>> { it.second }
                .thenBy { it.first.long("bandwidth") ?: 0L }
                .thenBy { it.first.long("id") ?: 0L })?.first
    }

    private fun selectDurlMediaUrl(playData: JsonObject): String? {
        val durl = playData["durl"] as? JsonArray ?: return null
        return durl.mapNotNull { it as? JsonObject }.firstNotNullOfOrNull(::mediaUrl)
    }

    internal fun loudnessFrom(playData: JsonObject): LoudnessInfo? {
        val volume = playData["volume"] as? JsonObject ?: return null
        val lufs = (volume["measured_i"] as? JsonPrimitive)?.content?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in -70.0..0.0 }
            ?: return null
        return LoudnessInfo {
            integratedLufs = lufs
        }
    }

    private fun playbackHeaders(referer: String): Map<String, String> = mapOf(
        "Accept" to "*/*",
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Origin" to BILIBILI_WEB_BASE,
        "Referer" to referer,
        "User-Agent" to USER_AGENT,
    )

    private fun pageUrl(bvid: String, page: Int): String = "$BILIBILI_WEB_BASE/video/$bvid?p=$page"

    private fun isAllowedMediaUrl(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host == "bilivideo.com" || host.endsWith(".bilivideo.com") ||
            host == "akamaized.net" || host.endsWith(".akamaized.net")
    }

    private fun mediaUrl(audio: JsonObject): String? {
        audio.string("baseUrl", "base_url", "url")?.takeIf(::isAllowedMediaUrl)?.let { return it }
        val backups = audio["backupUrl"] ?: audio["backup_url"] ?: return null
        return when (backups) {
            is JsonArray -> backups.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .firstOrNull(::isAllowedMediaUrl)
            is JsonPrimitive -> backups.contentOrNull?.takeIf(::isAllowedMediaUrl)
            else -> null
        }
    }

    private fun normalizeCoverUrl(value: String?): String? {
        val candidate = value?.trim()?.let { if (it.startsWith("//")) "https:$it" else it } ?: return null
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        return candidate.takeIf {
            host == "hdslb.com" || host.endsWith(".hdslb.com") || host == "biliimg.com" || host.endsWith(".biliimg.com")
        }
    }

    private fun logUpstreamFailure(action: String, failure: Throwable) {
        val detail = failure.cause?.message?.takeIf { it.isNotBlank() } ?: failure.message ?: failure.javaClass.simpleName
        logger.warn("Bilibili {} failed: {} ({})", action, detail, failure.javaClass.simpleName)
    }

    private fun playbackException(failure: Throwable): UserFacingException = when (failure) {
        is UserFacingException -> failure
        is BilibiliApiException -> when {
            failure.code in RATE_LIMIT_API_CODES -> SourceRateLimitException(failure)
            failure.code in RESTRICTED_API_CODES -> TrackUnavailableException(paidMessage(), failure)
            else -> SourceException(userMessage(failure, "error.moemusic.bilibili.request_failed"), failure)
        }
        is BilibiliBadResponseException -> SourceException(badResponseMessage(), failure)
        else -> SourceException(userMessage(failure, "error.moemusic.bilibili.request_failed"), failure)
    }

    private fun userMessage(failure: Throwable, fallbackKey: String): LocalizedText = when (failure) {
        is BilibiliApiException -> when (failure.code) {
            -404 -> trackNotFoundMessage()
            in RATE_LIMIT_API_CODES -> LocalizedText.key("error.moemusic.source.rate_limit")
            in RESTRICTED_API_CODES -> paidMessage()
            else -> LocalizedText.key(fallbackKey, failure.code)
        }
        is BilibiliBadResponseException -> badResponseMessage()
        is SourceTimeoutException -> LocalizedText.key("error.moemusic.source.timeout")
        is SourceRateLimitException -> LocalizedText.key("error.moemusic.source.rate_limit")
        is SourceNetworkException -> LocalizedText.key("error.moemusic.source.network")
        is SourceException -> failure.userMessage
        else -> LocalizedText.key(fallbackKey)
    }

    private fun invalidIdentifierMessage(): LocalizedText = LocalizedText.key("error.moemusic.bilibili.invalid_identifier")
    private fun trackNotFoundMessage(): LocalizedText = LocalizedText.key("error.moemusic.bilibili.track_not_found")
    private fun paidMessage(): LocalizedText = LocalizedText.key("error.moemusic.bilibili.paid_video")
    private fun noStreamMessage(): LocalizedText = LocalizedText.key("error.moemusic.bilibili.no_stream")
    private fun badResponseMessage(): LocalizedText = LocalizedText.key("error.moemusic.bilibili.bad_response")

    private fun BilibiliVideo.page(cid: Long): BilibiliPage? = pages.firstOrNull { it.cid == cid }
    private fun BilibiliVideo.pageNumber(number: Int): BilibiliPage? = pages.firstOrNull { it.page == number }
    private fun BilibiliPage.durationMillis(): Long = durationMillis(durationSeconds)
    private fun durationMillis(seconds: Long?): Long {
        val validSeconds = seconds?.takeIf { it >= 0 } ?: return -1L
        return runCatching { Math.multiplyExact(validSeconds, 1000L) }.getOrDefault(-1L)
    }

    private fun JsonObject.string(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.long(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key -> this[key]?.jsonPrimitive?.longOrNull }
    private fun JsonObject.int(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key -> this[key]?.jsonPrimitive?.intOrNull }
    private fun JsonObject.flag(vararg keys: String): Boolean = keys.any { key ->
        this[key]?.jsonPrimitive?.contentOrNull?.let { value ->
            value == "1" || value.equals("true", ignoreCase = true)
        } == true
    }

    private fun String.removePrefixIgnoreCase(prefix: String): String =
        if (startsWith(prefix, ignoreCase = true)) substring(prefix.length) else this

    private companion object {
        val logger = LoggerFactory.getLogger(BilibiliSource::class.java)
        val RESTRICTED_API_CODES = setOf(-101, -102, -403, -10403, -6000, -62001)
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        fun newCookieManager(): CookieManager = CookieManager().apply {
            setCookiePolicy(CookiePolicy.ACCEPT_ALL)
        }

        fun defaultHttpClient(cookieManager: CookieManager = newCookieManager()): HttpClient = HttpClient.newBuilder()
            .cookieHandler(cookieManager)
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

        fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
    }
}
