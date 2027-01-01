package com.neoncs3

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Shortizle kısa/mini dizi sağlayıcısı.
 *
 * Katalog verileri Inertia JSON yanıtından okunur ve kısa süreli bellekte tutulur.
 * Dizi bölüm adresleri katalog kaydından oluşturulur. Video çözümü yalnızca HTTP,
 * Inertia JSON, iframe ve JavaScript verilerini kullanır; WebView hiç açılmaz.
 */
class Shortizle : NeonMainAPI() {
    override var mainUrl = "https://shortizle.com"
    override var name = "Shortizle"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val usesWebView = false
    override val supportedTypes = setOf(TvType.TvSeries)
    override var sequentialMainPage = true

    private val requestTimeoutMs = 15_000L
    // Match the browser headers used by the supplied working Shortizle plugin.
    private val playerUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private val playerHeaders = mapOf(
        "User-Agent" to playerUserAgent,
        "Accept-Language" to "tr-TR,tr;q=0.9"
    )
    private val siteHeaders: Map<String, String>
        get() = neonHeaders + playerHeaders + mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Upgrade-Insecure-Requests" to "1",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "Referer" to (mainUrl + "/")
        )

    // Keep the home page lightweight: core rows plus the four most-used genres.
    private val genrePages = listOf(
        "Aksiyon" to "aksiyon",
        "Aşk" to "ask",
        "Dram" to "dram",
        "Komedi" to "komedi"
    )

    override val mainPage = buildList {
        addAll(
            mainPageOf(
                (mainUrl + "/") to "Öne Çıkanlar",
                (mainUrl + "/koleksiyonlar") to "Tüm Koleksiyonlar",
                (mainUrl + "/populer") to "En Çok İzlenenler",
                (mainUrl + "/yeni-cikanlar") to "Yeni Çıkanlar",
                (mainUrl + "/trendler") to "Trendler",
                (mainUrl + "/siralama") to "Sıralama"
            )
        )
        genrePages.forEach { item ->
            addAll(mainPageOf((mainUrl + "/kategori/" + item.second) to item.first))
        }
    }

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        val categorySlug = runCatching { URI(base).path.orEmpty() }
            .getOrNull()
            ?.takeIf { it.startsWith("/kategori/") }
            ?.substringAfterLast("/")
            ?.takeIf { it.isNotBlank() }

        val withGenre = if (categorySlug != null && !base.contains("genre=")) {
            base + (if (base.contains("?")) "&" else "?") +
                "genre=" + URLEncoder.encode(categorySlug, "UTF-8")
        } else {
            base
        }
        val delimiter = if (withGenre.contains("?")) "&" else "?"
        return withGenre + delimiter + "page=" + page
    }

    private companion object {
        const val INERTIA_CACHE_TTL_MS = 60_000L
        const val INERTIA_STALE_TTL_MS = 300_000L
        const val TITLE_CACHE_TTL_MS = 600_000L
        const val INERTIA_INITIAL_VERSION = "69f75c29d32c36921120743529f7247a"
        const val INERTIA_VERSION_CACHE_TTL_MS = 86_400_000L
    }

    private fun parseInertiaPayload(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }
            .getOrNull()
            ?.takeIf { it.optJSONObject("props") != null }
    }

    /**
     * Shortizle uses Inertia for its catalogue. The browser sends X-Inertia and
     * X-Requested-With; that same JSON response contains all 60 cards and their
     * poster_gradient URLs, so no DOM/WebView work is needed for catalogue rows.
     */
    private suspend fun inertiaPageFor(
        url: String,
        referer: String = mainUrl + "/",
        timeoutMs: Long = 8_000L
    ): JSONObject? {
        val normalized = absolute(url, mainUrl) ?: return null
        val cacheKey = "shortizle:inertia:" + normalized
        NeonMemoryCache.get(cacheKey)?.let { cached ->
            parseInertiaPayload(cached)?.let { return it }
        }

        val headers = siteHeaders.toMutableMap().apply {
            remove("Upgrade-Insecure-Requests")
            remove("Cache-Control")
            remove("Pragma")
            this["Accept"] = "text/html, application/xhtml+xml"
            this["X-Inertia"] = "true"
            this["X-Inertia-Version"] =
                NeonMemoryCache.get("shortizle:inertia:version") ?: INERTIA_INITIAL_VERSION
            this["X-Requested-With"] = "XMLHttpRequest"
            this["Sec-Fetch-Dest"] = "empty"
            this["Sec-Fetch-Mode"] = "cors"
            this["Sec-Fetch-Site"] = "same-origin"
            this["Referer"] = referer
        }

        val body = runCatching {
            app.get(
                normalized,
                headers = headers,
                referer = referer,
                timeout = timeoutMs,
                allowRedirects = true
            ).takeIf { it.isSuccessful }?.text?.takeIf { it.isNotBlank() }
        }.getOrNull()

        val payload = parseInertiaPayload(body)
        if (payload != null) {
            payload.optString("version")
                .takeIf { it.isNotBlank() && it != "null" }
                ?.let { version ->
                    NeonMemoryCache.put(
                        "shortizle:inertia:version",
                        version,
                        INERTIA_VERSION_CACHE_TTL_MS
                    )
                }
            NeonMemoryCache.put(cacheKey, body.orEmpty(), INERTIA_CACHE_TTL_MS)
            NeonMemoryCache.put(cacheKey + ":stale", body.orEmpty(), INERTIA_STALE_TTL_MS)
            return payload
        }

        // A short stale window keeps already-loaded catalogue rows available during
        // temporary Cloudflare/network failures without reopening a WebView.
        return parseInertiaPayload(NeonMemoryCache.get(cacheKey + ":stale"))
    }

    private fun parseInertiaCards(
        payload: JSONObject,
        base: String
    ): List<SearchResponse> {
        val rows = payload.optJSONObject("props")
            ?.optJSONObject("titles")
            ?.optJSONArray("data")
            ?: return emptyList()

        return buildList {
            for (index in 0 until rows.length()) {
                val item = rows.optJSONObject(index) ?: continue
                val slug = item.optString("slug").trim()
                val title = item.optString("name").trim()
                if (slug.isBlank() || slug == "null" || title.isBlank() || title == "null") continue
                if (item.optString("type", "series").equals("movie", true)) continue

                val detailUrl = mainUrl.trimEnd('/') + "/icerik/" + slug
                val poster = posterFromCatalogItem(item, base)
                NeonMemoryCache.put(
                    "shortizle:title:" + slug,
                    item.toString(),
                    TITLE_CACHE_TTL_MS
                )

                add(newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    posterUrl = poster
                    posterHeaders = siteHeaders + ("Referer" to (mainUrl + "/"))
                })
            }
        }.distinctBy { it.url }
    }

    private fun inertiaHasNext(payload: JSONObject, requestedPage: Int): Boolean {
        val titles = payload.optJSONObject("props")?.optJSONObject("titles") ?: return false
        val current = titles.optInt("current_page", requestedPage)
        val last = titles.optInt("last_page", current)
        return current < last || !titles.isNull("next_page_url")
    }

    private suspend fun documentFor(
        url: String,
        referer: String = mainUrl + "/",
        timeoutMs: Long = requestTimeoutMs,
        useSharedCacheFallback: Boolean = true
    ): Document? {
        val response = runCatching {
            app.get(
                url,
                headers = siteHeaders + ("Referer" to referer),
                referer = referer,
                timeout = timeoutMs,
                allowRedirects = true
            )
        }.getOrNull()

        val html = response?.takeIf { it.isSuccessful }?.text?.takeIf { it.isNotBlank() }
            ?: (if (useSharedCacheFallback) neonCachedHtml(url, referer, 30_000L) else null)
            ?: return null

        // Do not mistake a bot-check page for an empty catalogue.
        if (
            html.contains("cf-chl-", true) ||
            html.contains("Just a moment...", true) ||
            html.contains("Enable JavaScript and cookies to continue", true)
        ) return null

        return Jsoup.parse(html, url)
    }

    private fun normalizeText(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace('ı', 'i')
            .replace('ş', 's')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ö', 'o')
            .replace('ç', 'c')
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

    private fun cleanTitle(raw: String): String =
        raw.replace(
            Regex("""(?i)\b(?:altyazılı|altyazı|dublajlı|dublaj|alt\s*/\s*dub)\b"""),
            " "
        )
            .replace(Regex("""(?i)\bAI\b|\+18"""), " ")
            .replace(Regex("""(?i)\b\d+\s*bölüm\b"""), " ")
            .replace(Regex("""\s*[·|]\s*"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '–', '•', '|')

    private fun absolute(raw: String?, base: String): String? {
        val value = neonNormalizeUrl(raw, base)
        if (value.isBlank()) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return value
    }

    private fun firstSrcsetUrl(raw: String): String? =
        raw.split(',')
            .asSequence()
            .map { it.trim().substringBefore(' ').trim() }
            .firstOrNull { it.isNotBlank() }

    private fun usablePoster(raw: String?, base: String): String? {
        val value = raw?.trim().orEmpty()
        if (
            value.isBlank() ||
            value.startsWith("data:", true) ||
            value.startsWith("blob:", true) ||
            value.startsWith("javascript:", true) ||
            value.contains("placeholder", true) ||
            value.contains("transparent", true) ||
            value.contains("pixel.", true) ||
            value.contains("/blank", true) ||
            value.contains("spacer", true)
        ) return null
        return absolute(value, base)
    }

    private fun posterFromMarkup(raw: String?, base: String): String? {
        val text = raw.orEmpty()
            .replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("&#x2F;", "/")
            .replace("&amp;", "&")
            .replace("%2F", "/", ignoreCase = true)
        if (text.isBlank()) return null

        // Shortizle's catalog posters use this storage path, but some site
        // revisions expose a direct CDN URL or a CSS background instead.
        val pattern = Regex(
            """(?i)(?:https?:)?//[a-z0-9.-]+(?::\d+)?/storage/posters/[a-z0-9][a-z0-9._-]*(?:\.(?:webp|jpe?g|png|avif|gif|bmp))?(?:\?[^"'<>\s]*)?|/storage/posters/[a-z0-9][a-z0-9._-]*(?:\.(?:webp|jpe?g|png|avif|gif|bmp))?(?:\?[^"'<>\s]*)?"""
        )
        pattern.findAll(text)
            .mapNotNull { usablePoster(it.value, base) }
            .firstOrNull()
            ?.let { return it }

        val cssUrl = Regex("""(?i)url\(\s*['"]?([^'")]+)['"]?\s*\)""")
            .findAll(text)
            .firstNotNullOfOrNull { usablePoster(it.groupValues[1], base) }
        if (cssUrl != null) return cssUrl

        val candidate = text.trim().trim('"', 0x27.toChar())
        val looksLikeUrl = candidate.startsWith("http://", true) ||
            candidate.startsWith("https://", true) ||
            candidate.startsWith("//") ||
            candidate.startsWith("/") ||
            candidate.startsWith("storage/", true) ||
            candidate.startsWith("uploads/", true) ||
            candidate.startsWith("images/", true) ||
            Regex("""(?i)^[^\s"'<>]+\.(?:webp|jpe?g|png|avif|gif|bmp)(?:[?#].*)?$""")
                .containsMatchIn(candidate)

        return if (looksLikeUrl) usablePoster(candidate, base) else null
    }

    private fun posterFromCatalogValue(
        value: Any?,
        base: String,
        depth: Int = 0
    ): String? {
        if (value == null || value == JSONObject.NULL || depth > 5) return null

        return when (value) {
            is String -> posterFromMarkup(value, base)

            is JSONObject -> {
                val allKeys = value.keys().asSequence().toList()
                val imageKeys = allKeys
                    .filter {
                        Regex("""(?i)(poster|cover|thumbnail|thumb|image|artwork|gradient)""")
                            .containsMatchIn(it)
                    }
                    .sortedBy { key ->
                        when {
                            key.equals("poster", true) ||
                                key.equals("poster_url", true) ||
                                key.equals("poster_path", true) ||
                                key.equals("poster_image", true) -> 0
                            key.contains("poster", true) &&
                                !key.contains("gradient", true) -> 1
                            key.contains("cover", true) -> 2
                            key.contains("thumbnail", true) || key.contains("thumb", true) -> 3
                            key.contains("image", true) || key.contains("artwork", true) -> 4
                            key.contains("poster_gradient", true) -> 5
                            else -> 6
                        }
                    }
                // Detail Inertia payloads wrap the title under props/title/data.
                // Traverse those structural containers too, otherwise a valid
                // poster nested below "props" would be invisible to the fallback.
                val containers = allKeys.filter {
                    Regex("""(?i)^(props|title|titles|data|item|detail|content|result|page|series|media|meta)$""")
                        .containsMatchIn(it)
                }
                (imageKeys + containers).distinct().firstNotNullOfOrNull { key ->
                    posterFromCatalogValue(value.opt(key), base, depth + 1)
                }
            }

            is JSONArray -> {
                (0 until minOf(value.length(), 12)).firstNotNullOfOrNull { index ->
                    posterFromCatalogValue(value.opt(index), base, depth + 1)
                }
            }

            else -> null
        }
    }

    private fun posterFromCatalogItem(item: JSONObject, base: String): String? =
        posterFromCatalogValue(item, base)

    private fun posterFrom(anchor: Element, base: String): String? {
        val targetUrl = absolute(anchor.attr("href"), base) ?: return null
        val targetKey = targetUrl.substringBefore('#').trimEnd('/')

        fun posterInside(root: Element): String? {
            // First catch Shortizle storage poster URLs even when they are embedded
            // in a data blob, inline script, or escaped JSON instead of an img tag.
            posterFromMarkup(root.outerHtml(), base)?.let { return it }

            // Prefer poster/cover elements, then actual image elements. Do not scan
            // neighbouring cards unless the enclosing node belongs to this one title.
            val nodes = buildList {
                add(root)
                addAll(root.select(
                    "[class*=poster], [class*=cover], [class*=image], [data-poster], [data-poster-url], " +
                        "[data-poster-gradient], [data-cover], [data-thumbnail], [data-image], " +
                        "[data-image-url], [data-background-image], img, picture source, source[srcset], " +
                        "[style*=background]"
                ))
            }.distinct()

            for (node in nodes) {
                val attributes = sequenceOf(
                    node.attr("data-poster"),
                    node.attr("data-poster-url"),
                    node.attr("data-poster-gradient"),
                    node.attr("data-cover"),
                    node.attr("data-thumbnail"),
                    node.attr("data-thumb"),
                    node.attr("data-image"),
                    node.attr("data-image-url"),
                    node.attr("data-background-image"),
                    node.attr("data-image-src"),
                    node.attr("data-original"),
                    node.attr("data-original-src"),
                    node.attr("data-lazy-src"),
                    node.attr("data-src"),
                    node.attr("data-lazy"),
                    node.attr("data-bg"),
                    node.attr("data-background"),
                    node.attr("poster"),
                    firstSrcsetUrl(node.attr("data-srcset")),
                    firstSrcsetUrl(node.attr("data-lazy-srcset")),
                    firstSrcsetUrl(node.attr("data-original-srcset")),
                    firstSrcsetUrl(node.attr("srcset")),
                    node.attr("src"),
                    node.attr("content")
                )
                for (candidate in attributes) {
                    usablePoster(candidate, base)?.let { return it }
                }

                Regex("""(?i)url\(['"]?([^'")]+)""")
                    .findAll(node.attr("style"))
                    .forEach { match ->
                        usablePoster(match.groupValues[1], base)?.let { return it }
                    }
            }
            return null
        }

        // First inspect only the supplied link itself.
        posterInside(anchor)?.let { return it }

        var scope: Element? = anchor.parent()
        repeat(7) {
            val container = scope ?: return@repeat
            val matchingLinks = buildList {
                if (container.normalName() == "a") add(container)
                addAll(container.select("a[href]"))
            }.filter { link ->
                absolute(link.attr("href"), base)
                    ?.substringBefore('#')
                    ?.trimEnd('/') == targetKey
            }

            // Category pages often put the title and poster in separate links to the
            // same /icerik/ URL. Match that exact URL instead of taking a neighbouring card's image.
            matchingLinks.forEach { link ->
                posterInside(link)?.let { return it }
            }

            val cardUrls = container.select("a[href*='/icerik/']")
                .mapNotNull { absolute(it.attr("href"), base)?.substringBefore('#')?.trimEnd('/') }
                .distinct()
            if (cardUrls.size == 1 && cardUrls.first() == targetKey) {
                posterInside(container)?.let { return it }
            }

            scope = container.parent()
        }
        return null
    }

    private fun cardTitle(anchor: Element): String? {
        val image = anchor.selectFirst("img")
            ?: anchor.parent()?.selectFirst("img")
            ?: anchor.parent()?.parent()?.selectFirst("img")
        val candidates = listOf(
            anchor.selectFirst("h2, h3, h4, [class*=title], [class*=name]")?.text(),
            anchor.attr("title"),
            image?.attr("alt"),
            image?.attr("title"),
            anchor.text()
        )
        return candidates.asSequence()
            .map { cleanTitle(it.orEmpty()) }
            .firstOrNull {
                it.length >= 2 &&
                    !it.equals("oynat", true) &&
                    !it.equals("diziyi izle", true)
            }
    }

    private fun posterCacheKey(url: String): String =
        "shortizle:poster:v2:" + url

    private fun withPoster(item: SearchResponse, poster: String): SearchResponse =
        newTvSeriesSearchResponse(item.name, item.url, TvType.TvSeries) {
            posterUrl = poster
            posterHeaders = siteHeaders + ("Referer" to (mainUrl + "/"))
        }

    private suspend fun fillMissingPosters(
        items: List<SearchResponse>,
        maxDetailLookups: Int = 8,
        preferDetailPosters: Boolean = false,
        detailTimeoutMs: Long = 3_000L,
    ): List<SearchResponse> {
        val candidates = items
            .filter { preferDetailPosters || it.posterUrl.isNullOrBlank() }
            .take(maxDetailLookups.coerceAtLeast(0))
        if (candidates.isEmpty()) return items

        val resolved = mutableMapOf<String, String?>()

        // Resolve detail pages in small parallel batches. This is deliberately
        // bounded so a category with many missing posters cannot stall the home page.
        for (batch in candidates.chunked(8)) {
            val results = coroutineScope {
                batch.map { item ->
                    async(Dispatchers.IO) {
                        val cacheKey = posterCacheKey(item.url)
                        val cached = NeonMemoryCache.get(cacheKey)
                        val cachedPoster = cached?.takeIf {
                            it.isNotBlank() && it != "-"
                        }

                        if (cachedPoster != null) {
                            item.url to cachedPoster
                        } else if (cached == "-") {
                            item.url to null
                        } else {
                            val detail = runCatching {
                                documentFor(item.url, mainUrl + "/", detailTimeoutMs)
                            }.getOrNull()

                            val contentRoot = detail?.selectFirst("main, article") ?: detail?.body()
                            val htmlPoster = detail?.let { detailPoster(it, item.url) }
                                ?: contentRoot?.let { posterFrom(it, item.url) }

                            // If a detail page is blocked or its image is rendered
                            // only from Inertia props, inspect its JSON response too.
                            val jsonPoster = if (htmlPoster.isNullOrBlank()) {
                                runCatching {
                                    inertiaPageFor(
                                        item.url,
                                        mainUrl + "/",
                                        detailTimeoutMs
                                    )?.let { posterFromCatalogValue(it, item.url) }
                                }.getOrNull()
                            } else {
                                null
                            }
                            val poster = htmlPoster ?: jsonPoster

                            when {
                                !poster.isNullOrBlank() ->
                                    NeonMemoryCache.put(cacheKey, poster, 12 * 60 * 60 * 1000L)
                                detail != null ->
                                    NeonMemoryCache.put(cacheKey, "-", 120_000L)
                                else ->
                                    NeonMemoryCache.put(cacheKey, "-", 30_000L)
                            }

                            item.url to poster
                        }
                    }
                }.awaitAll()
            }

            results.forEach { (url, poster) -> resolved[url] = poster }
        }

        return items.map { item ->
            val poster = if (preferDetailPosters || item.posterUrl.isNullOrBlank()) {
                resolved[item.url] ?: item.posterUrl
            } else {
                item.posterUrl
            }

            if (poster.isNullOrBlank() || poster == item.posterUrl) item else withPoster(item, poster)
        }
    }

    private suspend fun completeCatalogPosters(
        items: List<SearchResponse>,
        pageUrl: String,
        existingDocument: Document? = null
    ): List<SearchResponse> {
        if (items.none { it.posterUrl.isNullOrBlank() }) return items

        // Inertia records and rendered cards are not always identical. Retry the
        // ordinary HTML once because it may contain lazy img/srcset or CSS attributes.
        val htmlCards = runCatching {
            val document = existingDocument ?: documentFor(
                pageUrl,
                timeoutMs = 4_000L,
                useSharedCacheFallback = false
            )
            document?.let { parseCards(it) }.orEmpty()
        }.getOrDefault(emptyList())

        fun posterMatchKey(raw: String): String =
            absolute(raw, mainUrl)
                ?.substringBefore('#')
                ?.substringBefore('?')
                ?.trimEnd('/')
                .orEmpty()

        val htmlPosters = htmlCards
            .mapNotNull { card ->
                card.posterUrl?.takeIf { it.isNotBlank() }
                    ?.let { posterMatchKey(card.url) to it }
            }
            .toMap()

        val merged = items.map { item ->
            if (!item.posterUrl.isNullOrBlank()) {
                item
            } else {
                val poster = htmlPosters[posterMatchKey(item.url)]
                if (poster.isNullOrBlank()) {
                    item
                } else {
                    NeonMemoryCache.put(posterCacheKey(item.url), poster, 12 * 60 * 60 * 1000L)
                    withPoster(item, poster)
                }
            }
        }

        return fillMissingPosters(
            merged,
            // Category pages can contain 60 records. Do not stop after the first
            // handful: every missing card on the current page gets a poster lookup.
            maxDetailLookups = items.size,
            detailTimeoutMs = 2_500L
        )
    }

    private fun parseCards(document: Document): List<SearchResponse> {
        val base = document.location().ifBlank { mainUrl }
        return document.select("a[href*='/icerik/']")
            .mapNotNull { anchor ->
                val url = absolute(anchor.attr("href"), base) ?: return@mapNotNull null
                val path = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
                if (!path.contains("/icerik/")) return@mapNotNull null
                val title = cardTitle(anchor) ?: return@mapNotNull null
                val poster = posterFrom(anchor, base)
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    posterUrl = poster
                    posterHeaders = siteHeaders + ("Referer" to (mainUrl + "/"))
                }
            }
            .distinctBy { it.url }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = pageUrl(request.data, page)

        val inertia = inertiaPageFor(url)
        val titleData = inertia?.optJSONObject("props")?.optJSONObject("titles")
        if (inertia != null && titleData != null) {
            val items = completeCatalogPosters(parseInertiaCards(inertia, url), url)
            return newHomePageResponse(
                request.name,
                items,
                inertiaHasNext(inertia, page)
            )
        }

        // Compatibility fallback for non-Inertia routes. This is ordinary HTTP only;
        // catalogue loading must not open a WebView or wait for a browser challenge.
        val document = documentFor(
            url,
            timeoutMs = 5_000L,
            useSharedCacheFallback = false
        ) ?: return newHomePageResponse(request.name, emptyList(), false)

        val items = completeCatalogPosters(parseCards(document), url, document)
        val lastPage = document.select("a[href*='page=']")
            .mapNotNull { anchor ->
                Regex("""[?&]page=(\d+)""")
                    .find(anchor.attr("href"))
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
            }
            .maxOrNull()
        val hasNext = if (lastPage != null) {
            lastPage > page
        } else {
            items.size >= 60 && page < 200
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    private fun matchesQuery(item: SearchResponse, query: String): Boolean {
        val normalizedQuery = normalizeText(query)
        val normalizedTitle = normalizeText(item.name)
        if (normalizedQuery.isBlank()) return false
        if (normalizedTitle.contains(normalizedQuery)) return true
        val words = normalizedQuery.split(" ").filter { it.length > 1 }
        return words.isNotEmpty() && words.all { normalizedTitle.contains(it) }
    }

    private fun encodeParams(values: Map<String, String>): String =
        values.entries.joinToString("&") { entry ->
            URLEncoder.encode(entry.key, "UTF-8") + "=" +
                URLEncoder.encode(entry.value, "UTF-8")
        }

    private fun appendQuery(url: String, query: String): String {
        if (query.isBlank()) return url
        return url + (if (url.contains("?")) "&" else "?") + query
    }

    private suspend fun searchThroughSiteForm(query: String): List<SearchResponse> {
        val collectionUrl = mainUrl + "/koleksiyonlar"
        val document = documentFor(collectionUrl) ?: return emptyList()

        for (form in document.select("form")) {
            val input = form.select("input").firstOrNull { element ->
                val placeholder = element.attr("placeholder")
                val name = element.attr("name")
                placeholder.contains("ara", true) ||
                    placeholder.contains("search", true) ||
                    name.contains("search", true) ||
                    name.equals("q", true) ||
                    name.equals("query", true)
            } ?: continue

            val inputName = input.attr("name").ifBlank { "q" }
            val values = linkedMapOf<String, String>()
            form.select("input[name]").forEach { field ->
                val type = field.attr("type").lowercase(Locale.ROOT)
                if (type !in setOf("submit", "button", "reset", "file")) {
                    values[field.attr("name")] = field.attr("value")
                }
            }
            form.select("select[name]").forEach { field ->
                val selected = field.selectFirst("option[selected]") ?: field.selectFirst("option")
                values[field.attr("name")] = selected?.attr("value").orEmpty()
            }
            values[inputName] = query
            values["page"] = "1"

            val action = absolute(form.attr("action").ifBlank { collectionUrl }, collectionUrl)
                ?: collectionUrl
            val method = form.attr("method").ifBlank { "get" }
            val resultDocument = if (method.equals("post", true)) {
                runCatching {
                    app.post(
                        action,
                        data = values,
                        headers = siteHeaders + mapOf(
                            "Referer" to collectionUrl,
                            "Origin" to mainUrl
                        ),
                        referer = collectionUrl,
                        timeout = requestTimeoutMs,
                        allowRedirects = true
                    ).document
                }.getOrNull()
            } else {
                documentFor(appendQuery(action, encodeParams(values)), collectionUrl)
            } ?: continue

            val results = parseCards(resultDocument)
            if (results.isNotEmpty()) {
                val matching = results.filter { matchesQuery(it, query) }
                if (matching.isNotEmpty()) return fillMissingPosters(matching)
            }
        }
        return emptyList()
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()

        val formResults = runCatching { searchThroughSiteForm(term) }
            .getOrDefault(emptyList())
        if (formResults.isNotEmpty()) return formResults

        val encoded = URLEncoder.encode(term, "UTF-8")
        val candidates = listOf(
            mainUrl + "/koleksiyonlar?q=" + encoded,
            mainUrl + "/koleksiyonlar?search=" + encoded,
            mainUrl + "/koleksiyonlar?query=" + encoded,
            mainUrl + "/arama?q=" + encoded,
            mainUrl + "/ara?q=" + encoded,
            mainUrl + "/search?q=" + encoded
        )

        for (candidate in candidates) {
            val document = documentFor(candidate) ?: continue
            val items = parseCards(document)
            val matching = items.filter { matchesQuery(it, term) }
            if (matching.isNotEmpty()) return fillMissingPosters(matching)
        }
        return emptyList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private data class EpisodeTarget(
        val season: Int,
        val number: Int,
        val watchUrl: String,
        val label: String
    )

    private fun episodeTarget(anchor: Element, base: String): EpisodeTarget? {
        val url = absolute(anchor.attr("href"), base) ?: return null
        val match = Regex(
            """(?i)/watch/([^/?#]+)/(\d+)/(\d+)(?:[/?#]|$)"""
        ).find(url) ?: return null
        val season = match.groupValues[2].toIntOrNull() ?: return null
        val number = match.groupValues[3].toIntOrNull() ?: return null
        if (season !in 1..100 || number !in 1..1000) return null
        val label = anchor.text().trim().ifBlank {
            "Bölüm " + number.toString().padStart(2, '0')
        }
        return EpisodeTarget(season, number, url, label)
    }

    private fun totalEpisodeCount(document: Document, detectedMax: Int): Int {
        val text = document.text()
        val headingCount = Regex("""(?i)bölümler?\s*[:：-]?\s*(\d{1,4})""")
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val groupMax = Regex("""(?<!\d)(\d{1,4})\s*[–—-]\s*(\d{1,4})(?!\d)""")
            .findAll(text)
            .mapNotNull { it.groupValues.getOrNull(2)?.toIntOrNull() }
            .maxOrNull() ?: 0
        return maxOf(headingCount, groupMax, detectedMax).coerceIn(0, 1000)
    }

    private fun makeEpisodes(
        document: Document,
        detailUrl: String,
        poster: String?
    ): List<Episode> {
        val targets = document.select("a[href*='/watch/']")
            .mapNotNull { episodeTarget(it, detailUrl) }
            .distinctBy { it.season to it.number }

        val first = targets.minByOrNull { it.number } ?: return emptyList()
        val slug = Regex("""(?i)/watch/([^/?#]+)/""")
            .find(first.watchUrl)
            ?.groupValues
            ?.getOrNull(1)
            .orEmpty()
        val season = first.season
        val detectedMax = targets.maxOfOrNull { it.number } ?: 0
        val count = totalEpisodeCount(document, detectedMax)
        if (slug.isBlank() || count <= 0) return emptyList()

        val known = targets.associateBy { it.season to it.number }
        val watchBase = mainUrl + "/watch/" + slug + "/" + season + "/"
        return (1..count).map { number ->
            val target = known[season to number]
            val watchUrl = target?.watchUrl ?: (watchBase + number)
            val cleanLabel = target?.label?.takeIf {
                it.isNotBlank() && !it.matches(Regex("""\d{1,3}"""))
            }
            val label = cleanLabel ?: ("Bölüm " + number.toString().padStart(2, '0'))

            newEpisode(watchUrl + "||" + detailUrl) {
                name = label
                this.season = season
                episode = number
                posterUrl = poster
            }
        }
    }

    private fun detailPoster(document: Document, detailUrl: String): String? {
        val candidates = buildList {
            add(document.selectFirst("meta[property=og:image]")?.attr("content"))
            add(document.selectFirst("meta[name=twitter:image]")?.attr("content"))
            add(document.selectFirst("meta[itemprop=image]")?.attr("content"))
            document.select(
                "main img, article img, picture source, img[data-poster], " +
                    "img[data-cover], img[data-thumbnail], img[data-src], img[data-lazy-src]"
            ).take(24).forEach { node ->
                add(node.attr("data-poster"))
                add(node.attr("data-poster-url"))
                add(node.attr("data-cover"))
                add(node.attr("data-thumbnail"))
                add(node.attr("data-thumb"))
                add(node.attr("data-image"))
                add(node.attr("data-image-url"))
                add(node.attr("data-original"))
                add(node.attr("data-original-src"))
                add(node.attr("data-lazy-src"))
                add(node.attr("data-src"))
                add(node.attr("src"))
                add(firstSrcsetUrl(node.attr("data-srcset")))
                add(firstSrcsetUrl(node.attr("srcset")))
                add(node.attr("content"))
                val background = Regex("""(?i)url\(['"]?([^'")]+)""")
                    .find(node.attr("style"))?.groupValues?.getOrNull(1)
                add(background)
            }
            document.select("script[type*=json], script:not([src])").take(12).forEach { script ->
                val raw = script.data().ifBlank { script.html() }
                add(posterFromMarkup(raw, detailUrl))
                add(runCatching { JSONObject(raw) }.getOrNull()
                    ?.let { posterFromCatalogItem(it, detailUrl) })
            }
        }
        return candidates.firstNotNullOfOrNull { usablePoster(it, detailUrl) }
            ?: posterFromMarkup(document.html(), detailUrl)
    }

    private fun detailPlot(document: Document): String? {
        val aboutHeading = document.select("h2, h3, h4").firstOrNull {
            it.text().contains("hakkında", true) ||
                it.text().contains("konu", true) ||
                it.text().contains("özet", true)
        }
        val nearby = aboutHeading?.nextElementSibling()?.text()?.trim()
        val candidates = listOf(
            nearby,
            document.selectFirst("[class*=synopsis], [class*=description], [class*=overview]")?.text(),
            document.selectFirst("meta[property=og:description]")?.attr("content"),
            document.selectFirst("meta[name=description]")?.attr("content")
        )
        return candidates.firstOrNull {
            !it.isNullOrBlank() && it.length > 35
        }?.trim()
    }

    private fun detailTags(document: Document): List<String> =
        document.select("a[href*='/kategori/'], a[href*='/tur/'], a[href*='/genre/']")
            .map { it.text().trim() }
            .filter {
                it.length in 2..45 &&
                    !it.equals("Diziler", true) &&
                    !it.equals("Kategoriler", true)
            }
            .distinct()
            .take(20)

    private fun detailLanguage(document: Document): String? {
        val text = document.text()
        val match = Regex(
            """(?i)(?:Dil|Ses)\s*[:：]?\s*(Türkçe altyazı|Türkçe dublaj|Altyazılı|Dublajlı)"""
        ).find(text)?.groupValues?.getOrNull(1)
        return match?.trim()
    }

    private fun detailScore(document: Document): String? {
        val raw = Regex("""(?i)(\d+(?:[.,]\d+)?)\s*/\s*5""")
            .find(document.text())?.groupValues?.getOrNull(1)
            ?.replace(',', '.')?.toDoubleOrNull()
            ?: return null
        if (raw !in 0.0..5.0) return null
        return (raw * 2.0).toString()
    }

    private suspend fun loadFromCatalogItem(
        item: JSONObject,
        detailUrl: String
    ): LoadResponse? {
        val slug = item.optString("slug").trim()
        val title = item.optString("name").trim()
        val episodeCount = item.optInt("episode_count", 0).coerceIn(0, 1000)
        if (
            slug.isBlank() || slug == "null" ||
            title.isBlank() || title == "null" ||
            episodeCount <= 0
        ) return null

        val poster = posterFromCatalogItem(item, detailUrl)
        val episodes = (1..episodeCount).map { number ->
            val watchUrl = mainUrl.trimEnd('/') + "/watch/" + slug + "/1/" + number
            newEpisode(watchUrl + "||" + detailUrl) {
                name = "Bölüm " + number.toString().padStart(2, '0')
                season = 1
                episode = number
                posterUrl = poster
            }
        }

        val tags = item.optJSONArray("genres")?.let { genres ->
            (0 until genres.length()).mapNotNull { index ->
                genres.optJSONObject(index)?.optString("name")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() && it != "null" }
            }.distinct()
        }.orEmpty()

        return newTvSeriesLoadResponse(title, detailUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            posterHeaders = siteHeaders + ("Referer" to (mainUrl + "/"))
            plot = item.optString("description").takeIf { it.isNotBlank() && it != "null" }
            this.tags = tags
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = absolute(url, mainUrl) ?: return null
        if (!pageUrl.contains("/icerik/")) return null

        val slug = runCatching { URI(pageUrl).path.orEmpty().substringAfterLast("/") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        // Metadata and episode count are already present in the cached catalogue record.
        val catalogItem = slug?.let { NeonMemoryCache.get("shortizle:title:" + it) }
            ?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
        catalogItem?.let { loadFromCatalogItem(it, pageUrl) }?.let { return it }

        val document = documentFor(pageUrl) ?: return null
        val title = sequenceOf(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ).mapNotNull { it?.trim()?.takeIf { value -> value.isNotBlank() } }
            .map {
                it.replace(Regex("""(?i)\s*(?:izle|watch)\s*[–|-].*$"""), "").trim()
            }
            .firstOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Shortizle dizi başlığı okunamadı.")

        val poster = detailPoster(document, pageUrl)
        val plot = detailPlot(document)
        val tags = (detailTags(document) + listOfNotNull(detailLanguage(document))).distinct()
        val episodes = makeEpisodes(document, pageUrl, poster)
        if (episodes.isEmpty()) {
            throw ErrorLoadingException(
                "Shortizle bölüm listesi okunamadı. Dizi sayfasındaki bölüm bağlantıları bulunamadı."
            )
        }

        val recommendations = parseCards(document)
            .filterNot { it.url.equals(pageUrl, true) }
            .distinctBy { it.url }
            .take(12)

        val response = newTvSeriesLoadResponse(
            title,
            pageUrl,
            TvType.TvSeries,
            episodes
        ) {
            posterUrl = poster
            posterHeaders = siteHeaders + ("Referer" to (mainUrl + "/"))
            this.plot = plot
            this.tags = tags
            detailScore(document)?.let { score = Score.from10(it) }
            this.recommendations = recommendations
        }
        return neonEnrichResponse(response, document, pageUrl)
    }

    private fun mediaUrlsFromText(raw: String, baseUrl: String): List<String> {
        val text = raw
            .replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u003A", ":")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("&#x2F;", "/")
            .replace("\\\"", "\"")

        val results = LinkedHashSet<String>()
        results.addAll(neonExtractMediaUrls(text))

        // Player responses can contain a relative master.m3u8 path instead of an absolute URL.
        val relativeMediaPattern = Regex(
            """(?i)(?:^|[\s"'=(])((?:/|\.{1,2}/)[^"'<>\s\x60]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^"'<>\s\x60]*)?)"""
        )
        relativeMediaPattern.findAll(text).forEach { match ->
            val normalized = neonNormalizeUrl(match.groupValues[1], baseUrl)
            if (neonIsMediaUrl(normalized)) results.add(normalized)
        }

        // Some players expose signed HLS manifests as API routes without a protocol prefix.
        val apiManifestPattern = Regex(
            """(?i)(?:https?:)?//[a-z0-9.-]+/api/v\d+/media/[^"'<>\s\x60]+?/(?:master|index|playlist)\.m3u8(?:\?[^"'<>\s\x60]+)?|(?<![:/])(?:[a-z0-9-]+\.)+[a-z]{2,}/api/v\d+/media/[^"'<>\s\x60]+?/(?:master|index|playlist)\.m3u8(?:\?[^"'<>\s\x60]+)?"""
        )
        apiManifestPattern.findAll(text).forEach { match ->
            val rawUrl = match.value.trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
            val candidate = if (rawUrl.startsWith("http", true) || rawUrl.startsWith("//")) {
                rawUrl
            } else {
                "https://$rawUrl"
            }
            val normalized = neonNormalizeUrl(candidate, baseUrl)
            if (neonIsMediaUrl(normalized)) results.add(normalized)
        }
        return results.toList()
    }

    private fun playerUrlsFromText(raw: String, baseUrl: String): List<String> {
        val text = raw
            .replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u003A", ":")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("\\\"", "\"")

        val keyPattern = Regex(
            """(?is)["']?(?:src|file|file_url|source|source_url|url|embed|embed_url|iframe|iframe_url|video|video_url|video_src|videosource|video_source|videourl|play_url|playurl|player_url|playerurl|api|api_url|endpoint|endpoint_url|hls|hls_url|playlist|playlist_url|playlisturl|master|master_url|m3u8|m3u8_url|m3u8url|stream|stream_url|streams|media|media_url|mediaurl|manifest|manifest_url|playback|playback_url|playbackurl|content_url|sourceurl)["']?\s*[:=]\s*["']([^"'<>\s]+)["']"""
        )
        val results = LinkedHashSet<String>()
        results.addAll(mediaUrlsFromText(text, baseUrl))

        // Shortizle's player API is hosted separately from the catalogue domain.
        // Catch its endpoint even when the JS does not assign it to a common "url" key.
        val providerApiPattern = Regex(
            """(?i)(?:(?:https?:)?//)?api\.mybigdramapool\.com/[^"'<>\s\x60]+"""
        )
        providerApiPattern.findAll(text).forEach { match ->
            val rawUrl = match.value.trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
            val candidate = when {
                rawUrl.startsWith("//") -> "https:$rawUrl"
                rawUrl.startsWith("api.mybigdramapool.com", true) -> "https://$rawUrl"
                else -> rawUrl
            }
            val normalized = neonNormalizeUrl(candidate, baseUrl)
            val uri = runCatching { URI(normalized) }.getOrNull() ?: return@forEach
            if (uri.host.equals("api.mybigdramapool.com", true)) results.add(normalized)
        }

        keyPattern.findAll(text).forEach { match ->
            val value = neonNormalizeUrl(match.groupValues[1], baseUrl)
                .trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
            val uri = runCatching { URI(value) }.getOrNull() ?: return@forEach
            if (uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                if (neonIsMediaUrl(value)) {
                    results.add(value)
                } else if (
                    uri.path.orEmpty().contains("/api/", true) ||
                    listOf("player", "embed", "stream", "video", "media", "watch", "play")
                        .any(uri.path.orEmpty().lowercase()::contains)
                ) results.add(value)
            }
        }
        return results.take(120)
    }

    /**
     * Preserve the browser request context for Shortizle's signed MBDP streams.
     * The generic NeonCore emitter only carries the CloudStream User-Agent and
     * Referer; the Shortizle player sends a browser User-Agent and an Origin.
     */
    private suspend fun emitShortizleMedia(
        raw: String,
        baseUrl: String,
        pageReferer: String,
        callback: (ExtractorLink) -> Unit,
        forceType: ExtractorLinkType? = null,
        sourceLabel: String? = null,
        qualityHint: String? = null,
        allowUnknownMedia: Boolean = false
    ): Boolean {
        val normalized = neonNormalizeUrl(raw, baseUrl)
            .trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
        if (!neonIsMediaUrl(normalized) && forceType == null && !allowUnknownMedia) return false

        val sourceName = name
        val hintedQuality = Regex("""(?<!\d)(2160|1440|1080|720|576|540|480|360|240)(?:p)?(?!\d)""")
            .find(qualityHint.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: 0
        val quality = hintedQuality.takeIf { it > 0 } ?: neonMediaQuality(normalized)
        val qualityName = buildList {
            add(sourceName)
            sourceLabel?.trim()?.takeIf { it.isNotBlank() }?.let { add(it.take(32)) }
            if (quality > 0) add(quality.toString() + "p")
        }.joinToString(" • ")
        val origin = runCatching {
            val uri = URI(pageReferer)
            if (uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                uri.scheme + "://" + uri.rawAuthority
            } else {
                null
            }
        }.getOrNull()

        val mediaHeaders = mutableMapOf(
            "User-Agent" to playerUserAgent,
            "Accept" to "*/*",
            "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to pageReferer
        )
        if (!origin.isNullOrBlank()) mediaHeaders["Origin"] = origin

        val link = newExtractorLink(
            source = sourceName,
            name = qualityName,
            url = normalized,
            type = forceType ?: neonMediaType(normalized)
        ) {
            this.referer = pageReferer
            this.quality = quality
            this.headers = mediaHeaders
        }
        callback(link)
        return true
    }

    private data class ShortizleWatchPage(
        val text: String,
        val cookies: Map<String, String>
    )

    private suspend fun fetchWatchPage(
        url: String,
        referer: String,
        timeoutMs: Long
    ): ShortizleWatchPage? {
        if (timeoutMs <= 0L) return null
        return runCatching {
            // The working plugin sends only its desktop browser UA and Turkish language
            // for the watch-page GET. Avoid adding a synthetic same-origin fetch context.
            val response = app.get(
                url,
                headers = playerHeaders,
                timeout = timeoutMs,
                allowRedirects = true
            )
            if (!response.isSuccessful) return@runCatching null
            val body = response.text.takeIf { it.isNotBlank() } ?: return@runCatching null
            ShortizleWatchPage(body, response.cookies)
        }.getOrNull()
    }

    private fun playerPageProps(raw: String): JSONObject? {
        parseInertiaPayload(raw)?.optJSONObject("props")?.let { return it }

        // Same extraction pattern as the supplied working plugin.
        val pageData = Regex("""(?is)<script[^>]*data-page[^>]*>(.*?)</script>""")
            .find(raw)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
        if (!pageData.isNullOrBlank()) {
            runCatching { JSONObject(pageData).optJSONObject("props") }
                .getOrNull()
                ?.let { return it }
        }

        val document = runCatching { Jsoup.parse(raw, mainUrl) }.getOrNull() ?: return null
        document.select("script[data-page]").forEach { node ->
            val candidate = node.data().ifBlank { node.html() }.trim()
            val props = runCatching { JSONObject(candidate).optJSONObject("props") }.getOrNull()
            if (props?.has("externalSources") == true) return props
        }
        return null
    }

    private val hlsHttp11Client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private suspend fun fetchHlsManifestHttp11(
        url: String,
        headers: Map<String, String>
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(url)
                .apply {
                    headers.forEach { (key, value) -> header(key, value) }
                    header("Accept", "application/vnd.apple.mpegurl, application/x-mpegURL, */*")
                }
                .get()
                .build()

            hlsHttp11Client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()?.takeIf { it.contains("#EXTM3U", ignoreCase = true) }
            }
        }.getOrNull()
    }

    private data class ShortizleHlsVariant(
        val url: String,
        val quality: Int,
        val bandwidth: Long
    )

    private fun parseShortizleHlsVariants(
        manifest: String,
        manifestUrl: String
    ): List<ShortizleHlsVariant> {
        val lines = manifest.lineSequence().map { it.trim() }.toList()
        val variants = LinkedHashMap<String, ShortizleHlsVariant>()
        var streamInfo: String? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                streamInfo = line.substringAfter(':')
                continue
            }

            val info = streamInfo ?: continue
            if (line.isBlank() || line.startsWith("#")) continue
            streamInfo = null

            val absoluteUrl = runCatching {
                URI(manifestUrl).resolve(line).toString()
            }.getOrNull()?.takeIf {
                it.startsWith("http://", true) || it.startsWith("https://", true)
            } ?: continue

            val resolution = Regex("""(?i)RESOLUTION\s*=\s*\d+\s*x\s*(\d+)""")
                .find(info)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val namedQuality = Regex("""(?i)NAME\s*=\s*["']?(\d{3,4})p?""")
                .find(info)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val quality = resolution.takeIf { it > 0 } ?: namedQuality
            val bandwidth = Regex("""(?i)BANDWIDTH\s*=\s*(\d+)""")
                .find(info)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

            variants.putIfAbsent(
                absoluteUrl,
                ShortizleHlsVariant(absoluteUrl, quality, bandwidth)
            )
        }

        return variants.values
            .sortedWith(
                compareByDescending<ShortizleHlsVariant> { it.quality }
                    .thenByDescending { it.bandwidth }
            )
            .take(8)
    }

    private suspend fun emitShortizleHlsVariants(
        mediaUrl: String,
        pageReferer: String,
        sourceLabel: String?,
        qualityHint: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = runCatching {
            val uri = URI(pageReferer)
            if (uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                uri.scheme + "://" + uri.rawAuthority
            } else null
        }.getOrNull()

        val headers = mutableMapOf(
            "User-Agent" to playerUserAgent,
            "Accept" to "application/vnd.apple.mpegurl, application/x-mpegURL, */*",
            "Accept-Language" to "tr-TR,tr;q=0.9",
            "Referer" to pageReferer
        )
        if (!origin.isNullOrBlank()) headers["Origin"] = origin

        // The reference player reads HLS manifests over HTTP/1.1 before emitting
        // quality variants. This avoids depending on the generic HTTP/2 site client.
        val manifest = fetchHlsManifestHttp11(mediaUrl, headers)
        val variants = manifest?.let { parseShortizleHlsVariants(it, mediaUrl) }.orEmpty()
        if (variants.isEmpty()) {
            return emitShortizleMedia(
                raw = mediaUrl,
                baseUrl = mediaUrl,
                pageReferer = pageReferer,
                callback = callback,
                forceType = ExtractorLinkType.M3U8,
                sourceLabel = sourceLabel,
                qualityHint = qualityHint,
                allowUnknownMedia = true
            )
        }

        var emitted = false
        variants.forEach { variant ->
            if (emitShortizleMedia(
                    raw = variant.url,
                    baseUrl = mediaUrl,
                    pageReferer = pageReferer,
                    callback = callback,
                    forceType = ExtractorLinkType.M3U8,
                    sourceLabel = sourceLabel,
                    qualityHint = variant.quality.takeIf { it > 0 }?.toString() ?: qualityHint,
                    allowUnknownMedia = true
                )
            ) emitted = true
        }
        return emitted
    }

    private suspend fun emitExternalSources(
        props: JSONObject,
        episodePage: String,
        pageCookies: Map<String, String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val externalSources = props.optJSONObject("externalSources") ?: return false
        val resolveHeaders = playerHeaders + mapOf(
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest"
        )
        var sessionCookies = pageCookies
        var emitted = false
        val keys = externalSources.keys()

        suspend fun resolveUrl(path: String, cookies: Map<String, String>): JSONObject? {
            val fullUrl = absolute(path, mainUrl) ?: return null
            return runCatching {
                val response = app.get(
                    fullUrl,
                    headers = resolveHeaders,
                    referer = episodePage,
                    cookies = cookies,
                    timeout = 7_000L,
                    allowRedirects = true
                )
                if (!response.isSuccessful) return@runCatching null
                JSONObject(response.text)
            }.getOrNull()
        }

        while (keys.hasNext()) {
            val sourceLabel = keys.next()
            if (sourceLabel.equals("fragman", ignoreCase = true)) continue

            val entries = externalSources.optJSONArray(sourceLabel) ?: continue
            for (index in 0 until entries.length()) {
                var source = entries.optJSONObject(index) ?: continue
                var streamUrl = source.optString("url").trim()
                    .takeUnless { it.isBlank() || it == "null" }
                    .orEmpty()
                var subtitlePath = source.optString("subtitle_url").trim()
                    .takeUnless { it.isBlank() || it == "null" }
                    .orEmpty()
                var resolvedJson: JSONObject? = null
                var resolvePath = source.optString("resolve_url").trim()
                    .takeUnless { it.isBlank() || it == "null" }
                    .orEmpty()

                // Resolve the signed media URL using the same cookies and XHR headers
                // as the supplied working plugin.
                if (streamUrl.isBlank() && resolvePath.isNotBlank()) {
                    resolvedJson = resolveUrl(resolvePath, sessionCookies)
                    streamUrl = resolvedJson?.optString("url")?.trim()
                        ?.takeUnless { it.isBlank() || it == "null" }
                        .orEmpty()
                    if (subtitlePath.isBlank()) {
                        subtitlePath = resolvedJson?.optString("subtitle_url")?.trim()
                            ?.takeUnless { it.isBlank() || it == "null" }
                            .orEmpty()
                    }
                }

                // A stale XSRF/session can invalidate resolve_url. Refresh the episode
                // page, its source list and cookies, then retry the new resolve_url once.
                if (streamUrl.isBlank() && resolvePath.isNotBlank()) {
                    val freshPage = fetchWatchPage(episodePage, mainUrl + "/", 7_000L)
                    if (freshPage != null && freshPage.cookies.isNotEmpty()) {
                        sessionCookies = freshPage.cookies
                        val freshProps = playerPageProps(freshPage.text)
                        val freshSource = freshProps
                            ?.optJSONObject("externalSources")
                            ?.optJSONArray(sourceLabel)
                            ?.optJSONObject(index)

                        if (freshSource != null) {
                            source = freshSource
                            val freshDirect = source.optString("url").trim()
                                .takeUnless { it.isBlank() || it == "null" }
                                .orEmpty()
                            val freshResolve = source.optString("resolve_url").trim()
                                .takeUnless { it.isBlank() || it == "null" }
                                .orEmpty()

                            subtitlePath = source.optString("subtitle_url").trim()
                                .takeUnless { it.isBlank() || it == "null" }
                                .orEmpty()

                            if (freshDirect.isNotBlank()) {
                                streamUrl = freshDirect
                            } else if (freshResolve.isNotBlank()) {
                                resolvePath = freshResolve
                                resolvedJson = resolveUrl(freshResolve, sessionCookies)
                                streamUrl = resolvedJson?.optString("url")?.trim()
                                    ?.takeUnless { it.isBlank() || it == "null" }
                                    .orEmpty()
                                if (subtitlePath.isBlank()) {
                                    subtitlePath = resolvedJson?.optString("subtitle_url")?.trim()
                                        ?.takeUnless { it.isBlank() || it == "null" }
                                        .orEmpty()
                                }
                            }
                        }
                    }
                }

                if (streamUrl.isBlank()) continue
                val mediaUrl = absolute(streamUrl, episodePage) ?: continue

                if (subtitlePath.isNotBlank()) {
                    val subtitleUrl = absolute(subtitlePath, mainUrl)
                    if (!subtitleUrl.isNullOrBlank()) {
                        runCatching {
                            subtitleCallback(newSubtitleFile("Türkçe", subtitleUrl) {
                                headers = playerHeaders + ("Referer" to (mainUrl + "/"))
                            })
                        }
                    }
                }

                val label = sourceLabel.replaceFirstChar { it.titlecase(Locale.ROOT) }
                val linkName = "$name $label"
                val declaredType = source.optString("type").trim()
                val qualityHint = source.optString("quality")
                    .takeIf { it.isNotBlank() && it != "null" }
                    ?: source.optString("label").takeIf { it.isNotBlank() && it != "null" }

                // HLS without an explicit .m3u8 URL is often a gateway/master endpoint:
                // inspect it and expose its individual variants. A real .m3u8 stays HLS;
                // non-HLS sources use CloudStream's normal VIDEO path.
                val didEmit = when {
                    declaredType.equals("hls", ignoreCase = true) &&
                        !mediaUrl.contains(".m3u8", ignoreCase = true) -> {
                        emitShortizleHlsVariants(
                            mediaUrl = mediaUrl,
                            pageReferer = mainUrl + "/",
                            sourceLabel = label,
                            qualityHint = qualityHint,
                            callback = callback
                        )
                    }

                    declaredType.equals("hls", ignoreCase = true) ||
                        mediaUrl.contains(".m3u8", ignoreCase = true) -> {
                        emitShortizleMedia(
                            raw = mediaUrl,
                            baseUrl = episodePage,
                            pageReferer = mainUrl + "/",
                            callback = callback,
                            forceType = ExtractorLinkType.M3U8,
                            sourceLabel = label,
                            qualityHint = qualityHint,
                            allowUnknownMedia = true
                        )
                    }

                    else -> {
                        emitShortizleMedia(
                            raw = mediaUrl,
                            baseUrl = episodePage,
                            pageReferer = mainUrl + "/",
                            callback = callback,
                            forceType = ExtractorLinkType.VIDEO,
                            sourceLabel = label,
                            qualityHint = qualityHint,
                            allowUnknownMedia = true
                        )
                    }
                }

                if (didEmit) emitted = true
            }
        }
        return emitted
    }

    private suspend fun fetchPlayerText(
        url: String,
        referer: String,
        timeoutMs: Long
    ): String? {
        if (timeoutMs <= 0L) return null

        val mainHost = runCatching { URI(mainUrl).host.orEmpty() }.getOrDefault("")
        val targetHost = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
        val fetchSite = when {
            targetHost.equals(mainHost, ignoreCase = true) -> "same-origin"
            targetHost.endsWith(".$mainHost", ignoreCase = true) ||
                mainHost.endsWith(".$targetHost", ignoreCase = true) -> "same-site"
            else -> "cross-site"
        }

        return runCatching {
            app.get(
                url,
                headers = siteHeaders + mapOf(
                    "Referer" to referer,
                    "Origin" to mainUrl.trimEnd('/'),
                    "Accept" to "*/*",
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    // Player API hosts are cross-site; do not send a false same-origin hint.
                    "Sec-Fetch-Site" to fetchSite
                ),
                referer = referer,
                timeout = timeoutMs,
                allowRedirects = true
            ).takeIf { it.isSuccessful }?.text?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * Resolve only with ordinary HTTP and local HTML/JSON/JavaScript parsing.
     * Signed media URLs are emitted immediately and are never cached.
     * A strict time budget prevents slow player hosts from stalling CloudStream.
     */
    private suspend fun resolveLocally(
        mediaPage: String,
        referer: String,
        seedTexts: List<Pair<String, String>>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        data class Candidate(val url: String, val referer: String, val script: Boolean)

        val queue = java.util.ArrayDeque<Candidate>()
        val queued = HashSet<String>()
        val visited = HashSet<String>()
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + 18_000L
        var fetchedPages = 0
        var fetchedScripts = 0
        var found = false

        fun enqueue(raw: String, base: String, pageReferer: String, script: Boolean = false) {
            val normalized = neonNormalizeUrl(raw, base)
                .trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
            val uri = runCatching { URI(normalized) }.getOrNull() ?: return
            if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return
            val path = uri.path.orEmpty().lowercase()
            if (listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".css", ".woff", ".woff2", ".ttf")
                    .any(path::endsWith)
            ) return
            if (normalized == mediaPage || !queued.add(normalized)) return
            if (queued.size <= 10) queue.add(Candidate(normalized, pageReferer, script))
        }

        suspend fun emitMedia(raw: String, base: String, pageReferer: String): Boolean {
            val normalized = neonNormalizeUrl(raw, base)
                .trimEnd('"', 0x27.toChar(), ')', ']', '}', ',', ';')
            if (!neonIsMediaUrl(normalized)) return false
            return emitShortizleMedia(
                raw = normalized,
                baseUrl = base,
                pageReferer = pageReferer,
                callback = callback
            )
        }

        fun inspectText(raw: String, base: String, pageReferer: String) {
            playerUrlsFromText(raw, base).forEach { candidate ->
                enqueue(candidate, base, pageReferer)
            }
            mediaUrlsFromText(raw, base).forEach { candidate ->
                enqueue(candidate, base, pageReferer)
            }

            val json = runCatching { JSONObject(raw) }.getOrNull()
            if (json != null) {
                playerUrlsFromText(json.toString(), base).forEach { candidate ->
                    enqueue(candidate, base, pageReferer)
                }
            }

            val document = runCatching { Jsoup.parse(raw, base) }.getOrNull() ?: return
            neonSubtitleUrls(document, base).forEach { (subtitleUrl, label) ->
                runCatching {
                    // Subtitle callbacks are cheap and preserve the page's request context.
                    subtitleCallback(newSubtitleFile(lang = label, url = subtitleUrl) {
                        headers = siteHeaders + ("Referer" to pageReferer)
                    })
                }
            }

            neonExtractPlayerCandidates(document, base).forEach { candidate ->
                enqueue(candidate, base, pageReferer)
            }
            document.select("script:not([src]), script[type*=json], [data-player], [data-config], [data-state]")
                .forEach { node ->
                    val block = node.data().ifBlank { node.html() }
                    playerUrlsFromText(block, base).forEach { enqueue(it, base, pageReferer) }
                    mediaUrlsFromText(block, base).forEach { enqueue(it, base, pageReferer) }
                }

            // Only inspect player-related bundles, never analytics/ads or every site script.
            document.select("script[src]")
                .map { neonNormalizeUrl(it.attr("src"), base) }
                .filter { it.endsWith(".js", true) || ".js?" in it.lowercase() }
                .filter {
                    Regex("""(?i)(player|video|stream|embed|media|watch|episode|source|app|main|index|site|bundle|chunk)""")
                        .containsMatchIn(it)
                }
                .filterNot {
                    it.contains("analytics", true) ||
                        it.contains("googletagmanager", true) ||
                        it.contains("doubleclick", true) ||
                        it.contains("/ads", true)
                }
                .distinct()
                .take(3)
                .forEach { enqueue(it, base, pageReferer, script = true) }
        }

        // Extract plain media URLs from all already available payloads before any extra request.
        for ((raw, base) in seedTexts) {
            mediaUrlsFromText(raw, base).forEach { candidate ->
                if (emitMedia(candidate, base, referer)) return true
            }
            inspectText(raw, base, referer)
        }

        val baseHost = runCatching { URI(mainUrl).host.orEmpty() }.getOrDefault("")
        while (queue.isNotEmpty() &&
            System.currentTimeMillis() < deadline &&
            fetchedPages < 5
        ) {
            val candidate = queue.removeFirst()
            if (!visited.add(candidate.url)) continue
            if (candidate.script && fetchedScripts >= 3) continue

            if (emitMedia(candidate.url, mediaPage, candidate.referer)) return true

            val uri = runCatching { URI(candidate.url) }.getOrNull() ?: continue
            val path = uri.path.orEmpty().lowercase()
            val host = uri.host.orEmpty()
            val isLikelyPlayer = candidate.script ||
                host != baseHost ||
                listOf("/api/", "player", "embed", "stream", "video", "media", "watch", "play")
                    .any(path::contains)
            if (!isLikelyPlayer) continue

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            val timeout = minOf(if (candidate.script) 3_000L else 4_000L, remaining)
            if (candidate.script) fetchedScripts++ else fetchedPages++
            val body = fetchPlayerText(candidate.url, candidate.referer, timeout) ?: continue

            mediaUrlsFromText(body, candidate.url).forEach { direct ->
                if (emitMedia(direct, candidate.url, candidate.referer)) return true
            }
            inspectText(body, candidate.url, candidate.referer)
        }

        return found
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("||", limit = 2)
        val watchUrl = parts.firstOrNull()?.trim().orEmpty()
        val referer = parts.getOrNull(1)?.trim()?.takeIf { it.startsWith("http", true) }
            ?: (mainUrl + "/")
        val mediaPage = absolute(watchUrl, referer) ?: return false

        val seeds = mutableListOf<Pair<String, String>>()

        // Use the working player's externalSources resolver before generic iframe scanning.
        val watchPage = fetchWatchPage(mediaPage, referer, 7_000L)
        val html = watchPage?.text
        if (!html.isNullOrBlank()) {
            val props = playerPageProps(html)
            if (props != null && emitExternalSources(
                    props,
                    mediaPage,
                    watchPage.cookies,
                    subtitleCallback,
                    callback
                )
            ) return true

            seeds.add(html to mediaPage)
            mediaUrlsFromText(html, mediaPage).forEach { direct ->
                if (emitShortizleMedia(direct, mediaPage, mainUrl + "/", callback)) return true
            }
        }

        // Inertia can also return the same props as a JSON response.
        val htmlHasPlayerHints = html?.let { page ->
            val document = runCatching { Jsoup.parse(page, mediaPage) }.getOrNull()
            playerPageProps(page)?.has("externalSources") == true ||
                mediaUrlsFromText(page, mediaPage).isNotEmpty() ||
                playerUrlsFromText(page, mediaPage).isNotEmpty() ||
                document?.let { neonExtractPlayerCandidates(it, mediaPage).isNotEmpty() } == true ||
                document?.select("script[src]")?.any { script ->
                    Regex("""(?i)(player|video|stream|embed|media|watch|episode|source|app|main|index|site|bundle|chunk)""")
                        .containsMatchIn(script.attr("src"))
                } == true
        } ?: false

        if (!htmlHasPlayerHints) {
            val watchPayload = inertiaPageFor(mediaPage, referer)
            if (watchPayload != null) {
                val props = watchPayload.optJSONObject("props")
                if (props != null && emitExternalSources(
                        props,
                        mediaPage,
                        watchPage?.cookies.orEmpty(),
                        subtitleCallback,
                        callback
                    )
                ) return true

                seeds.add(watchPayload.toString() to mediaPage)
                mediaUrlsFromText(watchPayload.toString(), mediaPage).forEach { direct ->
                    if (emitShortizleMedia(direct, mediaPage, mainUrl + "/", callback)) return true
                }
            }
        }

        if (seeds.isEmpty()) return false

        // Keep the original no-WebView resolver as a fallback.
        return resolveLocally(
            mediaPage = mediaPage,
            referer = referer,
            seedTexts = seeds,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }
}

