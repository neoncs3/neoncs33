package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.graphics.BitmapFactory
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class XtreamSmartFavorite(
    val key: String,
    val kind: String,
    val name: String,
    val logo: String = "",
    val profileId: String = "",
    val streamId: String = "",
    val extension: String = "ts",
    val directSource: String = "",
    val epgId: String = "",
    val m3uChannelId: String = ""
)

internal object XtreamSmartChannelStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val FAVORITES_KEY = "smart_channel_favorites"
    private const val LOGOS_KEY = "smart_channel_logo_overrides"

    fun all(context: Context): List<XtreamSmartFavorite> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(FAVORITES_KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val key = item.optString("key").trim()
                    val kind = item.optString("kind").trim()
                    val name = item.optString("name").trim()
                    if (key.isBlank() || name.isBlank() || kind !in setOf("xtream", "m3u")) continue
                    add(
                        XtreamSmartFavorite(
                            key = key,
                            kind = kind,
                            name = name,
                            logo = item.optString("logo"),
                            profileId = item.optString("profile_id"),
                            streamId = item.optString("stream_id"),
                            extension = item.optString("extension").ifBlank { "ts" },
                            directSource = item.optString("direct_source"),
                            epgId = item.optString("epg_id"),
                            m3uChannelId = item.optString("m3u_channel_id")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, favorites: List<XtreamSmartFavorite>) {
        val array = JSONArray()
        favorites.distinctBy { it.key }.forEach { favorite ->
            array.put(
                JSONObject()
                    .put("key", favorite.key)
                    .put("kind", favorite.kind)
                    .put("name", favorite.name)
                    .put("logo", favorite.logo)
                    .put("profile_id", favorite.profileId)
                    .put("stream_id", favorite.streamId)
                    .put("extension", favorite.extension)
                    .put("direct_source", favorite.directSource)
                    .put("epg_id", favorite.epgId)
                    .put("m3u_channel_id", favorite.m3uChannelId)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(FAVORITES_KEY, array.toString()).apply()
    }

    fun add(context: Context, favorite: XtreamSmartFavorite) {
        save(context, all(context).filterNot { it.key == favorite.key } + favorite)
    }

    fun remove(context: Context, key: String) {
        save(context, all(context).filterNot { it.key == key })
    }

    fun logoOverride(context: Context, profileId: String, streamId: String): String? {
        val key = profileId + "|" + streamId
        return runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(LOGOS_KEY, "{}")?.let(::JSONObject)?.optString(key)
                ?.takeIf {
                    it.startsWith("http://", true) || it.startsWith("https://", true) ||
                        it.startsWith("file://", true)
                }
        }.getOrNull()
    }

    fun saveLogoOverrides(context: Context, values: Map<String, String>) {
        if (values.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(prefs.getString(LOGOS_KEY, "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        values.forEach { (key, value) ->
            if (key.isNotBlank() && (
                    value.startsWith("http://", true) || value.startsWith("https://", true) ||
                        value.startsWith("file://", true)
                )
            ) {
                root.put(key, value)
            }
        }
        prefs.edit().putString(LOGOS_KEY, root.toString()).apply()
    }

    fun matchingM3uChannels(context: Context, channelName: String, excludedId: String = ""): List<XtreamM3uChannel> {
        val wanted = normalizeName(channelName)
        if (wanted.isBlank()) return emptyList()
        return XtreamM3uStore.all(context).filter {
            it.id != excludedId && normalizeName(it.name) == wanted
        }.distinctBy { it.url.trim() }
    }

    fun normalizeName(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(Regex("\\([^)]*\\)"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]"), "")
}

internal object XtreamSmartChannelSettings {
    private data class ChannelCandidate(
        val key: String,
        val kind: String,
        val name: String,
        val urls: List<String>,
        val referer: String,
        val m3uId: String = ""
    )

    private data class ScanResult(
        val candidate: ChannelCandidate,
        val healthy: Boolean,
        val detail: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"

    fun show(context: Context) {
        AlertDialog.Builder(context)
            .setTitle("Akıllı Kanal Kontrolü")
            .setItems(
                arrayOf(
                    "Favori kanallarım",
                    "Favorilere kanal ekle",
                    "Kanalları tara • bozuk yayınları bul",
                    "Yinelenen kanalları temizle",
                    "Eksik logoları otomatik bul • Google Görseller",
                    "Alternatif yayın kaynakları"
                )
            ) { _, index ->
                when (index) {
                    0 -> showFavorites(context)
                    1 -> addFavorite(context)
                    2 -> scanChannels(context)
                    3 -> removeDuplicates(context)
                    4 -> findMissingLogos(context)
                    5 -> showAlternativeInfo(context)
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showFavorites(context: Context) {
        val favorites = XtreamSmartChannelStore.all(context)
        if (favorites.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("Favori kanallarım")
                .setMessage("Henüz favori kanal eklenmedi.")
                .setPositiveButton("Kanal ekle") { _, _ -> addFavorite(context) }
                .setNegativeButton("Geri") { _, _ -> show(context) }
                .show()
            return
        }
        val labels = favorites.map {
            (if (it.kind == "xtream") "XTREAM" else "M3U") + " • " + it.name
        }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("Favori kanallar • " + favorites.size)
            .setItems(labels) { _, index ->
                favorites.getOrNull(index)?.let { favorite ->
                    AlertDialog.Builder(context)
                        .setTitle(favorite.name)
                        .setMessage("Bu kanalı favorilerden kaldırmak istiyor musun?")
                        .setPositiveButton("Favorilerden kaldır") { _, _ ->
                            XtreamSmartChannelStore.remove(context, favorite.key)
                            showFavorites(context)
                        }
                        .setNegativeButton("Geri", null)
                        .show()
                }
            }
            .setPositiveButton("Kanal ekle") { _, _ -> addFavorite(context) }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }

    private fun addFavorite(context: Context) {
        Toast.makeText(context, "Kanallar yükleniyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val options = mutableListOf<XtreamSmartFavorite>()
            XtreamM3uStore.all(context).forEach { channel ->
                options.add(
                    XtreamSmartFavorite(
                        key = "m3u:" + channel.id,
                        kind = "m3u",
                        name = channel.name,
                        logo = channel.logo,
                        m3uChannelId = channel.id
                    )
                )
            }
            val profile = XtreamProfileStore.active(context)
            if (profile != null) {
                runCatching { fetchXtreamChannels(profile) }.getOrDefault(emptyList())
                    .forEach { options.add(it) }
            }
            val existingKeys = XtreamSmartChannelStore.all(context).map { it.key }.toSet()
            val available = options.filterNot { it.key in existingKeys }
                .distinctBy { it.key }
                .take(2500)
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            mainHandler.post {
                if (available.isEmpty()) {
                    AlertDialog.Builder(context)
                        .setTitle("Favoriye eklenecek kanal yok")
                        .setMessage("Önce bir Xtream profili veya M3U kanalı ekleyip ana sayfayı yenile.")
                        .setPositiveButton("Tamam", null)
                        .show()
                    return@post
                }
                val labels = available.map {
                    (if (it.kind == "xtream") "XTREAM" else "M3U") + " • " + it.name
                }.toTypedArray()
                AlertDialog.Builder(context)
                    .setTitle("Favoriye eklenecek kanalı seç")
                    .setItems(labels) { _, index ->
                        available.getOrNull(index)?.let { favorite ->
                            XtreamSmartChannelStore.add(context, favorite)
                            Toast.makeText(context, favorite.name + " favorilere eklendi.", Toast.LENGTH_SHORT).show()
                            showFavorites(context)
                        }
                    }
                    .setNegativeButton("Geri") { _, _ -> show(context) }
                    .show()
            }
        }, "NeonSmartFavoriteLoader").apply {
            isDaemon = true
            start()
        }
    }

    private fun scanChannels(context: Context) {
        Toast.makeText(context, "Xtream ve M3U kanalları taranıyor. Büyük listelerde işlem sürebilir.", Toast.LENGTH_LONG).show()
        Thread({
            val candidates = runCatching { buildScanCandidates(context) }.getOrDefault(emptyList())
            val results = mutableListOf<ScanResult>()
            if (candidates.isNotEmpty()) {
                val pool = Executors.newFixedThreadPool(8)
                try {
                    val tasks = candidates.map { candidate ->
                        Callable {
                            var detail = "Yayın yanıt vermedi"
                            var healthy = false
                            for (url in candidate.urls.distinct()) {
                                val result = probe(url, candidate.referer)
                                detail = result.second
                                if (result.first) {
                                    healthy = true
                                    break
                                }
                            }
                            ScanResult(candidate, healthy, detail)
                        }
                    }
                    val futures = pool.invokeAll(tasks, 8, TimeUnit.MINUTES)
                    futures.forEach { future ->
                        if (!future.isCancelled) runCatching { results.add(future.get()) }
                    }
                } finally {
                    pool.shutdownNow()
                }
            }
            val healthy = results.count { it.healthy }
            val failed = results.filterNot { it.healthy }
            mainHandler.post {
                val report = buildString {
                    append("Kontrol edilen: ").append(results.size).append("\n")
                    append("Yanıt veren: ").append(healthy).append("\n")
                    append("Yanıt vermeyen: ").append(failed.size)
                    if (results.size < candidates.size) {
                        append("\n\nZaman sınırı nedeniyle tamamlanamayan: ")
                            .append(candidates.size - results.size)
                    }
                    if (failed.isNotEmpty()) {
                        append("\n\nSorunlu kanallar (ilk 45):\n")
                        append(failed.take(45).joinToString("\n") {
                            "• " + it.candidate.name + " — " + it.detail
                        })
                    }
                    append("\n\nNot: HTTP yanıtı alınması tam oynatma/codec uyumluluğunu garanti etmez.")
                }
                val brokenM3uIds = failed.filter { it.candidate.kind == "m3u" }
                    .map { it.candidate.m3uId }.filter { it.isNotBlank() }
                AlertDialog.Builder(context)
                    .setTitle("Kanal tarama raporu")
                    .setMessage(report)
                    .setNeutralButton(
                        if (brokenM3uIds.isNotEmpty()) "Yanıtsız M3U'ları sil (" + brokenM3uIds.size + ")" else "Kapat"
                    ) { _, _ ->
                        if (brokenM3uIds.isNotEmpty()) {
                            val toDelete = brokenM3uIds.toSet()
                            XtreamM3uStore.save(context, XtreamM3uStore.all(context).filterNot { it.id in toDelete })
                            Toast.makeText(context, brokenM3uIds.size.toString() + " M3U kanalı kaldırıldı.", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }, "NeonSmartChannelScan").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildScanCandidates(context: Context): List<ChannelCandidate> {
        val targets = mutableListOf<ChannelCandidate>()
        XtreamM3uStore.all(context).forEach { channel ->
            val uri = runCatching { URI(channel.url) }.getOrNull()
            val referer = uri?.let { it.scheme + "://" + it.authority + "/" }.orEmpty()
            targets.add(
                ChannelCandidate(
                    key = "m3u:" + channel.id,
                    kind = "m3u",
                    name = channel.name,
                    urls = listOf(channel.url),
                    referer = referer,
                    m3uId = channel.id
                )
            )
        }
        val profile = XtreamProfileStore.active(context)
        if (profile != null) {
            val mediaBases = fetchMediaBases(profile)
            fetchXtreamChannels(profile).forEach { favorite ->
                val candidates = mutableListOf<String>()
                if (favorite.directSource.isNotBlank()) candidates.add(favorite.directSource)
                val user = Uri.encode(profile.username)
                val password = Uri.encode(profile.password)
                mediaBases.forEach { server ->
                    candidates.add(server + "/live/" + user + "/" + password + "/" + favorite.streamId + ".ts")
                    candidates.add(server + "/live/" + user + "/" + password + "/" + favorite.streamId + ".m3u8")
                }
                val uri = runCatching { URI(mediaBases.first()) }.getOrNull()
                val referer = uri?.let { it.scheme + "://" + it.authority + "/" }.orEmpty()
                targets.add(
                    ChannelCandidate(
                        key = favorite.key,
                        kind = "xtream",
                        name = favorite.name,
                        urls = candidates.distinct(),
                        referer = referer
                    )
                )
            }
        }
        return targets.distinctBy { it.key }
    }

    private fun fetchMediaBases(profile: XtreamProfile): List<String> {
        val fallback = profile.server.trimEnd('/')
        val query = "username=" + URLEncoder.encode(profile.username, "UTF-8") +
            "&password=" + URLEncoder.encode(profile.password, "UTF-8")
        val connection = (URL(fallback + "/player_api.php?" + query).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 9000
            readTimeout = 12000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        val root = try {
            val code = connection.responseCode
            if (code !in 200..299) return listOf(fallback)
            JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } catch (_: Exception) {
            return listOf(fallback)
        } finally {
            connection.disconnect()
        }
        val info = root.optJSONObject("server_info") ?: return listOf(fallback)
        val inputUri = runCatching { URI(fallback) }.getOrNull()
        val protocol = info.optString("server_protocol")
            .lowercase(Locale.ROOT)
            .takeIf { it == "http" || it == "https" }
            ?: inputUri?.scheme?.lowercase(Locale.ROOT)
            ?: "http"
        val serverValue = info.optString("url").trim()
        val serverUri = runCatching {
            if (serverValue.isBlank()) inputUri
            else URI(if (serverValue.contains("://")) serverValue else protocol + "://" + serverValue)
        }.getOrNull() ?: inputUri ?: return listOf(fallback)
        val host = serverUri.host ?: inputUri?.host ?: return listOf(fallback)
        val path = serverUri.path?.trimEnd('/').orEmpty()
            .ifBlank { inputUri?.path?.trimEnd('/').orEmpty() }
        val httpPort = info.optString("port").toIntOrNull()?.takeIf { it in 1..65535 }
        val httpsPort = info.optString("https_port").toIntOrNull()?.takeIf { it in 1..65535 }
        val bases = linkedSetOf<String>()
        fun add(scheme: String, port: Int?) {
            if (scheme !in setOf("http", "https")) return
            runCatching {
                URI(scheme, null, host, port ?: -1, path, null, null)
                    .toASCIIString().trimEnd('/')
            }.getOrNull()?.let(bases::add)
        }
        add(protocol, if (protocol == "https") httpsPort else httpPort)
        httpPort?.let { add("http", it) }
        httpsPort?.let { add("https", it) }
        add(serverUri.scheme ?: protocol, serverUri.port.takeIf { it > 0 })
        inputUri?.let { add(it.scheme ?: protocol, it.port.takeIf { it > 0 }) }
        bases.add(fallback)
        return bases.toList()
    }

    private fun probe(url: String, referer: String, timeoutMs: Int = 4500): Pair<Boolean, String> {
        var connection: HttpURLConnection? = null
        return try {
            val uri = URI(url)
            if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                return false to "Geçersiz URL"
            }
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", USER_AGENT)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "application/vnd.apple.mpegurl,audio/*,video/*,*/*")
                setRequestProperty("Range", "bytes=0-511")
                setRequestProperty("Connection", "close")
            }
            val code = connection.responseCode
            val type = connection.contentType.orEmpty().lowercase(Locale.ROOT)
            if (code !in 200..299) {
                false to "HTTP " + code
            } else if (type.contains("text/html") || type.contains("application/json") || type.contains("text/xml")) {
                false to "HTTP " + code + " • web/JSON yanıtı"
            } else {
                val buffer = ByteArray(512)
                val read = runCatching {
                    connection.inputStream.use { it.read(buffer, 0, buffer.size) }
                }.getOrDefault(-1)
                val preview = if (read > 0) String(buffer, 0, read, Charsets.UTF_8).trimStart() else ""
                if (read <= 0 || preview.startsWith("<html", true) || preview.startsWith("<!doctype", true)) {
                    false to "HTTP " + code + " • yayın verisi yok"
                } else {
                    true to "HTTP " + code + " • veri alındı"
                }
            }
        } catch (error: Exception) {
            val message = when (error) {
                is java.net.SocketTimeoutException -> "Zaman aşımı"
                is java.net.UnknownHostException -> "DNS / sunucu bulunamadı"
                else -> "Bağlantı hatası (" + error.javaClass.simpleName + ")"
            }
            false to message
        } finally {
            connection?.disconnect()
        }
    }

    private fun removeDuplicates(context: Context) {
        val channels = XtreamM3uStore.all(context)
        if (channels.isEmpty()) {
            Toast.makeText(context, "Temizlenecek M3U kanalı yok.", Toast.LENGTH_SHORT).show()
            return
        }
        val byUrl = LinkedHashMap<String, XtreamM3uChannel>()
        var duplicates = 0
        channels.forEach { channel ->
            val key = runCatching {
                URI(channel.url.trim()).normalize().toASCIIString().trim().removeSuffix("/")
            }.getOrDefault(channel.url.trim()).lowercase(Locale.ROOT)
            val previous = byUrl[key]
            if (previous == null) {
                byUrl[key] = channel
            } else {
                duplicates++
                if (previous.logo.isBlank() && channel.logo.isNotBlank()) {
                    byUrl[key] = previous.copy(logo = channel.logo)
                }
            }
        }
        if (duplicates == 0) {
            AlertDialog.Builder(context)
                .setTitle("Yinelenen kanal bulunmadı")
                .setMessage(channels.size.toString() + " M3U kaydı kontrol edildi.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }
        AlertDialog.Builder(context)
            .setTitle("Yinelenen kanallar bulundu")
            .setMessage(
                duplicates.toString() + " tekrar kayıt tespit edildi. " +
                    "Aynı yayın URL'sine sahip kanallardan bir kayıt bırakılacak; farklı URL'li aynı adlı kanallara dokunulmayacak."
            )
            .setPositiveButton("Tekrarları temizle") { _, _ ->
                XtreamM3uStore.save(context, byUrl.values.toList())
                Toast.makeText(context, duplicates.toString() + " tekrar kayıt kaldırıldı.", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private data class GoogleImageCandidate(
        val imageUrl: String,
        val title: String,
        val referer: String,
        val score: Int
    )

    private data class DownloadedLogo(
        val bytes: ByteArray,
        val mimeType: String
    )

    private data class LogoResolution(
        val channelName: String,
        val localUri: String,
        val fromGoogle: Boolean
    )

    /**
     * Automatically searches Google Images, verifies that result metadata matches
     * the channel name, downloads a real image, validates its dimensions and keeps
     * a private local copy. The public iptv-org catalogue is only a fallback.
     */
    private fun findMissingLogos(context: Context) {
        Toast.makeText(
            context,
            "Google Görseller üzerinden eksik kanal logoları otomatik aranıyor...",
            Toast.LENGTH_LONG
        ).show()

        Thread({
            val outcome = runCatching {
                val m3uChannels = XtreamM3uStore.all(context)
                val profile = XtreamProfileStore.active(context)
                val xtreamChannels = profile?.let {
                    runCatching { fetchXtreamChannels(it) }.getOrDefault(emptyList())
                }.orEmpty()

                val namesByKey = LinkedHashMap<String, String>()
                m3uChannels.filter { it.logo.isBlank() }.forEach { channel ->
                    val key = XtreamSmartChannelStore.normalizeName(channel.name)
                    if (key.isNotBlank()) namesByKey.putIfAbsent(key, channel.name)
                }
                xtreamChannels.filter { channel ->
                    channel.logo.isBlank() && profile != null &&
                        XtreamSmartChannelStore.logoOverride(context, profile.id, channel.streamId).isNullOrBlank()
                }.forEach { channel ->
                    val key = XtreamSmartChannelStore.normalizeName(channel.name)
                    if (key.isNotBlank()) namesByKey.putIfAbsent(key, channel.name)
                }

                if (namesByKey.isEmpty()) {
                    return@runCatching Triple(0, 0, -1)
                }

                // This catalogue is downloaded once and used only when Google has
                // no safe, downloadable result for a particular channel.
                val catalogue = runCatching { downloadLogoIndex() }.getOrDefault(emptyMap())
                val targets = namesByKey.values.toList()
                val pool = Executors.newFixedThreadPool(2)
                val resolutions = mutableListOf<LogoResolution>()
                try {
                    val tasks = targets.map { channelName ->
                        Callable {
                            val googleImage = findGoogleLogo(context, channelName)
                            if (!googleImage.isNullOrBlank()) {
                                return@Callable LogoResolution(channelName, googleImage, true)
                            }

                            val fallbackUrl = catalogue[
                                XtreamSmartChannelStore.normalizeName(channelName)
                            ]
                            if (!fallbackUrl.isNullOrBlank()) {
                                val downloaded = downloadAndValidateLogo(fallbackUrl, "https://iptv-org.github.io/")
                                val local = downloaded?.let { saveLogoFile(context, channelName, it) }
                                if (!local.isNullOrBlank()) {
                                    return@Callable LogoResolution(channelName, local, false)
                                }
                            }
                            null
                        }
                    }
                    pool.invokeAll(tasks).forEach { future ->
                        runCatching { future.get() }.getOrNull()?.let(resolutions::add)
                    }
                } finally {
                    pool.shutdownNow()
                }

                val logoByName = resolutions.associateBy {
                    XtreamSmartChannelStore.normalizeName(it.channelName)
                }
                val updatedM3u = m3uChannels.map { channel ->
                    if (channel.logo.isNotBlank()) channel else {
                        val local = logoByName[
                            XtreamSmartChannelStore.normalizeName(channel.name)
                        ]?.localUri
                        if (local.isNullOrBlank()) channel else channel.copy(logo = local)
                    }
                }
                XtreamM3uStore.save(context, updatedM3u)

                val overrides = linkedMapOf<String, String>()
                if (profile != null) {
                    xtreamChannels.forEach { channel ->
                        if (channel.logo.isBlank() &&
                            XtreamSmartChannelStore.logoOverride(context, profile.id, channel.streamId).isNullOrBlank()
                        ) {
                            val local = logoByName[
                                XtreamSmartChannelStore.normalizeName(channel.name)
                            ]?.localUri
                            if (!local.isNullOrBlank()) {
                                overrides[profile.id + "|" + channel.streamId] = local
                            }
                        }
                    }
                }
                XtreamSmartChannelStore.saveLogoOverrides(context, overrides)

                val updatedFavorites = XtreamSmartChannelStore.all(context).map { favorite ->
                    if (favorite.logo.isNotBlank()) favorite else {
                        val local = logoByName[
                            XtreamSmartChannelStore.normalizeName(favorite.name)
                        ]?.localUri
                        if (local.isNullOrBlank()) favorite else favorite.copy(logo = local)
                    }
                }
                XtreamSmartChannelStore.save(context, updatedFavorites)

                val googleCount = resolutions.count { it.fromGoogle }
                val catalogueCount = resolutions.size - googleCount
                val missingCount = targets.size - resolutions.size
                Triple(googleCount, catalogueCount, missingCount)
            }

            mainHandler.post {
                outcome.onSuccess { counts ->
                    val report = if (counts.third < 0) {
                        "Aktif IPTV profili ve M3U listelerinde logosu eksik kanal bulunmadı."
                    } else {
                        "Google Görseller'den bulunan ve indirilen: " + counts.first + "\n" +
                            "Yedek katalogdan bulunan: " + counts.second + "\n" +
                            "Eşleşme bulunamayan: " + counts.third + "\n\n" +
                            "Bulunan logolar cihazda saklandı ve kanallara otomatik tanımlandı. Ana sayfayı yenile."
                    }
                    AlertDialog.Builder(context)
                        .setTitle("Otomatik logo araması tamamlandı")
                        .setMessage(report)
                        .setPositiveButton("Tamam", null)
                        .show()
                }.onFailure { error ->
                    Toast.makeText(
                        context,
                        error.message ?: "Otomatik logo araması başarısız oldu.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "NeonAutomaticGoogleLogoSearch").apply {
            isDaemon = true
            start()
        }
    }

    private fun findGoogleLogo(context: Context, channelName: String): String? {
        val candidates = googleImageCandidates(channelName)
        for (candidate in candidates.take(8)) {
            val downloaded = downloadAndValidateLogo(candidate.imageUrl, candidate.referer) ?: continue
            val saved = saveLogoFile(context, channelName, downloaded)
            if (!saved.isNullOrBlank()) return saved
        }
        return null
    }

    private fun googleImageCandidates(channelName: String): List<GoogleImageCandidate> {
        val query = channelName + " TV kanal logosu resmi PNG"
        val searchUrl = "https://www.google.com/search?tbm=isch&hl=tr&safe=active&num=40&q=" +
            URLEncoder.encode(query, "UTF-8")
        val html = downloadSearchPage(searchUrl) ?: return emptyList()

        // Google Images includes the original image as the "ou" field and its
        // page title as "pt". These fields are read from the search result data,
        // not from the thumbnail URLs hosted on encrypted-tbn*.gstatic.com.
        val originalPattern = Regex("\"ou\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])+)\"")
        val titlePattern = Regex("\"pt\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val pagePattern = Regex("\"ru\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val rawNameTokens = channelName.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
        val nameTokens = rawNameTokens.filter {
            it.length > 1 && it !in setOf("tv", "hd", "uhd", "kanal", "channel", "logo", "resmi", "png")
        }.ifEmpty {
            // Preserve short official brands such as "Kanal D" and "TV 8".
            rawNameTokens.lastOrNull()?.let(::listOf).orEmpty()
        }

        val candidates = mutableListOf<GoogleImageCandidate>()
        val seen = HashSet<String>()
        val originalMatches = originalPattern.findAll(html).toList()
        val matches: List<MatchResult> = if (originalMatches.isNotEmpty()) {
            originalMatches
        } else {
            // Some Google result variants expose original image URLs in arrays
            // instead of the "ou" object field.
            Regex(
                "https?://[^\"\\s<>]+\\.(?:png|jpe?g|webp)(?:\\?[^\"\\s<>]*)?",
                RegexOption.IGNORE_CASE
            ).findAll(html).toList()
        }
        for (match in matches) {
            val rawImageUrl = match.groupValues.getOrNull(1).takeIf { !it.isNullOrBlank() }
                ?: match.value
            val imageUrl = decodeGoogleValue(rawImageUrl).trim()
            val uri = runCatching { URI(imageUrl) }.getOrNull() ?: continue
            if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") ||
                uri.host.isNullOrBlank() ||
                uri.host.contains("encrypted-tbn", true) ||
                uri.host.endsWith("gstatic.com", true) ||
                !seen.add(imageUrl)
            ) continue

            val contextStart = (match.range.first - 2600).coerceAtLeast(0)
            val contextEnd = (match.range.last + 2600).coerceAtMost(html.length)
            val resultContext = html.substring(contextStart, contextEnd)
            val relativePosition = match.range.first - contextStart
            val title = nearestGoogleField(titlePattern, resultContext, relativePosition)
            val sourcePage = nearestGoogleField(pagePattern, resultContext, relativePosition)
                .let(::decodeGoogleValue)
            val searchableTokens = (
                title + " " + uri.path.orEmpty() + " " +
                    runCatching { URI(sourcePage).path.orEmpty() }.getOrDefault("")
                ).lowercase(Locale.ROOT)
                .split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.isNotBlank() }
                .toSet()
            val matchedWords = nameTokens.count { token -> token in searchableTokens }
            val requiredWords = when {
                nameTokens.isEmpty() -> 1
                nameTokens.size <= 2 -> nameTokens.size
                else -> kotlin.math.ceil(nameTokens.size * 0.65).toInt().coerceAtLeast(2)
            }
            if (matchedWords < requiredWords) continue

            val hasLogoHint = Regex("logo|logotype|brand|kanal|channel|png|svg", RegexOption.IGNORE_CASE)
                .containsMatchIn(title + " " + uri.path.orEmpty())
            val extensionHint = uri.path.orEmpty().lowercase(Locale.ROOT)
                .let { it.endsWith(".png") || it.endsWith(".webp") || it.endsWith(".jpg") || it.endsWith(".jpeg") }
            val score = matchedWords * 20 + (if (hasLogoHint) 12 else 0) + (if (extensionHint) 6 else 0)
            val referer = sourcePage.takeIf {
                val ref = runCatching { URI(it) }.getOrNull()
                ref?.scheme in setOf("http", "https") && !ref.host.isNullOrBlank()
            } ?: "https://www.google.com/"
            candidates.add(GoogleImageCandidate(imageUrl, title, referer, score))
        }
        return candidates.sortedByDescending { it.score }
    }

    private fun nearestGoogleField(pattern: Regex, context: String, position: Int): String {
        return pattern.findAll(context)
            .minByOrNull { kotlin.math.abs(it.range.first - position) }
            ?.groupValues?.getOrNull(1)
            .orEmpty()
            .let(::decodeGoogleValue)
    }

    private fun decodeGoogleValue(raw: String): String {
        return raw
            .replace("\\u003d", "=")
            .replace("\\u0026", "&")
            .replace("\\u003a", ":")
            .replace("\\u002f", "/")
            .replace("\\u003c", "<")
            .replace("\\u003e", ">")
            .replace("\\/", "/")
            .replace("\\x3d", "=")
            .replace("&amp;", "&")
            .replace("\\", "")
    }

    private fun downloadSearchPage(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 9000
            readTimeout = 12000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            setRequestProperty("Accept-Language", "tr-TR,tr;q=0.9,en-US;q=0.7,en;q=0.6")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return null
            val length = connection.getHeaderFieldLong("Content-Length", -1L)
            if (length > 4_000_000L) return null
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 4_000_000) return null
                    output.write(buffer, 0, count)
                }
                output.toString(Charsets.UTF_8.name())
            }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadAndValidateLogo(url: String, referer: String): DownloadedLogo? {
        var connection: HttpURLConnection? = null
        return try {
            val uri = URI(url)
            if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                return null
            }
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 9000
                readTimeout = 12000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
                )
                setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "image/png,image/jpeg,image/webp,image/*;q=0.8,*/*;q=0.5")
            }
            val code = connection.responseCode
            if (code !in 200..299) return null
            val contentType = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
            if (contentType.contains("text/html") || contentType.contains("json") || contentType.contains("svg")) {
                return null
            }
            val declaredLength = connection.getHeaderFieldLong("Content-Length", -1L)
            if (declaredLength > 5_000_000L) return null

            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 5_000_000) return null
                    output.write(buffer, 0, count)
                }
            }
            val bytes = output.toByteArray()
            if (bytes.isEmpty()) return null

            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val width = options.outWidth
            val height = options.outHeight
            if (width < 48 || height < 32 || width > 4096 || height > 4096) return null
            val ratio = width.toFloat() / height.toFloat()
            if (ratio < 0.22f || ratio > 6.0f) return null
            val imageMime = options.outMimeType?.lowercase(Locale.ROOT)
                ?: contentType.takeIf { it.startsWith("image/") }
                ?: return null
            if (!imageMime.startsWith("image/") || imageMime.contains("svg")) return null
            DownloadedLogo(bytes, imageMime)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun saveLogoFile(context: Context, channelName: String, image: DownloadedLogo): String? {
        return runCatching {
            val directory = File(context.applicationContext.filesDir, "neon-channel-logos")
            if (!directory.exists() && !directory.mkdirs()) return null
            val key = XtreamSmartChannelStore.normalizeName(channelName)
                .ifBlank { channelName.lowercase(Locale.ROOT) }
            val hash = Integer.toHexString(key.hashCode())
            val extension = when (image.mimeType) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            }
            val file = File(directory, "logo-$hash.$extension")
            FileOutputStream(file, false).use { it.write(image.bytes) }
            Uri.fromFile(file).toString()
        }.getOrNull()
    }

    private fun downloadLogoIndex(): Map<String, String> {
        val channels = downloadJsonArray("https://iptv-org.github.io/api/channels.json")
        val channelIds = LinkedHashMap<String, String>()
        for (i in 0 until channels.length()) {
            val item = channels.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isBlank()) continue
            val names = mutableListOf(item.optString("name"))
            val alt = item.optJSONArray("alt_names")
            if (alt != null) {
                for (j in 0 until alt.length()) names.add(alt.optString(j))
            }
            names.forEach { name ->
                val key = XtreamSmartChannelStore.normalizeName(name)
                if (key.isNotBlank() && key !in channelIds) channelIds[key] = id
            }
        }

        // Current iptv-org data keeps channel identity in channels.json and
        // logo URLs in the separate logos.json dataset.
        val logoRows = downloadJsonArray("https://iptv-org.github.io/api/logos.json")
        val bestLogoByChannel = LinkedHashMap<String, Pair<Boolean, String>>()
        for (i in 0 until logoRows.length()) {
            val item = logoRows.optJSONObject(i) ?: continue
            val channelId = item.optString("channel").trim()
            val logo = item.optString("url").trim()
            if (channelId.isBlank() ||
                (!logo.startsWith("http://", true) && !logo.startsWith("https://", true))
            ) continue
            val inUse = item.optBoolean("in_use", false)
            val current = bestLogoByChannel[channelId]
            if (current == null || (inUse && !current.first)) {
                bestLogoByChannel[channelId] = inUse to logo
            }
        }

        val result = LinkedHashMap<String, String>()
        channelIds.forEach { (name, id) ->
            bestLogoByChannel[id]?.second?.let { result[name] = it }
        }
        return result
    }

    private fun downloadJsonArray(url: String): JSONArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        val raw = try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Logo kataloğu HTTP " + code)
            val size = connection.getHeaderFieldLong("Content-Length", -1L)
            if (size > 20_000_000L) throw IllegalStateException("Logo kataloğu 20 MB sınırını aşıyor.")
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val output = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (output.length + count > 20_000_000) {
                        throw IllegalStateException("Logo kataloğu 20 MB sınırını aşıyor.")
                    }
                    output.append(buffer, 0, count)
                }
                output.toString()
            }
        } finally {
            connection.disconnect()
        }
        return JSONArray(raw)
    }

    private fun showAlternativeInfo(context: Context) {
        val channels = XtreamM3uStore.all(context)
        val possible = channels.groupBy { XtreamSmartChannelStore.normalizeName(it.name) }
            .filter { it.key.isNotBlank() && it.value.map { channel -> channel.url }.distinct().size > 1 }
            .values.sumOf { it.size }
        AlertDialog.Builder(context)
            .setTitle("Alternatif yayın kaynakları")
            .setMessage(
                "Aynı isimli M3U kanallarının farklı yayın adresleri oynatıcıdaki kaynak listesine alternatif olarak eklenir. " +
                    "Xtream kanallarında doğrudan adres, TS ve HLS bağlantıları da ayrı kaynak olarak denenir.\n\n" +
                    "Bulunan farklı M3U URL kayıtları: " + possible + "\n\n" +
                    "Kaynak listesini görmek için kanalı açıp oynatıcıdaki kaynak seçimini kullan."
            )
            .setPositiveButton("Tamam", null)
            .show()
    }

    fun alternativeChannels(context: Context, title: String, excludedId: String = ""): List<XtreamM3uChannel> =
        XtreamSmartChannelStore.matchingM3uChannels(context, title, excludedId)

    private fun fetchXtreamChannels(profile: XtreamProfile): List<XtreamSmartFavorite> {
        val query = "username=" + URLEncoder.encode(profile.username, "UTF-8") +
            "&password=" + URLEncoder.encode(profile.password, "UTF-8") +
            "&action=get_live_streams"
        val url = profile.server.trimEnd('/') + "/player_api.php?" + query
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        val raw = try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Xtream kanal listesi HTTP " + code)
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
        val array = parseLiveArray(raw)
        val seen = HashSet<String>()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val streamId = item.optString("stream_id").ifBlank { item.optString("id") }.trim()
                val name = item.optString("name").ifBlank { item.optString("title") }.trim()
                if (streamId.isBlank() || name.isBlank() || !streamId.matches(Regex("[A-Za-z0-9_-]+"))) continue
                if (!seen.add(streamId)) continue
                val rawLogo = item.optString("stream_icon").ifBlank { item.optString("logo") }
                val logo = rawLogo.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
                val extension = item.optString("container_extension").ifBlank { "ts" }
                    .removePrefix(".").lowercase(Locale.ROOT)
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "ts"
                add(
                    XtreamSmartFavorite(
                        key = "xtream:" + profile.id + ":" + streamId,
                        kind = "xtream",
                        name = name,
                        logo = logo,
                        profileId = profile.id,
                        streamId = streamId,
                        extension = extension,
                        directSource = item.optString("direct_source"),
                        epgId = item.optString("epg_channel_id").ifBlank { item.optString("epg_id") }
                    )
                )
            }
        }
    }

    private fun parseLiveArray(raw: String): JSONArray {
        runCatching { return JSONArray(raw) }
        val root = JSONObject(raw)
        val names = listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
        for (name in names) {
            root.optJSONArray(name)?.let { return it }
        }
        root.optJSONObject("data")?.let { nested ->
            for (name in names) nested.optJSONArray(name)?.let { return it }
        }
        throw IllegalStateException("Xtream sunucusu canlı kanal listesi döndürmedi.")
    }
}
