package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import android.widget.Toast
import android.text.InputType
import android.content.ClipboardManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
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
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        }.getOrNull()
    }

    fun saveLogoOverrides(context: Context, values: Map<String, String>) {
        if (values.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(prefs.getString(LOGOS_KEY, "{}") ?: "{}") }
            .getOrDefault(JSONObject())
        values.forEach { (key, value) ->
            if (key.isNotBlank() && (value.startsWith("http://", true) || value.startsWith("https://", true))) {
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
                    "Google Görseller'de eksik logo ara",
                    "Katalogdan otomatik logo bul",
                    "Alternatif yayın kaynakları"
                )
            ) { _, index ->
                when (index) {
                    0 -> showFavorites(context)
                    1 -> addFavorite(context)
                    2 -> scanChannels(context)
                    3 -> removeDuplicates(context)
                    4 -> googleImageLogoSearch(context)
                    5 -> findMissingLogos(context)
                    6 -> showAlternativeInfo(context)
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

    private data class MissingLogoTarget(
        val kind: String,
        val name: String,
        val m3uChannelId: String = "",
        val profileId: String = "",
        val streamId: String = ""
    )

    // Google Images is a user-selected fallback; avoid brittle scraping of private result HTML.
    private fun googleImageLogoSearch(context: Context) {
        Toast.makeText(context, "Logosu eksik kanallar aranıyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val targets = mutableListOf<MissingLogoTarget>()
            XtreamM3uStore.all(context).filter { it.logo.isBlank() }.forEach { channel ->
                targets.add(MissingLogoTarget("m3u", channel.name, m3uChannelId = channel.id))
            }
            val profile = XtreamProfileStore.active(context)
            if (profile != null) {
                runCatching { fetchXtreamChannels(profile) }.getOrDefault(emptyList())
                    .filter { it.logo.isBlank() &&
                        XtreamSmartChannelStore.logoOverride(context, profile.id, it.streamId).isNullOrBlank()
                    }
                    .forEach { channel ->
                        targets.add(
                            MissingLogoTarget(
                                kind = "xtream",
                                name = channel.name,
                                profileId = profile.id,
                                streamId = channel.streamId
                            )
                        )
                    }
            }
            val available = targets.distinctBy {
                it.kind + "|" + it.profileId + "|" + it.m3uChannelId + "|" + it.streamId
            }.take(500).sortedBy { it.name.lowercase(Locale.ROOT) }
            mainHandler.post {
                if (available.isEmpty()) {
                    AlertDialog.Builder(context)
                        .setTitle("Eksik logo bulunamadı")
                        .setMessage("Mevcut M3U ve aktif Xtream profilindeki kanalların logoları dolu görünüyor.")
                        .setPositiveButton("Tamam", null)
                        .show()
                    return@post
                }
                val labels = available.map {
                    (if (it.kind == "xtream") "XTREAM" else "M3U") + " • " + it.name
                }.toTypedArray()
                AlertDialog.Builder(context)
                    .setTitle("Google'da aranacak kanal • " + available.size)
                    .setItems(labels) { _, index ->
                        available.getOrNull(index)?.let { showGoogleLogoActions(context, it) }
                    }
                    .setNegativeButton("Geri") { _, _ -> show(context) }
                    .show()
            }
        }, "NeonGoogleLogoSearch").apply {
            isDaemon = true
            start()
        }
    }

    private fun showGoogleLogoActions(context: Context, target: MissingLogoTarget) {
        AlertDialog.Builder(context)
            .setTitle(target.name)
            .setMessage("Google Görseller'den uygun kanal logosunu bul. Görselin doğrudan adresini kopyaladıktan sonra buraya geri dönüp kaydedebilirsin.")
            .setItems(arrayOf("Google Görseller'de ara", "Logo adresini yapıştır ve kaydet")) { _, index ->
                when (index) {
                    0 -> {
                        val query = target.name + " TV kanal logosu PNG"
                        val searchUrl = "https://www.google.com/search?tbm=isch&q=" +
                            URLEncoder.encode(query, "UTF-8")
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(searchUrl)))
                        }.onFailure {
                            Toast.makeText(context, "Google Görseller açılamadı.", Toast.LENGTH_LONG).show()
                        }
                    }
                    1 -> showGoogleLogoUrlEditor(context, target)
                }
            }
            .setNegativeButton("Geri") { _, _ -> googleImageLogoSearch(context) }
            .show()
    }

    private fun showGoogleLogoUrlEditor(context: Context, target: MissingLogoTarget) {
        val field = EditText(context).apply {
            hint = "https://.../kanal-logosu.png"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val copied = runCatching {
                clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull().orEmpty().trim()
            if (copied.startsWith("http://", true) || copied.startsWith("https://", true)) {
                setText(copied)
            }
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("Logo adresini kaydet")
            .setMessage("Google Görseller'de resmi açıp doğrudan görsel adresini kopyala. Sayfa adresi yerine PNG, JPG veya WebP görsel adresini kullan.")
            .setView(field)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = field.text.toString().trim()
                val uri = runCatching { URI(value) }.getOrNull()
                if (uri == null || uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") ||
                    uri.host.isNullOrBlank()
                ) {
                    Toast.makeText(context, "Geçerli bir doğrudan görsel URL'si gir.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                when (target.kind) {
                    "m3u" -> {
                        val channel = XtreamM3uStore.all(context)
                            .firstOrNull { it.id == target.m3uChannelId }
                        if (channel == null) {
                            Toast.makeText(context, "M3U kanalı artık bulunamadı.", Toast.LENGTH_LONG).show()
                            dialog.dismiss()
                            return@setOnClickListener
                        }
                        XtreamM3uStore.upsert(context, channel.copy(logo = value))
                    }
                    "xtream" -> {
                        XtreamSmartChannelStore.saveLogoOverrides(
                            context,
                            mapOf(target.profileId + "|" + target.streamId to value)
                        )
                    }
                }
                val updatedFavorites = XtreamSmartChannelStore.all(context).map { favorite ->
                    val matches = if (target.kind == "m3u") {
                        favorite.kind == "m3u" && favorite.m3uChannelId == target.m3uChannelId
                    } else {
                        favorite.kind == "xtream" && favorite.profileId == target.profileId &&
                            favorite.streamId == target.streamId
                    }
                    if (matches) favorite.copy(logo = value) else favorite
                }
                XtreamSmartChannelStore.save(context, updatedFavorites)
                dialog.dismiss()
                Toast.makeText(context, target.name + " logosu kaydedildi.", Toast.LENGTH_LONG).show()
            }
        }
        dialog.show()
    }

    private fun findMissingLogos(context: Context) {
        Toast.makeText(context, "Kanal logo kataloğu kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = runCatching {
                val logos = downloadLogoIndex()
                var m3uUpdated = 0
                val channels = XtreamM3uStore.all(context).map { channel ->
                    if (channel.logo.isNotBlank()) return@map channel
                    val logo = logos[XtreamSmartChannelStore.normalizeName(channel.name)]
                    if (!logo.isNullOrBlank()) {
                        m3uUpdated++
                        channel.copy(logo = logo)
                    } else channel
                }
                if (m3uUpdated > 0) XtreamM3uStore.save(context, channels)

                var xtreamUpdated = 0
                val overrides = linkedMapOf<String, String>()
                val profile = XtreamProfileStore.active(context)
                if (profile != null) {
                    fetchXtreamChannels(profile).forEach { favorite ->
                        if (favorite.logo.isBlank() &&
                            XtreamSmartChannelStore.logoOverride(context, profile.id, favorite.streamId).isNullOrBlank()
                        ) {
                            val logo = logos[XtreamSmartChannelStore.normalizeName(favorite.name)]
                            if (!logo.isNullOrBlank()) {
                                overrides[profile.id + "|" + favorite.streamId] = logo
                                xtreamUpdated++
                            }
                        }
                    }
                }
                XtreamSmartChannelStore.saveLogoOverrides(context, overrides)

                val favorites = XtreamSmartChannelStore.all(context).map { favorite ->
                    if (favorite.logo.isNotBlank()) favorite else {
                        val logo = when (favorite.kind) {
                            "m3u" -> channels.firstOrNull { it.id == favorite.m3uChannelId }?.logo
                            "xtream" -> overrides[favorite.profileId + "|" + favorite.streamId]
                                ?: XtreamSmartChannelStore.logoOverride(context, favorite.profileId, favorite.streamId)
                            else -> null
                        }
                        if (!logo.isNullOrBlank()) favorite.copy(logo = logo) else favorite
                    }
                }
                XtreamSmartChannelStore.save(context, favorites)
                Triple(m3uUpdated, xtreamUpdated, logos.size)
            }.getOrElse { error -> error }
            mainHandler.post {
                if (result is Triple<*, *, *>) {
                    AlertDialog.Builder(context)
                        .setTitle("Logo arama tamamlandı")
                        .setMessage(
                            "M3U kanalına eklenen logo: " + result.first + "\n" +
                                "Xtream kanalına bulunan logo: " + result.second + "\n" +
                                "Katalogda bulunan kanal adı: " + result.third + "\n\n" +
                                "Sadece logosu boş olan kanallar güncellendi. Ana sayfayı yenile."
                        )
                        .setPositiveButton("Tamam", null)
                        .show()
                } else {
                    Toast.makeText(
                        context,
                        (result as? Exception)?.message ?: "Logo kataloğu okunamadı.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "NeonSmartLogoSearch").apply {
            isDaemon = true
            start()
        }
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
