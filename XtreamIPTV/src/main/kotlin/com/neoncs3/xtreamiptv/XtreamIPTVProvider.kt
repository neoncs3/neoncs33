package com.neoncs3.xtreamiptv

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val NEON_AUTO_LIVE_FALLBACK_PREFIX = "NEONLIVEAUTO1:"

private fun isAutoHlsUrl(url: String): Boolean {
    val cleanUrl = url.substringBefore("?").substringBefore("#")
    return cleanUrl.endsWith(".m3u8", true) ||
        url.substringAfter("?", "").contains(".m3u8", true)
}

private fun encodeNeonAutoFallback(candidates: List<Pair<String, String>>): String {
    return NEON_AUTO_LIVE_FALLBACK_PREFIX + candidates.drop(1).joinToString("\n") { (url, referer) ->
        Uri.encode(url) + "|" + Uri.encode(referer)
    }
}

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
    private val apiBaseCache = ConcurrentHashMap<String, String>()
    private val routeCache = ConcurrentHashMap<String, Route>()
    private val cacheTtlMs = 60_000L
    private val pageSize = 60
    private val xmltvFileLock = Any()
    private val xmltvPlotCache = ConcurrentHashMap<String, CacheItem>()
    private val xmltvPlotCacheTtlMs = 120_000L
    private val xmltvFileCacheTtlMs = 30 * 60 * 1000L
    private val maxXmltvBytes = 96L * 1024L * 1024L

    private data class Route(
        val profileId: String,
        val kind: String,
        val id: String,
        val extension: String,
        val title: String,
        val poster: String,
        val directSource: String,
        val epgId: String = ""
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * Creates a remote, category-themed fallback cover for channels without
     * an actual poster/logo. The image is generated on demand; no image file
     * is downloaded or stored on the device.
     */
    private fun fallbackPosterUrl(title: String, category: String): String {
        val categoryName = category.trim().ifBlank { "Canlı TV" }.take(28)
        val channelName = title.trim().ifBlank { "Kanal" }.take(42)
        val key = categoryName.lowercase(Locale.ROOT)
        val background = when {
            listOf("spor", "sport", "football", "futbol").any { it in key } -> "123B5D"
            listOf("haber", "news", "gündem").any { it in key } -> "713232"
            listOf("müzik", "music", "klip").any { it in key } -> "56316F"
            listOf("belgesel", "documentary").any { it in key } -> "28534A"
            listOf("çocuk", "cocuk", "kids", "cartoon").any { it in key } -> "76521F"
            listOf("film", "sinema", "movie").any { it in key } -> "34345F"
            listOf("radyo", "radio").any { it in key } -> "24545A"
            else -> "26364D"
        }
        val text = URLEncoder.encode("$categoryName | $channelName", "UTF-8")
        return "https://placehold.co/320x480/$background/FFFFFF/png?text=$text&font=montserrat"
    }

    private fun dec(value: String?): String =
        runCatching { URLDecoder.decode(value.orEmpty(), "UTF-8") }.getOrDefault("")

    private fun queryMap(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split("&")
            .filter { it.isNotBlank() }
            .associate { part ->
                dec(part.substringBefore("=")) to dec(part.substringAfter("=", ""))
            }

    // Keep credentials out of CloudStream's visible/search URL. The route
    // contains only a profile ID and stream ID; credentials stay in profile storage.
    private fun routeLookupUrl(
        profile: XtreamProfile,
        id: String,
        extension: String
    ): String {
        return mainUrl.trimEnd('/') + "/item/" + Uri.encode(profile.id) +
            "/live/" + id + "." + extension
    }

    private fun parseLookupUrl(url: String): Route? {
        return runCatching {
            val uri = URI(url)
            val internalHost = URI(mainUrl).host.orEmpty()
            if (!uri.host.equals(internalHost, ignoreCase = true)) return null
            val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
            when {
                parts.size >= 4 && parts[0] == "item" && parts[2] == "live" -> {
                    val profileId = Uri.decode(parts[1])
                    val media = parts[3]
                    val id = media.substringBeforeLast('.', media)
                    val extension = media.substringAfterLast('.', "ts").lowercase(Locale.ROOT)
                    if (!profileId.matches(Regex("[A-Za-z0-9_-]{1,80}")) ||
                        !id.matches(Regex("[A-Za-z0-9_-]+")) ||
                        !extension.matches(Regex("[A-Za-z0-9]{1,8}"))
                    ) return null
                    val profile = XtreamProfileStore.byId(appContext, profileId) ?: return null
                    Route(profile.id, "live", id, extension, "IPTV", "", "")
                }
                parts.size >= 2 && parts[0] == "m3u" -> {
                    val id = Uri.decode(parts[1])
                    val channel = XtreamM3uStore.all(appContext).firstOrNull { it.id == id } ?: return null
                    val streamPath = runCatching { URI(channel.url).path.orEmpty() }.getOrDefault("")
                    val extension = streamPath.substringAfterLast('.', "ts")
                        .lowercase(Locale.ROOT)
                        .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "ts"
                    Route("", "m3u", id, extension, channel.name, channel.logo, channel.url)
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun apiBaseCacheKey(profile: XtreamProfile): String =
        profile.id + "|" + profile.server + "|" + profile.username

    private fun encodeRoute(route: Route): String {
        val payload = JSONObject()
            .put("profileId", route.profileId)
            .put("kind", route.kind)
            .put("id", route.id)
            .put("extension", route.extension)
            .put("title", route.title)
            .put("poster", route.poster)
            .put("directSource", route.directSource)
            .put("epgId", route.epgId)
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
            if (kind !in setOf("live", "m3u") ||
                (kind == "live" && (
                    profileId.isBlank() ||
                        !profileId.matches(Regex("[A-Za-z0-9_-]{1,80}"))
                    )) ||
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
                directSource = json.optString("directSource"),
                epgId = json.optString("epgId")
            )
        }.getOrNull()
    }


    private fun manualM3uLookupUrl(channel: XtreamM3uChannel): String {
        return mainUrl.trimEnd('/') + "/m3u/" + Uri.encode(channel.id)
    }

    private fun fallbackM3uResponse(profile: XtreamProfile, entry: XtreamM3uEntry): LiveSearchResponse {
        val id = UUID.randomUUID().toString().replace("-", "")
        val lookupUrl = mainUrl.trimEnd('/') + "/m3u/" + id
        val poster = entry.logo.takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        } ?: fallbackPosterUrl(entry.name, entry.group)
        val path = runCatching { URI(entry.url).path.orEmpty() }.getOrDefault("")
        val extension = path.substringAfterLast('.', "ts")
            .lowercase(Locale.ROOT)
            .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "ts"
        routeCache[lookupUrl] = Route(
            profileId = profile.id,
            kind = "m3u",
            id = id,
            extension = extension,
            title = entry.name,
            poster = poster,
            directSource = entry.url
        )
        return newLiveSearchResponse(entry.name, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private suspend fun fetchM3uFallback(profile: XtreamProfile): List<XtreamM3uEntry> {
        val profileKey = apiBaseCacheKey(profile)
        val bases = linkedSetOf<String>()
        apiBaseCache[profileKey]?.let(bases::add)
        bases.addAll(XtreamApiCompat.apiBaseCandidates(profile.server))

        for (base in bases) {
            for (output in listOf("ts", "m3u8")) {
                val query = "username=${enc(profile.username)}&password=${enc(profile.password)}" +
                    "&type=m3u_plus&output=" + output
                val url = base.trimEnd('/') + "/get.php?" + query
                val response = runCatching {
                    app.get(
                        url,
                        headers = mapOf(
                            "User-Agent" to userAgent,
                            "Accept" to "application/x-mpegURL, application/vnd.apple.mpegurl, */*",
                            "Referer" to base.trimEnd('/') + "/"
                        ),
                        timeout = 30
                    )
                }.getOrNull() ?: continue
                if (response.code !in 200..299) continue
                val body = response.text.removePrefix("\uFEFF").trim()
                if (body.length > 12_000_000 || !body.startsWith("#EXTM3U", true)) continue
                val entries = XtreamApiCompat.parseM3u(body)
                if (entries.isNotEmpty()) {
                    apiBaseCache[profileKey] = base
                    return entries
                }
            }
        }
        return emptyList()
    }

    private fun createManualM3uResponse(channel: XtreamM3uChannel): LiveSearchResponse {
        val path = runCatching { URI(channel.url).path.orEmpty() }.getOrDefault("").lowercase()
        val extension = path.substringAfterLast('.', "ts").takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "ts"
        val lookupUrl = manualM3uLookupUrl(channel)
        val poster = channel.logo.takeIf { it.isNotBlank() }
            ?: fallbackPosterUrl(channel.name, "Canlı TV")
        routeCache[lookupUrl] = Route(
            profileId = "",
            kind = "m3u",
            id = channel.id,
            extension = extension,
            title = channel.name,
            poster = poster,
            directSource = channel.url
        )
        return newLiveSearchResponse(channel.name, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private fun profileOrThrow(): XtreamProfile {
        return XtreamProfileStore.active(appContext)
            ?: throw ErrorLoadingException(
                "Xtream IPTV hesabı eklenmemiş. Eklentinin ayarlarından Profil Ekle bölümünü aç."
            )
    }

    private fun apiUrl(
        profile: XtreamProfile,
        action: String?,
        extra: Map<String, String> = emptyMap(),
        base: String = profile.server
    ): String = XtreamApiCompat.apiUrl(
        base,
        profile.username,
        profile.password,
        action,
        extra
    )

    /**
     * Discover the working API base once per profile. Reverse-proxy paths can
     * differ from media paths, so we try the supplied path and the host root.
     * HTML/portal pages with HTTP 200 are not accepted as API responses.
     */
    private suspend fun apiText(
        profile: XtreamProfile,
        action: String?,
        extra: Map<String, String> = emptyMap(),
        timeoutSeconds: Int = 25
    ): String {
        val cacheKey = profile.id + "|" + profile.server + "|" + profile.username + "|" +
            profile.password.hashCode() + "|" + action.orEmpty() + "|" +
            extra.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        val now = System.currentTimeMillis()
        apiCache[cacheKey]?.takeIf { now - it.savedAt < cacheTtlMs }?.let { return it.body }

        val profileKey = apiBaseCacheKey(profile)
        val candidates = linkedSetOf<String>()
        apiBaseCache[profileKey]?.let(candidates::add)
        candidates.addAll(XtreamApiCompat.apiBaseCandidates(profile.server))
        if (candidates.isEmpty()) {
            throw ErrorLoadingException("Xtream sunucu adresi geçerli bir HTTP/HTTPS adresi değil.")
        }

        var lastHttpCode = 0
        var lastError: Throwable? = null
        for (base in candidates) {
            val response = try {
                app.get(
                    apiUrl(profile, action, extra, base),
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Accept" to "application/json, text/plain, */*",
                        "Referer" to base.trimEnd('/') + "/"
                    ),
                    timeout = timeoutSeconds.toLong()
                )
            } catch (error: Exception) {
                lastError = error
                continue
            }

            if (response.code !in 200..299) {
                lastHttpCode = response.code
                continue
            }

            val body = response.text.removePrefix("\uFEFF").trim()
            if (body.isBlank()) {
                lastError = IllegalStateException("Sunucu boş yanıt döndürdü.")
                continue
            }
            if (body.length > 12 * 1024 * 1024) {
                lastError = IllegalStateException("Xtream API yanıtı 12 MB sınırını aşıyor; kategori bazlı listeleme denenecek.")
                continue
            }
            val apiMessage = XtreamApiCompat.apiError(body)
            if (apiMessage.isNotBlank()) {
                lastError = IllegalStateException(apiMessage)
                continue
            }
            if (!XtreamApiCompat.isApiPayload(body, action)) {
                lastError = IllegalStateException("Sunucu API yerine HTML veya JSON olmayan bir yanıt döndürdü.")
                continue
            }

            apiBaseCache[profileKey] = base
            apiCache[cacheKey] = CacheItem(now, body)
            return body
        }

        if (lastHttpCode != 0) {
            val message = when (lastHttpCode) {
                401, 403 -> "Xtream sunucusu erişimi reddetti (HTTP $lastHttpCode). Hesap, IP izni veya abonelik durumunu kontrol et."
                404 -> "player_api.php olası API adreslerinde bulunamadı (HTTP 404). Sunucu kök yolu veya özel panel yolu farklı olabilir."
                else -> "Xtream API HTTP $lastHttpCode yanıtı verdi."
            }
            throw ErrorLoadingException(message)
        }

        val causes = generateSequence(lastError) { it.cause }.take(8).toList()
        val message = when {
            causes.any { it is UnknownHostException } ->
                "IPTV sunucusunun adresi bulunamadı. Sunucu ve DNS ayarını kontrol et."
            causes.any { it is SocketTimeoutException } ->
                "Xtream sunucusu zamanında yanıt vermedi. Sunucu yoğun veya erişim engelli olabilir."
            causes.any { it is SSLException } ->
                "Xtream HTTPS sertifikasıyla bağlantı kurulamadı. Sağlayıcının verdiği http/https adresini kontrol et."
            causes.any { it is IOException } ->
                "Xtream sunucusuna ağ bağlantısı kurulamadı."
            lastError != null ->
                lastError.message ?: "Xtream sunucusu geçerli API yanıtı döndürmedi."
            else ->
                "Xtream API adresi bulunamadı. Sunucu adresini ve özel panel yolunu kontrol et."
        }
        throw ErrorLoadingException(message)
    }

    private fun parseApiArray(raw: String, action: String): JSONArray {
        XtreamApiCompat.responseArray(raw, action)?.let { return it }
        val apiError = XtreamApiCompat.apiError(raw)
        if (apiError.isNotBlank()) throw ErrorLoadingException(apiError)
        throw ErrorLoadingException(
            "Xtream sunucusu $action isteği için beklenen listeyi döndürmedi. Yanıt biçimi desteklenmiyor."
        )
    }

    private suspend fun apiArray(
        profile: XtreamProfile,
        action: String,
        extra: Map<String, String> = emptyMap(),
        timeoutSeconds: Int = 25
    ): JSONArray = parseApiArray(
        apiText(profile, action, extra, timeoutSeconds),
        action
    )

    private fun decodeEpgText(raw: String): String {
        val value = raw.trim()
        if (value.isBlank()) return ""

        val decoded = listOf(Base64.DEFAULT, Base64.URL_SAFE)
            .mapNotNull { flag ->
                runCatching {
                    String(Base64.decode(value, flag), Charsets.UTF_8).trim()
                }.getOrNull()
            }
            .firstOrNull { candidate ->
                candidate.isNotBlank() && candidate.any { it.isLetterOrDigit() } &&
                    candidate.count { it.code in 32..126 || it == '\n' || it == '\r' || it == '\t' }
                        .toDouble() / candidate.length.coerceAtLeast(1) >= 0.92
            }

        return decoded ?: value
    }

    private fun epgTimestamp(item: JSONObject, vararg keys: String): Long? {
        val raw = jsonText(item, *keys)
        if (raw.isBlank()) return null

        raw.toLongOrNull()?.let { value ->
            return when {
                value >= 100_000_000_000L -> value / 1000L
                value > 0L -> value
                else -> null
            }
        }

        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                    isLenient = false
                }.parse(raw)?.time?.div(1000L)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private data class XmltvProgramme(
        val title: String,
        val description: String,
        val start: Long?,
        val end: Long?,
        val nowPlaying: Boolean = false
    )

    private fun xmltvTimestamp(raw: String): Long? {
        val value = raw.trim()
        if (value.isBlank()) return null
        val patterns = listOf(
            "yyyyMMddHHmmss Z",
            "yyyyMMddHHmmss"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                    isLenient = false
                }.parse(value)?.time?.div(1000L)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /**
     * Download an optional XMLTV feed to the app cache. Gzip feeds are expanded
     * while streaming, and both compressed/uncompressed transfers are bounded.
     */
    private fun xmltvFile(profile: XtreamProfile): File? {
        val feedUrl = profile.epgUrl.trim()
        if (feedUrl.isBlank()) return null
        val key = Integer.toHexString((profile.id + "|" + feedUrl).hashCode())
        val target = File(appContext.cacheDir, "neon-xmltv-$key.xml")
        val temporary = File(appContext.cacheDir, "neon-xmltv-$key.tmp")
        val now = System.currentTimeMillis()
        if (target.isFile && now - target.lastModified() < xmltvFileCacheTtlMs) return target

        synchronized(xmltvFileLock) {
            if (target.isFile && System.currentTimeMillis() - target.lastModified() < xmltvFileCacheTtlMs) {
                return target
            }
            var connection: java.net.HttpURLConnection? = null
            return try {
                connection = (java.net.URL(feedUrl).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 25_000
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                    )
                    setRequestProperty("Accept", "application/xml,text/xml,application/gzip,*/*")
                    setRequestProperty("Accept-Encoding", "gzip")
                }
                val code = connection.responseCode
                if (code !in 200..299) return null

                val declaredSize = connection.getHeaderFieldLong("Content-Length", -1L)
                if (declaredSize > maxXmltvBytes) return null

                val encoding = connection.getHeaderField("Content-Encoding").orEmpty()
                val contentType = connection.contentType.orEmpty()
                val gzip = encoding.contains("gzip", true) ||
                    feedUrl.substringBefore('?').endsWith(".gz", true) ||
                    contentType.contains("gzip", true)

                val rawInput = connection.inputStream
                val input = if (gzip) GZIPInputStream(rawInput) else rawInput
                var total = 0L
                FileOutputStream(temporary).use { output ->
                    input.use { source ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val count = source.read(buffer)
                            if (count <= 0) break
                            total += count
                            if (total > maxXmltvBytes) {
                                throw IllegalStateException("XMLTV dosyası 96 MB sınırını aşıyor.")
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (total == 0L) throw IllegalStateException("XMLTV sunucusu boş dosya döndürdü.")
                if (target.exists()) target.delete()
                if (!temporary.renameTo(target)) {
                    temporary.copyTo(target, overwrite = true)
                    temporary.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                target
            } catch (_: Exception) {
                temporary.delete()
                null
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun xmltvProgrammes(profile: XtreamProfile, epgId: String): List<XmltvProgramme> {
        val file = xmltvFile(profile) ?: return emptyList()
        val parser = Xml.newPullParser()
        val output = mutableListOf<XmltvProgramme>()
        file.inputStream().buffered().use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals("programme", true)) {
                    val channel = parser.getAttributeValue(null, "channel").orEmpty()
                    val start = xmltvTimestamp(parser.getAttributeValue(null, "start").orEmpty())
                    val end = xmltvTimestamp(parser.getAttributeValue(null, "stop").orEmpty())
                    var title = ""
                    var description = ""
                    val programmeDepth = parser.depth
                    event = parser.next()
                    while (event != XmlPullParser.END_DOCUMENT &&
                        !(event == XmlPullParser.END_TAG &&
                            parser.depth == programmeDepth &&
                            parser.name.equals("programme", true))
                    ) {
                        if (event == XmlPullParser.START_TAG) {
                            when (parser.name.lowercase()) {
                                "title" -> {
                                    title = runCatching { parser.nextText() }.getOrDefault("").trim()
                                    event = parser.eventType
                                }
                                "desc", "description" -> {
                                    if (description.isBlank()) {
                                        description = runCatching { parser.nextText() }.getOrDefault("").trim()
                                    } else {
                                        runCatching { parser.nextText() }
                                    }
                                    event = parser.eventType
                                }
                            }
                        }
                        event = parser.next()
                    }
                    if (channel.equals(epgId, true) && title.isNotBlank()) {
                        output.add(XmltvProgramme(title, description, start, end))
                    }
                }
                event = parser.next()
            }
        }
        return output.sortedBy { it.start ?: Long.MAX_VALUE }
    }

    /**
     * Builds a complete local-day guide. XMLTV and Xtream short-EPG data use
     * the same renderer so programme times, current/next state and daily rows
     * stay consistent regardless of the source.
     */
    private fun dailyEpgPlot(programmes: List<XmltvProgramme>): String? {
        if (programmes.isEmpty()) return null

        val now = System.currentTimeMillis() / 1000L
        val dayStartCalendar = java.util.Calendar.getInstance().apply {
            timeInMillis = now * 1000L
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val dayStart = dayStartCalendar.timeInMillis / 1000L
        val dayEndCalendar = (dayStartCalendar.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_MONTH, 1)
        }
        val dayEnd = dayEndCalendar.timeInMillis / 1000L

        val dayMatches = programmes.filter { programme ->
            if (programme.start == null && programme.end == null) {
                true
            } else {
                (programme.start ?: Long.MIN_VALUE) < dayEnd &&
                    (programme.end ?: Long.MAX_VALUE) > dayStart
            }
        }.sortedBy { it.start ?: Long.MAX_VALUE }
        val daily = dayMatches.take(36)

        if (daily.isEmpty()) return null

        val active = daily.firstOrNull { programme ->
            programme.nowPlaying ||
                (programme.start != null && programme.end != null &&
                    now >= programme.start && now < programme.end)
        }
        val next = daily.firstOrNull { programme ->
            programme !== active && programme.start != null && programme.start > now
        }

        fun timeLabel(timestamp: Long?): String =
            timestamp?.let {
                java.text.SimpleDateFormat("HH:mm", java.util.Locale("tr", "TR"))
                    .format(java.util.Date(it * 1000L))
            }.orEmpty()

        val dateLabel = java.text.SimpleDateFormat(
            "EEEE, d MMMM yyyy",
            java.util.Locale("tr", "TR")
        ).format(java.util.Date(dayStart * 1000L))

        return buildString {
            append("GÜNLÜK YAYIN AKIŞI • ").append(dateLabel)
            append("\nŞU AN ve SIRADAKİ programlar saatleriyle listelenir.")
            daily.forEach { programme ->
                append("\n\n")
                val status = when {
                    programme === active -> "ŞU AN"
                    programme === next -> "SIRADAKİ"
                    programme.end != null && programme.end <= now -> "YAYINLANDI"
                    else -> "PROGRAM"
                }
                append(status)
                val startLabel = timeLabel(programme.start)
                val endLabel = timeLabel(programme.end)
                if (startLabel.isNotBlank()) {
                    append(" • ").append(startLabel)
                    if (endLabel.isNotBlank()) append("–").append(endLabel)
                } else if (endLabel.isNotBlank()) {
                    append(" • –").append(endLabel)
                }
                append("\n").append(programme.title)
                if (programme.description.isNotBlank()) {
                    append("\n").append(programme.description.take(260))
                }
            }
            if (dayMatches.size > daily.size) {
                append("\n\nGünlük rehberde ilk ").append(daily.size).append(" program gösteriliyor.")
            }
        }
    }

    private fun externalXmltvPlot(profile: XtreamProfile, epgId: String): String? {
        if (profile.epgUrl.isBlank() || epgId.isBlank()) return null
        val key = profile.id + "|" + profile.epgUrl + "|" + epgId
        val nowMillis = System.currentTimeMillis()
        xmltvPlotCache[key]?.takeIf { nowMillis - it.savedAt < xmltvPlotCacheTtlMs }
            ?.let { return it.body.takeIf { body -> body.isNotBlank() } }

        val plot = dailyEpgPlot(xmltvProgrammes(profile, epgId)).orEmpty()
        xmltvPlotCache[key] = CacheItem(nowMillis, plot)
        return plot.takeIf { it.isNotBlank() }
    }

    private suspend fun shortEpgPlot(
        profile: XtreamProfile,
        streamId: String,
        epgId: String = ""
    ): String? {
        runCatching { externalXmltvPlot(profile, epgId) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val listings = runCatching {
            apiArray(
                profile,
                "get_short_epg",
                mapOf("stream_id" to streamId, "limit" to "48")
            )
        }.getOrNull() ?: return null

        val programmes = buildList {
            for (index in 0 until listings.length()) {
                val item = listings.optJSONObject(index) ?: continue
                val title = decodeEpgText(jsonText(item, "title", "name", "program_title"))
                if (title.isBlank()) continue
                val description = decodeEpgText(
                    jsonText(item, "description", "desc", "program_description")
                )
                val start = epgTimestamp(
                    item, "start_timestamp", "start", "start_time", "begin"
                )
                val end = epgTimestamp(
                    item, "stop_timestamp", "end_timestamp", "end", "stop", "end_time"
                )
                val nowPlaying = item.optBoolean("now_playing", false) ||
                    item.optString("now_playing").equals("1", true) ||
                    item.optString("is_now").equals("true", true)
                add(XmltvProgramme(title, description, start, end, nowPlaying))
            }
        }.sortedBy { it.start ?: Long.MAX_VALUE }

        return dailyEpgPlot(programmes)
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
        val fallbackBases = XtreamApiCompat.apiBaseCandidates(profile.server)
            .ifEmpty { listOf(profile.server.trimEnd('/')) }
        val root = runCatching { JSONObject(apiText(profile, null)) }.getOrNull()
            ?: return fallbackBases
        val info = root.optJSONObject("server_info") ?: return fallbackBases
        val inputUri = runCatching { URI(profile.server) }.getOrNull()

        val protocol = jsonText(info, "server_protocol").lowercase()
            .takeIf { it == "http" || it == "https" }
            ?: inputUri?.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: "http"

        val serverValue = jsonText(info, "url")
        val serverUri = runCatching {
            if (serverValue.isBlank()) inputUri
            else URI(if (serverValue.contains("://")) serverValue else "$protocol://$serverValue")
        }.getOrNull() ?: inputUri ?: return fallbackBases

        val host = serverUri.host ?: inputUri?.host ?: return fallbackBases
        val httpPort = jsonText(info, "port").toIntOrNull()?.takeIf { it in 1..65535 }
        val httpsPort = jsonText(info, "https_port").toIntOrNull()?.takeIf { it in 1..65535 }
        val serverUriPort = serverUri.port.takeIf { it in 1..65535 }
        val inputPort = inputUri?.port?.takeIf { it in 1..65535 }
        val path = serverUri.path?.trimEnd('/').orEmpty()
            .ifBlank { inputUri?.path?.trimEnd('/').orEmpty() }

        val bases = linkedSetOf<String>()
        fun addBase(scheme: String, port: Int?, basePath: String = path) {
            if (scheme != "http" && scheme != "https") return
            runCatching {
                URI(scheme, null, host, port ?: -1, basePath, null, null)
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
            if (inputScheme == "http" || inputScheme == "https") addBase(inputScheme, inputPort, it.path.orEmpty().trimEnd('/'))
        }

        // API proxy paths and media paths are not always the same. Keep both
        // candidates so the playback source resolver can find the right route.
        bases.addAll(fallbackBases)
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
            return allowed.ifEmpty { listOf(preferred, "m3u8", "ts").distinct() }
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
            val id = jsonText(category, "category_id", "categoryId", "id")
            val title = jsonText(category, "category_name", "categoryName", "name", "title")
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
            ?: XtreamSmartChannelStore.logoOverride(appContext, profile.id, id)
            ?: fallbackPosterUrl(title, fallbackCategory ?: "Canlı TV")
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
            directSource = directSource.orEmpty(),
            epgId = jsonText(item, "epg_channel_id", "epg_id", "epgChannelId", "xmltv_id")
        )
        val lookupUrl = routeLookupUrl(profile, id, extension)
        routeCache[lookupUrl] = route

        return newLiveSearchResponse(title, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private fun createFavoriteResponse(favorite: XtreamSmartFavorite): SearchResponse? {
        if (favorite.kind == "m3u") {
            val channel = XtreamM3uStore.all(appContext)
                .firstOrNull { it.id == favorite.m3uChannelId } ?: return null
            return createManualM3uResponse(channel)
        }
        if (favorite.kind != "xtream") return null
        val profile = XtreamProfileStore.byId(appContext, favorite.profileId) ?: return null
        val extension = favorite.extension.ifBlank { "ts" }
        val poster = favorite.logo.takeIf { it.isNotBlank() }
            ?: XtreamSmartChannelStore.logoOverride(appContext, profile.id, favorite.streamId)
            ?: fallbackPosterUrl(favorite.name, "Favoriler")
        val lookupUrl = routeLookupUrl(profile, favorite.streamId, extension)
        routeCache[lookupUrl] = Route(
            profileId = profile.id,
            kind = "live",
            id = favorite.streamId,
            extension = extension,
            title = favorite.name,
            poster = poster,
            directSource = favorite.directSource,
            epgId = favorite.epgId
        )
        return newLiveSearchResponse(favorite.name, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private fun createRecentResponse(recent: XtreamRecentChannel): SearchResponse? {
        if (recent.kind == "m3u") {
            val channel = XtreamM3uStore.all(appContext)
                .firstOrNull { it.id == recent.m3uChannelId } ?: return null
            return createManualM3uResponse(channel)
        }

        if (recent.streamId.isBlank()) return null
        val profile = XtreamProfileStore.byId(appContext, recent.profileId) ?: return null
        val poster = recent.poster.takeIf { it.isNotBlank() }
            ?: fallbackPosterUrl(recent.name, "Son İzlenenler")
        val lookupUrl = routeLookupUrl(profile, recent.streamId, recent.extension)
        routeCache[lookupUrl] = Route(
            profileId = profile.id,
            kind = "live",
            id = recent.streamId,
            extension = recent.extension,
            title = recent.name,
            poster = poster,
            directSource = recent.directSource,
            epgId = recent.epgId
        )
        return newLiveSearchResponse(recent.name, lookupUrl, TvType.Live) {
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

    private fun categoryIdNames(categories: JSONArray): List<Pair<String, String>> {
        val values = LinkedHashMap<String, String>()
        for (index in 0 until categories.length()) {
            val item = categories.optJSONObject(index) ?: continue
            val id = jsonText(item, "category_id", "categoryId", "id")
            val name = jsonText(item, "category_name", "categoryName", "name", "title")
            if (id.isNotBlank() && name.isNotBlank()) values[id] = name
        }
        return values.entries.map { it.key to it.value }
    }

    /**
     * First request the complete live list. If that endpoint is unsupported,
     * empty or partial, query every missing category the user has left visible.
     * Requests are bounded by per-call timeouts and a concurrency semaphore.
     */
    private suspend fun liveStreamsWithCategoryFallback(
        profile: XtreamProfile,
        categories: List<Pair<String, String>>
    ): JSONArray? {
        val full = runCatching { apiArray(profile, "get_live_streams") }.getOrNull()
        if (categories.isEmpty()) return full

        // Some panels return a partial get_live_streams list instead of an error.
        // Query categories missing from that response as well, otherwise valid
        // groups silently disappear from both the home page and category settings.
        val representedCategoryIds = HashSet<String>()
        if (full != null) {
            for (index in 0 until full.length()) {
                val item = full.optJSONObject(index) ?: continue
                jsonText(item, "category_id", "categoryId")
                    .takeIf { it.isNotBlank() }
                    ?.let(representedCategoryIds::add)
            }
        }
        val hiddenCategoryKeys = XtreamHomeCategoryStore.hidden(appContext)
        val categoriesToQuery = (if (full == null || full.length() == 0) {
            categories
        } else {
            categories.filterNot { it.first in representedCategoryIds }
        }).filter { (_, categoryName) ->
            XtreamHomeCategoryStore.xtreamKey(profile.id, categoryName) !in hiddenCategoryKeys
        }

        if (categoriesToQuery.isEmpty()) return full

        val semaphore = Semaphore(6)
        val results = coroutineScope {
            categoriesToQuery.map { (categoryId, _) ->
                async {
                    semaphore.withPermit {
                        runCatching {
                            categoryId to apiArray(
                                profile,
                                "get_live_streams",
                                mapOf("category_id" to categoryId),
                                timeoutSeconds = 8
                            )
                        }.getOrNull()
                    }
                }
            }.awaitAll()
        }

        val combined = JSONArray()
        val seen = HashSet<String>()
        fun append(item: JSONObject, fallbackCategoryId: String? = null) {
            val id = jsonText(item, "stream_id", "streamId", "id")
            if (id.isBlank() || !seen.add(id)) return
            val copy = runCatching { JSONObject(item.toString()) }.getOrNull() ?: return
            if (jsonText(copy, "category_id", "categoryId").isBlank() &&
                !fallbackCategoryId.isNullOrBlank()
            ) {
                copy.put("category_id", fallbackCategoryId)
            }
            combined.put(copy)
        }

        if (full != null) {
            for (index in 0 until full.length()) {
                full.optJSONObject(index)?.let { append(it) }
            }
        }
        results.filterNotNull().forEach { (categoryId, items) ->
            for (index in 0 until items.length()) {
                items.optJSONObject(index)?.let { append(it, categoryId) }
            }
        }
        return combined.takeIf { it.length() > 0 } ?: full
    }

    private fun m3uFallbackPage(
        profile: XtreamProfile,
        page: Int,
        entries: List<XtreamM3uEntry>
    ): HomePageResponse {
        val grouped = entries.groupBy { it.group.ifBlank { "Canlı TV" } }
        val categoryNames = grouped.keys
        XtreamHomeCategoryStore.migrateLegacyXtream(appContext, profile.id, categoryNames)
        XtreamHomeCategoryStore.rememberXtream(appContext, profile.id, categoryNames)

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        grouped.forEach { (category, channels) ->
            if (XtreamHomeCategoryStore.isVisible(
                    appContext,
                    XtreamHomeCategoryStore.xtreamKey(profile.id, category)
                )
            ) {
                val pageEntries = channels.drop(offset).take(pageSize)
                val responses = pageEntries.map { fallbackM3uResponse(profile, it) }
                if (responses.isNotEmpty()) rows.add(HomePageList(category, responses, false))
                if (channels.size > offset + pageSize) hasNext = true
            }
        }
        if (rows.isEmpty() && page <= 1) {
            throw ErrorLoadingException(
                "Xtream API kanal listesi vermedi. get.php M3U yedek listesi alındı ancak " +
                    "gösterilebilir kategori bulunamadı veya kategoriler gizli."
            )
        }
        return newHomePageResponse(rows, hasNext)
    }

    private suspend fun cataloguePage(
        profile: XtreamProfile,
        page: Int,
        sectionName: String
    ): HomePageResponse {
        // Category endpoint may be absent on some panels; inline category names
        // from the live stream objects remain a supported alternative.
        val categoryArray = runCatching {
            apiArray(profile, "get_live_categories")
        }.getOrNull()
        val categoryRows = categoryArray?.let(::categoryIdNames).orEmpty()
        val categoryNames = categoryRows.toMap()

        val streams = liveStreamsWithCategoryFallback(profile, categoryRows)
        if (streams == null || streams.length() == 0) {
            val m3uEntries = fetchM3uFallback(profile)
            if (m3uEntries.isNotEmpty()) {
                return m3uFallbackPage(profile, page, m3uEntries)
            }
            throw ErrorLoadingException(
                "Xtream API girişini kabul etti ancak canlı kanal listesi alınamadı. " +
                    "get_live_streams, kategori bazlı istekler ve get.php M3U yedeği başarısız oldu. " +
                    "Hesabın canlı TV yetkisini ve sağlayıcının API yolunu kontrol et."
            )
        }

        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        val seenStreamIds = HashSet<String>()
        for (index in 0 until streams.length()) {
            val item = streams.optJSONObject(index) ?: continue
            val streamId = jsonText(item, "stream_id", "streamId", "id")
            if (streamId.isBlank() || !streamId.matches(Regex("[A-Za-z0-9_-]+"))) continue
            if (!seenStreamIds.add(streamId)) continue

            val categoryId = jsonText(item, "category_id", "categoryId")
            val inlineCategory = jsonText(
                item,
                "category_name",
                "categoryName",
                "category_title",
                "group-title",
                "group",
                "category"
            )
            val category = categoryNames[categoryId]
                ?: inlineCategory.takeIf { it.isNotBlank() }
                ?: sectionName
            grouped.getOrPut(category) { mutableListOf() }.add(item)
        }

        if (grouped.isEmpty()) {
            val m3uEntries = fetchM3uFallback(profile)
            if (m3uEntries.isNotEmpty()) {
                return m3uFallbackPage(profile, page, m3uEntries)
            }
            throw ErrorLoadingException(
                "Xtream sunucusu " + streams.length() + " canlı kanal kaydı döndürdü ancak " +
                    "hiçbir kayıtta geçerli stream_id veya id alanı bulunamadı."
            )
        }

        // Keep every category name advertised by the panel in the settings cache,
        // not only groups that happened to appear in the first stream response.
        val knownCategoryNames = (categoryRows.map { it.second } + grouped.keys).distinct()
        XtreamHomeCategoryStore.migrateLegacyXtream(appContext, profile.id, knownCategoryNames)
        XtreamHomeCategoryStore.rememberXtream(appContext, profile.id, knownCategoryNames)

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        var visibleCategoryCount = 0
        var rejectedChannelCount = 0
        grouped.forEach { (category, items) ->
            if (XtreamHomeCategoryStore.isVisible(
                    appContext,
                    XtreamHomeCategoryStore.xtreamKey(profile.id, category)
                )
            ) {
                visibleCategoryCount++
                val pageItems = items.drop(offset).take(pageSize)
                val responses = pageItems.mapNotNull { createSearchResponse(profile, it, category) }
                rejectedChannelCount += pageItems.size - responses.size
                if (responses.isNotEmpty()) rows.add(HomePageList(category, responses, false))
                if (items.size > offset + pageSize) hasNext = true
            }
        }

        if (rows.isEmpty() && page <= 1) {
            val reason = when {
                visibleCategoryCount == 0 ->
                    "Canlı TV kategorileri bulundu ancak hepsi gizli. Eklenti ayarlarından " +
                        "Ana Sayfa Kategorileri bölümünde göstermek istediklerini aç."
                rejectedChannelCount > 0 ->
                    "Canlı kanal kayıtları alındı ancak kanal kimlikleri CloudStream kartlarına dönüştürülemedi."
                else ->
                    "Canlı TV kategorileri bulundu ancak bu sayfada gösterilebilir kanal kartı oluşmadı."
            }
            throw ErrorLoadingException(reason)
        }
        return newHomePageResponse(rows, hasNext)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Respect the MainPageData route (same contract as the reference Xtream implementation).
        // This Neon build intentionally exposes only the Live catalogue.
        val requestedPath = runCatching { URI(request.data).path.orEmpty() }
            .getOrDefault(request.data.substringBefore('?'))
        val section = requestedPath.substringAfterLast('/').lowercase()
        if (section.isNotBlank() && section !in setOf("live", "catalog")) {
            return diagnosticPage("Bu Xtream eklentisi şu anda yalnızca Canlı TV kataloğunu destekliyor.")
        }

        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        var profileError: String? = null

        val profile = XtreamProfileStore.active(appContext)
        if (profile != null) {
            try {
                validateAccount(profile)
                val response = cataloguePage(profile, page, "Canlı TV")
                rows.addAll(response.items)
                hasNext = response.hasNext
            } catch (error: ErrorLoadingException) {
                profileError = error.message ?: "Xtream profili yüklenemedi."
            } catch (error: Exception) {
                profileError = "Xtream bağlantı hatası: " + error.javaClass.simpleName
            }
        }

        if (page <= 1) {
            XtreamM3uStore.all(appContext)
                .groupBy { it.group.ifBlank { "Kendi M3U" } }
                .forEach { (group, channels) ->
                    if (XtreamHomeCategoryStore.isVisible(
                            appContext,
                            XtreamHomeCategoryStore.m3uKey(group)
                        )
                    ) {
                        val items = channels.map(::createManualM3uResponse)
                        if (items.isNotEmpty()) rows.add(HomePageList("M3U • " + group, items, false))
                    }
                }

            val recentItems = XtreamRecentChannelStore.all(appContext)
                .mapNotNull(::createRecentResponse)
            if (recentItems.isNotEmpty()) {
                rows.add(0, HomePageList("⏱ Son İzlenen 10 Kanal", recentItems, false))
            }

            val favoriteItems = XtreamSmartChannelStore.all(appContext)
                .mapNotNull(::createFavoriteResponse)
            if (favoriteItems.isNotEmpty()) {
                rows.add(0, HomePageList("★ Favorilerim", favoriteItems, false))
            }
        }

        if (profileError != null) {
            if (rows.isEmpty()) return diagnosticPage(profileError)
            val errorItem = newLiveSearchResponse(
                "IPTV bağlantı uyarısı: " + profileError.replace(Regex("\\s+"), " ").take(120),
                "xtream-error://" + enc(profileError),
                TvType.Live
            )
            rows.add(0, HomePageList("Xtream Profil Durumu", listOf(errorItem), false))
        }

        if (rows.isEmpty()) {
            return diagnosticPage(
                "Ana sayfada gösterilecek kategori yok. Profil bağlantısını ve kategori görünürlük ayarlarını kontrol et."
            )
        }
        return newHomePageResponse(rows, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()

        val results = mutableListOf<SearchResponse>()
        XtreamM3uStore.all(appContext)
            .filter { it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true) }
            .forEach { results.add(createManualM3uResponse(it)) }

        val profile = XtreamProfileStore.active(appContext)
        if (profile != null) {
            val items = runCatching {
                validateAccount(profile)
                apiArray(profile, "get_live_streams")
            }.getOrNull()

            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val title = jsonText(item, "name", "title")
                    if (title.contains(q, ignoreCase = true)) {
                        createSearchResponse(profile, item)?.let(results::add)
                    }
                }
            }
        }
        return results
    }



    override suspend fun load(url: String): LoadResponse {
        if (url.startsWith("xtream-error://")) {
            throw ErrorLoadingException(dec(url.substringAfter("xtream-error://")))
        }
        val route = routeCache[url] ?: parseLookupUrl(url)
            ?: throw ErrorLoadingException(
                "Kanal bağlantısı bulunamadı. Canlı TV listesini yenileyip kanalı tekrar aç."
            )
        routeCache[url] = route
        val programGuide = if (route.kind == "live") {
            val profile = XtreamProfileStore.byId(appContext, route.profileId)
                ?: throw ErrorLoadingException("Bu kanalın bağlı olduğu IPTV profili silinmiş.")
            // EPG is optional: a provider without programme data must still play normally.
            runCatching { shortEpgPlot(profile, route.id, route.epgId) }.getOrNull()
        } else if (route.kind != "m3u") {
            throw ErrorLoadingException("Desteklenmeyen kanal türü.")
        } else {
            null
        }

        return newLiveStreamLoadResponse(route.title, url, encodeRoute(route)) {
            posterUrl = route.poster.takeIf { it.isNotBlank() }
            plot = programGuide
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val route = parseRoute(data) ?: return false

        if (route.kind == "m3u") {
            val directUrl = route.directSource
            val streamUri = runCatching { URI(directUrl) }.getOrNull() ?: return false
            if (streamUri.scheme !in setOf("http", "https") || streamUri.host.isNullOrBlank()) return false
            val referer = streamUri.scheme + "://" + streamUri.authority + "/"
            val candidates = linkedMapOf<String, String>()
            candidates[directUrl] = referer

            XtreamSmartChannelSettings.alternativeChannels(appContext, route.title, route.id)
                .forEach { alternative ->
                    val alternativeUri = runCatching { URI(alternative.url) }.getOrNull() ?: return@forEach
                    if (alternativeUri.scheme !in setOf("http", "https") || alternativeUri.host.isNullOrBlank()) return@forEach
                    candidates.putIfAbsent(
                        alternative.url,
                        alternativeUri.scheme + "://" + alternativeUri.authority + "/"
                    )
                }

            val primary = candidates.entries.firstOrNull() ?: return false
            callback(
                newExtractorLink(
                    source = name,
                    name = route.title + " (Otomatik)",
                    url = primary.key,
                    type = if (isAutoHlsUrl(primary.key)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = primary.value
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to primary.value,
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                    extractorData = encodeNeonAutoFallback(candidates.entries.map { it.key to it.value })
                }
            )
            XtreamRecentChannelStore.record(
                appContext,
                XtreamRecentChannel(
                    key = "m3u:" + route.id,
                    kind = "m3u",
                    name = route.title,
                    poster = route.poster,
                    extension = route.extension,
                    directSource = route.directSource,
                    m3uChannelId = route.id
                )
            )
            return true
        }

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

        XtreamSmartChannelSettings.alternativeChannels(appContext, route.title)
            .forEach { alternative ->
                val alternativeUri = runCatching { URI(alternative.url) }.getOrNull() ?: return@forEach
                if (alternativeUri.scheme !in setOf("http", "https") || alternativeUri.host.isNullOrBlank()) return@forEach
                if (!urls.containsKey(alternative.url)) {
                    urls[alternative.url] =
                        alternativeUri.scheme + "://" + alternativeUri.authority + "/"
                }
            }

        val candidates = urls.entries.map { it.key to it.value }
        val primary = candidates.firstOrNull()
        if (primary != null) {
            callback(
                newExtractorLink(
                    source = name,
                    name = route.title + " (Otomatik)",
                    url = primary.first,
                    type = if (isAutoHlsUrl(primary.first)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = primary.second
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to primary.second,
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                    extractorData = encodeNeonAutoFallback(candidates)
                }
            )
        }
        if (urls.isNotEmpty()) {
            XtreamRecentChannelStore.record(
                appContext,
                XtreamRecentChannel(
                    key = "live:" + route.profileId + ":" + route.id,
                    kind = "live",
                    name = route.title,
                    poster = route.poster,
                    profileId = route.profileId,
                    streamId = route.id,
                    extension = route.extension,
                    directSource = route.directSource,
                    epgId = route.epgId
                )
            )
        }
        return urls.isNotEmpty()
    }
}
