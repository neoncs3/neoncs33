package com.neoncs3

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Random

/**
 * HDFilmCehennemi - current public .land site integration.
 *
 * The previous .ws/.is implementation targeted the retired page structure.
 * The active catalogue uses article.item cards and a SetPlay player:
 * WordPress get_video_url -> SetPlay -> fastplay.
 *
 * The SetPlay/X-Sp request flow is implemented for the public web player.
 * It does not use or emulate the separate VIP app authentication API.
 */
class HDFilmCehennemi : MainAPI() {
    override var mainUrl = "https://www.hdfilmcehennemi.land"
    override var name = "HDFilmCehennemi"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        mainUrl to "Son Eklenenler",
        "$mainUrl/film/" to "Filmler",
        "$mainUrl/dizi/" to "Diziler",
        "$mainUrl/bolum/" to "Yeni Bölümler",
        "$mainUrl/populer-izle/" to "Popüler",
        "$mainUrl/boxset-izle/" to "Seriler"
    )

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private fun pageHeaders(referer: String = "$mainUrl/"): Map<String, String> =
        browserHeaders + mapOf("Referer" to referer)

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim()

    private fun absoluteUrl(raw: String?): String? {
        val value = raw.orEmpty().trim()
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        if (value.isBlank() || value.startsWith("data:", true)) return null
        return fixUrlNull(value)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = selectFirst("div.poster a[href], .poster a[href], a[href]") ?: return null
        val href = absoluteUrl(anchor.attr("href")) ?: return null
        val image = selectFirst("img")
        val title = firstNonBlank(
            selectFirst("h2.flbaslik")?.text(),
            selectFirst("h2, h3, .flbaslik, .title")?.text(),
            anchor.attr("title"),
            image?.attr("alt")
        ) ?: return null

        val poster = absoluteUrl(
            firstNonBlank(
                image?.attr("data-src"),
                image?.attr("data-lazy-src"),
                image?.attr("data-original"),
                image?.attr("src")
            )
        )

        return if (href.contains("/dizi/", true)) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val target = if (page <= 1) request.data else "$base/page/$page/"
        val document = app.get(
            target,
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document

        val items = document.select("article.item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get(
            "$mainUrl/?s=$encoded",
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document

        return document.select("article.item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    private fun parseEpisodes(
        document: org.jsoup.nodes.Document,
        seriesPoster: String?
    ): List<Episode> {
        val seen = HashSet<String>()
        val result = ArrayList<Episode>()

        val links = document.select("a[href]").filter { anchor ->
            val href = absoluteUrl(anchor.attr("href")).orEmpty()
            href.contains("/bolum/", true) ||
                anchor.text().contains("bölüm", true) ||
                anchor.attr("title").contains("bölüm", true)
        }

        for (anchor in links) {
            val episodeUrl = absoluteUrl(anchor.attr("href")) ?: continue
            if (!episodeUrl.contains("/bolum/", true) && !episodeUrl.contains("bolum", true)) continue
            if (!seen.add(episodeUrl)) continue

            val label = firstNonBlank(
                anchor.selectFirst("h2, h3, h4, .title")?.text(),
                anchor.attr("title"),
                anchor.text()
            ) ?: episodeUrl.substringAfterLast('/').replace('-', ' ')

            val combined = "$label $episodeUrl"
            val season = Regex("""(?i)(\d+)\s*[-.]?\s*sezon""")
                .find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val episode = Regex("""(?i)(\d+)\s*[-.]?\s*b[öo]l[üu]m""")
                .find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()

            result.add(newEpisode(episodeUrl) {
                name = label
                this.season = season
                this.episode = episode
                posterUrl = seriesPoster
            })
        }

        return result.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(
            url,
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document

        val title = firstNonBlank(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ) ?: return null

        val poster = absoluteUrl(
            firstNonBlank(
                document.selectFirst("meta[property=og:image]")?.attr("content"),
                document.selectFirst("meta[name=twitter:image]")?.attr("content"),
                document.selectFirst("article img, .poster img")?.attr("data-src"),
                document.selectFirst("article img, .poster img")?.attr("src")
            )
        )
        val description = firstNonBlank(
            document.selectFirst("meta[name=description]")?.attr("content"),
            document.selectFirst("meta[property=og:description]")?.attr("content"),
            document.selectFirst(".description, .film-aciklama, .ozet")?.text()
        )
        val tags = document.select("a[rel=tag], .genres a, .kategori a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val isSeries = url.contains("/dizi/", true)

        if (isSeries) {
            val episodes = parseEpisodes(document, poster)
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                posterUrl = poster
                plot = description
                this.tags = tags
            }
        }

        // /bolum/ pages are individual playable episode pages.
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            posterUrl = poster
            plot = description
            this.tags = tags
        }
    }

    /** FNV-1a 32-bit hash used by the current SetPlay X-Sp header. */
    private fun fnv1a(input: String): String {
        var hash = -2128831035
        for (byte in input.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= 16777619
        }
        return Integer.toUnsignedString(hash, 16)
    }

    private fun generateXSp(sp: String, spT: Long): String {
        val randomPart = java.lang.Long.toString(
            (2176782336.0 * Random().nextDouble()).toLong(),
            36
        )
        val hash = fnv1a("$sp|$spT|$randomPart")
        return "$spT.$randomPart.$hash"
    }

    private fun decodeBase64(value: String): ByteArray? {
        val normalized = value.trim()
            .replace('-', '+')
            .replace('_', '/')
            .replace("\\n", "")
            .replace("\\r", "")

        return runCatching {
            Base64.decode(normalized, Base64.DEFAULT)
        }.recoverCatching {
            Base64.decode(normalized, Base64.URL_SAFE or Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun extractAjaxUrl(response: String): String? {
        val jsonUrl = runCatching {
            val json = org.json.JSONObject(response)
            firstNonBlank(
                json.optJSONObject("data")?.optString("url"),
                json.optJSONObject("result")?.optString("url"),
                json.optString("url")
            )
        }.getOrNull()

        val raw = firstNonBlank(
            jsonUrl,
            Regex(""""url"\s*:\s*"([^"]+)"""")
                .find(response)?.groupValues?.getOrNull(1)
        ) ?: return null

        val value = raw.replace("\\/", "/")
            .replace("\\u002F", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        return absoluteUrl(value)
    }

    private suspend fun resolveSetPlay(
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(
            pageUrl,
            headers = pageHeaders(),
            referer = "$mainUrl/"
        ).document
        val html = document.html()

        val nonce = firstNonBlank(
            Regex(
                """(?is)window\.videoAjax\s*=\s*\{[\s\S]{0,800}?nonce\s*:\s*["']([^"']+)["']"""
            ).find(html)?.groupValues?.getOrNull(1),
            Regex("""(?i)\bnonce\s*[:=]\s*["']([^"']+)["']""")
                .find(html)?.groupValues?.getOrNull(1)
        ) ?: return false

        val postId = firstNonBlank(
            document.selectFirst("[data-post-id]")?.attr("data-post-id"),
            document.selectFirst("#playex")?.attr("data-post-id"),
            document.selectFirst(".player_sist")?.attr("data-post-id"),
            document.selectFirst("input[name=post_id]")?.attr("value")
        ) ?: return false

        val playerName = firstNonBlank(
            document.selectFirst("[data-player-name]")?.attr("data-player-name"),
            document.selectFirst("[data-player]")?.attr("data-player")
        ) ?: "SetPlay"

        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"
        val ajaxHeaders = pageHeaders(pageUrl) + mapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to mainUrl,
            "Accept" to "application/json, text/javascript, */*; q=0.01"
        )

        val ajaxResponse = runCatching {
            app.post(
                ajaxUrl,
                data = mapOf(
                    "action" to "get_video_url",
                    "nonce" to nonce,
                    "post_id" to postId,
                    "player_name" to playerName,
                    "part_key" to ""
                ),
                headers = ajaxHeaders,
                referer = pageUrl
            ).text
        }.getOrNull().orEmpty()

        val iframeUrl = extractAjaxUrl(ajaxResponse) ?: return false

        val iframeHtml = runCatching {
            app.get(
                iframeUrl,
                headers = pageHeaders(pageUrl),
                referer = pageUrl
            ).text
        }.getOrNull().orEmpty()
        if (iframeHtml.isBlank()) return false

        val frameMatch = Regex(
            """SPG\.cerceve\s*\(\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*\)""",
            RegexOption.IGNORE_CASE
        ).find(iframeHtml) ?: return false

        val encrypted = decodeBase64(frameMatch.groupValues[2]) ?: return false
        val key = decodeBase64(frameMatch.groupValues[3]) ?: return false
        if (encrypted.isEmpty() || key.isEmpty()) return false

        val fastplayUrl = String(
            CharArray(encrypted.size) { index ->
                ((encrypted[index].toInt() xor key[index % key.size].toInt()) and 0xFF).toChar()
            }
        ).trim()
        if (!fastplayUrl.startsWith("http://", true) &&
            !fastplayUrl.startsWith("https://", true)
        ) return false

        val fastplayHtml = runCatching {
            app.get(
                fastplayUrl,
                headers = pageHeaders(iframeUrl),
                referer = iframeUrl
            ).text
        }.getOrNull().orEmpty()
        if (fastplayHtml.isBlank()) return false

        val streamPath = firstNonBlank(
            Regex("""(?is)\bstream\s*:\s*["']([^"']+)["']""")
                .find(fastplayHtml)?.groupValues?.getOrNull(1),
            Regex("""(?is)["']stream["']\s*:\s*["']([^"']+)["']""")
                .find(fastplayHtml)?.groupValues?.getOrNull(1)
        ) ?: return false

        val sp = Regex("""(?is)["']sp["']\s*:\s*["']([^"']+)["']""")
            .find(fastplayHtml)?.groupValues?.getOrNull(1) ?: return false
        val spT = Regex("""(?is)["']spT["']\s*:\s*(\d+)""")
            .find(fastplayHtml)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false

        val manifestUrl = when {
            streamPath.startsWith("https://", true) || streamPath.startsWith("http://", true) ->
                streamPath
            streamPath.startsWith("//") -> "https:$streamPath"
            else -> "https://fastplay.mom/" + streamPath.trimStart('/')
        }

        val xSp = generateXSp(sp, spT)
        callback.invoke(
            newExtractorLink(
                source = name,
                name = "SetPlay",
                url = manifestUrl,
                type = ExtractorLinkType.M3U8
            ) {
                referer = fastplayUrl
                headers = mapOf(
                    "X-Sp" to xSp,
                    "Origin" to "https://fastplay.mom",
                    "Referer" to fastplayUrl,
                    "User-Agent" to browserHeaders["User-Agent"].orEmpty()
                )
                quality = Qualities.Unknown.value
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrls = data.split(";;")
            .map { it.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }

        for (pageUrl in pageUrls) {
            val resolved = runCatching {
                resolveSetPlay(pageUrl, callback)
            }.getOrDefault(false)
            if (resolved) return true
        }
        return false
    }
}
