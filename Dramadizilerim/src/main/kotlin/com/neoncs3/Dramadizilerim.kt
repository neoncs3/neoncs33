package com.neoncs3

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class Dramadizilerim : NeonMainAPI() {

    override var name = "DramaDizilerim"
    override var mainUrl = "https://dramadizilerim1.com"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val instantLinkLoading = false
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie,
        TvType.AsianDrama
    )

    private val browserHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "$mainUrl/"
    )

    private val rows = listOf(
        "Son Eklenen" to "/diziler?sort=latest&page=SAYFA",
        "Popüler" to "/populer?page=SAYFA",
        "Türkçe Dublaj" to "/turkce-dublaj-drama?page=SAYFA",
        "DramaBox" to "/p/dramabox?page=SAYFA",
        "ReelShort" to "/p/reelshort?page=SAYFA",
        "ShortMax" to "/p/shortmax?page=SAYFA",
        "DramaWave" to "/p/dramawave?page=SAYFA",
        "GoodShort" to "/p/goodshort?page=SAYFA"
    )

    override val mainPage: List<MainPageData>
        get() = rows.map { row -> MainPageData(row.first, mainUrl + row.second, false) }

    // ------------------------------------------------------------------------
    // SEARCH
    // ------------------------------------------------------------------------

    override suspend fun search(query: String): List<SearchResponse> {
        val normalizedQuery = query.trim()
        if (normalizedQuery.length < 2) return emptyList()

        val found = linkedMapOf<String, SearchResponse>()
        val searchHeaders = browserHeaders + mapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
        )

        // Site içi arama aynı katalog sayfasındaki q parametresini kullanıyor.
        // İkinci rota, ana katalog aramasının geçici olarak cevap vermediği durumlar için.
        for (path in listOf("/diziler", "/drama-izle")) {
            val document = runCatching {
                app.get(
                    mainUrl + path,
                    headers = searchHeaders,
                    params = mapOf("q" to normalizedQuery, "page" to "1"),
                    timeout = 15_000L
                ).document
            }.getOrNull() ?: continue

            parseCards(document, mainUrl + path).forEach { item ->
                found[item.url] = item.toSearchResponse(this)
            }
            if (found.isNotEmpty()) break
        }

        return neonRelevantSearchResults(found.values, normalizedQuery)
            .distinctBy { it.url }
    }

        // HOME / MAIN PAGE
    // ------------------------------------------------------------------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data.replace("SAYFA", page.toString()).replace("{page}", page.toString())
        val doc = app.get(url, headers = browserHeaders).document

        val results = parseCards(doc, url).map { it.toSearchResponse(this) }
        val hasNext = hasNextPage(doc, page)

        return newHomePageResponse(request.name, results, hasNext)
    }

    // ------------------------------------------------------------------------
    // DETAIL
    // ------------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = neonNormalizeUrl(url, mainUrl)
        val response = runCatching {
            app.get(pageUrl, headers = browserHeaders + mapOf("Referer" to mainUrl + "/"), timeout = 15_000L)
        }.getOrElse {
            throw ErrorLoadingException("$name: dizi sayfası yüklenemedi: " + it.javaClass.simpleName)
        }
        val doc = response.document

        val title = cleanTitle(
            firstNonBlank(
                doc.selectFirst("h1#series-title")?.text(),
                doc.selectFirst("h1")?.text(),
                doc.selectFirst("meta[property=og:title]")?.attr("content"),
                doc.selectFirst("title")?.text(),
                pageUrl.substringAfterLast('/').replace('-', ' ')
            ).orEmpty()
        )
        if (title.isBlank()) throw ErrorLoadingException("$name: dizi adı okunamadı.")

        val info = infoTable(doc)
        val poster = firstNonBlank(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
            doc.selectFirst("meta[name=twitter:image]")?.attr("content"),
            doc.selectFirst("main img, article img, .detail img, .details img")?.let(::imageUrl)
        )?.let { neonNormalizeUrl(it, pageUrl) } ?: neonPoster(doc, pageUrl)

        val plot = firstNonBlank(
            doc.selectFirst("meta[property=og:description]")?.attr("content"),
            doc.selectFirst("meta[name=description]")?.attr("content"),
            doc.selectFirst(".description, .plot, .summary, #description")?.text()
        )?.trim()

        val tags = doc.select("a[href^=/kategori/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty {
                info["Kategoriler"]?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }.orEmpty()
            }

        val scoreValue = Regex("""(?i)(?:IMDb\s*)?(\d+(?:[.,]\d+)?)""")
            .find(doc.selectFirst("span.wp-imdb")?.text().orEmpty())
            ?.groupValues?.getOrNull(1)
            ?.replace(',', '.')?.toDoubleOrNull()

        val recommendations = parseCards(doc, pageUrl)
            .map { it.toSearchResponse(this) }
            .filter { it.url != pageUrl && !it.posterUrl.isNullOrBlank() }
            .distinctBy { it.url }
            .take(12)

        val episodes = doc.select("a[href*=/izle/]")
            .mapNotNull { anchor ->
                val href = neonNormalizeUrl(anchor.attr("href"), pageUrl)
                val query = href.substringAfter('?', "")
                val season = Regex("""(?:^|&)s=(\d+)""").find(query)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val number = Regex("""(?:^|&)e=(\d+)""").find(query)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: Regex("""(?i)(\d{1,3})\s*\.?\s*(?:bölüm|bolum)""")
                        .find(anchor.text())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: anchor.attr("data-episode-number").toIntOrNull()
                    ?: anchor.attr("data-episode").toIntOrNull()
                    ?: return@mapNotNull null

                newEpisode(href) {
                    this.season = season
                    this.episode = number
                    this.name = "Bölüm " + number
                }
            }
            .distinctBy { it.data }
            .sortedWith(compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: 0 })

        val isMovie = info["Tür"]?.text()?.contains("Film", true) == true ||
            doc.selectFirst("[data-content-type=movie], a.wp-play") != null

        if (isMovie) {
            val playUrl = firstNonBlank(
                doc.selectFirst("a.wp-play")?.attr("href"),
                doc.selectFirst("a[href*=/izle/]")?.attr("href")
            )?.let { neonNormalizeUrl(it, pageUrl) } ?: pageUrl
            val movie = newMovieLoadResponse(title, pageUrl, TvType.Movie, playUrl) {
                posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.score = scoreValue?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
            return neonEnrichResponse(movie, doc, pageUrl)
        }

        if (episodes.isEmpty()) {
            throw ErrorLoadingException("$name: bölüm listesi bulunamadı. Sayfa düzeni değişmiş olabilir.")
        }

        val series = newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.score = scoreValue?.let { Score.from10(it) }
            this.recommendations = recommendations
        }
        return neonEnrichResponse(series, doc, pageUrl)
    }

        // VIDEO LINKS
    // ------------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = neonNormalizeUrl(data.trim(), mainUrl)
        if (pageUrl.isBlank()) return false

        val episodeResponse = runCatching {
            app.get(
                pageUrl,
                headers = browserHeaders + mapOf("Referer" to mainUrl + "/"),
                timeout = 15_000L
            )
        }.getOrNull() ?: return false

        val html = episodeResponse.text
        val episodeDoc = episodeResponse.document
        val episodeId = episodeDoc.selectFirst("[data-episode-id]")?.attr("data-episode-id")
            ?.takeIf { it.isNotBlank() }
            ?: Regex("""(?i)data-episode-id\s*=\s*["']?([a-zA-Z0-9_-]+)""")
                .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""(?i)["']episodeId["']\s*:\s*["']?([a-zA-Z0-9_-]+)""")
                .find(html)?.groupValues?.getOrNull(1)

        var emitted = false
        val emit: (ExtractorLink) -> Unit = { link ->
            emitted = true
            callback(link)
        }

        // Version 20 kaynak kodundaki asıl oynatma API'si.
        if (!episodeId.isNullOrBlank()) {
            val playbackText = runCatching {
                app.get(
                    "$mainUrl/api/playback",
                    headers = browserHeaders + mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Accept" to "application/json, text/plain, */*",
                        "Referer" to pageUrl
                    ),
                    referer = pageUrl,
                    params = mapOf("episodeId" to episodeId),
                    timeout = 15_000L
                ).text
            }.getOrNull()

            val root = playbackText?.let { runCatching { JSONObject(it) }.getOrNull() }
            val playback = root?.optJSONObject("data")
                ?: root?.optJSONObject("playback")
                ?: root

            if (playback != null) {
                val candidates = linkedMapOf<String, String>()
                fun addCandidate(label: String, raw: String?) {
                    val value = raw?.trim().orEmpty()
                    if (value.isBlank() || value.equals("null", true)) return
                    val normalized = neonNormalizeUrl(value, mainUrl)
                    if (normalized.startsWith("http")) candidates.putIfAbsent(normalized, label)
                }

                addCandidate("Ana", playback.optString("url"))
                addCandidate("MP4", playback.optString("compatibilityUrl"))

                playback.optJSONArray("fallbackUrls")?.let { fallback ->
                    for (i in 0 until fallback.length()) {
                        val item = fallback.opt(i)
                        when (item) {
                            is JSONObject -> addCandidate(
                                "Yedek " + (i + 1),
                                item.optString("url").ifBlank { item.optString("src") }
                            )
                            is String -> addCandidate("Yedek " + (i + 1), item)
                        }
                    }
                }

                val kindIsHls = playback.optString("kind").contains("hls", true)
                var lastCode = 0
                var subtitlesSent = false

                for ((streamUrl, label) in candidates) {
                    val probe = runCatching {
                        app.get(
                            streamUrl,
                            headers = browserHeaders + mapOf("Range" to "bytes=0-0", "Referer" to pageUrl),
                            referer = pageUrl,
                            timeout = 12_000L
                        )
                    }.getOrNull()

                    val code = probe?.code ?: 0
                    lastCode = code
                    if (code !in 200..299) continue

                    val contentType = probe?.headers?.get("content-type")
                        ?.lowercase(Locale.ROOT).orEmpty()

                    val isHls = when {
                        contentType.contains("mpegurl") || contentType.contains("m3u8") -> true
                        contentType.contains("video/mp4") -> false
                        streamUrl.contains(".m3u8", true) -> true
                        streamUrl.contains(".mp4", true) -> false
                        else -> kindIsHls
                    }

                    if (!subtitlesSent) {
                        emitSubtitles(html, playback, pageUrl, subtitleCallback)
                        subtitlesSent = true
                    }

                    val quality = neonMediaQuality(streamUrl)
                    val qualityText = if (quality > 0) quality.toString() + "p" else "Otomatik"
                    emit(
                        newExtractorLink(
                            name,
                            label + " • " + qualityText,
                            streamUrl,
                            if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = pageUrl
                            this.headers = browserHeaders + mapOf(
                                "Referer" to pageUrl,
                                "Origin" to mainUrl
                            )
                            this.quality = quality
                        }
                    )
                }

                if (!emitted && lastCode != 0) {
                    // API yanıtı var ama stream kontrolü başarısızsa alttaki Neon resolver denenir.
                }
            }
        }

        // Eski / alternatif sayfalarda doğrudan medya veya iframe bulunursa yedek çözüm.
        val fallbackCandidates = linkedSetOf<String>()
        fallbackCandidates.addAll(findMediaUrls(html))
        episodeDoc.select("video[src], video source[src], source[src], iframe[src], iframe[data-src]")
            .forEach { node ->
                val raw = node.attr("src").ifBlank { node.attr("data-src") }
                if (raw.isNotBlank()) fallbackCandidates.add(neonNormalizeUrl(raw, pageUrl))
            }

        fallbackCandidates.toList().forEach { raw ->
            emitMediaLink(raw, pageUrl, emit)
        }

        val iframeUrls = episodeDoc.select("iframe[src], iframe[data-src]")
            .mapNotNull { node ->
                val raw = node.attr("src").ifBlank { node.attr("data-src") }
                raw.takeIf { it.isNotBlank() }?.let { neonNormalizeUrl(it, pageUrl) }
            }
            .distinct()

        for (iframeUrl in iframeUrls) {
            runCatching { loadExtractor(iframeUrl, pageUrl, subtitleCallback, emit) }
            fallbackCandidates.add(iframeUrl)
        }

        if (!emitted) {
            neonResolveLinkCandidates(
                candidates = fallbackCandidates.ifEmpty { setOf(pageUrl) },
                sourceName = "$name - NeonCore",
                subtitleCallback = subtitleCallback,
                callback = emit,
                maxDepth = 3,
                referer = pageUrl
            )
        }

        return emitted
    }

        // HELPERS
    // ------------------------------------------------------------------------

    private data class CardItem(
        val title: String,
        val url: String,
        val poster: String?,
        val referer: String,
        val type: TvType = TvType.TvSeries
    ) {
        fun toSearchResponse(api: MainAPI): SearchResponse {
            return when (type) {
                TvType.Movie -> api.newMovieSearchResponse(title, url, TvType.Movie) {
                    posterUrl = poster
                    posterHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
                }
                else -> api.newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    posterUrl = poster
                    posterHeaders = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)
                }
            }
        }
    }

    private fun parseCards(doc: org.jsoup.nodes.Document, pageReferer: String): List<CardItem> {
        val out = LinkedHashMap<String, CardItem>()

        // Sitenin kendi çalışan eklentisindeki kart türleri + güncel /dizi/ bağlantıları.
        doc.select("a.card-link, a.video-item-card, a.drama-card, a.video-link, a[href*=/dizi/]")
            .forEach { anchor ->
                val raw = anchor.attr("href").trim()
                if (raw.isBlank()) return@forEach

                val url = neonNormalizeUrl(raw, mainUrl)
                if (!url.contains("/dizi/")) return@forEach
                if (url.contains("/diziler")) return@forEach

                val image = anchor.selectFirst("img")
                val title = cleanTitle(
                    firstNonBlank(
                        anchor.selectFirst("h3, h2, h4, .title, .name")?.text(),
                        anchor.attr("aria-label")?.substringBefore(" — "),
                        anchor.attr("title"),
                        image?.attr("alt"),
                        anchor.selectFirst("p[title]")?.attr("title"),
                        anchor.text()
                    ).orEmpty()
                )
                if (title.length < 2 || title.equals("Diziler", true)) return@forEach

                // Bazı kategoriler gerçek posteri src yerine data-src/data-lazy-src
                // alanında veya kartın CSS arka planında tutuyor.
                val posterRaw = firstNonBlank(
                    posterFromCard(anchor)
                )
                val poster = posterRaw?.let { neonNormalizeUrl(it, url) }
                    ?.takeIf { it.startsWith("http") }

                out[url] = CardItem(title, url, poster, pageReferer)
            }

        return out.values.toList()
    }

    private fun infoTable(doc: org.jsoup.nodes.Document): Map<String, Element> {
        return doc.select("div.wp-infobox tr, table tr").mapNotNull { row ->
            val key = row.selectFirst("th, td:first-child")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val value = row.selectFirst("td:last-child") ?: return@mapNotNull null
            key to value
        }.toMap()
    }

    private suspend fun emitSubtitles(
        html: String,
        playback: JSONObject,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        var captions = playback.optJSONArray("captions")
        if (captions == null) {
            val raw = Regex("""data-custom-captions\s*=\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.getOrNull(1)
            if (raw != null) {
                val decoded = Parser.unescapeEntities(raw, false).trim()
                if (decoded.startsWith("[")) {
                    captions = runCatching { JSONArray(decoded) }.getOrNull()
                }
            }
        }
        if (captions == null) return

        val ordered = (0 until captions.length()).mapNotNull { index ->
            val item = captions.optJSONObject(index) ?: return@mapNotNull null
            val rawUrl = item.optString("url").takeIf { it.isNotBlank() && !it.equals("null", true) }
                ?: return@mapNotNull null
            val url = neonNormalizeUrl(rawUrl, mainUrl)
            if (!url.startsWith("http")) return@mapNotNull null

            val language = item.optString("language").trim()
            val label = item.optString("label").trim().ifBlank { language }.ifBlank { "Altyazı" }
            val normalized = (language + " " + label).lowercase(Locale.ROOT)
            val priority = when {
                normalized.contains("tr") || normalized.contains("türk") || normalized.contains("turk") -> 0
                normalized.contains("en") || normalized.contains("english") -> 1
                else -> 2
            }
            Triple(url, label, priority)
        }.distinctBy { it.first }.sortedBy { it.third }.take(8)

        val subtitleHeaders = browserHeaders + mapOf("Referer" to pageUrl)
        ordered.forEach { item ->
            subtitleCallback(newSubtitleFile(item.second, item.first) {
                headers = subtitleHeaders
            })
        }
    }

    private fun hasNextPage(doc: org.jsoup.nodes.Document, currentPage: Int): Boolean {
        val next = doc.select("a[href]").firstOrNull { a ->
            val text = a.text().trim().lowercase()
            text.contains("sonraki") || text == "next" || text == ">"
        }
        if (next != null) return true

        return doc.text().contains("${currentPage + 1} /", ignoreCase = true)
    }

    private suspend fun emitMediaLink(
        rawUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val url = cleanMediaUrl(rawUrl) ?: return
        if (!url.startsWith("http")) return
        if (!url.contains(".m3u8", true) &&
            !url.contains(".mp4", true) &&
            !url.contains(".mkv", true) &&
            !url.contains(".webm", true)) return

        val type = if (url.contains(".m3u8", true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        val quality = when {
            Regex("(?i)(2160|4k)").containsMatchIn(url) -> Qualities.P2160.value
            Regex("(?i)1080").containsMatchIn(url) -> Qualities.P1080.value
            Regex("(?i)720").containsMatchIn(url) -> Qualities.P720.value
            Regex("(?i)480").containsMatchIn(url) -> Qualities.P480.value
            else -> Qualities.Unknown.value
        }

        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = url,
                type = type
            ) {
                this.referer = referer
                this.quality = quality
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to referer,
                    "Origin" to mainUrl
                )
            }
        )
    }

    private fun findMediaUrls(text: String): Set<String> {
        val result = linkedSetOf<String>()
        val regexes = listOf(
            Regex("https?://[^\\\"'<>\\s]+\\.m3u8(?:\\?[^\\\"'<>\\s]*)?", RegexOption.IGNORE_CASE),
            Regex("https?://[^\\\"'<>\\s]+\\.mp4(?:\\?[^\\\"'<>\\s]*)?", RegexOption.IGNORE_CASE),
            Regex("https?://[^\\\"'<>\\s]+\\.mkv(?:\\?[^\\\"'<>\\s]*)?", RegexOption.IGNORE_CASE),
            Regex("https?://[^\\\"'<>\\s]+\\.webm(?:\\?[^\\\"'<>\\s]*)?", RegexOption.IGNORE_CASE)
        )

        regexes.forEach { regex ->
            regex.findAll(text).forEach { match ->
                result += match.value
                    .replace("\\/", "/")
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
            }
        }

        return result
    }

    private fun tryDecryptMedia(ct: String, ivB64: String, keys: Set<String>): Set<String> {
        val result = linkedSetOf<String>()
        val cipherBytes = runCatching { Base64.decode(ct, Base64.DEFAULT) }.getOrNull() ?: return result
        val iv = runCatching { Base64.decode(ivB64, Base64.DEFAULT) }.getOrNull() ?: return result
        if (iv.size != 16) return result

        for (keyText in keys) {
            val variants = linkedSetOf<ByteArray>()
            variants += keyText.toByteArray(StandardCharsets.UTF_8)
            variants += md5(keyText)
            variants += sha256(keyText)

            for (rawKey in variants) {
                val sizes = listOf(16, 24, 32)
                for (size in sizes) {
                    val normalized = normalizeKey(rawKey, size)
                    val clear = runAes(cipherBytes, iv, normalized) ?: continue
                    val decoded = runCatching {
                        String(clear, StandardCharsets.UTF_8)
                    }.getOrNull() ?: continue

                    listOf(decoded, URLDecoder.decode(decoded, "UTF-8")).forEach { candidate ->
                        val clean = cleanMediaUrl(candidate)
                        if (clean != null &&
                            (clean.contains(".m3u8", true) || clean.contains(".mp4", true) ||
                                clean.contains(".mkv", true) || clean.contains(".webm", true))
                        ) {
                            result += clean
                        }
                    }
                }
            }
        }

        return result
    }

    private fun runAes(data: ByteArray, iv: ByteArray, key: ByteArray): ByteArray? {
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(iv)
            )
            cipher.doFinal(data)
        }.getOrNull()
    }

    private fun md5(value: String): ByteArray = MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(StandardCharsets.UTF_8))

    private fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))

    private fun normalizeKey(source: ByteArray, size: Int): ByteArray {
        if (source.size == size) return source
        if (source.size > size) return source.copyOf(size)
        return ByteArray(size) { index -> source[index % source.size] }
    }

    private fun cleanMediaUrl(value: String): String? {
        var url = value.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .trim('"', '\'')

        if (url.startsWith("\\\"http")) url = url.removePrefix("\\\"")
        if (!url.startsWith("http")) return null

        // JSON içinden çıkan URL'lerde sondaki escape karakterlerini temizle.
        url = url.replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u002F", "/")

        return url
    }

    private fun parseQuery(url: String): Map<String, String> {
        val query = url.substringAfter('?', "")
        if (query.isBlank()) return emptyMap()

        return query.split('&')
            .mapNotNull { pair ->
                val key = pair.substringBefore('=', "").trim()
                val value = pair.substringAfter('=', "").trim()
                if (key.isBlank()) null else key to URLDecoder.decode(value, "UTF-8")
            }
            .toMap()
    }

    private fun decodeB64Url(value: String): String? {
        return runCatching {
            val normalized = value.replace(' ', '+')
            String(Base64.decode(normalized, Base64.DEFAULT), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun posterFromCard(anchor: Element): String? {
        // Kartların afişleri sayfaya göre farklı lazy-load alanlarında tutulabiliyor.
        // Bu nedenle img/src dışında picture/source, data-* ve CSS arka planlarını da tara.
        val nodes = linkedSetOf<Element>()
        nodes.add(anchor)
        nodes.addAll(
            anchor.select(
                "img, source, picture, video, [style], [data-src], [data-lazy-src], " +
                    "[data-original], [data-poster], [data-image], [data-thumb], " +
                    "[data-thumbnail], [data-bg], [data-background], [data-background-image]"
            )
        )

        for (node in nodes) {
            val candidate = imageCandidates(node).firstOrNull() ?: continue
            return candidate
        }
        return null
    }

    private fun imageCandidates(element: Element): List<String> {
        val result = linkedSetOf<String>()
        val attributes = listOf(
            "data-original",
            "data-original-src",
            "data-lazy-src",
            "data-lazy",
            "data-lazyload",
            "data-src",
            "data-srcset",
            "data-poster",
            "data-image",
            "data-image-url",
            "data-thumb",
            "data-thumbnail",
            "data-echo",
            "data-cfsrc",
            "data-bg",
            "data-background",
            "data-background-image",
            "data-lazy-bg",
            "poster",
            "content",
            "srcset",
            "src"
        )

        for (attribute in attributes) {
            val raw = element.attr(attribute).trim()
            if (raw.isBlank()) continue
            if (attribute.contains("srcset")) {
                // srcset içindeki son aday çoğunlukla en yüksek çözünürlüklü afiştir.
                raw.split(',').asReversed().forEach { entry ->
                    result.add(entry.trim().substringBefore(' ').trim())
                }
            } else {
                result.add(raw)
            }
        }

        val styles = listOf(element.attr("style"), element.attr("data-style"))
        val backgroundRegex = Regex("""url\(\s*['"]?([^)'"]+)""")
        styles.forEach { style ->
            backgroundRegex.findAll(style).forEach { match ->
                match.groupValues.getOrNull(1)?.let(result::add)
            }
        }

        return result.mapNotNull(::cleanImageCandidate)
    }

    private fun cleanImageCandidate(raw: String): String? {
        var value = Parser.unescapeEntities(raw, false)
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()
            .trim('"', '\'')

        if (value.startsWith("https%3A", true) || value.startsWith("http%3A", true)) {
            value = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
        }

        val normalized = value.lowercase(Locale.ROOT)
        if (
            value.isBlank() ||
            normalized.startsWith("data:") ||
            normalized.startsWith("javascript:") ||
            normalized == "#" ||
            normalized == "about:blank" ||
            normalized.contains("placeholder") ||
            normalized.contains("no-image") ||
            normalized.contains("no_image") ||
            normalized.contains("default-poster") ||
            normalized.contains("loading") ||
            normalized.endsWith("/blank.gif")
        ) return null

        return value
    }

    private fun fixUrl(url: String): String {
        val cleaned = url.trim()
            .replace("&amp;", "&")
            .replace("\\/", "/")
        return when {
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> mainUrl + cleaned
            cleaned.startsWith("http://") || cleaned.startsWith("https://") -> cleaned
            else -> "$mainUrl/${cleaned.removePrefix("./")}"
        }
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }

    private fun cleanTitle(text: String): String {
        return text
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\s+DIZILER\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^\\s*DramaBox\\s*\\d+\\s*", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun normalizeSearch(text: String): String =
        text.lowercase()
            .replace('ı', 'i')
            .replace('ş', 's')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ö', 'o')
            .replace('ç', 'c')
            .replace(Regex("[^a-z0-9 ]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
}
