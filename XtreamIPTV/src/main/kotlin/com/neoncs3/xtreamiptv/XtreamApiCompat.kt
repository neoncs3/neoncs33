package com.neoncs3.xtreamiptv

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.Locale

internal data class XtreamM3uEntry(
    val name: String,
    val url: String,
    val logo: String,
    val group: String
)

/**
 * Shared Xtream compatibility helpers.
 *
 * These helpers deliberately handle URL and payload variations in one place so
 * the provider and profile tools do not each implement slightly different rules.
 */
internal object XtreamApiCompat {
    private val arrayKeys = mapOf(
        "get_live_categories" to listOf("categories", "category", "data", "results", "result", "items"),
        "get_live_streams" to listOf("streams", "live_streams", "channels", "data", "results", "result", "items"),
        "get_short_epg" to listOf("epg_listings", "epg", "listings", "programmes", "programs", "data", "results", "result", "items")
    )
    private val wrapperKeys = listOf("data", "result", "response", "payload", "content")

    fun apiBaseCandidates(server: String): List<String> {
        val uri = runCatching { URI(server.trim().trimEnd('/')) }.getOrNull() ?: return emptyList()
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return emptyList()
        val host = uri.host ?: return emptyList()
        if (scheme !in setOf("http", "https")) return emptyList()

        val origin = runCatching {
            URI(scheme, null, host, uri.port, null, null, null).toASCIIString().trimEnd('/')
        }.getOrNull() ?: return emptyList()
        val path = uri.path.orEmpty().trimEnd('/')
        val candidates = linkedSetOf<String>()

        // Prefer the exact path supplied by the provider. Reverse proxies often
        // expose Xtream below a custom base path such as /iptv or /panel.
        candidates.add(origin + path)
        if (path.isNotBlank()) {
            candidates.add(origin)
            if (path.endsWith("/iptv", ignoreCase = true)) {
                candidates.add(origin + path.dropLast("/iptv".length))
            }
        } else {
            // A few installations expose their API below /iptv while media
            // links remain at the server root. Try this only after the root.
            candidates.add(origin + "/iptv")
        }
        return candidates.filter { it.isNotBlank() }
    }

    fun apiUrl(
        base: String,
        username: String,
        password: String,
        action: String?,
        extra: Map<String, String> = emptyMap()
    ): String {
        val params = linkedMapOf(
            "username" to username,
            "password" to password
        )
        if (!action.isNullOrBlank()) params["action"] = action
        params.putAll(extra)
        val query = params.entries.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
        return base.trimEnd('/') + "/player_api.php?" + query
    }

    /** Blocking counterpart used by profile/settings screens running on worker threads. */
    fun requestApiText(
        server: String,
        username: String,
        password: String,
        action: String? = null,
        extra: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 10000,
        readTimeoutMs: Int = 15000
    ): String {
        var lastCode = 0
        var sawNonJson = false
        var lastApiError = ""
        for (base in apiBaseCandidates(server)) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(apiUrl(base, username, password, action, extra))
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                    )
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                    setRequestProperty("Referer", base.trimEnd('/') + "/")
                }
                val code = connection.responseCode
                if (code !in 200..299) {
                    lastCode = code
                    continue
                }
                val declaredSize = connection.getHeaderFieldLong("Content-Length", -1L)
                if (declaredSize > 12L * 1024L * 1024L) {
                    throw IllegalStateException("Xtream API yanıtı 12 MB sınırını aşıyor.")
                }
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (body.length > 12 * 1024 * 1024) {
                    throw IllegalStateException("Xtream API yanıtı 12 MB sınırını aşıyor.")
                }
                val apiMessage = apiError(body)
                if (apiMessage.isNotBlank()) {
                    lastApiError = apiMessage
                    continue
                }
                if (!isApiPayload(body, action)) {
                    sawNonJson = true
                    continue
                }
                return body.removePrefix("\uFEFF").trim()
            } catch (error: Exception) {
                if (error is IllegalStateException && error.message?.contains("12 MB") == true) throw error
            } finally {
                connection?.disconnect()
            }
        }
        when (lastCode) {
            401, 403 -> throw IllegalStateException("Xtream sunucusu erişimi reddetti (HTTP $lastCode). Hesap veya IP iznini kontrol et.")
            404 -> throw IllegalStateException("player_api.php denenen API yollarında bulunamadı (HTTP 404).")
        }
        if (lastApiError.isNotBlank()) throw IllegalStateException(lastApiError)
        if (sawNonJson) throw IllegalStateException("Xtream sunucusu API yerine HTML veya JSON olmayan yanıt döndürdü.")
        throw IllegalStateException("Xtream API adresine bağlanılamadı veya zaman aşımına uğradı.")
    }

    fun isJsonPayload(raw: String): Boolean {
        val value = raw.removePrefix("\uFEFF").trim()
        if (value.isBlank()) return false
        return when (value.first()) {
            '[' -> runCatching { JSONArray(value) }.isSuccess
            '{' -> runCatching { JSONObject(value) }.isSuccess
            else -> false
        }
    }

    fun isApiPayload(raw: String, action: String?): Boolean {
        if (!isJsonPayload(raw)) return false
        if (apiError(raw).isNotBlank()) return false
        if (!action.isNullOrBlank()) return responseArray(raw, action) != null

        // A login response should identify the account or its server. This
        // prevents an unrelated JSON portal response from being cached as API.
        val root = runCatching { JSONObject(raw.removePrefix("\uFEFF").trim()) }.getOrNull()
            ?: return false
        val queue = java.util.ArrayDeque<Pair<JSONObject, Int>>()
        queue.add(root to 0)
        val identityKeys = setOf(
            "user_info", "userInfo", "server_info", "serverInfo",
            "auth", "username", "exp_date", "is_trial", "status"
        )
        while (queue.isNotEmpty()) {
            val (item, depth) = queue.removeFirst()
            if (identityKeys.any { item.has(it) }) return true
            if (depth < 4) {
                for (key in wrapperKeys) {
                    item.optJSONObject(key)?.let { queue.add(it to depth + 1) }
                }
            }
        }
        return false
    }

    fun responseArray(raw: String, action: String): JSONArray? {
        val value = raw.removePrefix("\uFEFF").trim()
        runCatching { JSONArray(value) }.getOrNull()?.let { return it }
        val root = runCatching { JSONObject(value) }.getOrNull() ?: return null
        val keys = arrayKeys[action].orEmpty() + wrapperKeys

        val queue = java.util.ArrayDeque<Pair<JSONObject, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty()) {
            val (container, depth) = queue.removeFirst()
            for (key in keys) {
                container.optJSONArray(key)?.let { return it }
                container.optJSONObject(key)?.let { objectList ->
                    val values = JSONArray()
                    val names = objectList.keys()
                    var objectCount = 0
                    var invalidValue = false
                    while (names.hasNext()) {
                        val value = objectList.opt(names.next())
                        if (value !is JSONObject) {
                            invalidValue = true
                            break
                        }
                        objectCount++
                        values.put(value)
                    }
                    // Only convert a keyed object when it is genuinely a map of
                    // records, not a wrapper carrying status/data/metadata fields.
                    if (!invalidValue && objectCount > 0) return values
                }
                val nestedText = container.opt(key) as? String
                if (nestedText != null) {
                    val trimmed = nestedText.trimStart()
                    if (trimmed.startsWith("[")) {
                        runCatching { JSONArray(trimmed) }.getOrNull()?.let { return it }
                    } else if (trimmed.startsWith("{")) {
                        val nestedObject = runCatching { JSONObject(trimmed) }.getOrNull()
                        if (nestedObject != null) {
                            val values = JSONArray()
                            val names = nestedObject.keys()
                            var objectCount = 0
                            var invalidValue = false
                            while (names.hasNext()) {
                                val value = nestedObject.opt(names.next())
                                if (value !is JSONObject) {
                                    invalidValue = true
                                    break
                                }
                                objectCount++
                                values.put(value)
                            }
                            if (!invalidValue && objectCount > 0) return values
                        }
                    }
                }
            }
            if (depth < 5) {
                for (key in wrapperKeys) {
                    container.optJSONObject(key)?.let { queue.add(it to depth + 1) }
                }
            }
        }
        return null
    }

    fun apiError(raw: String): String {
        val root = runCatching { JSONObject(raw.removePrefix("\uFEFF").trim()) }.getOrNull()
            ?: return ""
        val userInfo = root.optJSONObject("user_info")
        val auth = userInfo?.opt("auth")?.toString()
        if (auth == "0" || auth.equals("false", true)) return "Kullanıcı adı veya şifre reddedildi."
        val message = sequenceOf(
            root.optString("message"),
            root.optString("error"),
            root.optString("detail")
        ).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
        if (message.isNotBlank()) return message
        val status = root.optString("status").lowercase(Locale.ROOT)
        return status.takeIf {
            it in setOf("error", "failed", "failure", "unauthorized", "forbidden", "invalid")
        }.orEmpty()
    }

    fun parseM3u(raw: String, maxEntries: Int = 10000): List<XtreamM3uEntry> {
        val text = raw.removePrefix("\uFEFF")
        if (text.isBlank() || text.length > 12_000_000 || !text.contains("#EXTM3U", true)) {
            return emptyList()
        }

        fun attribute(source: String, name: String): String {
            val key = Regex.escape(name)
            val pattern = Regex(
                """(?:^|\s)$key\s*=\s*(?:"([^"]*)"|'([^']*)'|([^,\s]*))""",
                RegexOption.IGNORE_CASE
            )
            val match = pattern.find(source) ?: return ""
            return (match.groups[1]?.value ?: match.groups[2]?.value ?: match.groups[3]?.value)
                .orEmpty().trim()
        }

        val output = ArrayList<XtreamM3uEntry>()
        val seen = HashSet<String>()
        var name = ""
        var logo = ""
        var group = "Canlı TV"
        var index = 0
        for (lineRaw in text.lineSequence()) {
            val line = lineRaw.trim()
            if (line.isBlank()) continue
            when {
                line.startsWith("#EXTINF:", true) -> {
                    val info = line.substringAfter(':')
                    val comma = info.indexOf(',')
                    val attrs = if (comma >= 0) info.substring(0, comma) else info
                    val listedName = if (comma >= 0) info.substring(comma + 1).trim() else ""
                    name = attribute(attrs, "tvg-name").ifBlank { listedName }
                    logo = attribute(attrs, "tvg-logo")
                    group = attribute(attrs, "group-title").ifBlank { "Canlı TV" }
                }
                line.startsWith("#EXTGRP:", true) -> {
                    group = line.substringAfter(':').trim().ifBlank { group }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val uri = runCatching { URI(line) }.getOrNull()
                    if (uri != null && uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") &&
                        !uri.host.isNullOrBlank() && seen.add(line)
                    ) {
                        index++
                        val fallback = uri.path.orEmpty().substringAfterLast('/')
                            .substringBeforeLast('.').replace('_', ' ').ifBlank { "Kanal $index" }
                        output.add(
                            XtreamM3uEntry(
                                name = name.ifBlank { fallback }.take(180),
                                url = line,
                                logo = logo.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty(),
                                group = group.ifBlank { "Canlı TV" }.take(100)
                            )
                        )
                        if (output.size >= maxEntries) break
                    }
                    name = ""
                    logo = ""
                    group = "Canlı TV"
                }
            }
        }
        return output
    }
}
