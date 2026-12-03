package com.neoncs3.xtreamiptv

import android.content.Context
import android.net.Uri
import android.util.Base64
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
    override val supportedTypes = setOf(TvType.Live)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    override val mainPage = mainPageOf(
        "$mainUrl/catalog/live" to "Canlı TV"
    )

    private data class CacheItem(val savedAt: Long, val body: String)
    private val apiCache = ConcurrentHashMap<String, CacheItem>()
    private val routeCache = ConcurrentHashMap<String, Route>()
    private val cacheTtlMs = 60_000L
    private val pageSize = 60

    private data class Route(
        val profileId: String,
        val kind: String,
        val id: String,
        val extension: String,
        val title: String,
        val poster: String,
        val directSource: String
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

    // CloudStream-facing URL follows KayraLive's proven pattern: a normal
    // HTTP stream-shaped URL. The private route payload is carried separately
    // as Base64 in LoadResponse.data, not in a custom URI scheme.
    private fun routeLookupUrl(
        profile: XtreamProfile,
        id: String,
        extension: String
    ): String {
        val user = Uri.encode(profile.username)
        val password = Uri.encode(profile.password)
        return profile.server.trimEnd('/') + "/live/" + user + "/" +
            password + "/" + id + "." + extension
    }

    private fun encodeRoute(route: Route): String {
        val payload = JSONObject()
            .put("profileId", route.profileId)
            .put("kind", route.kind)
            .put("id", route.id)
            .put("extension", route.extension)
            .put("title", route.title)
            .put("poster", route.poster)
            .put("directSource", route.directSource)
            .toString()
        return Base64.encodeToString(
            payload.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    private fun parseRoute(data: String): Route? {
        return runCatching {
            val decoded = String(
                Base64.decode(
                    data.trim(),
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                ),
                Charsets.UTF_8
            )
            val json = JSONObject(decoded)
            val profileId = json.optString("profileId").trim()
            val kind = json.optString("kind").trim()
            val id = json.optString("id").trim()
            val extension = json.optString("extension").trim().lowercase().ifBlank { "ts" }
            if (profileId.isBlank() ||
                !profileId.matches(Regex("[A-Za-z0-9_-]{1,80}")) ||
                kind != "live" ||
                !id.matches(Regex("[A-Za-z0-9_-]+")) ||
                !extension.matches(Regex("[A-Za-z0-9]{1,8}"))
            ) return null

            Route(
                profileId = profileId,
                kind = kind,
                id = id,
                extension = extension,
                title = json.optString("title").ifBlank { "IPTV" },
                poster = json.optString("poster"),
                directSource = json.optString("directSource")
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
            "get_live_categories" -> listOf("categories", "data", "results", "result", "items")
            "get_live_streams" -> listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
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

    /**
     * The API endpoint and media endpoint can use different hosts/ports.
     * Try the server_info endpoint first, then its advertised HTTP/HTTPS ports,
     * and retain the user-entered URL as a fallback.
     */
    private suspend fun mediaServerBases(profile: XtreamProfile): List<String> {
        val fallback = profile.server.trimEnd('/')
        val root = runCatching { JSONObject(apiText(profile, null)) }.getOrNull()
            ?: return listOf(fallback)
        val info = root.optJSONObject("server_info") ?: return listOf(fallback)
        val inputUri = runCatching { URI(profile.server) }.getOrNull()

        val protocol = jsonText(info, "server_protocol").lowercase()
            .takeIf { it == "http" || it == "https" }
            ?: inputUri?.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: "http"

        val serverValue = jsonText(info, "url")
        val serverUri = runCatching {
            if (serverValue.isBlank()) inputUri
            else URI(if (serverValue.contains("://")) serverValue else "$protocol://$serverValue")
        }.getOrNull() ?: inputUri ?: return listOf(fallback)

        val host = serverUri.host ?: inputUri?.host ?: return listOf(fallback)
        val httpPort = jsonText(info, "port").toIntOrNull()?.takeIf { it in 1..65535 }
        val httpsPort = jsonText(info, "https_port").toIntOrNull()?.takeIf { it in 1..65535 }
        val serverUriPort = serverUri.port.takeIf { it in 1..65535 }
        val inputPort = inputUri?.port?.takeIf { it in 1..65535 }
        val path = serverUri.path?.trimEnd('/').orEmpty()
            .ifBlank { inputUri?.path?.trimEnd('/').orEmpty() }

        val bases = linkedSetOf<String>()
        fun addBase(scheme: String, port: Int?) {
            if (scheme != "http" && scheme != "https") return
            runCatching {
                URI(scheme, null, host, port ?: -1, path, null, null)
                    .toASCIIString()
                    .trimEnd('/')
            }.getOrNull()?.let(bases::add)
        }

        val preferredPort = if (protocol == "https") httpsPort else httpPort
        addBase(protocol, preferredPort ?: serverUriPort ?: inputPort)
        httpPort?.let { addBase("http", it) }
        httpsPort?.let { addBase("https", it) }
        addBase(serverUri.scheme?.lowercase() ?: protocol, serverUriPort)
        inputUri?.let {
            val inputScheme = it.scheme?.lowercase()
            if (inputScheme == "http" || inputScheme == "https") addBase(inputScheme, inputPort)
        }
        bases.add(fallback)
        return bases.toList()
    }

    private suspend fun allowedLiveExtensions(profile: XtreamProfile, preferred: String): List<String> {
        val root = runCatching { JSONObject(apiText(profile, null)) }.getOrNull()
            ?: return listOf(preferred, "m3u8", "ts").distinct()
        val formats = root.optJSONObject("user_info")?.optJSONArray("allowed_output_formats")

        // If the panel declares permitted formats, use only those formats and honor its order.
        if (formats != null && formats.length() > 0) {
            val allowed = mutableListOf<String>()
            for (index in 0 until formats.length()) {
                val format = formats.optString(index).lowercase().removePrefix(".")
                if (format in setOf("m3u8", "ts") && format !in allowed) allowed.add(format)
            }
            return allowed
        }

        // Older or non-standard panels may omit allowed_output_formats.
        return listOf(preferred, "m3u8", "ts").distinct()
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
        item: JSONObject,
        fallbackCategory: String? = null
    ): SearchResponse? {
        val id = jsonText(item, "stream_id", "id")
        if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]+"))) return null

        val title = jsonText(item, "name", "title")
            .ifBlank { (fallbackCategory?.plus(" ") ?: "Kanal ") + id }
        val poster = jsonText(item, "stream_icon", "cover", "logo")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val extension = jsonText(item, "container_extension")
            .ifBlank { "ts" }
            .lowercase()
            .removePrefix(".")
            .takeIf { it.matches(Regex("[A-Za-z0-9]+")) } ?: "ts"
        val directSource = jsonText(item, "direct_source", "directSource")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val route = Route(
            profileId = profile.id,
            kind = "live",
            id = id,
            extension = extension,
            title = title,
            poster = poster.orEmpty(),
            directSource = directSource.orEmpty()
        )
        val lookupUrl = routeLookupUrl(profile, id, extension)
        routeCache[lookupUrl] = route

        return newLiveSearchResponse(title, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private fun diagnosticPage(message: String): HomePageResponse {
        val shortMessage = message.replace(Regex("\\s+"), " ").take(150)
        val item = newLiveSearchResponse(
            "IPTV Hata: " + shortMessage,
            "xtream-error://" + enc(message),
            TvType.Live
        )
        return newHomePageResponse(
            listOf(HomePageList("Bağlantı Tanısı", listOf(item), false)),
            false
        )
    }

    private suspend fun cataloguePage(
        profile: XtreamProfile,
        page: Int,
        sectionName: String
    ): HomePageResponse {
        val categoryNames = try {
            categoryNameMap(apiArray(profile, "get_live_categories"))
        } catch (_: ErrorLoadingException) {
            emptyMap()
        }

        val streams = apiArray(profile, "get_live_streams")
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val categoryId = jsonText(item, "category_id")
            val category = categoryNames[categoryId] ?: sectionName
            grouped.getOrPut(category) { mutableListOf() }.add(item)
        }

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        grouped.forEach { (category, items) ->
            val responses = items.drop(offset).take(pageSize)
                .mapNotNull { createSearchResponse(profile, it, category) }
            if (responses.isNotEmpty()) rows.add(HomePageList(category, responses, false))
            if (items.size > offset + pageSize) hasNext = true
        }

        if (rows.isEmpty()) {
            throw ErrorLoadingException(
                "Canlı kanal listesi boş veya tanınmayan biçimde döndü (get_live_streams: " +
                    streams.length() + ")."
            )
        }
        return newHomePageResponse(rows, hasNext)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val profile = profileOrThrow()
            validateAccount(profile)
            cataloguePage(profile, page, "Canlı TV")
        } catch (error: ErrorLoadingException) {
            diagnosticPage(error.message ?: "Canlı TV listesi yüklenemedi.")
        } catch (error: Exception) {
            diagnosticPage("Beklenmeyen hata: " + error.javaClass.simpleName)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val profile = profileOrThrow()
        validateAccount(profile)
        val items = apiArray(profile, "get_live_streams")
        return buildList {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val title = jsonText(item, "name", "title")
                if (title.contains(q, ignoreCase = true)) {
                    createSearchResponse(profile, item)?.let(::add)
                }
            }
        }
    }



    override suspend fun load(url: String): LoadResponse {
        if (url.startsWith("xtream-error://")) {
            throw ErrorLoadingException(dec(url.substringAfter("xtream-error://")))
        }
        val route = routeCache[url]
            ?: throw ErrorLoadingException(
                "Kanal bağlantısı bulunamadı. Canlı TV listesini yenileyip kanalı tekrar aç."
            )
        XtreamProfileStore.byId(appContext, route.profileId)
            ?: throw ErrorLoadingException("Bu kanalın bağlı olduğu IPTV profili silinmiş.")

        // As in KayraLive, the search item uses a normal stream URL and the
        // private playback payload is carried in LoadResponse.data.
        return newLiveStreamLoadResponse(route.title, url, encodeRoute(route)) {
            posterUrl = route.poster.takeIf { it.isNotBlank() }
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
        val user = Uri.encode(profile.username)
        val password = Uri.encode(profile.password)

        val bases = mediaServerBases(profile)
        val extensions = allowedLiveExtensions(profile, route.extension)
        // Each candidate uses its own origin as Referer. direct_source may be served
        // from a CDN rather than the Xtream API/media host.
        val urls = linkedMapOf<String, String>()

        if (route.directSource.startsWith("http://", true) ||
            route.directSource.startsWith("https://", true)
        ) {
            val directReferer = runCatching {
                val directUri = URI(route.directSource)
                URI(directUri.scheme, null, directUri.host, directUri.port, "/", null, null).toASCIIString()
            }.getOrDefault("")
            urls[route.directSource] = directReferer
        }

        for (base in bases) {
            val baseReferer = base.trimEnd('/') + "/"
            for (extension in extensions) {
                urls.putIfAbsent(
                    baseReferer.trimEnd('/') + "/live/" + user + "/" +
                        password + "/" + route.id + "." + extension,
                    baseReferer
                )
            }

            // Some compatible panels expose a rewrite-style URL without an extension.
            urls.putIfAbsent(
                baseReferer.trimEnd('/') + "/live/" + user + "/" +
                    password + "/" + route.id,
                baseReferer
            )
        }

        urls.forEach { (streamUrl, referer) ->
            val cleanUrl = streamUrl.substringBefore("?").substringBefore("#")
            val isHls = cleanUrl.endsWith(".m3u8", true)
            val label = when {
                streamUrl == route.directSource -> "Doğrudan"
                isHls -> "HLS"
                cleanUrl.endsWith(".ts", true) -> "TS"
                else -> "Otomatik"
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = route.title + " (" + label + ")",
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to referer,
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                }
            )
        }
        return urls.isNotEmpty()
    }
}
