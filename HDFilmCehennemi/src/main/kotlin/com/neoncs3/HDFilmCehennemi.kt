package com.neoncs3

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.net.URI
import java.util.Locale

/**
 * HDFilmCehennemi poster and playback provider.
 * Uses regular HTTP requests and the repository's shared resolver.
 */
class HDFilmCehennemi : NeonMainAPI() {
    override var mainUrl = "https://www.hdfilmcehennemi.is"
    override var name = "HDFilmCehennemi"
    override var lang = "tr"
    override val hasMainPage = true
    // Load catalogue rows concurrently to avoid the long one-by-one startup delay.
    override var sequentialMainPage = false
    override val hasQuickSearch = false
    override val usesWebView = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36"

    private val headers: Map<String, String>
        get() = neonHeaders + mapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/"
        )

    private val posterHeaders: Map<String, String>
        get() = headers + ("Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")

    // Some detail pages are protected by a Cloudflare browser check.
    // Keep the normal HTTP path; only hand challenge pages to CloudflareKiller.
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val cloudflareInterceptor by lazy {
        object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val response = chain.proceed(chain.request())
                val body = runCatching {
                    response.peekBody(1024L * 1024L).string()
                }.getOrDefault("")
                if (body.contains("Just a moment", true)) {
                    response.close()
                    return cloudflareKiller.intercept(chain)
                }
                return response
            }
        }
    }

    // Live HDFilmCehennemi genre pages use /tur/ paths.
    private val rows = listOf(
        "Son Eklenen Filmler" to "home",
        "Aile" to "tur/aile-filmleri-izleyin-11",
        "Aksiyon" to "tur/aksiyon-filmleri-izleyin-9",
        "Animasyon" to "tur/animasyon-filmlerini-izleyin-5",
        "Belgesel" to "tur/belgesel-filmlerini-izle-2",
        "Bilim Kurgu" to "tur/bilim-kurgu-filmlerini-izleyin-9",
        "Dram" to "tur/dram-filmlerini-izle-4",
        "Gerilim" to "tur/gerilim-filmlerini-izle-5"
    )
    override val mainPage: List<MainPageData>
        get() = rows.map { MainPageData(it.first, it.second, false) }

    private data class Source(val id: String, val label: String)
    private data class EpisodeInfo(val urls: List<String>, val title: String, val season: Int?, val episode: Int?)
    private data class DecodeStep(val op: String, val a: Int = 0, val b: Int = 0)
    private data class Decoder(val parts: List<String>, val steps: List<DecodeStep>)

    private fun normalize(raw: String?, base: String = mainUrl): String {
        var url = neonNormalizeUrl(raw, base)
        if (url.isBlank()) return ""
        val siteHost = Regex("""(?i)^https?://(?:www\.)?hdfilmcehennemi\.(?!mobi\b)[a-z0-9-]+(?=/|$)""")
        if (siteHost.containsMatchIn(url)) url = siteHost.replaceFirst(url, mainUrl.trimEnd('/'))
        return url
    }

    private suspend fun text(
        url: String,
        referer: String = "$mainUrl/",
        timeout: Long = 10_000L,
        extra: Map<String, String> = emptyMap()
    ): String? = runCatching {
        app.get(
            normalize(url, referer),
            headers = headers + mapOf("Referer" to referer) + extra,
            referer = referer,
            timeout = timeout,
            allowRedirects = true,
            interceptor = cloudflareInterceptor
        ).takeIf { it.isSuccessful }?.text?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun valid(document: Document): Boolean {
        val title = document.title()
        val html = document.outerHtml()
        if (
            title.contains("Just a moment", true) ||
            title.contains("Attention Required", true) ||
            title.contains("Checking your browser", true) ||
            html.contains("_cf_chl_opt") || html.contains("challenges.cloudflare.com")
        ) return false
        return document.selectFirst("h1.section-title, h1, meta[property=og:title], article.post-info-content") != null ||
            document.select("a.poster[href], iframe[src], [data-video]").isNotEmpty()
    }

    private suspend fun document(url: String, referer: String = "$mainUrl/", timeout: Long = 10_000L): Document? {
        val page = normalize(url, referer)
        // Detail pages get one bounded direct request. Avoid the Cloudflare
        // interceptor retry path here: it can stall for a long time then make
        // CloudStream show "Yeniden bağlanın".
        val html = fastText(page, referer, timeout.coerceAtMost(7_000L)) ?: return null
        return Jsoup.parse(html, page).takeIf { valid(it) }
    }

    private fun posterCandidate(raw: String?, base: String): String? {
        val value = raw.orEmpty().trim().replace("\\/", "/").replace("&amp;", "&")
        if (
            value.isBlank() || value.startsWith("data:", true) ||
            value.startsWith("blob:", true) || value.startsWith("javascript:", true) ||
            value.contains("placeholder", true) || value.contains("transparent", true) ||
            value.contains("pixel.", true) || value.contains("/blank", true) || value.contains("spacer", true)
        ) return null
        return normalize(value, base).takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun image(image: Element, base: String): String? {
        val background = Regex("""(?i)url\(['"]?([^'")]+)""")
            .find(image.attr("style"))?.groupValues?.getOrNull(1).orEmpty()
        val values = listOf(
            image.attr("data-src"), image.attr("data-lazy-src"), image.attr("data-lazyload"),
            image.attr("data-original"), image.attr("data-original-src"), image.attr("data-lazy"),
            image.attr("data-image"), image.attr("data-poster"), image.attr("data-bg"),
            image.attr("data-background"), image.attr("src"),
            image.attr("data-srcset").substringBefore(",").substringBefore(" ").trim(),
            image.attr("srcset").substringBefore(",").substringBefore(" ").trim(),
            background
        )
        return values.firstNotNullOfOrNull { posterCandidate(it, base) }
    }

    private fun detailPoster(doc: Document, base: String): String? {
        doc.select("aside.post-info-poster img").lastOrNull()?.let { image(it, base) }?.let { return it }
        doc.selectFirst("div.poster img, div.poster-wrapper img, figure.poster img, figure img")
            ?.let { image(it, base) }?.let { return it }
        doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { posterCandidate(it, base) }?.let { return it }
        doc.selectFirst("meta[name=twitter:image]")?.attr("content")
            ?.let { posterCandidate(it, base) }?.let { return it }
        return doc.selectFirst("img.lazyload")?.let { image(it, base) } ?: neonPoster(doc, base)
    }

    private fun ancestorCards(anchor: Element): List<Element> {
        val result = ArrayList<Element>()
        var current: Element? = anchor
        repeat(5) {
            val node = current ?: return@repeat
            result.add(node)
            current = node.parent()
        }
        return result
    }

    private fun slugTitle(url: String): String {
        val slug = runCatching { URI(url).path.orEmpty().trim('/').substringAfterLast('/') }.getOrDefault("")
        return slug.replace(Regex("[-_]+"), " ")
            .replace(Regex("\\b(19|20)\\d{2}\\b"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun cardTitle(anchor: Element, containers: List<Element>, url: String): String {
        val image = containers.asSequence().mapNotNull { it.selectFirst("img") }.firstOrNull()
        val selectors = "h1, h2, h3, h4, .title, .film-title, .movie-title, .entry-title, .post-title, .card-title, .name, [class*=title]"
        val candidates = ArrayList<String>()
        candidates.add(anchor.attr("title"))
        candidates.add(anchor.attr("aria-label"))
        candidates.add(image?.attr("alt").orEmpty())
        candidates.add(image?.attr("title").orEmpty())
        candidates.add(anchor.text())
        containers.forEach { node ->
            candidates.add(node.selectFirst(selectors)?.text().orEmpty())
        }
        return candidates.asSequence()
            .map { it.replace(Regex("\\s+"), " ").removeSuffix(" izle").trim() }
            .firstOrNull { it.isNotBlank() }
            ?: slugTitle(url)
    }

    private fun contentLink(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        if (host != "www.hdfilmcehennemi.is" && host != "hdfilmcehennemi.is") return false
        val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return false
        val blocked = setOf(
            "tur", "category", "categories", "tag", "etiket", "page", "search",
            "load", "wp-content", "wp-json", "author", "iletisim", "yardim",
            "film-istekleri-yapiniz-8", "hd-film-izle-3"
        )
        return segments.first().lowercase(Locale.ROOT) !in blocked
    }

    private fun response(title: String, url: String, poster: String?): SearchResponse {
        val isSeries = url.contains("/dizi/", true) || url.contains("/series/", true) || url.contains("/tv/", true)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = poster
                posterHeaders = this@HDFilmCehennemi.posterHeaders
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = poster
                posterHeaders = this@HDFilmCehennemi.posterHeaders
            }
        }
    }

    private fun cards(doc: Document): List<SearchResponse> {
        val base = doc.location().ifBlank { mainUrl }
        val results = LinkedHashMap<String, SearchResponse>()

        // The current site layout does not consistently put poster/title
        // classes on the clickable anchor. Walk up the card wrapper and use
        // its title and lazy-loaded poster instead.
        doc.select("a[href]").forEach { anchor ->
            val url = normalize(anchor.attr("href"), base)
            if (url.isBlank() || !contentLink(url) || results.containsKey(url)) return@forEach

            val containers = ancestorCards(anchor)
            val title = cardTitle(anchor, containers, url)
            if (title.isBlank()) return@forEach

            val posterSelectors =
                "img, picture img, [data-src], [data-lazy-src], [data-lazyload], [data-original], [data-poster], [data-bg], [data-background], [style*=background]"
            val posterNode = containers.asSequence()
                .mapNotNull { it.selectFirst(posterSelectors) }
                .firstOrNull { image(it, base) != null }
            val poster = posterNode?.let { image(it, base) }
                ?: containers.asSequence()
                    .mapNotNull { node ->
                        posterCandidate(node.attr("data-poster"), base)
                            ?: posterCandidate(node.attr("data-image"), base)
                    }.firstOrNull()
            results[url] = response(title, url, poster)
        }
        return results.values.toList()
    }

    private fun htmlPayload(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val html = runCatching { JSONObject(raw).optString("html") }.getOrNull()
        return html?.takeIf { it.isNotBlank() && it != "null" } ?: raw
    }

    // Fast catalogue request: do not run the Cloudflare retry interceptor here.
    // The retry can perform a second network exchange and made multi-row homepages stall.
    private suspend fun fastText(
        url: String,
        referer: String = "$mainUrl/",
        timeout: Long = 6_000L,
        extra: Map<String, String> = emptyMap()
    ): String? = runCatching {
        app.get(
            normalize(url, referer),
            headers = headers + mapOf("Referer" to referer) + extra,
            referer = referer,
            timeout = timeout,
            allowRedirects = true
        ).takeIf { it.isSuccessful }?.text?.takeIf { it.isNotBlank() }
    }.getOrNull()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.removePrefix("$mainUrl/").trim('/')

        // Only the "home" row uses the legacy JSON fragment endpoint.
        // Current genre pages are regular HTML pages under /tur/... .
        val isHome = path == "home"
        val endpoint = if (isHome) {
            "$mainUrl/load/page/$page/home/"
        } else {
            "$mainUrl/$path/"
        }

        val raw = fastText(
            endpoint, "$mainUrl/", 6_000L,
            if (isHome) {
                mapOf("X-Requested-With" to "fetch", "Accept" to "application/json, */*")
            } else {
                mapOf("Accept" to "text/html,application/xhtml+xml,*/*")
            }
        )

        val payload = if (isHome) htmlPayload(raw) else raw.orEmpty()
        val base = if (isHome && payload != raw) mainUrl else endpoint
        val items = if (payload.isBlank()) emptyList() else cards(Jsoup.parse(payload, base))

        // Do not advertise more pages unless pagination is explicitly handled;
        // prevents CloudStream from issuing extra slow empty requests.
        return newHomePageResponse(request.name, items, false)
    }

    private fun fold(value: String): String = value.lowercase(Locale.ROOT)
        .replace('ü', 'u').replace('ö', 'o').replace('ç', 'c')
        .replace('ş', 's').replace('ğ', 'g').replace('ı', 'i')
        .replace(Regex("[^a-z0-9]+"), " ").trim()

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val result = text(
            "$mainUrl/search/?q=" + URLEncoder.encode(term, "UTF-8"),
            "$mainUrl/", 8_000L,
            mapOf("X-Requested-With" to "fetch", "Accept" to "application/json")
        )
        if (!result.isNullOrBlank()) {
            val rows = runCatching { JSONObject(result).optJSONArray("results") }.getOrNull()
            if (rows != null) {
                val found = ArrayList<SearchResponse>()
                for (i in 0 until rows.length()) {
                    val fragment = Jsoup.parseBodyFragment(rows.optString(i), mainUrl)
                    val anchor = fragment.selectFirst("a.search-result[href]") ?: continue
                    val url = normalize(anchor.attr("href"))
                    val title = fragment.selectFirst(".search-result-content .title, h4.title")
                        ?.text()?.trim()?.takeIf { it.isNotBlank() } ?: cardTitle(anchor, ancestorCards(anchor), url)
                    if (url.isBlank() || title.isBlank()) continue
                    val img = fragment.selectFirst("img")
                    val poster = img?.let { image(it, mainUrl) }
                        ?: img?.attr("src")?.replace("/thumb/", "/list/")?.let { posterCandidate(it, mainUrl) }
                    val isSeries = fragment.select(".meta span, span.type").any { it.text().trim().equals("Dizi", true) }
                    found.add(if (isSeries) {
                        newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                            posterUrl = poster
                            posterHeaders = this@HDFilmCehennemi.posterHeaders
                        }
                    } else {
                        newMovieSearchResponse(title, url, TvType.Movie) {
                            posterUrl = poster
                            posterHeaders = this@HDFilmCehennemi.posterHeaders
                        }
                    })
                }
                if (found.isNotEmpty()) return found.distinctBy { it.url }
            }
        }
        val home = text(
            "$mainUrl/load/page/1/home/", "$mainUrl/", 7_000L,
            mapOf("X-Requested-With" to "fetch", "Accept" to "application/json")
        ) ?: return emptyList()
        val key = fold(term)
        return cards(Jsoup.parse(htmlPayload(home), mainUrl)).filter {
            fold(it.name).contains(key) || fold(it.url).contains(key)
        }
    }

    private fun episodes(doc: Document, base: String): List<EpisodeInfo> {
        val grouped = LinkedHashMap<Pair<Int, Int>, MutableList<Pair<String, String>>>()
        val extra = ArrayList<EpisodeInfo>()
        val seen = HashSet<String>()
        doc.select("div.seasons-tab-content a[href], a[href*='/sezon-'][href*='/bolum-']").forEach { a ->
            val url = normalize(a.attr("href"), base)
            if (url.isBlank() || !seen.add(url)) return@forEach
            val label = a.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: a.text().trim()
            val season = Regex("""(?i)/sezon-(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(?i)(\d+)-sezon""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(?i)(\d+)\.\s*Sezon""").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val episode = Regex("""(?i)/bolum-(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(?i)(\d+)-bolum""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""(?i)(\d+)\.\s*B[öo]l[üu]m""").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (episode == null && !url.contains("/bolum-", true)) return@forEach
            val seasonNumber = season ?: if (episode != null) 1 else null
            if (seasonNumber != null && episode != null) {
                grouped.getOrPut(seasonNumber to episode) { ArrayList() }.add(url to label)
            } else {
                extra.add(EpisodeInfo(listOf(url), label.ifBlank { "Bölüm" }, seasonNumber, episode))
            }
        }
        val combined = grouped.map { (key, values) ->
            EpisodeInfo(values.map { it.first }.distinct(), values.first().second, key.first, key.second)
        }
        return (combined + extra).sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    }

    override suspend fun load(url: String): LoadResponse? {
        val page = normalize(url)
        val doc = document(page, "$mainUrl/", 12_000L)
            ?: throw ErrorLoadingException("$name içerik sayfası yüklenemedi.")
        val h1 = doc.selectFirst("h1.section-title, h1")
        val title = (
            h1?.ownText()?.trim()?.removeSuffix(" izle")?.trim()
                ?.ifBlank { h1.text().trim().removeSuffix(" izle").trim() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?: doc.title()
            ).removeSuffix(" izle").trim()
        if (title.isBlank()) throw ErrorLoadingException("$name başlığı bulunamadı.")
        val poster = detailPoster(doc, page)
        val backdrop = doc.selectFirst("img[src*='/images/list/cover/'], img[data-src*='/images/list/cover/']")
            ?.let { image(it, page) }
        val plot = neonPlot(doc)
        val tags = doc.select("a[href*='/kategori/'], a[href*='/category/']")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        val year = h1?.selectFirst("small")?.text()?.trim('(', ')')?.trim()?.toIntOrNull()
            ?: Regex("""\((\d{4})\)""").find(h1?.text().orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: neonExtractYear(doc.text())
        val score = doc.selectFirst("span.imdb, div.rating, [class*=imdb]")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }?.let { Score.from10(it) }
        val duration = doc.selectFirst("span.sure, div.duration")?.text()?.filter { it.isDigit() }?.toIntOrNull()
        val episodeData = episodes(doc, page)

        val loaded: LoadResponse = if (episodeData.isEmpty()) {
            newMovieLoadResponse(title, page, TvType.Movie, page) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                posterHeaders = this@HDFilmCehennemi.posterHeaders
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = duration
            }
        } else {
            val episodeList = episodeData.map { item ->
                newEpisode(item.urls.joinToString(";;")) {
                    name = item.title
                    season = item.season
                    episode = item.episode
                    posterUrl = poster
                }
            }
            newTvSeriesLoadResponse(title, page, TvType.TvSeries, episodeList) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                posterHeaders = this@HDFilmCehennemi.posterHeaders
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
            }
        }
        return neonEnrichResponse(loaded, doc, page)
    }

    private val hiddenCss = Regex(
        """(?i)display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(?:\.0+)?(?:\s*[;!}]|$)|left\s*:\s*-\d{3,}"""
    )

    private fun hiddenClasses(doc: Document): Set<String> {
        val result = HashSet<String>()
        val rule = Regex("""\.([A-Za-z0-9_-]+)\s*\{([^}]+)\}""")
        doc.select("style").forEach { style ->
            rule.findAll(style.data()).forEach {
                if (hiddenCss.containsMatchIn(it.groupValues[2])) result.add(it.groupValues[1])
            }
        }
        return result
    }

    private fun hidden(element: Element, classes: Set<String>): Boolean =
        element.hasAttr("inert") || element.hasAttr("hidden") ||
            element.attr("aria-hidden").equals("true", true) ||
            element.attr("tabindex").trim() == "-1" ||
            element.classNames().any { it in classes } ||
            hiddenCss.containsMatchIn(element.attr("style"))

    private fun sourceLabel(langRaw: String, textRaw: String): String {
        val language = langRaw.trim().lowercase(Locale.ROOT)
        val text = textRaw.replace("(HDrip Xbet)", "", true).replace(Regex("""\s+"""), " ").trim()
        val folded = fold("$language $text")
        val dubbed = folded.contains("dublaj") || language == "tr"
        val subbed = folded.contains("altyazi") || folded.contains("sub") || language == "en"
        val languageName = when {
            dubbed && subbed -> "Dublaj & Altyazılı"
            dubbed -> "Türkçe Dublaj"
            subbed -> "Türkçe Altyazılı"
            else -> ""
        }
        val player = text.replace(
            Regex("""(?i)\b(?:türkçe|turkce)?\s*(?:dublaj|altyazılı|altyazili|altyazı|altyazi)\b"""), " "
        ).replace(Regex("""[•|/–—-]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        return when {
            languageName.isNotBlank() && player.isNotBlank() -> "$languageName ($player)"
            languageName.isNotBlank() -> languageName
            player.isNotBlank() -> player
            else -> "Otomatik"
        }
    }

    private fun sources(doc: Document): List<Source> {
        val result = LinkedHashMap<String, Source>()
        doc.select("div.alternative-links[data-lang], div.alternative-links").forEach { group ->
            val groupLang = group.attr("data-lang").trim()
            group.select("button.alternative-link[data-video], [data-video]").forEach { button ->
                val id = button.attr("data-video").trim()
                if (id.isBlank() || result.containsKey(id)) return@forEach
                val language = button.attr("data-lang").trim().ifBlank { groupLang }
                val label = button.text().trim().ifBlank { button.attr("title").trim() }
                result[id] = Source(id, sourceLabel(language, label))
            }
        }
        if (result.isEmpty()) {
            doc.select("button.alternative-link[data-video], button[data-video], a[data-video], [data-video]").forEach { button ->
                val id = button.attr("data-video").trim()
                if (id.isBlank() || result.containsKey(id)) return@forEach
                val language = button.attr("data-lang").trim().ifBlank {
                    button.parents().firstOrNull { it.hasAttr("data-lang") }?.attr("data-lang").orEmpty()
                }
                val label = button.text().trim().ifBlank { button.attr("title").trim() }
                result[id] = Source(id, sourceLabel(language, label))
            }
        }
        return result.values.toList()
    }

    private fun iframes(doc: Document, base: String): List<String> =
        doc.select("iframe[src], iframe[data-src], iframe[data-url], iframe[data-vsrc], iframe[data-video-src]")
            .mapNotNull { frame ->
                val raw = frame.attr("data-src").ifBlank { frame.attr("data-vsrc") }
                    .ifBlank { frame.attr("data-video-src") }.ifBlank { frame.attr("data-url") }
                    .ifBlank { frame.attr("src") }
                normalize(raw, base).takeIf { it.isNotBlank() }
            }.distinct()

    private fun playerUrlsFromApi(apiHtml: String, apiUrl: String): List<String> {
        val result = LinkedHashSet<String>()
        val cleaned = apiHtml.replace("\\/", "/").replace("\\u002F", "/")
            .replace("\\u003A", ":").replace("&amp;", "&")
        val doc = Jsoup.parse(cleaned, apiUrl)

        doc.select("iframe[data-src], iframe[src], iframe[data-url]").forEach { frame ->
            val raw = frame.attr("data-src").ifBlank { frame.attr("data-url") }.ifBlank { frame.attr("src") }
            normalize(raw, apiUrl).takeIf { it.isNotBlank() }?.let(result::add)
        }
        listOf("data-src", "data-player", "data-embed", "data-url", "data-vsrc").forEach { attr ->
            doc.select("[$attr]").forEach { node ->
                normalize(node.attr(attr), apiUrl).takeIf { it.isNotBlank() }?.let(result::add)
            }
        }

        // The /video/{id}/ API commonly returns rapidrame_id instead of an iframe.
        Regex("""rapidrame_id\s*=\s*["']?([^&"'\s}]+)""", RegexOption.IGNORE_CASE)
            .findAll(cleaned).forEach { match ->
                val id = match.groupValues[1].trim()
                if (id.isNotBlank()) {
                    result.add("$mainUrl/rplayer/$id/")
                    result.add("$mainUrl/playerr/$id")
                }
            }
        Regex("""/(?:rplayer|playerr)/([^/?#"'\s]+)""", RegexOption.IGNORE_CASE)
            .findAll(cleaned).forEach { match ->
                val id = match.groupValues[1]
                result.add("$mainUrl/rplayer/$id/")
                result.add("$mainUrl/playerr/$id")
            }

        return result.map { normalize(it, apiUrl) }.filter { it.isNotBlank() }.distinct()
    }

    private suspend fun videoIframe(id: String, page: String): List<String> {
        val value = id.trim()
        if (value.isBlank()) return emptyList()
        if (value.startsWith("http://", true) || value.startsWith("https://", true) || value.startsWith("//")) {
            return listOf(normalize(value, page))
        }
        val endpoint = "$mainUrl/video/$value/"
        val body = text(
            endpoint, page, 10_000L,
            mapOf("X-Requested-With" to "fetch", "Accept" to "*/*", "Content-Type" to "application/json")
        ) ?: return emptyList()

        val html = htmlPayload(body).replace("\\/", "/").replace("\\u002F", "/")
            .replace("\\u003A", ":")
        val candidates = LinkedHashSet<String>()
        playerUrlsFromApi(html, endpoint).forEach(candidates::add)
        extractMedia(html, endpoint).forEach(candidates::add)
        decodedUrls(html).forEach { normalize(it, endpoint).takeIf { u -> u.isNotBlank() }?.let(candidates::add) }
        return candidates.toList()
    }

    private fun isMedia(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return (lower.startsWith("https://") || lower.startsWith("http://")) &&
            listOf(".m3u8", ".mpd", ".mp4", ".m4v", ".webm", "/hls/", "/txt/master.txt")
                .any { lower.contains(it) }
    }

    private fun extractMedia(raw: String, base: String): List<String> {
        val clean = raw.replace("\\/", "/").replace("\\u002F", "/")
            .replace("\\u003A", ":").replace("\\u0026", "&")
            .replace("&#x2F;", "/").replace("&amp;", "&").replace("\\\"", "\"")
        val result = LinkedHashSet<String>()
        val absolute = Regex(
            """(?i)(?:https?:)?//[^"'<>\s]+?(?:\.m3u8|\.mpd|\.mp4|\.m4v|\.webm|/hls/[^"'<>\s]+|/txt/master\.txt)(?:\?[^"'<>\s]*)?"""
        )
        absolute.findAll(clean).forEach {
            val url = normalize(it.value.trimEnd('"', '\'', ')', ']', '}', ',', ';'), base)
            if (isMedia(url)) result.add(url)
        }
        val relative = Regex(
            """(?i)(?:^|[\s"'=(])((?:/|\.{1,2}/)[^"'<>\s]+?\.(?:m3u8|mpd|mp4|m4v|webm)(?:\?[^"'<>\s]*)?)"""
        )
        relative.findAll(clean).forEach {
            val url = normalize(it.groupValues[1], base)
            if (isMedia(url)) result.add(url)
        }
        return result.toList()
    }

    private fun base64(value: String): String? = runCatching {
        val compact = value.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/')
        val unpadded = compact.trimEnd('=')
        if (unpadded.length % 4 == 1) return null
        val padded = unpadded + "=".repeat((4 - unpadded.length % 4) % 4)
        String(Base64.decode(padded, Base64.DEFAULT), Charsets.ISO_8859_1)
    }.getOrNull()

    private fun rot13(value: String): String = value.map { c ->
        when (c) {
            in 'a'..'z' -> (((c.code - 97 + 13) % 26) + 97).toChar()
            in 'A'..'Z' -> (((c.code - 65 + 13) % 26) + 65).toChar()
            else -> c
        }
    }.joinToString("")

    private fun unmix(value: String): String = buildString(value.length) {
        value.forEachIndexed { i, c -> append(((c.code - (399756995L % (i + 5)) + 256) % 256).toChar()) }
    }

    private data class PositionedStep(val position: Int, val step: DecodeStep)

    private fun findBalancedEnd(
        source: String,
        start: Int,
        open: Char = '{',
        close: Char = '}'
    ): Int {
        var depth = 0
        var quote: Char? = null
        var escaped = false

        for (i in start until source.length) {
            val ch = source[i]
            if (quote != null) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == quote) quote = null
                continue
            }
            if (ch == '"' || ch == '\'' || ch == '`') {
                quote = ch
                continue
            }
            when (ch) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun extractQuotedParts(arrayText: String): List<String> {
        val pattern = Regex("""(?s)"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)'""")
        return pattern.findAll(arrayText).map { match ->
            (match.groupValues[1].takeIf { it.isNotEmpty() } ?: match.groupValues[2])
                .replace("\\/", "/")
                .replace("\\\"", "\"")
                .replace("\\'", "'")
                .replace("\\\\", "\\")
        }.toList()
    }

    private fun parseDecodeSteps(body: String): List<DecodeStep> {
        val found = ArrayList<PositionedStep>()

        Regex("""(?:=|\b)return?\s*atob\s*\(|=\s*(?:window\.)?atob\s*\(""")
            .findAll(body).forEach { found.add(PositionedStep(it.range.first, DecodeStep("base64"))) }

        Regex("""\.split\(\s*(?:''|"")\s*\)\s*\.reverse\(\)\s*\.join\(\s*(?:''|"")\s*\)""")
            .findAll(body).forEach { found.add(PositionedStep(it.range.first, DecodeStep("reverse"))) }

        Regex("""\(\s*o\s*-\s*base\s*\+\s*(-?\d+)\s*\)\s*%\s*26""")
            .findAll(body).forEach {
                found.add(PositionedStep(it.range.first, DecodeStep("rot", it.groupValues[1].toInt())))
            }

        Regex("""charCode\s*=\s*\(\(charCode\s*-\s*\(\s*(-?\d+)\s*%\s*\(\s*i\s*\+\s*(\d+)\s*\)\s*\)\s*%\s*256""")
            .findAll(body).forEach {
                found.add(PositionedStep(
                    it.range.first,
                    DecodeStep("unmix", it.groupValues[1].toInt(), it.groupValues[2].toInt())
                ))
            }

        Regex("""(?:var|let|const)\s+acc\s*=\s*(\d+)[\s\S]{0,320}?acc\s*=\s*\(\s*acc\s*\+\s*(\d+)\s*\)\s*%\s*256""")
            .findAll(body).forEach {
                found.add(PositionedStep(
                    it.range.first,
                    DecodeStep("xor", it.groupValues[1].toInt(), it.groupValues[2].toInt())
                ))
            }

        return found.sortedBy { it.position }.map { it.step }
            .fold(ArrayList<DecodeStep>()) { acc, step ->
                if (acc.lastOrNull() != step) acc.add(step)
                acc
            }
    }

    private fun parseDecoders(html: String): List<Decoder> {
        val source = html.replace("\\/", "/").replace("\\u002F", "/")
            .replace("\\\"", "\"")
        val functionRegex = Regex(
            """function\s+(dc_[A-Za-z0-9_$]+)\s*\(\s*[A-Za-z0-9_$]+\s*\)\s*\{""",
            RegexOption.IGNORE_CASE
        )
        val output = ArrayList<Decoder>()

        functionRegex.findAll(source).forEach { fn ->
            val openBrace = source.indexOf('{', fn.range.last)
            if (openBrace < 0) return@forEach
            val closeBrace = findBalancedEnd(source, openBrace)
            if (closeBrace <= openBrace) return@forEach

            val name = fn.groupValues[1]
            val body = source.substring(openBrace + 1, closeBrace)
            val call = Regex(Regex.escape(name) + """\s*\(\s*\[""")
                .find(source) ?: return@forEach
            val arrayOpen = source.indexOf('[', call.range.last)
            if (arrayOpen < 0) return@forEach
            val arrayClose = findBalancedEnd(source, arrayOpen, '[', ']')
            if (arrayClose <= arrayOpen) return@forEach

            val parts = extractQuotedParts(source.substring(arrayOpen + 1, arrayClose))
            val steps = parseDecodeSteps(body)
            if (parts.isNotEmpty() && steps.isNotEmpty()) {
                output.add(Decoder(parts, steps))
            }
        }
        return output.distinctBy { it.parts.joinToString("|") + it.steps.joinToString("|") }
    }

    private fun applyDecoder(decoder: Decoder): String? {
        var data = decoder.parts.joinToString("")
        decoder.steps.forEach { step ->
            data = when (step.op) {
                "base64" -> base64(data) ?: return null
                "reverse" -> data.reversed()
                "rot" -> data.map { c ->
                    if (c in 'a'..'z') (((c.code - 97 + step.a) % 26 + 26) % 26 + 97).toChar()
                    else if (c in 'A'..'Z') (((c.code - 65 + step.a) % 26 + 26) % 26 + 65).toChar()
                    else c
                }.joinToString("")
                "unmix" -> buildString(data.length) {
                    data.forEachIndexed { i, c ->
                        val div = (i + step.b).coerceAtLeast(1)
                        append((((c.code - (step.a % div)) % 256 + 256) % 256).toChar())
                    }
                }
                "xor" -> {
                    var accumulator = step.a
                    buildString(data.length) {
                        data.forEach { c ->
                            val byte = c.code and 255
                            accumulator = (accumulator + step.b) % 256
                            append((byte xor accumulator).toChar())
                            accumulator = (accumulator + byte) % 256
                        }
                    }
                }
                else -> data
            }
        }
        return data
    }

    private fun decodedUrls(html: String): List<String> {
        val result = LinkedHashSet<String>()
        parseDecoders(html).forEach { decoder ->
            val decoded = applyDecoder(decoder)?.trim().orEmpty()
            if (isMedia(decoded)) result.add(decoded)
        }

        // Older pages use three fixed ROT13/base64/reverse variants.
        val call = Regex("""dc_[A-Za-z0-9_$]+\s*\(\s*\[([^\]]+)\]\s*\)""")
        call.findAll(html).forEach { match ->
            val parts = Regex("\"((?:\\\\.|[^\"\\\\])*)\"").findAll(match.groupValues[1])
                .map { it.groupValues[1].replace("\\/", "/") }.toList()
            if (parts.isEmpty()) return@forEach
            val joined = parts.joinToString("")
            val reverse = joined.reversed()
            listOfNotNull(
                base64(joined)?.let { unmix(rot13(it.reversed())) },
                base64(rot13(reverse))?.let(::unmix),
                base64(reverse)?.let { unmix(rot13(it)) }
            ).filter { isMedia(it.trim()) }.forEach { result.add(it.trim()) }
        }
        return result.toList()
    }

    private fun subtitles(html: String, baseUrl: String): List<Pair<String, String>> {
        val result = LinkedHashMap<String, String>()
        val doc = Jsoup.parse(html, baseUrl)
        neonSubtitleUrls(doc, baseUrl).forEach { result[it.first] = it.second }

        val block = Regex(
            """(?is)tracks\s*:\s*(\[[\s\S]*?\])\s*(?:,\s*(?:captions|image|type|sources|qualityLabels)|[}])"""
        ).find(html)?.groupValues?.getOrNull(1)
        val trackArray = block?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (trackArray != null) {
            for (i in 0 until trackArray.length()) {
                val track = trackArray.optJSONObject(i) ?: continue
                val kind = track.optString("kind").lowercase(Locale.ROOT)
                if (kind.isNotBlank() && kind !in setOf("captions", "subtitles")) continue
                val file = track.optString("file").trim()
                if (file.isBlank() || file == "null") continue
                val url = normalize(file, baseUrl)
                val label = track.optString("label").ifBlank { track.optString("language") }
                val lang = when {
                    label.contains("turk", true) || label.equals("tr", true) -> "Türkçe"
                    label.contains("english", true) || label.equals("en", true) -> "İngilizce"
                    label.contains("forced", true) -> "Türkçe (Forced)"
                    else -> label.ifBlank { "Altyazı" }
                }
                result[url] = lang
            }
        }
        return result.map { it.key to it.value }
    }

    private suspend fun emit(
        raw: String,
        referer: String,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = normalize(raw, referer)
        if (!isMedia(url)) return false
        val type = if (
            url.contains(".m3u8", true) || url.contains("/hls/", true) ||
            url.contains("/txt/master.txt", true)
        ) ExtractorLinkType.M3U8 else neonMediaType(url)
        val quality = neonMediaQuality(url)
        val qualityText = when (quality) {
            2160 -> "4K"; 1440 -> "1440p"; 1080 -> "1080p"; 720 -> "720p"
            576 -> "576p"; 540 -> "540p"; 480 -> "480p"; 360 -> "360p"; 240 -> "240p"
            else -> ""
        }
        val label = listOf(sourceLabel, qualityText).filter { it.isNotBlank() }.joinToString(" • ")
        callback(newExtractorLink(
            source = name,
            name = label.ifBlank { name },
            url = url,
            type = type
        ) {
            this.referer = referer
            this.quality = quality
            val origin = runCatching {
                val uri = URI(referer)
                "${uri.scheme}://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}"
            }.getOrNull()
            this.headers = this@HDFilmCehennemi.headers + mapOf("Referer" to referer, "Accept" to "*/*") +
                (origin?.let { mapOf("Origin" to it) } ?: emptyMap())
        })
        return true
    }

    private suspend fun resolveEmbed(
        url: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = text(
            url, referer, 10_000L,
            mapOf("Sec-Fetch-Dest" to "iframe", "Sec-Fetch-Mode" to "navigate")
        )
        if (!html.isNullOrBlank()) {
            subtitles(html, url).forEach { track ->
                runCatching { neonEmitSubtitle(track.first, track.second, url, subtitleCallback) }
            }
            val candidates = LinkedHashSet<String>()
            extractMedia(html, url).forEach { candidates.add(it) }
            decodedUrls(html).forEach { candidates.add(normalize(it, url)) }
            val playerDoc = Jsoup.parse(html, url)
            playerDoc.select("video[src], video source[src], source[src], video[data-src]").forEach { node ->
                val direct = normalize(node.attr("src").ifBlank { node.attr("data-src") }, url)
                if (isMedia(direct)) candidates.add(direct)
            }
            var emitted = false
            candidates.forEach {
                if (emit(it, url, "$name • $label", callback)) emitted = true
            }
            if (emitted) return true

            // Some player versions keep the changing decoder in a separately loaded script.
            val scriptUrls = Jsoup.parse(html, url).select("script[src]")
                .mapNotNull { normalize(it.attr("src"), url).takeIf { u -> u.isNotBlank() } }
                .distinct().take(10)
            for (scriptUrl in scriptUrls) {
                val script = text(scriptUrl, url, 10_000L, mapOf("Accept" to "*/*")).orEmpty()
                if (script.isBlank()) continue
                val scriptCandidates = LinkedHashSet<String>()
                extractMedia(script, scriptUrl).forEach(scriptCandidates::add)
                decodedUrls(script).forEach {
                    normalize(it, scriptUrl).takeIf { u -> u.isNotBlank() }?.let(scriptCandidates::add)
                }
                var scriptEmitted = false
                scriptCandidates.forEach {
                    if (emit(it, url, "$name • $label", callback)) scriptEmitted = true
                }
                if (scriptEmitted) return true
            }
        }

        // Fallback for third-party players understood by the repository's shared resolver.
        return runCatching {
            neonResolveLinks(
                data = url, sourceName = "$name • $label",
                subtitleCallback = subtitleCallback, callback = callback,
                maxDepth = 2, referer = referer
            )
        }.getOrDefault(false)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrls = data.split(";;").map { it.substringBefore('|').trim() }.filter { it.isNotBlank() }
        var found = false

        for (rawPage in pageUrls) {
            val page = normalize(rawPage)
            val doc = document(page, "$mainUrl/", 12_000L) ?: continue

            // Resolve each alternative through /video/{id}/, then rplayer/playerr.
            for (source in sources(doc).take(8)) {
                val candidates = videoIframe(source.id, page)
                for (candidate in candidates) {
                    if (isMedia(candidate)) {
                        if (emit(candidate, page, "$name • ${source.label}", callback)) found = true
                    } else if (resolveEmbed(candidate, page, source.label, subtitleCallback, callback)) {
                        found = true
                    }
                }
                if (found) break
            }

            // Direct embeds are retained as a fallback for pages without alternative-link blocks.
            if (!found) {
                iframes(doc, page).forEachIndexed { index, iframe ->
                    if (resolveEmbed(
                        iframe, page, if (index == 0) "Ana Kaynak" else "Alternatif $index",
                        subtitleCallback, callback
                    )) found = true
                }
            }
            if (found) break
        }

        if (!found) {
            throw ErrorLoadingException(
                "$name: oynatılabilir video bağlantısı bulunamadı. Video API veya oynatıcı adresi değişmiş olabilir."
            )
        }
        return true
    }
}
