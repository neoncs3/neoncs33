package com.neoncs3

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * MiniDiziIzle provider.
 *
 * Public catalogue and episode pages are read over HTTP. Playback does not
 * open a WebView: embedded frames, player JSON/JS, direct media URLs and
 * CloudStream's native extractors are inspected.
 */
class MiniDiziIzleProvider : NeonMainAPI() {
    override var name = "MiniDiziİzle"
    override var mainUrl = "https://minidiziizle.com"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val usesWebView = false
    override val supportedTypes = setOf(TvType.TvSeries)

    private val browserUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val siteHeaders: Map<String, String>
        get() = neonHeaders + mapOf(
            "User-Agent" to browserUa,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to "$mainUrl/",
        )

    private val playbackHeaders: Map<String, String>
        get() = siteHeaders + mapOf(
            "Accept" to "*/*",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
        )

    private data class CataloguePage(val title: String, val url: String)
    private data class PlayerCandidate(val url: String, val referer: String)

    private val cataloguePages = listOf(
        CataloguePage("Yeni Eklenenler", "$mainUrl/yeni-eklenenler/"),
        CataloguePage("En Çok İzlenenler", "$mainUrl/en-cok-izlenenler/"),
        CataloguePage("Türkçe Dublajlı", "$mainUrl/dublajli-mini-diziler/"),
        CataloguePage("Türkçe Altyazılı", "$mainUrl/altyazili-mini-diziler/"),
        CataloguePage("Tüm Mini Diziler", "$mainUrl/kategori/"),
        CataloguePage("Çin Mini Dizileri", "$mainUrl/kategori/cin-dizileri/"),
        CataloguePage("Kore Mini Dizileri", "$mainUrl/kategori/k-drama/"),
        CataloguePage("Batı Yapımı Diziler", "$mainUrl/kategori/bati-yapimi-diziler/"),
        CataloguePage("Aşk", "$mainUrl/kategori/ask/"),
        CataloguePage("İntikam", "$mainUrl/kategori/intikam/"),
        CataloguePage("Gizli Kimlik", "$mainUrl/kategori/gizli-kimlik/"),
        CataloguePage("Dram", "$mainUrl/kategori/dramalar/"),
        CataloguePage("Aile Dramı", "$mainUrl/kategori/aile/"),
        CataloguePage("Romantik", "$mainUrl/kategori/romantik/"),
        CataloguePage("Milyarder", "$mainUrl/kategori/milyarder/"),
        CataloguePage("CEO", "$mainUrl/kategori/ceo/"),
        CataloguePage("Mafya", "$mainUrl/kategori/mafya/"),
        CataloguePage("Fantastik", "$mainUrl/kategori/fantastik/"),
        CataloguePage("Gizem", "$mainUrl/kategori/gizem/"),
    )

    override val mainPage = buildList {
        cataloguePages.forEach { page ->
            addAll(mainPageOf(page.url to page.title))
        }
    }

    private fun absolute(raw: String?, base: String = mainUrl): String? {
        val value = neonCleanText(raw).orEmpty()
        if (value.isBlank() ||
            value.equals("null", true) ||
            value.equals("undefined", true) ||
            value.startsWith("data:", true) ||
            value.startsWith("javascript:", true) ||
            value.startsWith("blob:", true)
        ) return null

        val normalized = neonNormalizeUrl(value, base)
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return normalized
    }

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        return base.trimEnd('/') + "/page/" + page + "/"
    }

    private suspend fun fetchDocument(
        url: String,
        referer: String = "$mainUrl/",
        timeoutMs: Long = 12_000L,
    ): Document? {
        val normalized = absolute(url, referer) ?: return null
        return runCatching {
            app.get(
                normalized,
                headers = siteHeaders + ("Referer" to referer),
                referer = referer,
                timeout = timeoutMs,
                allowRedirects = true,
            ).takeIf { it.isSuccessful }?.document
        }.getOrNull()
    }

    private fun cleanTitle(raw: String?): String =
        raw.orEmpty()
            // Kart görselinin alt/title metni çoğu zaman "Dizi adı afişi" oluyor.
            // Bu ifade dizi adının parçası değil; yalnızca sonda geçtiğinde temizle.
            .replace(Regex("""(?i)\s*(?:dizi\s*)?afişi?\s*$"""), "")
            .replace(Regex("""(?i)\s*(?:izle|watch)\s*$"""), "")
            .replace(Regex("""(?i)\s*(?:türkçe\s*)?(?:dublaj|altyazılı)\s*izle\s*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '–', '•', '|')

    private fun firstSrcset(raw: String): String? =
        raw.split(',')
            .asSequence()
            .map { it.trim().substringBefore(' ').trim() }
            .firstOrNull { it.isNotBlank() }

    private fun imageUrl(raw: String?, base: String): String? {
        val value = raw?.trim().orEmpty()
        if (value.isBlank() ||
            value.startsWith("data:", true) ||
            value.startsWith("blob:", true) ||
            value.contains("placeholder", true) ||
            value.contains("transparent", true) ||
            value.contains("pixel.", true) ||
            value.contains("spacer", true)
        ) return null
        return absolute(value, base)
    }

    private fun imageFromNode(node: Element, base: String): String? {
        val candidates = sequenceOf(
            node.attr("data-poster"),
            node.attr("data-poster-url"),
            node.attr("data-src"),
            node.attr("data-lazy-src"),
            node.attr("data-original"),
            node.attr("data-original-src"),
            node.attr("data-image"),
            node.attr("data-image-url"),
            node.attr("data-thumb"),
            node.attr("data-thumbnail"),
            node.attr("data-bg"),
            node.attr("data-background"),
            node.attr("content"),
            firstSrcset(node.attr("data-srcset")),
            firstSrcset(node.attr("srcset")),
            node.attr("src"),
        )
        for (raw in candidates) {
            imageUrl(raw, base)?.let { return it }
        }

        return Regex("""(?i)url\(\s*['"]?([^'")]+)['"]?\s*\)""")
            .findAll(node.attr("style"))
            .firstNotNullOfOrNull { imageUrl(it.groupValues[1], base) }
    }

    private fun cardPoster(anchor: Element, base: String): String? {
        imageFromNode(anchor, base)?.let { return it }

        val exactUrl = absolute(anchor.attr("href"), base)
            ?.substringBefore('#')
            ?.trimEnd('/')
            ?: return null

        var scope: Element? = anchor.parent()
        repeat(5) {
            val container = scope ?: return@repeat
            val cardLinks = container.select("a[href*='/icerik/']")
                .mapNotNull { absolute(it.attr("href"), base)?.substringBefore('#')?.trimEnd('/') }
                .distinct()

            if (cardLinks.size == 1 && cardLinks.first() == exactUrl) {
                val nodes = buildList {
                    add(container)
                    addAll(container.select(
                        "img, picture source, source[srcset], [style*=background], " +
                            "[data-poster], [data-src], [data-lazy-src], [data-image]"
                    ))
                }.distinct()
                nodes.forEach { node ->
                    imageFromNode(node, base)?.let { return it }
                }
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
            anchor.selectFirst("h1, h2, h3, h4, [class*=title], [class*=name]")?.text(),
            anchor.attr("title"),
            image?.attr("alt"),
            image?.attr("title"),
            anchor.text(),
            anchor.parent()?.selectFirst("h2, h3, h4, [class*=title], [class*=name]")?.text(),
        )

        return candidates.asSequence()
            .map { cleanTitle(it) }
            .firstOrNull {
                it.length >= 2 &&
                    !it.equals("izle", true) &&
                    !it.equals("diziyi izle", true) &&
                    !it.matches(Regex("""(?i)^(?:♡|\+|favori|detaylar)$"""))
            }
    }

    private fun parseCards(document: Document): List<SearchResponse> {
        val base = document.location().ifBlank { mainUrl }
        return document.select("a[href*='/icerik/']")
            .mapNotNull { anchor ->
                val url = absolute(anchor.attr("href"), base) ?: return@mapNotNull null
                val title = cardTitle(anchor) ?: return@mapNotNull null
                val poster = cardPoster(anchor, base)
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    posterUrl = poster
                    posterHeaders = siteHeaders + ("Referer" to "$mainUrl/")
                }
            }
            .distinctBy { it.url }
    }

    private fun hasNextPage(document: Document, page: Int, itemCount: Int): Boolean {
        val pageNumbers = document.select("a[href*='/page/']")
            .mapNotNull { link ->
                Regex("""/page/(\d+)""")
                    .find(link.attr("href"))
                    ?.groupValues?.getOrNull(1)
                    ?.toIntOrNull()
            }
        val lastPage = pageNumbers.maxOrNull()
        return (lastPage != null && lastPage > page) || itemCount >= 18
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val url = pageUrl(request.data, page)
        val document = fetchDocument(url)
            ?: return newHomePageResponse(request.name, emptyList(), false)

        val items = parseCards(document)
        return newHomePageResponse(
            request.name,
            items,
            hasNextPage(document, page, items.size),
        )
    }

    private fun normalizedText(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace('ı', 'i')
            .replace('ş', 's')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ö', 'o')
            .replace('ç', 'c')
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

    private fun matchesQuery(item: SearchResponse, query: String): Boolean {
        val q = normalizedText(query)
        val title = normalizedText(item.name)
        if (q.isBlank()) return false
        if (title.contains(q)) return true
        val words = q.split(' ').filter { it.length > 1 }
        return words.isNotEmpty() && words.all { title.contains(it) }
    }

    private suspend fun searchViaForm(query: String): List<SearchResponse> {
        val home = fetchDocument("$mainUrl/") ?: return emptyList()

        for (form in home.select("form")) {
            val input = form.select("input").firstOrNull { field ->
                val name = field.attr("name")
                val placeholder = field.attr("placeholder")
                name.contains("search", true) ||
                    name.equals("s", true) ||
                    name.equals("q", true) ||
                    name.equals("query", true) ||
                    placeholder.contains("ara", true) ||
                    placeholder.contains("search", true)
            } ?: continue

            val values = linkedMapOf<String, String>()
            form.select("input[name]").forEach { field ->
                val type = field.attr("type").lowercase(Locale.ROOT)
                if (type !in setOf("submit", "button", "reset", "file")) {
                    values[field.attr("name")] = field.attr("value")
                }
            }
            values[input.attr("name").ifBlank { "q" }] = query

            val action = absolute(form.attr("action").ifBlank { "$mainUrl/" }, "$mainUrl/")
                ?: "$mainUrl/"
            val method = form.attr("method").ifBlank { "get" }

            val result = if (method.equals("post", true)) {
                runCatching {
                    app.post(
                        action,
                        data = values,
                        headers = siteHeaders + mapOf(
                            "Referer" to "$mainUrl/",
                            "Origin" to mainUrl,
                        ),
                        referer = "$mainUrl/",
                        allowRedirects = true,
                    ).document
                }.getOrNull()
            } else {
                val params = values.entries.joinToString("&") {
                    URLEncoder.encode(it.key, "UTF-8") + "=" +
                        URLEncoder.encode(it.value, "UTF-8")
                }
                fetchDocument(action + (if (action.contains("?")) "&" else "?") + params)
            }

            val cards = result?.let { parseCards(it) }.orEmpty()
            if (cards.isNotEmpty()) {
                val matching = cards.filter { matchesQuery(it, query) }
                if (matching.isNotEmpty()) return matching
            }
        }
        return emptyList()
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()

        val fromForm = runCatching { searchViaForm(term) }.getOrDefault(emptyList())
        if (fromForm.isNotEmpty()) return fromForm

        val encoded = URLEncoder.encode(term, "UTF-8")
        val candidates = listOf(
            "$mainUrl/?s=$encoded",
            "$mainUrl/?q=$encoded",
            "$mainUrl/ara/?q=$encoded",
            "$mainUrl/arama/?q=$encoded",
            "$mainUrl/search/?q=$encoded",
            "$mainUrl/?search=$encoded",
        )

        for (candidate in candidates) {
            val document = fetchDocument(candidate) ?: continue
            val items = parseCards(document)
            val matching = items.filter { matchesQuery(it, term) }
            if (matching.isNotEmpty()) return matching
        }
        return emptyList()
    }

    private fun pageTitle(document: Document, fallback: String): String =
        sequenceOf(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.selectFirst("meta[name=twitter:title]")?.attr("content"),
            document.title(),
            fallback,
        ).mapNotNull { cleanTitle(it).takeIf(String::isNotBlank) }
            .firstOrNull()
            ?: fallback

    private fun detailPoster(document: Document, base: String): String? {
        val candidates = listOf(
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
            document.selectFirst("meta[itemprop=image]")?.attr("content"),
            document.selectFirst("main img")?.attr("data-src"),
            document.selectFirst("main img")?.attr("data-lazy-src"),
            document.selectFirst("main img")?.attr("src"),
            document.selectFirst("img")?.attr("data-src"),
            document.selectFirst("img")?.attr("src"),
        )
        return candidates.firstNotNullOfOrNull { imageUrl(it, base) }
    }

    private fun detailPlot(document: Document): String? =
        sequenceOf(
            document.selectFirst("meta[property=og:description]")?.attr("content"),
            document.selectFirst("meta[name=description]")?.attr("content"),
            document.selectFirst("[class*=synopsis]")?.text(),
            document.selectFirst("[class*=description]")?.text(),
            document.selectFirst("[class*=overview]")?.text(),
        ).mapNotNull { neonCleanText(it) }
            .firstOrNull { it.length > 25 }

    private fun detailTags(document: Document): List<String> =
        document.select("a[href*='/kategori/']")
            .map { it.text().trim() }
            .filter { it.length in 2..50 }
            .distinct()
            .take(40)

    private fun parseEpisodeNumber(url: String, label: String): Int? {
        val fromUrl = Regex("""(?i)(?:bolum|bölüm)[^0-9]{0,8}(\d+)""")
            .find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return fromUrl ?: Regex("""(?i)(\d{1,4})\s*\.?\s*(?:bolum|bölüm)""")
            .find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(\d{1,4})""").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun parseEpisodes(document: Document, seriesUrl: String, poster: String?): List<Episode> {
        val base = document.location().ifBlank { seriesUrl }
        return document.select("a[href*='/bolum/']")
            .mapNotNull { anchor ->
                val episodeUrl = absolute(anchor.attr("href"), base) ?: return@mapNotNull null
                val rawLabel = sequenceOf(
                    anchor.selectFirst("[class*=number], [class*=episode]")?.text(),
                    anchor.attr("title"),
                    anchor.text(),
                ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
                    .firstOrNull().orEmpty()

                val number = parseEpisodeNumber(episodeUrl, rawLabel)
                    ?: return@mapNotNull null
                val label = if (rawLabel.isBlank() ||
                    rawLabel.length > 60 ||
                    rawLabel.equals("izle", true)
                ) "$number. Bölüm" else rawLabel

                newEpisode(episodeUrl) {
                    name = label
                    episode = number
                    season = 1
                    posterUrl = poster
                }
            }
            .distinctBy { it.data }
            .sortedBy { it.episode ?: Int.MAX_VALUE }
    }

    private fun recommendations(document: Document, currentUrl: String): List<SearchResponse> {
        val current = absolute(currentUrl, mainUrl)?.trimEnd('/')
        return document.select("a[href*='/icerik/']")
            .mapNotNull { anchor ->
                val href = absolute(anchor.attr("href"), currentUrl) ?: return@mapNotNull null
                if (href.trimEnd('/') == current) return@mapNotNull null
                val title = cardTitle(anchor) ?: return@mapNotNull null
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    posterUrl = cardPoster(anchor, currentUrl)
                    posterHeaders = siteHeaders + ("Referer" to "$mainUrl/")
                }
            }
            .distinctBy { it.url }
            .take(20)
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = absolute(url, mainUrl) ?: return null
        if (!pageUrl.contains("/icerik/")) return null

        val document = fetchDocument(pageUrl, "$mainUrl/")
            ?: throw ErrorLoadingException("MiniDiziİzle dizi sayfası açılamadı.")

        val title = pageTitle(document, pageUrl.substringAfterLast('/'))
        val poster = detailPoster(document, pageUrl)
        val plot = detailPlot(document)
        val tags = detailTags(document)
        val episodes = parseEpisodes(document, pageUrl, poster)

        if (episodes.isEmpty()) {
            throw ErrorLoadingException(
                "MiniDiziİzle bölüm listesi bulunamadı. Dizi sayfasındaki /bolum/ bağlantıları okunamadı."
            )
        }

        val text = document.text()
        val platform = Regex("""(?i)Platform\s+([A-Za-z0-9 .&_-]{2,40})""")
            .find(text)?.groupValues?.getOrNull(1)?.trim()
        val language = when {
            text.contains("Türkçe dublaj", true) -> "Türkçe dublaj"
            text.contains("Türkçe altyazı", true) -> "Türkçe altyazı"
            else -> null
        }
        val totalEpisodes = Regex("""(?i)Bölüm\s+(\d{1,4})""")
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val enrichedPlot = buildList {
            plot?.let(::add)
            platform?.let { add("Platform: $it") }
            totalEpisodes?.let { add("Toplam bölüm: $it") }
            language?.let { add("Dil: $it") }
        }.distinct().joinToString("\n\n").takeIf { it.isNotBlank() }

        val response = newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            posterHeaders = siteHeaders + ("Referer" to "$mainUrl/")
            this.plot = enrichedPlot
            this.tags = tags
            this.recommendations = recommendations(document, pageUrl)
        }
        return neonEnrichResponse(response, document, pageUrl)
    }

    private fun decodePlayerText(raw: String): String =
        raw.replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u003A", ":")
            .replace("\\u0026", "&")
            .replace("\\u003D", "=")
            .replace("\\\"", "\"")
            .replace("&amp;", "&")
            .replace("&#x2F;", "/")
            .replace("&quot;", "\"")

    private fun mediaType(url: String): ExtractorLinkType? {
        val path = runCatching { URI(url).path.orEmpty().lowercase() }
            .getOrDefault(url.substringBefore('?').lowercase())
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") ||
                path.endsWith(".m4v") ||
                path.endsWith(".webm") ||
                path.endsWith(".mov") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun qualityFromText(value: String): Int =
        Regex("""(?i)(2160|1440|1080|720|576|540|480|360|240)\s*p?""")
            .find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Qualities.Unknown.value

    private suspend fun emitHls(
        url: String,
        label: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val manifest = runCatching {
            app.get(
                url,
                headers = playbackHeaders + ("Referer" to referer),
                referer = referer,
                timeout = 8_000L,
                allowRedirects = true,
            ).text
        }.getOrNull().orEmpty()

        val emitted = linkedSetOf<String>()
        if (manifest.trimStart().startsWith("#EXTM3U")) {
            val lines = manifest.lines()
            for (index in lines.indices) {
                val info = lines[index].trim()
                if (!info.startsWith("#EXT-X-STREAM-INF", true)) continue
                val next = lines.drop(index + 1)
                    .firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("#") }
                    ?.trim() ?: continue
                val variant = absolute(next, url) ?: continue
                if (!emitted.add(variant)) continue
                val quality = Regex("""(?i)RESOLUTION=\d+x(\d+)""")
                    .find(info)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: qualityFromText(info)

                callback(newExtractorLink(name, label + " " + quality + "p", variant, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.quality = quality
                    this.headers = playbackHeaders + ("Referer" to referer)
                })
            }
        }

        if (emitted.isEmpty()) {
            callback(newExtractorLink(name, label, url, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.quality = qualityFromText(url)
                this.headers = playbackHeaders + ("Referer" to referer)
            })
        }
        return true
    }

    private suspend fun emitMedia(
        raw: String,
        base: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val url = absolute(raw, base) ?: return false
        val type = mediaType(url) ?: return false

        if (type == ExtractorLinkType.M3U8) {
            return emitHls(url, "MiniDiziİzle", referer, callback)
        }

        callback(newExtractorLink(name, "MiniDiziİzle", url, type) {
            this.referer = referer
            this.quality = qualityFromText(url)
            this.headers = playbackHeaders + ("Referer" to referer)
        })
        return true
    }

    private fun isAssetUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return listOf(
            ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".css",
            ".woff", ".woff2", ".ttf", ".ico", ".map",
        ).any(path::endsWith)
    }

    private fun looksLikePlayer(url: String): Boolean {
        val value = url.lowercase()
        if (isAssetUrl(value)) return false
        if (mediaType(value) != null) return true
        return listOf(
            "player", "embed", "iframe", "video", "stream", "watch",
            "source", "episode", "play", "playlist", "manifest",
        ).any(value::contains)
    }

    private fun extractUrlsFromText(raw: String, base: String): List<String> {
        val text = decodePlayerText(raw)
        val results = linkedSetOf<String>()

        Regex("""(?i)(?:https?:)?//[^"'<>\s\\]+""")
            .findAll(text)
            .forEach { match ->
                val url = absolute(match.value.trimEnd(',', ';', ')', ']', '}'), base)
                    ?: return@forEach
                if (!isAssetUrl(url) && looksLikePlayer(url)) results.add(url)
                if (mediaType(url) != null) results.add(url)
            }

        Regex("""(?i)["']((?:/|\./|\.\./)[^"'<>\s]+)["']""")
            .findAll(text)
            .forEach { match ->
                val url = absolute(match.groupValues[1], base) ?: return@forEach
                if (!isAssetUrl(url) && looksLikePlayer(url)) results.add(url)
                if (mediaType(url) != null) results.add(url)
            }

        Regex("""(?i)["']((?:https?:)?//[^"'<>\s]+?\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:\?[^"'<>\s]*)?)["']""")
            .findAll(text)
            .forEach { match -> absolute(match.groupValues[1], base)?.let(results::add) }

        return results.toList()
    }

    private fun extractPageCandidates(document: Document, base: String): List<String> {
        val found = linkedSetOf<String>()

        document.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-url], iframe[data-embed], " +
                "video[src], video[data-src], video source[src], source[src], embed[src], " +
                "[data-player], [data-player-url], [data-embed], [data-video], " +
                "[data-file], [data-hls]"
        ).forEach { node ->
            val isPlayerElement = node.normalName() in setOf("iframe", "video", "source", "embed") ||
                node.hasAttr("data-player") ||
                node.hasAttr("data-player-url") ||
                node.hasAttr("data-embed") ||
                node.hasAttr("data-video") ||
                node.hasAttr("data-file") ||
                node.hasAttr("data-hls")

            listOf(
                node.attr("src"),
                node.attr("data-src"),
                node.attr("data-lazy-src"),
                node.attr("data-url"),
                node.attr("data-embed"),
                node.attr("data-player-url"),
                node.attr("data-file"),
                node.attr("data-hls"),
                node.attr("data-video"),
            ).forEach { raw ->
                val candidate = absolute(raw, base) ?: return@forEach
                if (isPlayerElement || looksLikePlayer(candidate) || mediaType(candidate) != null) {
                    found.add(candidate)
                }
            }
        }

        document.select("script:not([src]), script[type*=json]")
            .take(30)
            .forEach { script ->
                val raw = script.data().ifBlank { script.html() }
                extractUrlsFromText(raw, base).forEach(found::add)
            }

        return found.toList()
    }

    private fun recursivelyCollectJson(
        value: Any?,
        base: String,
        out: MutableSet<String>,
        depth: Int = 0,
    ) {
        if (depth > 8) return
        when (value) {
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if (child is String) {
                        val normalizedKey = key.lowercase()
                        if (listOf("src", "file", "url", "source", "hls", "dash", "video", "embed")
                                .any(normalizedKey::contains) ||
                            child.contains(".m3u8", true) ||
                            child.contains(".mp4", true) ||
                            child.contains("<iframe", true)
                        ) {
                            extractUrlsFromText(child, base).forEach(out::add)
                            absolute(child, base)?.let { if (looksLikePlayer(it)) out.add(it) }
                        }
                    } else {
                        recursivelyCollectJson(child, base, out, depth + 1)
                    }
                }
            }
            is JSONArray -> {
                for (index in 0 until minOf(value.length(), 100)) {
                    recursivelyCollectJson(value.opt(index), base, out, depth + 1)
                }
            }
            is String -> extractUrlsFromText(value, base).forEach(out::add)
        }
    }

    private suspend fun extractSubtitles(
        document: Document,
        base: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val seen = hashSetOf<String>()

        suspend fun addSubtitle(raw: String?, label: String?) {
            val url = absolute(raw, base) ?: return
            val path = url.substringBefore('?').lowercase()
            if (!(path.endsWith(".vtt") || path.endsWith(".srt") ||
                    path.endsWith(".ass") || path.endsWith(".ssa") ||
                    path.endsWith(".ttml"))
            ) return
            if (!seen.add(url)) return
            val language = label?.trim().takeUnless { it.isNullOrBlank() } ?: "Türkçe"
            val subtitle = newSubtitleFile(language, url) {
                headers = playbackHeaders + ("Referer" to base)
            }
            subtitleCallback(subtitle)
        }

        document.select("track[src], track[data-src], track[data-subtitle]")
            .forEach { track ->
                addSubtitle(
                    track.attr("src").ifBlank {
                        track.attr("data-src").ifBlank { track.attr("data-subtitle") }
                    },
                    track.attr("label").ifBlank { track.attr("srclang") },
                )
            }

        document.select("script:not([src]), script[type*=json]")
            .take(20)
            .forEach { script ->
                val raw = decodePlayerText(script.data().ifBlank { script.html() })
                Regex("""(?i)["'](?:file|src|url)["']\s*:\s*["']([^"']+\.(?:vtt|srt|ass|ssa|ttml)(?:\?[^"']*)?)["']""")
                    .findAll(raw)
                    .forEach { addSubtitle(it.groupValues[1], null) }
            }
    }

    private suspend fun loadPlayerPage(
        candidate: PlayerCandidate,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        visited: MutableSet<String>,
    ): Boolean {
        val url = absolute(candidate.url, candidate.referer) ?: return false
        if (!visited.add(url) || visited.size > 10) return false

        if (mediaType(url) != null) {
            return emitMedia(url, candidate.referer, candidate.referer, callback)
        }

        var emitted = false
        val response = runCatching {
            app.get(
                url,
                headers = playbackHeaders + ("Referer" to candidate.referer),
                referer = candidate.referer,
                timeout = 9_000L,
                allowRedirects = true,
            )
        }.getOrNull()

        if (response != null && response.isSuccessful) {
            val text = decodePlayerText(response.text)
            val document = runCatching { Jsoup.parse(text, url) }.getOrNull()

            if (document != null) {
                extractSubtitles(document, url, subtitleCallback)
                extractPageCandidates(document, url)
                    .distinct()
                    .take(8)
                    .forEach { source ->
                        if (mediaType(source) != null) {
                            if (emitMedia(source, url, url, callback)) emitted = true
                        } else if (looksLikePlayer(source) && visited.size < 10) {
                            if (loadPlayerPage(
                                    PlayerCandidate(source, url),
                                    subtitleCallback,
                                    callback,
                                    visited,
                                )
                            ) emitted = true
                        }
                    }

                document.select("script[type*=json], script:not([src])")
                    .take(20)
                    .forEach { script ->
                        val raw = decodePlayerText(script.data().ifBlank { script.html() })
                        val json = runCatching {
                            if (raw.trimStart().startsWith("[")) JSONArray(raw) else JSONObject(raw)
                        }.getOrNull()
                        if (json != null) {
                            val jsonUrls = linkedSetOf<String>()
                            recursivelyCollectJson(json, url, jsonUrls)
                            jsonUrls.forEach { source ->
                                if (mediaType(source) != null &&
                                    emitMedia(source, url, url, callback)
                                ) emitted = true
                            }
                        }
                    }

                document.select("script[src]")
                    .mapNotNull { absolute(it.attr("src"), url) }
                    .filter {
                        Regex("""(?i)(player|video|stream|embed|source|episode|watch|chunk|app|main)""")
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
                    .forEach { scriptUrl ->
                        val scriptText = runCatching {
                            app.get(
                                scriptUrl,
                                headers = playbackHeaders + ("Referer" to url),
                                referer = url,
                                timeout = 4_000L,
                            ).text
                        }.getOrNull().orEmpty()

                        extractUrlsFromText(scriptText, scriptUrl).forEach { source ->
                            if (mediaType(source) != null &&
                                emitMedia(source, scriptUrl, url, callback)
                            ) emitted = true
                            else if (looksLikePlayer(source) && visited.size < 10) {
                                if (loadPlayerPage(
                                        PlayerCandidate(source, scriptUrl),
                                        subtitleCallback,
                                        callback,
                                        visited,
                                    )
                                ) emitted = true
                            }
                        }
                    }
            }

            extractUrlsFromText(text, url).forEach { source ->
                if (mediaType(source) != null &&
                    emitMedia(source, url, url, callback)
                ) emitted = true
            }
        }

        var extractorFound = false
        runCatching {
            loadExtractor(url, candidate.referer, subtitleCallback) { link ->
                callback(link)
                extractorFound = true
            }
        }
        return emitted || extractorFound
    }

    /**
     * MiniDiziIzle creates the actual HLS URL through its own playback API.
     * The episode HTML only exposes the episode id and a short-lived token,
     * so generic iframe/URL scanning alone cannot resolve this player.
     */
    private suspend fun loadMiniDiziPlaybackApi(
        document: Document,
        episodeUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val player = document.selectFirst(".mdz-oynatici[data-bolum][data-jeton]")
            ?: return false

        val episodeId = player.attr("data-bolum").trim()
        val token = player.attr("data-jeton").trim()
        if (episodeId.isBlank() || token.isBlank()) return false

        val isPool = player.attr("data-havuz").trim().lowercase(Locale.ROOT) in
            setOf("1", "true", "yes")

        val endpointNames = if (isPool) {
            listOf("pool-playback", "playback")
        } else {
            listOf("playback", "pool-playback")
        }
        val languageOptions = listOf(
            "dublaj" to "Türkçe Dublaj",
            "altyazi" to "Türkçe Altyazılı",
        )

        val seenStreams = linkedSetOf<String>()
        val seenSubtitles = linkedSetOf<String>()
        var emitted = false

        for ((languageKey, languageLabel) in languageOptions) {
            for (endpoint in endpointNames) {
                val apiUrl = "$mainUrl/wp-json/minidizizle/v1/$endpoint/$episodeId" +
                    "?token=${URLEncoder.encode(token, "UTF-8")}&lang=$languageKey"

                val apiResponse = runCatching {
                    app.get(
                        apiUrl,
                        headers = siteHeaders + mapOf(
                            "Referer" to episodeUrl,
                            "Origin" to mainUrl,
                            "Accept" to "application/json, text/plain, */*",
                        ),
                        referer = episodeUrl,
                        timeout = 10_000L,
                        allowRedirects = true,
                    )
                }.getOrNull() ?: continue

                if (!apiResponse.isSuccessful) continue
                val json = runCatching {
                    JSONObject(decodePlayerText(apiResponse.text))
                }.getOrNull() ?: continue

                val rawStream = sequenceOf(
                    json.optString("video_url"),
                    json.optString("stream_url"),
                    json.optString("url"),
                ).firstOrNull {
                    it.isNotBlank() && !it.equals("null", true) &&
                        !it.equals("undefined", true)
                } ?: continue

                val streamUrl = absolute(rawStream, apiUrl) ?: continue
                if (!seenStreams.add(streamUrl)) break

                val rawSubtitle = sequenceOf(
                    json.optString("altyazi_url"),
                    json.optString("subtitle_url"),
                    json.optString("subtitles"),
                ).firstOrNull {
                    it.isNotBlank() && !it.equals("null", true) &&
                        !it.equals("undefined", true)
                }

                val subtitleUrl = absolute(rawSubtitle, apiUrl)
                if (subtitleUrl != null && seenSubtitles.add(subtitleUrl)) {
                    val subtitle = newSubtitleFile("Türkçe", subtitleUrl) {
                        headers = playbackHeaders + mapOf(
                            "Referer" to "$mainUrl/",
                            "Origin" to mainUrl,
                        )
                    }
                    subtitleCallback(subtitle)
                }

                val declaredType = json.optString("tur")
                val linkType = if (
                    declaredType.equals("hls", true) ||
                    mediaType(streamUrl) == ExtractorLinkType.M3U8 ||
                    streamUrl.contains(".m3u8", true)
                ) {
                    ExtractorLinkType.M3U8
                } else {
                    mediaType(streamUrl) ?: ExtractorLinkType.VIDEO
                }

                val streamHeaders = playbackHeaders + mapOf(
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl,
                )

                callback(
                    newExtractorLink(
                        name,
                        "$name • $languageLabel",
                        streamUrl,
                        linkType,
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = qualityFromText(streamUrl)
                            .takeIf { it != Qualities.Unknown.value }
                            ?: Qualities.P1080.value
                        this.headers = streamHeaders
                    }
                )
                emitted = true
                break
            }
        }

        return emitted
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val episodeUrl = data.substringBefore("||").trim()
        val pageUrl = absolute(episodeUrl, mainUrl) ?: return false
        if (!pageUrl.contains("/bolum/") && !pageUrl.contains("/episode/")) return false

        val response = runCatching {
            app.get(
                pageUrl,
                headers = siteHeaders + ("Referer" to "$mainUrl/"),
                referer = "$mainUrl/",
                timeout = 12_000L,
                allowRedirects = true,
            )
        }.getOrNull() ?: return false

        if (!response.isSuccessful) return false
        val html = decodePlayerText(response.text)
        val document = runCatching { Jsoup.parse(html, pageUrl) }.getOrNull()
            ?: return false

        extractSubtitles(document, pageUrl, subtitleCallback)

        // Resolve the site's API player first; it returns the signed HLS URL.
        if (loadMiniDiziPlaybackApi(document, pageUrl, subtitleCallback, callback)) {
            return true
        }

        val candidates = extractPageCandidates(document, pageUrl)
            .distinct()
            .take(12)
        val visited = linkedSetOf<String>()
        var found = false

        extractUrlsFromText(html, pageUrl).forEach { raw ->
            if (mediaType(raw) != null &&
                emitMedia(raw, pageUrl, pageUrl, callback)
            ) found = true
        }

        candidates.forEach { candidate ->
            val normalized = absolute(candidate, pageUrl) ?: return@forEach
            if (mediaType(normalized) != null) {
                if (emitMedia(normalized, pageUrl, pageUrl, callback)) found = true
            } else if (looksLikePlayer(normalized)) {
                if (loadPlayerPage(
                        PlayerCandidate(normalized, pageUrl),
                        subtitleCallback,
                        callback,
                        visited,
                    )
                ) found = true
            } else {
                var extractorFound = false
                runCatching {
                    loadExtractor(normalized, pageUrl, subtitleCallback) { link ->
                        callback(link)
                        extractorFound = true
                    }
                }
                if (extractorFound) found = true
            }
        }

        if (!found && candidates.isNotEmpty()) {
            // Shared NeonCore resolver is the final fallback for player hosts
            // whose iframe needs a provider-specific extractor.
            found = neonResolveLinkCandidates(
                candidates,
                sourceName = name,
                subtitleCallback = subtitleCallback,
                callback = callback,
                maxDepth = 3,
                referer = pageUrl,
            )
        }

        if (!found) {
            document.select("script[src]")
                .mapNotNull { absolute(it.attr("src"), pageUrl) }
                .filter {
                    Regex("""(?i)(player|video|stream|embed|source|episode|watch|chunk|app|main)""")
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
                .forEach { scriptUrl ->
                    val body = runCatching {
                        app.get(
                            scriptUrl,
                            headers = playbackHeaders + ("Referer" to pageUrl),
                            referer = pageUrl,
                            timeout = 4_000L,
                        ).text
                    }.getOrNull().orEmpty()

                    extractUrlsFromText(body, scriptUrl).forEach { source ->
                        if (mediaType(source) != null &&
                            emitMedia(source, scriptUrl, pageUrl, callback)
                        ) found = true
                        else if (looksLikePlayer(source)) {
                            if (loadPlayerPage(
                                    PlayerCandidate(source, scriptUrl),
                                    subtitleCallback,
                                    callback,
                                    visited,
                                )
                            ) found = true
                        }
                    }
                }
        }

        return found
    }
}
