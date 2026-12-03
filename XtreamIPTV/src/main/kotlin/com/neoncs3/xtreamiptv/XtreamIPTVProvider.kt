package com.neoncs3.xtreamiptv

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.io.IOException
import javax.net.ssl.SSLException

class XtreamIPTVProvider : MainAPI() {
    private val appContext: Context
        get() = XtreamProfileStore.context()
    override var mainUrl = "https://xtream.neoncs.invalid"
    override var name = "Xtream IPTV"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Live, TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    override val mainPage = mainPageOf(
        "$mainUrl/catalog/live" to "Canlı TV",
        "$mainUrl/catalog/movies" to "Filmler",
        "$mainUrl/catalog/series" to "Diziler"
    )

    private data class CacheItem(val savedAt: Long, val body: String)
    private val apiCache = ConcurrentHashMap<String, CacheItem>()
    private val cacheTtlMs = 60_000L
    private val pageSize = 60

    private data class Route(
        val profileId: String,
        val kind: String,
        val id: String,
        val extension: String,
        val title: String,
        val poster: String
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun dec(value: String?): String =
        runCatching { URLDecoder.decode(value.orEmpty(), "UTF-8") }.getOrDefault("")

    private fun queryMap(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split("&")
            .filter { it.isNotBlank() }
            .associate { part ->
                dec(part.substringBefore("=")) to dec(part.substringAfter("=", ""))
            }

    private fun routeUrl(
        profile: XtreamProfile,
        kind: String,
        id: String,
        extension: String,
        title: String,
        poster: String?
    ): String {
        val query = listOf(
            "ext" to extension,
            "name" to title,
            "poster" to poster.orEmpty()
        ).joinToString("&") { (key, value) -> "$key=${enc(value)}" }
        return "xtream://${profile.id}/$kind/$id?$query"
    }

    private fun parseRoute(raw: String): Route? {
        return runCatching {
            val uri = URI(raw)
            if (!uri.scheme.equals("xtream", true)) return null
            val profileId = uri.host ?: return null
            val parts = uri.path.orEmpty().trim('/').split('/')
            if (parts.size < 2) return null
            val kind = parts[0]
            val id = parts[1]
            if (kind !in setOf("live", "movie", "series", "episode")) return null
            if (!id.matches(Regex("[A-Za-z0-9_-]+"))) return null
            val query = queryMap(uri)
            Route(
                profileId = profileId,
                kind = kind,
                id = id,
                extension = query["ext"].orEmpty().ifBlank {
                    if (kind == "live") "ts" else "mp4"
                },
                title = query["name"].orEmpty().ifBlank { "IPTV" },
                poster = query["poster"].orEmpty()
            )
        }.getOrNull()
    }

    private fun profileOrThrow(): XtreamProfile {
        return XtreamProfileStore.active(appContext)
            ?: throw ErrorLoadingException(
                "Xtream IPTV hesabı eklenmemiş. Eklentinin ayarlarından Profil Ekle bölümünü aç."
            )
    }

    private fun apiUrl(profile: XtreamProfile, action: String?, extra: Map<String, String> = emptyMap()): String {
        val params = linkedMapOf(
            "username" to profile.username,
            "password" to profile.password
        )
        if (!action.isNullOrBlank()) params["action"] = action
        params.putAll(extra)
        val query = params.entries.joinToString("&") { (key, value) ->
            "${enc(key)}=${enc(value)}"
        }
        return "${profile.server}/player_api.php?$query"
    }

    private suspend fun apiText(
        profile: XtreamProfile,
        action: String?,
        extra: Map<String, String> = emptyMap()
    ): String {
        val cacheKey = profile.id + "|" + profile.server + "|" + profile.username + "|" + profile.password.hashCode() + "|" + action.orEmpty() + "|" +
            extra.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        val now = System.currentTimeMillis()
        apiCache[cacheKey]?.takeIf { now - it.savedAt < cacheTtlMs }?.let { return it.body }

        val response = try {
            app.get(
                apiUrl(profile, action, extra),
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to profile.server.trimEnd('/') + "/"
                ),
                timeout = 25
            )
        } catch (error: Exception) {
            val causes = generateSequence(error as Throwable?) { it.cause }.take(8).toList()
            val message = when {
                causes.any { it is UnknownHostException } ->
                    "IPTV sunucusunun adresi bulunamadı. URL ve DNS ayarını kontrol et."
                causes.any { it is SocketTimeoutException } ->
                    "IPTV sunucusu zamanında yanıt vermedi. Sunucu yoğun veya erişim engelli olabilir."
                causes.any { it is SSLException } ->
                    "IPTV sunucusunun HTTPS sertifikasıyla bağlantı kurulamadı. Sağlayıcının verdiği http/https adresini kontrol et."
                causes.any { it is IOException } ->
                    "IPTV sunucusuna ağ bağlantısı kurulamadı. Sunucu adresini ve internet bağlantısını kontrol et."
                else ->
                    "IPTV isteği başarısız oldu (${error.javaClass.simpleName}). Sunucu adresini kontrol et."
            }
            throw ErrorLoadingException(message)
        }

        if (response.code !in 200..299) {
            val message = when (response.code) {
                401, 403 -> "IPTV sunucusu erişimi reddetti (HTTP ${response.code}). Hesap, IP izni veya abonelik durumunu kontrol et."
                404 -> "player_api.php bulunamadı (HTTP 404). Sunucu alanına yalnızca sağlayıcının ana Xtream adresini yaz."
                else -> "IPTV sunucusu HTTP ${response.code} yanıtı verdi."
            }
            throw ErrorLoadingException(message)
        }

        val body = response.text.removePrefix("\uFEFF").trim()
        if (body.isBlank()) throw ErrorLoadingException("IPTV sunucusu boş yanıt döndürdü.")
        apiCache[cacheKey] = CacheItem(now, body)
        return body
    }

    private fun parseApiArray(raw: String, action: String): JSONArray {
        runCatching { return JSONArray(raw) }
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw ErrorLoadingException("IPTV sunucusu $action için JSON olmayan bir yanıt döndürdü.")
        }

        val keys = when (action) {
            "get_live_categories", "get_series_categories", "get_vod_categories" ->
                listOf("categories", "data", "results", "result", "items")
            "get_live_streams" ->
                listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
            "get_vod_streams" ->
                listOf("streams", "vod_streams", "movies", "data", "results", "result", "items")
            "get_series" ->
                listOf("series", "data", "results", "result", "items")
            else -> listOf("data", "results", "result", "items")
        }

        val containers = buildList {
            add(root)
            root.optJSONObject("data")?.let(::add)
            root.optJSONObject("result")?.let(::add)
        }
        for (container in containers) {
            for (key in keys) {
                container.optJSONArray(key)?.let { return it }
            }
        }

        val authInfo = root.optJSONObject("user_info")
        val auth = authInfo?.opt("auth")?.toString()
        if (auth == "0" || auth.equals("false", true)) {
            throw ErrorLoadingException("IPTV kullanıcı adı veya şifresi sunucu tarafından reddedildi.")
        }
        val message = root.optString("message").ifBlank {
            root.optString("error").ifBlank {
                root.optString("detail")
            }
        }
        throw ErrorLoadingException(
            message.takeIf { it.isNotBlank() }
                ?: "IPTV sunucusu $action için liste döndürmedi. Gelen yanıt biçimi desteklenmiyor."
        )
    }

    private suspend fun apiArray(
        profile: XtreamProfile,
        action: String,
        extra: Map<String, String> = emptyMap()
    ): JSONArray = parseApiArray(apiText(profile, action, extra), action)

    private suspend fun apiObject(
        profile: XtreamProfile,
        action: String,
        extra: Map<String, String> = emptyMap()
    ): JSONObject {
        val raw = apiText(profile, action, extra)
        return runCatching { JSONObject(raw) }
            .getOrElse { throw ErrorLoadingException("IPTV sunucusundan ayrıntı bilgisi okunamadı.") }
    }


    private suspend fun validateAccount(profile: XtreamProfile) {
        val raw = apiText(profile, null)
        val info = runCatching { JSONObject(raw).optJSONObject("user_info") }.getOrNull()
            ?: return
        val auth = info.opt("auth")?.toString()
        if (auth == "0" || auth.equals("false", true)) {
            throw ErrorLoadingException("IPTV kullanıcı adı veya şifresi hatalı ya da hesap devre dışı.")
        }
        val status = jsonText(info, "status").lowercase()
        if (status in setOf("disabled", "expired", "banned", "inactive", "blocked")) {
            throw ErrorLoadingException("IPTV hesabının durumu: $status. Sağlayıcından abonelik durumunu kontrol etmesini iste.")
        }
    }

    private fun jsonText(item: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = item.optString(key, "").trim()
            if (value.isNotBlank() && value != "null") return value
        }
        return ""
    }

    private fun categoryNameMap(categories: JSONArray): Map<String, String> {
        val output = LinkedHashMap<String, String>()
        for (i in 0 until categories.length()) {
            val category = categories.optJSONObject(i) ?: continue
            val id = jsonText(category, "category_id", "id")
            val title = jsonText(category, "category_name", "name")
            if (id.isNotBlank() && title.isNotBlank()) output[id] = title
        }
        return output
    }

    private fun createSearchResponse(
        profile: XtreamProfile,
        kind: String,
        item: JSONObject,
        fallbackCategory: String? = null
    ): SearchResponse? {
        val id = when (kind) {
            "live", "movie" -> jsonText(item, "stream_id", "id")
            "series" -> jsonText(item, "series_id", "id")
            else -> ""
        }
        if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]+"))) return null

        val title = jsonText(item, "name", "title").ifBlank { "$fallbackCategory $id" }
        val poster = jsonText(item, "stream_icon", "cover", "movie_image")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val extension = jsonText(item, "container_extension").ifBlank {
            if (kind == "live") "ts" else "mp4"
        }.lowercase()
        val route = routeUrl(profile, kind, id, extension, title, poster)

        return when (kind) {
            "live" -> newLiveSearchResponse(title, route, TvType.Live) {
                posterUrl = poster
            }
            "movie" -> newMovieSearchResponse(title, route, TvType.Movie) {
                posterUrl = poster
            }
            "series" -> newTvSeriesSearchResponse(title, route, TvType.TvSeries) {
                posterUrl = poster
            }
            else -> null
        }
    }

    private fun diagnosticPage(message: String): HomePageResponse {
        val shortMessage = message.replace(Regex("\\s+"), " ").take(150)
        val item = newMovieSearchResponse(
            "IPTV Hata: $shortMessage",
            "xtream-error://\${enc(message)}",
            TvType.Movie
        )
        return newHomePageResponse(
            listOf(HomePageList("Bağlantı Tanısı", listOf(item), false)),
            false
        )
    }

    private suspend fun cataloguePage(
        profile: XtreamProfile,
        kind: String,
        page: Int,
        sectionName: String
    ): HomePageResponse {
        val categoryAction: String
        val streamAction: String
        when (kind) {
            "live" -> {
                categoryAction = "get_live_categories"
                streamAction = "get_live_streams"
            }
            "movies" -> {
                categoryAction = "get_vod_categories"
                streamAction = "get_vod_streams"
            }
            else -> {
                categoryAction = "get_series_categories"
                streamAction = "get_series"
            }
        }

        // Category endpoints are optional on some Xtream clones. Still show
        // the content list if the corresponding category action is unsupported.
        val categoryNames = try {
            categoryNameMap(apiArray(profile, categoryAction))
        } catch (_: ErrorLoadingException) {
            emptyMap()
        }
        val streams = apiArray(profile, streamAction)
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()

        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val categoryId = jsonText(item, "category_id")
            val title = categoryNames[categoryId]
                ?: if (categoryNames.isEmpty()) sectionName else "Diğer"
            grouped.getOrPut(title) { mutableListOf() }.add(item)
        }

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val homeLists = mutableListOf<HomePageList>()
        var hasNext = false

        grouped.forEach { (category, items) ->
            val pageItems = items.drop(offset).take(pageSize)
            if (pageItems.isNotEmpty()) {
                val responses = pageItems.mapNotNull { item ->
                    createSearchResponse(profile, if (kind == "movies") "movie" else kind, item, category)
                }
                if (responses.isNotEmpty()) homeLists.add(HomePageList(category, responses, false))
            }
            if (items.size > offset + pageSize) hasNext = true
        }

        if (homeLists.isEmpty()) {
            throw ErrorLoadingException(
                "$sectionName listesi boş veya tanınmayan biçimde döndü (API: $streamAction, kayıt: ${streams.length()})."
            )
        }

        return newHomePageResponse(homeLists, hasNext)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val profile = profileOrThrow()
            validateAccount(profile)
            val kind = when {
                request.data.endsWith("/catalog/live") -> "live"
                request.data.endsWith("/catalog/movies") -> "movies"
                request.data.endsWith("/catalog/series") -> "series"
                else -> "live"
            }
            val label = when (kind) {
                "live" -> "Canlı TV"
                "movies" -> "Filmler"
                else -> "Diziler"
            }
            cataloguePage(profile, kind, page, label)
        } catch (error: ErrorLoadingException) {
            diagnosticPage(error.message ?: "IPTV ana sayfası yüklenemedi.")
        } catch (error: Exception) {
            diagnosticPage("Beklenmeyen hata: ${error.javaClass.simpleName}")
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val profile = profileOrThrow()
        validateAccount(profile)
        val results = mutableListOf<SearchResponse>()

        val actions = listOf(
            "live" to "get_live_streams",
            "movie" to "get_vod_streams",
            "series" to "get_series"
        )

        for ((kind, action) in actions) {
            val items = runCatching { apiArray(profile, action) }.getOrNull() ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val title = jsonText(item, "name", "title")
                if (title.contains(q, ignoreCase = true)) {
                    createSearchResponse(profile, kind, item)?.let(results::add)
                }
            }
        }
        return results
    }

    private fun routeFromEpisode(
        profile: XtreamProfile,
        item: JSONObject,
        seriesPoster: String,
        seasonFallback: Int,
        episodeFallback: Int
    ): Episode? {
        val id = jsonText(item, "id", "stream_id")
        if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]+"))) return null
        val title = jsonText(item, "title", "name")
            .ifBlank { "Bölüm $episodeFallback" }
        val extension = jsonText(item, "container_extension").ifBlank { "mp4" }.lowercase()
        val poster = jsonText(item, "movie_image", "cover")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: seriesPoster
        val number = item.optInt("episode_num", item.optInt("episode_number", episodeFallback))
        val season = item.optInt("season", seasonFallback)
        val data = routeUrl(profile, "episode", id, extension, title, poster)

        return newEpisode(data) {
            name = title
            this.season = season
            episode = number
            posterUrl = poster
        }
    }

    private fun yearFrom(raw: String): Int? =
        Regex("""(?:19|20)\d{2}""").find(raw)?.value?.toIntOrNull()

    override suspend fun load(url: String): LoadResponse {
        if (url.startsWith("xtream-error://")) {
            throw ErrorLoadingException(dec(url.substringAfter("xtream-error://")))
        }
        val route = parseRoute(url) ?: throw ErrorLoadingException("Xtream içerik adresi geçersiz.")
        val profile = XtreamProfileStore.byId(appContext, route.profileId)
            ?: throw ErrorLoadingException("Bu içeriğin bağlı olduğu IPTV profili silinmiş.")

        return when (route.kind) {
            "live" -> newLiveStreamLoadResponse(route.title, url, url) {
                posterUrl = route.poster.takeIf { it.isNotBlank() }
            }

            "movie" -> {
                val root = apiObject(profile, "get_vod_info", mapOf("vod_id" to route.id))
                val info = root.optJSONObject("info") ?: JSONObject()
                val movieData = root.optJSONObject("movie_data") ?: JSONObject()
                val title = jsonText(movieData, "name").ifBlank { route.title }
                val poster = jsonText(info, "movie_image", "cover_big")
                    .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    ?: route.poster

                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    posterUrl = poster.takeIf { it.isNotBlank() }
                    plot = jsonText(info, "plot", "description").takeIf { it.isNotBlank() }
                    year = yearFrom(jsonText(info, "releasedate", "releaseDate"))
                }
            }

            "series" -> {
                val root = apiObject(profile, "get_series_info", mapOf("series_id" to route.id))
                val info = root.optJSONObject("info") ?: JSONObject()
                val title = jsonText(info, "name").ifBlank { route.title }
                val poster = jsonText(info, "cover", "movie_image")
                    .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                    ?: route.poster
                val episodesObject = root.optJSONObject("episodes") ?: JSONObject()
                val episodes = mutableListOf<Episode>()
                val seasonKeys = episodesObject.keys().asSequence()
                    .toList()
                    .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }

                for (seasonKey in seasonKeys) {
                    val seasonArray = episodesObject.optJSONArray(seasonKey) ?: continue
                    val seasonNumber = seasonKey.toIntOrNull() ?: 1
                    for (index in 0 until seasonArray.length()) {
                        val episode = seasonArray.optJSONObject(index) ?: continue
                        routeFromEpisode(profile, episode, poster, seasonNumber, index + 1)
                            ?.let(episodes::add)
                    }
                }

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    posterUrl = poster.takeIf { it.isNotBlank() }
                    plot = jsonText(info, "plot", "description").takeIf { it.isNotBlank() }
                    year = yearFrom(jsonText(info, "releaseDate", "release_date"))
                }
            }

            else -> throw ErrorLoadingException("Xtream içerik türü desteklenmiyor.")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val route = parseRoute(data) ?: return false
        val profile = XtreamProfileStore.byId(appContext, route.profileId) ?: return false
        val safeId = route.id
        val user = Uri.encode(profile.username)
        val password = Uri.encode(profile.password)
        val extension = route.extension.takeIf {
            it.matches(Regex("[A-Za-z0-9]+"))
        } ?: if (route.kind == "live") "ts" else "mp4"

        // Xtream panels do not all expose the same live-stream format.
        // Prefer the format supplied by the panel, then offer TS and HLS fallbacks.
        val extensions = if (route.kind == "live") {
            listOf(extension, "ts", "m3u8").distinct()
        } else {
            listOf(extension)
        }

        val referer = profile.server.trimEnd('/') + "/"
        extensions.forEach { streamExtension ->
            val streamPath = when (route.kind) {
                "live" -> "live/$user/$password/$safeId.$streamExtension"
                "movie" -> "movie/$user/$password/$safeId.$streamExtension"
                "episode" -> "series/$user/$password/$safeId.$streamExtension"
                else -> return false
            }
            val streamUrl = profile.server.trimEnd('/') + "/" + streamPath
            val linkType = if (streamExtension.equals("m3u8", true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            val linkName = if (route.kind == "live") {
                "${route.title} (${streamExtension.uppercase()})"
            } else {
                route.title
            }

            callback(
                newExtractorLink(
                    source = name,
                    name = linkName,
                    url = streamUrl,
                    type = linkType
                ) {
                    this.referer = referer
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to referer,
                        "Accept" to "*/*"
                    )
                }
            )
        }
        return true
    }
}
