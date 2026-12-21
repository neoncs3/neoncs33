package com.neoncs3

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * HDFilmCehennemi provider.
 *
 * Uses the current hdfilmcehennemi2.biz catalogue, its explicit search API
 * media type, film-collection pages, and the public videoPlayerData embeds.
 */
class HDFilmCehennemi : NeonMainAPI() {
    override var mainUrl = "https://www.hdfilmcehennemi2.biz"
    override var name = "HDFilmCehennemi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Yeni Eklenenler",        
        "$mainUrl/dizi-izle/" to "Diziler",
        "$mainUrl/kategori/tavsiye-filmleri-izle/" to "Tavsiye Filmler",
        "$mainUrl/tur/komedi-filmleri/" to "Komedi",
        "$mainUrl/tur/bilim-kurgu-filmleri-izle/" to "Bilim Kurgu",
        "$mainUrl/tur/fantastik-filmleri/" to "Fantastik",
        "$mainUrl/tur/romantik-filmler/" to "Romantik",
        "$mainUrl/tur/korku-filmleri/" to "Korku",
        "$mainUrl/tur/gerilim-filmleri/" to "Gerilim",
        "$mainUrl/ulke/kore-filmleri-izle/" to "Kore Yapımı"
    )

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private fun pageHeaders(referer: String = "$mainUrl/"): Map<String, String> =
        browserHeaders + ("Referer" to referer)

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim()

    private fun absoluteUrl(raw: String?, base: String = mainUrl): String? {
        val value = raw.orEmpty().trim()
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        if (value.isBlank() || value.startsWith("data:", true) || value.startsWith("javascript:", true)) {
            return null
        }
        val absolute = when {
            value.startsWith("https://", true) || value.startsWith("http://", true) -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> base.trimEnd('/') + value
            else -> base.trimEnd('/') + "/" + value
        }
        return fixUrlNull(absolute)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = if (tagName().equals("a", true)) {
            this
        } else {
            selectFirst("a[href]") ?: return null
        }
        val href = absoluteUrl(anchor.attr("href")) ?: return null

        // Collection landing pages are containers, not playable movies.
        if (href.contains("/seri-filmler/", true)) return null

        val image = selectFirst("img") ?: anchor.selectFirst("img")
        val title = firstNonBlank(
            selectFirst("h3, h2, .title")?.text(),
            anchor.selectFirst("h3, h2, .title")?.text(),
            anchor.attr("title"),
            image?.attr("alt"),
            anchor.text()
        ) ?: return null

        val poster = absoluteUrl(
            firstNonBlank(
                image?.attr("data-src"),
                image?.attr("data-lazy-src"),
                image?.attr("src"),
                image?.attr("data-original")
            )
        )

        val isSeries = href.contains("/dizi/", true)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
            }
        }
    }

    private fun collectionPageUrls(document: Document): List<String> {
        val collectionCards = document.select("a[class*=group/poster][href*='/seri-filmler/']")
        val source = if (collectionCards.isNotEmpty()) collectionCards else document.select("a[href*='/seri-filmler/']")
        return source
            .mapNotNull { absoluteUrl(it.attr("href")) }
            .filter { url ->
                val path = url.substringAfter("$mainUrl/").trim('/')
                path.startsWith("seri-filmler/", true) &&
                    path.removePrefix("seri-filmler/").isNotBlank()
            }
            .distinct()
            .take(10)
    }

    /**
     * The Seri Filmler index is a list of franchise cards. Each franchise
     * detail page contains the actual individual film cards. Flatten those
     * child films so CloudStream shows one poster per movie.
     */
    private suspend fun loadCollectionMovies(document: Document): List<SearchResponse> {
        val collectionUrls = collectionPageUrls(document)
        val results = LinkedHashMap<String, SearchResponse>()

        for (collectionUrl in collectionUrls) {
            val collectionDocument = runCatching {
                app.get(
                    collectionUrl,
                    headers = pageHeaders("$mainUrl/seri-filmler/"),
                    referer = "$mainUrl/seri-filmler/"
                ).document
            }.getOrNull() ?: continue

            collectionDocument.select("a[class*=group/poster][href]")
                .mapNotNull { it.toSearchResult() }
                .filterNot { it.url.contains("/seri-filmler/", true) }
                .forEach { result ->
                    results.putIfAbsent(result.url, result)
                }
        }

        // A fallback for a page variant that already exposes movie cards directly.
        if (results.isEmpty()) {
            document.select("a[class*=group/poster][href]")
                .mapNotNull { it.toSearchResult() }
                .filterNot { it.url.contains("/seri-filmler/", true) }
                .forEach { result -> results.putIfAbsent(result.url, result) }
        }

        return results.values.toList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val target = if (page <= 1) request.data else request.data + separator + "page=" + page

        val document = app.get(
            target,
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document

        val isCollectionIndex = request.data.trimEnd('/').endsWith("/seri-filmler", true)
        val items = if (isCollectionIndex) {
            loadCollectionMovies(document)
        } else {
            document.select("a[class*=group/poster][href]")
                .mapNotNull { it.toSearchResult() }
                .distinctBy { it.url }
        }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val normalizedQuery = query.trim()
        if (normalizedQuery.length < 2) return emptyList()

        val encoded = URLEncoder.encode(normalizedQuery, "UTF-8")
        val searchUrl = "$mainUrl/api/search?q=$encoded"
        val searchHeaders = pageHeaders() + mapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Accept" to "application/json, text/plain, */*"
        )

        // The site's working web/Nuvio search endpoint is GET. A POST can return
        // a non-empty error page, so do not treat that response as a search result.
        val responseText = runCatching {
            app.get(
                searchUrl,
                headers = searchHeaders,
                referer = "$mainUrl/",
                timeout = 15_000L
            ).text
        }.getOrElse {
            return emptyList()
        }

        val root = runCatching { JSONObject(responseText) }.getOrNull()
            ?: return emptyList()

        fun arrayFrom(value: Any?): JSONArray? {
            return when (value) {
                is JSONArray -> value
                is JSONObject -> value.optJSONArray("data")
                    ?: value.optJSONArray("results")
                    ?: value.optJSONArray("items")
                is String -> {
                    val raw = value.trim()
                    runCatching { JSONArray(raw) }.getOrNull()
                        ?: runCatching {
                            val nested = JSONObject(raw)
                            nested.optJSONArray("data")
                                ?: nested.optJSONArray("results")
                                ?: nested.optJSONArray("items")
                        }.getOrNull()
                }
                else -> null
            }
        }

        val rows = arrayFrom(root.opt("data"))
            ?: arrayFrom(root.opt("result"))
            ?: root.optJSONArray("results")
            ?: root.optJSONArray("items")
            ?: return emptyList()

        val results = ArrayList<SearchResponse>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val title = firstNonBlank(
                row.optString("title"),
                row.optString("name"),
                row.optString("original_title")
            ) ?: continue
            val slug = firstNonBlank(
                row.optString("slug"),
                row.optString("url"),
                row.optString("link")
            ) ?: continue
            val href = absoluteUrl(slug) ?: continue

            val contentType = firstNonBlank(
                row.optString("contentableType"),
                row.optString("contentable_type"),
                row.optString("type"),
                row.optString("media_type")
            ).orEmpty()

            // Current API returns TVSeries for series and ordinary film records
            // for movies. URL path is the fallback for older search responses.
            val normalizedType = contentType.lowercase()
            val isSeries = normalizedType.contains("series") ||
                normalizedType == "tv" ||
                normalizedType == "dizi" ||
                slug.trimStart('/').startsWith("dizi/", true) ||
                href.contains("/dizi/", true)

            val poster = absoluteUrl(
                firstNonBlank(
                    row.optString("posterUrl"),
                    row.optString("poster_url"),
                    row.optString("poster"),
                    row.optString("image"),
                    row.optString("cover")
                )
            )
            val year = firstNonBlank(
                row.optString("releaseYear"),
                row.optString("release_year"),
                row.optString("year")
            )?.take(4)?.toIntOrNull()
            val rating = firstNonBlank(
                row.optString("imdbRating"),
                row.optString("imdb_rating"),
                row.optString("rating")
            )

            val result = if (isSeries) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    posterUrl = poster
                    this.year = year
                    this.score = Score.from10(rating ?: "")
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    posterUrl = poster
                    this.year = year
                    this.score = Score.from10(rating ?: "")
                }
            }
            results.add(result)
        }

        return results.distinctBy { it.url }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun jsonLd(document: Document): JSONObject? {
        val raw = document.selectFirst("script[type=application/ld+json]")?.data()
            ?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { JSONObject(raw) }.getOrElse {
            runCatching { JSONArray(raw).optJSONObject(0) }.getOrNull()
        }
    }

    private fun jsonArrayStrings(value: Any?): List<String> {
        return when (value) {
            is JSONArray -> (0 until value.length()).mapNotNull { index ->
                value.opt(index)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            }
            is String -> listOf(value).filter { it.isNotBlank() }
            else -> emptyList()
        }
    }

    private fun parseEpisodes(document: Document, seriesPoster: String?): List<Episode> {
        val found = LinkedHashMap<String, Episode>()
        val anchors = document.select("a[href*='/sezon-'][href*='/bolum-']")

        for (anchor in anchors) {
            val episodeUrl = absoluteUrl(anchor.attr("href")) ?: continue
            val match = Regex("""/sezon-(\d+)/bolum-(\d+)""", RegexOption.IGNORE_CASE)
                .find(episodeUrl) ?: continue
            val season = match.groupValues.getOrNull(1)?.toIntOrNull() ?: 1
            val episode = match.groupValues.getOrNull(2)?.toIntOrNull() ?: continue
            val label = firstNonBlank(
                anchor.selectFirst("h3, h4, .title")?.text(),
                anchor.attr("title"),
                anchor.text()
            ) ?: "$season. Sezon $episode. Bölüm"

            if (!found.containsKey(episodeUrl)) {
                found[episodeUrl] = newEpisode(episodeUrl) {
                    name = label
                    this.season = season
                    this.episode = episode
                    posterUrl = seriesPoster
                }
            }
        }

        return found.values.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(
            url,
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document

        val ld = jsonLd(document)
        val ldType = firstNonBlank(ld?.optString("@type"))
            .orEmpty()
        val isSeries = url.contains("/dizi/", true) ||
            ldType.contains("TVSeries", true) ||
            ldType.contains("TVEpisode", true) ||
            ld?.has("numberOfSeasons") == true

        val title = firstNonBlank(
            document.selectFirst("h1")?.text(),
            ld?.optString("name"),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ) ?: return null

        val poster = absoluteUrl(
            firstNonBlank(
                ld?.optString("image"),
                document.selectFirst("meta[property=og:image]")?.attr("content"),
                document.selectFirst("meta[name=twitter:image]")?.attr("content"),
                document.selectFirst("img[alt]")?.attr("src"),
                document.selectFirst("img[alt]")?.attr("data-src")
            )
        )

        val description = firstNonBlank(
            ld?.optString("description"),
            document.selectFirst("meta[name=description]")?.attr("content"),
            document.selectFirst("meta[property=og:description]")?.attr("content"),
            document.selectFirst(".description, .content-description, .ozet")?.text()
        )

        val releaseDate = firstNonBlank(
            ld?.optString("dateCreated"),
            ld?.optString("datePublished"),
            ld?.optString("startDate"),
            document.selectFirst("[class*=year]")?.text()
        )
        val year = Regex("""(19|20)\d{2}""").find(releaseDate.orEmpty())
            ?.value?.toIntOrNull()

        val rating = firstNonBlank(
            ld?.optJSONObject("aggregateRating")?.optString("ratingValue"),
            document.selectFirst("[itemprop=ratingValue]")?.attr("content"),
            document.selectFirst(".imdb, .rating")?.text()
        )

        val tags = jsonArrayStrings(ld?.opt("genre"))
            .ifEmpty {
                document.select("a[href*='/tur/'], a[href*='/genre/'], .genres a")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }
            }
            .distinct()

        val actors = mutableListOf<Actor>()
        val actorValue = ld?.opt("actor")
        when (actorValue) {
            is JSONArray -> {
                for (index in 0 until actorValue.length()) {
                    val actor = actorValue.optJSONObject(index) ?: continue
                    val actorName = firstNonBlank(actor.optString("name")) ?: continue
                    actors.add(Actor(name = actorName))
                }
            }
            is JSONObject -> {
                firstNonBlank(actorValue.optString("name"))?.let {
                    actors.add(Actor(name = it))
                }
            }
        }

        if (isSeries) {
            val episodes = parseEpisodes(document, poster)
            val response = newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                posterUrl = poster
                plot = description
                this.year = year
                this.tags = tags
                this.score = Score.from10(rating ?: "")
                if (actors.isNotEmpty()) addActors(actors)
            }
            return neonEnrichResponse(response, document, url)
        }

        val response = newMovieLoadResponse(title, url, TvType.Movie, url) {
            posterUrl = poster
            plot = description
            this.year = year
            this.tags = tags
            this.score = Score.from10(rating ?: "")
            if (actors.isNotEmpty()) addActors(actors)
        }
        return neonEnrichResponse(response, document, url)
    }

    private fun extractSingleQuotedArgument(source: String, marker: String): String? {
        val start = source.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        val output = StringBuilder()

        while (index < source.length) {
            val current = source[index]
            if (current == '\\' && index + 1 < source.length) {
                output.append(current)
                output.append(source[index + 1])
                index += 2
            } else if (current == '\'') {
                return output.toString()
            } else {
                output.append(current)
                index++
            }
        }
        return null
    }

    /** Decodes JavaScript string literal escapes before JSON parsing. */
    private fun unescapeJsString(value: String): String {
        val output = StringBuilder(value.length)
        var index = 0

        while (index < value.length) {
            val current = value[index]
            if (current != '\\' || index + 1 >= value.length) {
                output.append(current)
                index++
                continue
            }

            val next = value[index + 1]
            when (next) {
                'u' -> {
                    if (index + 5 < value.length) {
                        val code = value.substring(index + 2, index + 6).toIntOrNull(16)
                        if (code != null) {
                            output.append(code.toChar())
                            index += 6
                        } else {
                            output.append(next)
                            index += 2
                        }
                    } else {
                        output.append(next)
                        index += 2
                    }
                }
                'x' -> {
                    if (index + 3 < value.length) {
                        val code = value.substring(index + 2, index + 4).toIntOrNull(16)
                        if (code != null) {
                            output.append(code.toChar())
                            index += 4
                        } else {
                            output.append(next)
                            index += 2
                        }
                    } else {
                        output.append(next)
                        index += 2
                    }
                }
                'n' -> { output.append('\n'); index += 2 }
                'r' -> { output.append('\r'); index += 2 }
                't' -> { output.append('\t'); index += 2 }
                'b' -> { output.append('\b'); index += 2 }
                'f' -> { output.append('\u000C'); index += 2 }
                '\\', '/', '\'', '"', '&' -> { output.append(next); index += 2 }
                else -> { output.append(next); index += 2 }
            }
        }

        return output.toString()
    }

    private fun decodeTemplate(value: String): String? {
        val normalized = value.trim()
        return runCatching {
            String(Base64.decode(normalized, Base64.DEFAULT), Charsets.UTF_8)
        }.recoverCatching {
            String(Base64.decode(normalized, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun playerOrigin(url: String): String {
        return runCatching {
            val uri = java.net.URI(url)
            uri.scheme + "://" + uri.host
        }.getOrDefault(mainUrl)
    }

    private fun buildPlayerHeaders(playerUrl: String): Map<String, String> {
        val origin = playerOrigin(playerUrl)
        return browserHeaders + mapOf(
            "Referer" to playerUrl,
            "Origin" to origin
        )
    }

    private suspend fun createStreamLink(
        streamUrl: String,
        playerUrl: String,
        serviceName: String,
        languageLabel: String,
        qualityLabel: String,
        callback: (ExtractorLink) -> Unit,
        forceHls: Boolean = false
    ) {
        var url = absoluteUrl(streamUrl, playerOrigin(playerUrl)) ?: return
        val path = url.substringBefore('?').substringBefore('#')
        val isMp4 = path.endsWith(".mp4", true)
        val isHls = !isMp4 && (forceHls || path.endsWith(".m3u8", true) ||
            path.endsWith(".txt", true) || url.contains("master.txt", true) ||
            url.contains("manifest", true))
        if (isHls && !path.endsWith(".m3u8", true) && !url.contains('#')) {
            url += "#.m3u8"
        }
        val type = if (isHls && !isMp4) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }
        val label = listOf(serviceName, languageLabel, qualityLabel)
            .filter { it.isNotBlank() }
            .joinToString(" ")

        callback(
            newExtractorLink(
                source = name,
                name = label.ifBlank { serviceName },
                url = url,
                type = type
            ) {
                referer = playerUrl
                headers = buildPlayerHeaders(playerUrl)
                quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun resolveVidLoad(
        playerUrl: String,
        pageUrl: String,
        serviceName: String,
        languageLabel: String,
        qualityLabel: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(
                playerUrl,
                headers = pageHeaders(pageUrl),
                referer = pageUrl
            ).text
        }.getOrNull().orEmpty()
        if (html.isBlank()) return false

        val rawConfig = extractSingleQuotedArgument(html, "JSON.parse('")
        val configText = rawConfig?.let(::unescapeJsString)
        val config = configText?.let { runCatching { JSONObject(it) }.getOrNull() }

        val streamUrl = firstNonBlank(
            config?.optString("file"),
            config?.optJSONArray("sources")?.optJSONObject(0)?.optString("file")
        ) ?: Regex("""(?is)(?:file|src)\s*[:=]\s*["'](https?://[^"']+\.(?:m3u8|mp4)[^"']*)["']""")
            .find(unescapeJsString(html))?.groupValues?.getOrNull(1)
            ?: return false

        // Some VidLoad pages expose subtitle tracks alongside the HLS file.
        val tracks = config?.optJSONArray("tracks")
        if (tracks != null) {
            for (index in 0 until tracks.length()) {
                val track = tracks.optJSONObject(index) ?: continue
                val trackUrl = absoluteUrl(track.optString("file"), playerUrl) ?: continue
                if (!trackUrl.startsWith("http", true)) continue
                val kind = track.optString("kind")
                if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) {
                    continue
                }
                val label = firstNonBlank(track.optString("label")) ?: "Türkçe"
                subtitleCallback(newSubtitleFile(label, trackUrl))
            }
        }

        createStreamLink(
            streamUrl,
            playerUrl,
            serviceName.ifBlank { "VidLoad" },
            languageLabel,
            qualityLabel,
            callback,
            forceHls = true
        )
        return true
    }

    private suspend fun resolveVidMoly(
        playerUrl: String,
        pageUrl: String,
        serviceName: String,
        languageLabel: String,
        qualityLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val target = playerUrl.replace(
            Regex("""(?i)^(https?://)(?:www\.)?vidmoly\.(?:to|me|net|org|sx)/"""),
            "$1vidmoly.biz/"
        )
        val html = runCatching {
            app.get(
                target,
                headers = buildPlayerHeaders(pageUrl),
                referer = pageUrl
            ).text
        }.getOrNull().orEmpty()
        if (html.isBlank()) return false

        val decoded = unescapeJsString(html).replace("\\/", "/")
        val streamUrl = Regex(
            """(?is)sources\s*:\s*\[\s*\{\s*file\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""
        ).find(decoded)?.groupValues?.getOrNull(1)
            ?: Regex("""(?is)file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
                .find(decoded)?.groupValues?.getOrNull(1)
            ?: return false

        createStreamLink(
            streamUrl,
            target,
            serviceName.ifBlank { "VidMoly" },
            languageLabel,
            qualityLabel,
            callback,
            forceHls = true
        )
        return true
    }

    private suspend fun resolveGenericPlayer(
        playerUrl: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val wrapped: (ExtractorLink) -> Unit = {
            found = true
            callback(it)
        }

        // Let CloudStream's built-in extractors handle supported third-party embeds.
        runCatching {
            loadExtractor(playerUrl, pageUrl, subtitleCallback, wrapped)
        }
        if (found) return true

        val html = runCatching {
            app.get(
                playerUrl,
                headers = pageHeaders(pageUrl),
                referer = pageUrl
            ).text
        }.getOrNull().orEmpty()
        if (html.isBlank()) return false

        val normalized = unescapeJsString(html)
            .replace("\\/", "/")
            .replace("\\u0026", "&")
        val streamUrl = Regex(
            """https?://[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?""",
            RegexOption.IGNORE_CASE
        ).find(normalized)?.value ?: return false

        createStreamLink(
            streamUrl,
            playerUrl,
            "Alternatif",
            "",
            "",
            callback
        )
        return true
    }

    private suspend fun resolvePlayer(
        playerUrl: String,
        pageUrl: String,
        serviceName: String,
        languageLabel: String,
        qualityLabel: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return when {
            playerUrl.contains("vidload.top", true) ->
                resolveVidLoad(
                    playerUrl, pageUrl, serviceName, languageLabel, qualityLabel,
                    subtitleCallback, callback
                )
            playerUrl.contains("vidmoly", true) ->
                resolveVidMoly(
                    playerUrl, pageUrl, serviceName, languageLabel, qualityLabel, callback
                )
            else ->
                resolveGenericPlayer(playerUrl, pageUrl, subtitleCallback, callback)
        }
    }

    private fun extractPlayerJson(document: Document): JSONObject? {
        val xData = document.selectFirst("[data-video-player]")?.attr("x-data").orEmpty()
        val candidates = listOf(xData, document.html())

        for (candidate in candidates) {
            val raw = extractSingleQuotedArgument(candidate, "JSON.parse('") ?: continue
            val decoded = unescapeJsString(raw)
            val json = runCatching { JSONObject(decoded) }.getOrNull()
            if (json != null) return json
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrls = data.split(";;")
            .map { it.trim() }
            .filter { it.startsWith("https://", true) || it.startsWith("http://", true) }

        var found = false
        for (pageUrl in pageUrls) {
            val document = runCatching {
                app.get(
                    pageUrl,
                    headers = pageHeaders(),
                    referer = "$mainUrl/"
                ).document
            }.getOrNull() ?: continue

            val playerData = extractPlayerJson(document)
            if (playerData == null) {
                // Fallback for direct iframes on older or alternate page templates.
                val iframes = document.select("iframe[src], iframe[data-src]")
                    .mapNotNull { iframe ->
                        absoluteUrl(firstNonBlank(iframe.attr("data-src"), iframe.attr("src")), pageUrl)
                    }
                    .distinct()
                for (iframeUrl in iframes.take(6)) {
                    val resolved = runCatching {
                        resolveGenericPlayer(iframeUrl, pageUrl, subtitleCallback) { link ->
                            found = true
                            callback(link)
                        }
                    }.getOrDefault(false)
                    found = found || resolved
                }
                if (!found) {
                    val commonResolved = runCatching {
                        neonResolveLinkCandidates(
                            candidates = listOf(pageUrl),
                            sourceName = name,
                            subtitleCallback = subtitleCallback,
                            callback = { link ->
                                found = true
                                callback(link)
                            },
                            maxDepth = 2,
                            referer = pageUrl
                        )
                    }.getOrDefault(false)
                    found = found || commonResolved
                }
                continue
            }

            val keys = playerData.keys()
            val seenEmbeds = HashSet<String>()
            var playerCount = 0

            while (keys.hasNext() && playerCount < 10) {
                val languageKey = keys.next()
                val entries = playerData.optJSONArray(languageKey) ?: continue
                val languageLabel = when (languageKey.lowercase()) {
                    "dual" -> "Dublaj & Altyazı"
                    "dub", "dublaj", "tr-dublaj" -> "Türkçe Dublaj"
                    "tr", "sub", "altyazi", "tr-altyazi" -> "Türkçe Altyazı"
                    "en", "eng" -> "İngilizce"
                    else -> languageKey
                }

                for (index in 0 until entries.length()) {
                    if (playerCount >= 10) break
                    val entry = entries.optJSONObject(index) ?: continue
                    val link = firstNonBlank(entry.optString("link")) ?: continue
                    val template = firstNonBlank(entry.optString("template")) ?: continue
                    val slug = firstNonBlank(entry.optString("slug")).orEmpty()
                    val serviceName = firstNonBlank(entry.optString("service_name")) ?: "Player"
                    val qualityLabel = firstNonBlank(entry.optString("quality")) ?: ""

                    val templateHtml = decodeTemplate(template) ?: continue
                    val iframeHtml = templateHtml
                        .replace("{url}", link)
                        .replace("{slug}", slug)

                    val iframeSource = Regex(
                        """(?:data-src|src)\s*=\s*["']([^"']+)["']""",
                        RegexOption.IGNORE_CASE
                    ).find(iframeHtml)?.groupValues?.getOrNull(1) ?: continue

                    val playerUrl = absoluteUrl(iframeSource, mainUrl) ?: continue
                    if (!playerUrl.startsWith("http", true) || !seenEmbeds.add(playerUrl)) continue
                    playerCount++

                    val resolved = runCatching {
                        resolvePlayer(
                            playerUrl,
                            pageUrl,
                            serviceName,
                            languageLabel,
                            qualityLabel,
                            subtitleCallback
                        ) { linkResult ->
                            found = true
                            callback(linkResult)
                        }
                    }.getOrDefault(false)
                    found = found || resolved
                }
            }

            if (!found) {
                val commonResolved = runCatching {
                    neonResolveLinkCandidates(
                        candidates = listOf(pageUrl),
                        sourceName = name,
                        subtitleCallback = subtitleCallback,
                        callback = { link ->
                            found = true
                            callback(link)
                        },
                        maxDepth = 2,
                        referer = pageUrl
                    )
                }.getOrDefault(false)
                found = found || commonResolved
            }
        }

        return found
    }
}
