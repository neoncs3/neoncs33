package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.EditText
import android.widget.CheckBox
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.io.IOException
import javax.net.ssl.SSLException
import java.util.UUID

internal data class XtreamProfile(
    val id: String,
    val name: String,
    val server: String,
    val username: String,
    val password: String,
    val epgUrl: String = ""
)

internal object XtreamProfileStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val PROFILES_KEY = "profiles"
    private const val ACTIVE_KEY = "active_profile"

    @Volatile private var applicationContext: Context? = null

    fun initialize(context: Context) {
        applicationContext = context.applicationContext
    }

    fun context(): Context = applicationContext
        ?: throw IllegalStateException("Xtream IPTV profilleri henüz başlatılmadı.")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<XtreamProfile> {
        val raw = prefs(context).getString(PROFILES_KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val server = item.optString("server").takeIf { it.isNotBlank() } ?: continue
                    val username = item.optString("username").takeIf { it.isNotBlank() } ?: continue
                    val password = item.optString("password").takeIf { it.isNotBlank() } ?: continue
                    val epgUrl = item.optString("epg_url").trim()
                    add(XtreamProfile(id, name, server, username, password, epgUrl))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun activeId(context: Context): String? =
        prefs(context).getString(ACTIVE_KEY, null)

    fun active(context: Context): XtreamProfile? {
        val profiles = all(context)
        val activeId = activeId(context)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    }

    fun byId(context: Context, id: String): XtreamProfile? =
        all(context).firstOrNull { it.id == id }

    fun save(context: Context, profiles: List<XtreamProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("server", profile.server)
                    .put("username", profile.username)
                    .put("password", profile.password)
                    .put("epg_url", profile.epgUrl)
            )
        }
        prefs(context).edit().putString(PROFILES_KEY, array.toString()).apply()
    }

    fun setActive(context: Context, id: String) {
        prefs(context).edit().putString(ACTIVE_KEY, id).apply()
    }

    fun delete(context: Context, id: String) {
        val remaining = all(context).filterNot { it.id == id }
        save(context, remaining)
        if (activeId(context) == id) {
            prefs(context).edit()
                .putString(ACTIVE_KEY, remaining.firstOrNull()?.id)
                .apply()
        }
    }

    internal data class ParsedConnection(
        val server: String,
        val username: String,
        val password: String,
        val streamId: String? = null
    )

    /**
     * Accepts Xtream base, playlist and media URL formats:
     *   https://host/user/password
     *   https://host/iptv/user/password/
     *   https://host/live/user/password/streamId.ts
     *   https://host/movie/user/password/streamId.mp4
     *   https://host/player_api.php?username=...&password=...
     *
     * "iptv", "live", "movie", "series" and "timeshift" are route names,
     * not part of the API base URL. Any path before the route is preserved.
     */
    fun parseConnectionUrl(raw: String): ParsedConnection? {
        return runCatching {
            val value = raw.trim().let { if (it.contains("://")) it else "http://$it" }
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) {
                return null
            }

            val queryValues = uri.rawQuery.orEmpty()
                .split("&")
                .filter { it.isNotBlank() }
                .associate { part ->
                    URLDecoder.decode(part.substringBefore("="), "UTF-8") to
                        URLDecoder.decode(part.substringAfter("=", ""), "UTF-8")
                }
            val queryUser = queryValues["username"]?.takeIf { it.isNotBlank() }
            val queryPassword = queryValues["password"]?.takeIf { it.isNotBlank() }
            if (queryUser != null && queryPassword != null) {
                var basePath = uri.path.orEmpty().trimEnd('/')
                if (basePath.lowercase().endsWith("/player_api.php")) {
                    basePath = basePath.dropLast("/player_api.php".length)
                } else if (basePath.lowercase().endsWith("/get.php")) {
                    basePath = basePath.dropLast("/get.php".length)
                }
                val server = URI(scheme, null, uri.host, uri.port, basePath, null, null)
                    .toASCIIString().trimEnd('/')
                return ParsedConnection(server, queryUser, queryPassword)
            }

            val parts = uri.rawPath.orEmpty().split("/").filter { it.isNotBlank() }
            val routePrefixIndex = parts.indexOfFirst {
                it.lowercase() in setOf("iptv", "live", "movie", "series", "timeshift")
            }
            val credentialStart = if (routePrefixIndex >= 0) routePrefixIndex + 1 else 0
            if (parts.size < credentialStart + 2) return null

            // Path segments are not form-encoded: preserve literal '+' characters.
            val username = Uri.decode(parts[credentialStart])
            val password = Uri.decode(parts[credentialStart + 1])
            if (username.isBlank() || password.isBlank() ||
                username.endsWith(".php", true) || password.endsWith(".php", true)
            ) return null

            val prefix = if (routePrefixIndex >= 0) {
                // /iptv/USER/PASS is commonly a custom API base path, while
                // /live, /movie and /series are media routes below the server root.
                if (parts[routePrefixIndex].equals("iptv", ignoreCase = true)) {
                    parts.take(routePrefixIndex + 1)
                } else {
                    parts.take(routePrefixIndex)
                }
            } else {
                emptyList()
            }
            val basePath = if (prefix.isEmpty()) "" else "/" + prefix.joinToString("/")
            val server = URI(scheme, null, uri.host, uri.port, basePath, null, null)
                .toASCIIString().trimEnd('/')
            val streamId = parts.getOrNull(credentialStart + 2)?.takeIf { it.isNotBlank() }

            ParsedConnection(server, username, password, streamId)
        }.getOrNull()
    }

    fun credentialsFromUrl(raw: String): Pair<String?, String?> {
        val parsed = parseConnectionUrl(raw) ?: return null to null
        return parsed.username to parsed.password
    }

    fun normalizeServer(raw: String): String? {
        val value = raw.trim()
        if (value.isBlank()) return null
        val parsed = parseConnectionUrl(value)
        if (parsed != null) return parsed.server

        var normalized = value
        if (!normalized.contains("://")) normalized = "http://$normalized"
        normalized = normalized.substringBefore("#").substringBefore("?").trimEnd('/')
        return runCatching {
            val uri = URI(normalized)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https") ||
                uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null
            ) return null

            var path = uri.path.orEmpty().trimEnd('/')
            val lowerPath = path.lowercase()
            when {
                lowerPath.endsWith("/player_api.php") ->
                    path = path.dropLast("/player_api.php".length)
                lowerPath.endsWith("/get.php") ->
                    path = path.dropLast("/get.php".length)
            }

            URI(scheme, null, uri.host, uri.port, path.trimEnd('/'), null, null)
                .toASCIIString().trimEnd('/')
        }.getOrNull()
    }
}


internal data class XtreamM3uChannel(
    val id: String,
    val name: String,
    val url: String,
    val logo: String,
    val group: String,
    val sourcePlaylistId: String? = null
)

internal data class XtreamM3uPlaylist(
    val id: String,
    val name: String,
    val url: String,
    val lastSyncedAt: Long = 0L,
    val channelCount: Int = 0
)

internal object XtreamM3uPlaylistStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val PLAYLISTS_KEY = "m3u_playlists"

    fun all(context: Context): List<XtreamM3uPlaylist> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PLAYLISTS_KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    val name = item.optString("name").trim()
                    val url = item.optString("url").trim()
                    val uri = runCatching { URI(url) }.getOrNull()
                    if (id.isBlank() || name.isBlank() || uri == null ||
                        uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()
                    ) continue
                    add(
                        XtreamM3uPlaylist(
                            id = id,
                            name = name,
                            url = url,
                            lastSyncedAt = item.optLong("last_synced_at", 0L),
                            channelCount = item.optInt("channel_count", 0).coerceAtLeast(0)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, playlists: List<XtreamM3uPlaylist>) {
        val array = JSONArray()
        playlists.forEach { playlist ->
            array.put(
                JSONObject()
                    .put("id", playlist.id)
                    .put("name", playlist.name)
                    .put("url", playlist.url)
                    .put("last_synced_at", playlist.lastSyncedAt)
                    .put("channel_count", playlist.channelCount)
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(PLAYLISTS_KEY, array.toString())
            .apply()
    }

    fun upsert(context: Context, playlist: XtreamM3uPlaylist) {
        val playlists = all(context).toMutableList()
        val index = playlists.indexOfFirst { it.id == playlist.id }
        if (index >= 0) {
            playlists[index] = playlist
        } else {
            if (playlists.size >= 30) {
                throw IllegalStateException("En fazla 30 kayıtlı M3U listesi ekleyebilirsin.")
            }
            playlists.add(playlist)
        }
        save(context, playlists)
    }

    fun delete(context: Context, id: String) {
        save(context, all(context).filterNot { it.id == id })
    }
}

internal object XtreamM3uStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val CHANNELS_KEY = "manual_m3u_channels"

    fun all(context: Context): List<XtreamM3uChannel> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CHANNELS_KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val url = item.optString("url").takeIf {
                        it.startsWith("http://", true) || it.startsWith("https://", true)
                    } ?: continue
                    add(
                        XtreamM3uChannel(
                            id = id,
                            name = name,
                            url = url,
                            logo = item.optString("logo"),
                            group = item.optString("group").ifBlank { "Kendi M3U" },
                            sourcePlaylistId = item.optString("source_playlist_id")
                                .takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, channels: List<XtreamM3uChannel>) {
        val array = JSONArray()
        channels.forEach { channel ->
            array.put(
                JSONObject()
                    .put("id", channel.id)
                    .put("name", channel.name)
                    .put("url", channel.url)
                    .put("logo", channel.logo)
                    .put("group", channel.group)
                    .put("source_playlist_id", channel.sourcePlaylistId ?: "")
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(CHANNELS_KEY, array.toString())
            .apply()
    }

    fun upsert(context: Context, channel: XtreamM3uChannel) {
        val channels = all(context).toMutableList()
        val index = channels.indexOfFirst { it.id == channel.id }
        if (index >= 0) channels[index] = channel else channels.add(channel)
        save(context, channels)
    }

    data class ImportSummary(val added: Int, val duplicates: Int, val invalid: Int)

    private fun attribute(attributes: String, name: String): String {
        val escaped = Regex.escape(name)
        val match = Regex(
            """(?:^|\s)$escaped\s*=\s*(?:"([^"]*)"|'([^']*)'|([^,\s]*))""",
            RegexOption.IGNORE_CASE
        ).find(attributes) ?: return ""
        return (match.groups[1]?.value ?: match.groups[2]?.value ?: match.groups[3]?.value).orEmpty().trim()
    }

    fun importText(context: Context, rawText: String): ImportSummary {
        if (rawText.length > 2_000_000) {
            throw IllegalArgumentException("M3U metni 2 MB sınırını aşıyor.")
        }
        val text = rawText.removePrefix("\uFEFF")
        if (text.isBlank()) throw IllegalArgumentException("M3U listesi boş.")
        val existing = all(context).toMutableList()
        val existingUrls = existing.map { it.url.trim() }.toMutableSet()
        val importedUrls = HashSet<String>()
        val addedChannels = mutableListOf<XtreamM3uChannel>()
        var duplicates = 0
        var invalid = 0
        var channelIndex = 0
        var pendingTitle = ""
        var pendingLogo = ""
        var pendingGroup = "Kendi M3U"

        for (lineRaw in text.lineSequence()) {
            val line = lineRaw.trim().removePrefix("\uFEFF")
            if (line.isBlank()) continue
            when {
                line.startsWith("#EXTINF:", true) -> {
                    val info = line.substringAfter(':')
                    val comma = info.indexOf(',')
                    val attributes = if (comma >= 0) info.substring(0, comma) else info
                    val listedTitle = if (comma >= 0) info.substring(comma + 1).trim() else ""
                    pendingTitle = attribute(attributes, "tvg-name").ifBlank { listedTitle }
                    pendingLogo = attribute(attributes, "tvg-logo")
                    pendingGroup = attribute(attributes, "group-title").ifBlank { "Kendi M3U" }
                }
                line.startsWith("#EXTGRP:", true) -> {
                    pendingGroup = line.substringAfter(':').trim().ifBlank { pendingGroup }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val uri = runCatching { URI(line) }.getOrNull()
                    if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                        invalid++
                    } else {
                        channelIndex++
                        val duplicateKey = line.trim()
                        if (duplicateKey in existingUrls || !importedUrls.add(duplicateKey)) {
                            duplicates++
                        } else if (existing.size + addedChannels.size >= 5000) {
                            invalid++
                        } else {
                            val fallbackTitle = uri.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                                ?.substringBeforeLast('.')?.replace('_', ' ')
                                ?.takeIf { it.isNotBlank() }
                                ?: "Kanal $channelIndex"
                            addedChannels.add(
                                XtreamM3uChannel(
                                    id = UUID.randomUUID().toString(),
                                    name = pendingTitle.ifBlank { fallbackTitle },
                                    url = line,
                                    logo = pendingLogo,
                                    group = pendingGroup.ifBlank { "Kendi M3U" }
                                )
                            )
                        }
                    }
                    pendingTitle = ""
                    pendingLogo = ""
                    pendingGroup = "Kendi M3U"
                }
            }
        }

        if (addedChannels.isNotEmpty()) save(context, existing + addedChannels)
        return ImportSummary(addedChannels.size, duplicates, invalid)
    }

    /**
     * Replaces only channels owned by the selected saved playlist. Channels
     * created manually, imported from clipboard, or owned by other playlists
     * remain untouched. Channel IDs are stable across refreshes.
     */
    fun importPlaylistText(
        context: Context,
        rawText: String,
        playlistId: String,
        playlistName: String
    ): ImportSummary {
        if (rawText.length > 2_000_000) {
            throw IllegalArgumentException("M3U metni 2 MB sınırını aşıyor.")
        }
        val text = rawText.removePrefix("\uFEFF")
        if (text.isBlank()) throw IllegalArgumentException("M3U listesi boş.")

        val otherChannels = all(context).filter { it.sourcePlaylistId != playlistId }
        val existingUrls = otherChannels.map { it.url.trim() }.toMutableSet()
        val importedUrls = HashSet<String>()
        val refreshedChannels = mutableListOf<XtreamM3uChannel>()
        var duplicates = 0
        var invalid = 0
        var validEntries = 0
        var channelIndex = 0
        var pendingTitle = ""
        var pendingLogo = ""
        var pendingGroup = ""

        for (lineRaw in text.lineSequence()) {
            val line = lineRaw.trim().removePrefix("\uFEFF")
            if (line.isBlank()) continue
            when {
                line.startsWith("#EXTINF:", true) -> {
                    val info = line.substringAfter(':')
                    val comma = info.indexOf(',')
                    val attributes = if (comma >= 0) info.substring(0, comma) else info
                    val listedTitle = if (comma >= 0) info.substring(comma + 1).trim() else ""
                    pendingTitle = attribute(attributes, "tvg-name").ifBlank { listedTitle }
                    pendingLogo = attribute(attributes, "tvg-logo")
                    pendingGroup = attribute(attributes, "group-title")
                }
                line.startsWith("#EXTGRP:", true) -> {
                    pendingGroup = line.substringAfter(':').trim().ifBlank { pendingGroup }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val uri = runCatching { URI(line) }.getOrNull()
                    if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                        invalid++
                    } else {
                        validEntries++
                        channelIndex++
                        val duplicateKey = line.trim()
                        if (duplicateKey in existingUrls || !importedUrls.add(duplicateKey)) {
                            duplicates++
                        } else if (otherChannels.size + refreshedChannels.size >= 5000) {
                            invalid++
                        } else {
                            val fallbackTitle = uri.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                                ?.substringBeforeLast('.')?.replace('_', ' ')
                                ?.takeIf { it.isNotBlank() }
                                ?: "Kanal $channelIndex"
                            val rawGroup = pendingGroup.ifBlank { "Genel" }
                            val displayGroup = "$playlistName • $rawGroup"
                            val stableId = UUID.nameUUIDFromBytes(
                                (playlistId + "|" + line.trim()).toByteArray(Charsets.UTF_8)
                            ).toString()
                            refreshedChannels.add(
                                XtreamM3uChannel(
                                    id = stableId,
                                    name = pendingTitle.ifBlank { fallbackTitle },
                                    url = line,
                                    logo = pendingLogo,
                                    group = displayGroup,
                                    sourcePlaylistId = playlistId
                                )
                            )
                        }
                    }
                    pendingTitle = ""
                    pendingLogo = ""
                    pendingGroup = ""
                }
            }
        }

        if (validEntries == 0) {
            throw IllegalArgumentException("M3U içinde geçerli bir http:// veya https:// kanal adresi bulunamadı. Eski kayıtlar korunmuştur.")
        }

        save(context, otherChannels + refreshedChannels)
        return ImportSummary(refreshedChannels.size, duplicates, invalid)
    }

    fun delete(context: Context, id: String) {
        save(context, all(context).filterNot { it.id == id })
    }

    fun deletePlaylist(context: Context, playlistId: String) {
        save(context, all(context).filterNot { it.sourcePlaylistId == playlistId })
        XtreamM3uPlaylistStore.delete(context, playlistId)
    }
}

internal object XtreamHomeCategoryStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val HIDDEN_KEY = "hidden_home_categories"
    private const val CACHE_KEY = "home_category_cache"
    private const val PROFILE_MIGRATED_KEY = "xtream_profile_categories_migrated"

    fun xtreamKey(profileId: String, name: String): String = "xtream:$profileId:$name"
    fun m3uKey(group: String): String = "m3u:$group"

    fun hidden(context: Context): Set<String> =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(HIDDEN_KEY, emptySet())
            ?.toSet()
            ?: emptySet()

    fun isVisible(context: Context, key: String): Boolean =
        key !in hidden(context)

    fun saveHidden(context: Context, keys: Set<String>) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(HIDDEN_KEY, HashSet(keys))
            .apply()
    }

    /**
     * Old releases stored Xtream visibility without a profile ID. On the first
     * successful category load, carry those choices to the then-active profile
     * only. Other profiles start with their own independent visible categories.
     */
    fun migrateLegacyXtream(context: Context, profileId: String, names: Collection<String>) {
        val cleanNames = names.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (profileId.isBlank() || cleanNames.isEmpty()) return

        val preferences = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (preferences.getBoolean(PROFILE_MIGRATED_KEY, false)) return

        val hidden = preferences.getStringSet(HIDDEN_KEY, emptySet())
            ?.toMutableSet()
            ?: mutableSetOf()
        val knownProfileIds = XtreamProfileStore.all(context).map { it.id }.toSet()
        val legacyKeys = hidden.filter { key ->
            key.startsWith("xtream:") &&
                knownProfileIds.none { knownId -> key.startsWith("xtream:$knownId:") }
        }.toSet()
        cleanNames.forEach { name ->
            if ("xtream:$name" in legacyKeys) {
                hidden.add(xtreamKey(profileId, name))
            }
        }
        // Retire old global keys so a later backup/restore cannot apply them
        // accidentally to a different profile.
        hidden.removeAll(legacyKeys)
        preferences.edit()
            .putStringSet(HIDDEN_KEY, HashSet(hidden))
            .putBoolean(PROFILE_MIGRATED_KEY, true)
            .apply()
    }

    /**
     * The settings screen reads the category names that the provider itself
     * successfully used to build the home page. This avoids a second,
     * potentially incompatible API request from the settings activity.
     */
    fun cachedXtream(context: Context, profileId: String): List<String> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CACHE_KEY, "{}")
            ?: "{}"
        return runCatching {
            val array = JSONObject(raw).optJSONArray(profileId) ?: return emptyList()
            buildList {
                for (index in 0 until array.length()) {
                    val name = array.optString(index).trim()
                    if (name.isNotBlank() && name !in this) add(name)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun rememberXtream(context: Context, profileId: String, names: Collection<String>) {
        val cleanNames = names.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (profileId.isBlank() || cleanNames.isEmpty()) return

        val preferences = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching {
            JSONObject(preferences.getString(CACHE_KEY, "{}") ?: "{}")
        }.getOrDefault(JSONObject())
        root.put(profileId, JSONArray(cleanNames))
        preferences.edit().putString(CACHE_KEY, root.toString()).apply()
    }
}

internal object XtreamBackupStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val FORMAT = "NeonXtreamIPTVBackup"

    data class Summary(
        val profileCount: Int,
        val channelCount: Int,
        val playlistCount: Int,
        val hiddenCategoryCount: Int
    )

    private data class Snapshot(
        val profiles: List<XtreamProfile>,
        val activeProfileId: String?,
        val channels: List<XtreamM3uChannel>,
        val playlists: List<XtreamM3uPlaylist>,
        val hiddenCategories: Set<String>,
        val categoryCache: JSONObject
    )

    fun create(context: Context): String {
        val values = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .all
        val profiles = runCatching {
            JSONArray(values["profiles"] as? String ?: "[]")
        }.getOrDefault(JSONArray())
        val channels = runCatching {
            JSONArray(values["manual_m3u_channels"] as? String ?: "[]")
        }.getOrDefault(JSONArray())
        val playlists = runCatching {
            JSONArray(values["m3u_playlists"] as? String ?: "[]")
        }.getOrDefault(JSONArray())
        val hidden = (values["hidden_home_categories"] as? Set<*>)
            ?.mapNotNull { it as? String }
            ?: emptyList()
        val cache = runCatching {
            JSONObject(values["home_category_cache"] as? String ?: "{}")
        }.getOrDefault(JSONObject())

        return JSONObject()
            .put("format", FORMAT)
            .put("version", 2)
            .put("created_at", System.currentTimeMillis())
            .put("profiles", profiles)
            .put("active_profile", values["active_profile"] as? String ?: "")
            .put("m3u_channels", channels)
            .put("m3u_playlists", playlists)
            .put("hidden_categories", JSONArray(hidden))
            .put("home_category_cache", cache)
            .toString(2)
    }

    private fun parse(raw: String): Snapshot {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw IllegalArgumentException("Yedek metni geçerli JSON değil.")
        }
        if (root.optString("format") != FORMAT || root.optInt("version") !in 1..2) {
            throw IllegalArgumentException("Bu dosya desteklenen Neon Xtream yedeği değil.")
        }

        val profileArray = root.optJSONArray("profiles")
            ?: throw IllegalArgumentException("Yedekte IPTV profil listesi bulunamadı.")
        val profiles = buildList {
            val ids = HashSet<String>()
            for (index in 0 until profileArray.length()) {
                val item = profileArray.optJSONObject(index)
                    ?: throw IllegalArgumentException("Yedekte bozuk profil kaydı var.")
                val id = item.optString("id").trim()
                val name = item.optString("name").trim()
                val server = XtreamProfileStore.normalizeServer(item.optString("server"))
                val username = item.optString("username").trim()
                val password = item.optString("password")
                val epgUrl = item.optString("epg_url").trim()
                val epgUri = if (epgUrl.isBlank()) null else runCatching { URI(epgUrl) }.getOrNull()
                if (id.isBlank() || !ids.add(id) || name.isBlank() ||
                    server.isNullOrBlank() || username.isBlank() || password.isBlank() ||
                    (epgUrl.isNotBlank() &&
                        (epgUri == null || epgUri.scheme !in setOf("http", "https") || epgUri.host.isNullOrBlank()))
                ) {
                    throw IllegalArgumentException("Yedekte eksik veya geçersiz IPTV profil bilgisi var.")
                }
                add(XtreamProfile(id, name, server, username, password, epgUrl))
            }
        }

        val channelArray = root.optJSONArray("m3u_channels")
            ?: throw IllegalArgumentException("Yedekte M3U kanal listesi bulunamadı.")
        val channels = buildList {
            val ids = HashSet<String>()
            for (index in 0 until channelArray.length()) {
                val item = channelArray.optJSONObject(index)
                    ?: throw IllegalArgumentException("Yedekte bozuk M3U kanal kaydı var.")
                val id = item.optString("id").trim()
                val name = item.optString("name").trim()
                val url = item.optString("url").trim()
                val uri = runCatching { URI(url) }.getOrNull()
                if (id.isBlank() || !ids.add(id) || name.isBlank() ||
                    uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()
                ) {
                    throw IllegalArgumentException("Yedekte geçersiz M3U kanal adresi veya bilgisi var.")
                }
                add(
                    XtreamM3uChannel(
                        id = id,
                        name = name,
                        url = url,
                        logo = item.optString("logo"),
                        group = item.optString("group").ifBlank { "Kendi M3U" },
                        sourcePlaylistId = item.optString("source_playlist_id").takeIf { it.isNotBlank() }
                    )
                )
            }
        }

        val playlistArray = root.optJSONArray("m3u_playlists") ?: JSONArray()
        val playlists = buildList {
            val ids = HashSet<String>()
            for (index in 0 until playlistArray.length()) {
                val item = playlistArray.optJSONObject(index)
                    ?: throw IllegalArgumentException("Yedekte bozuk M3U liste kaydı var.")
                val id = item.optString("id").trim()
                val name = item.optString("name").trim()
                val url = item.optString("url").trim()
                val uri = runCatching { URI(url) }.getOrNull()
                if (id.isBlank() || !ids.add(id) || name.isBlank() ||
                    uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()
                ) {
                    throw IllegalArgumentException("Yedekte geçersiz M3U liste adresi veya bilgisi var.")
                }
                add(
                    XtreamM3uPlaylist(
                        id = id,
                        name = name,
                        url = url,
                        lastSyncedAt = item.optLong("last_synced_at", 0L),
                        channelCount = item.optInt("channel_count", 0).coerceAtLeast(0)
                    )
                )
            }
        }

        val hiddenArray = root.optJSONArray("hidden_categories") ?: JSONArray()
        val hidden = buildSet {
            for (index in 0 until hiddenArray.length()) {
                hiddenArray.optString(index).trim().takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        val cache = root.optJSONObject("home_category_cache") ?: JSONObject()
        val requestedActive = root.optString("active_profile").takeIf { it.isNotBlank() }
        val active = profiles.firstOrNull { it.id == requestedActive }?.id
            ?: profiles.firstOrNull()?.id

        return Snapshot(profiles, active, channels, playlists, hidden, cache)
    }

    fun inspect(raw: String): Summary {
        val snapshot = parse(raw)
        return Summary(
            profileCount = snapshot.profiles.size,
            channelCount = snapshot.channels.size,
            playlistCount = snapshot.playlists.size,
            hiddenCategoryCount = snapshot.hiddenCategories.size
        )
    }

    fun restore(context: Context, raw: String): Summary {
        val snapshot = parse(raw)
        val editor = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString("profiles", JSONArray().apply {
                snapshot.profiles.forEach { profile ->
                    put(
                        JSONObject()
                            .put("id", profile.id)
                            .put("name", profile.name)
                            .put("server", profile.server)
                            .put("username", profile.username)
                            .put("password", profile.password)
                            .put("epg_url", profile.epgUrl)
                    )
                }
            }.toString())
            .putString("active_profile", snapshot.activeProfileId)
            .putString("manual_m3u_channels", JSONArray().apply {
                snapshot.channels.forEach { channel ->
                    put(
                        JSONObject()
                            .put("id", channel.id)
                            .put("name", channel.name)
                            .put("url", channel.url)
                            .put("logo", channel.logo)
                            .put("group", channel.group)
                            .put("source_playlist_id", channel.sourcePlaylistId ?: "")
                    )
                }
            }.toString())
            .putString("m3u_playlists", JSONArray().apply {
                snapshot.playlists.forEach { playlist ->
                    put(
                        JSONObject()
                            .put("id", playlist.id)
                            .put("name", playlist.name)
                            .put("url", playlist.url)
                            .put("last_synced_at", playlist.lastSyncedAt)
                            .put("channel_count", playlist.channelCount)
                    )
                }
            }.toString())
            .putStringSet("hidden_home_categories", HashSet(snapshot.hiddenCategories))
            .putString("home_category_cache", snapshot.categoryCache.toString())

        if (!editor.commit()) {
            throw IllegalStateException("Yedek verileri cihaza kaydedilemedi.")
        }
        return inspect(raw)
    }
}

internal object XtreamProfileSettings {
    fun show(context: Context) {
        val profiles = XtreamProfileStore.all(context)
        val activeId = XtreamProfileStore.activeId(context)
        val profileLabels = profiles.map { profile ->
            val marker = if (profile.id == activeId) "✓ " else ""
            val host = runCatching { URI(profile.server).host }.getOrNull().orEmpty()
            "$marker${profile.name}  •  $host"
        }
        val labels = (profileLabels + listOf(
            "⚙ Ana Sayfa Kategorileri",
            "Yedekleme / Geri Yükleme",
            "Akıllı Kanal Kontrolü"
        )).toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Xtream IPTV • Profiller")
            .setItems(labels) { _, index ->
                when {
                    index == profiles.size -> showHomeCategorySettings(context)
                    index == profiles.size + 1 -> showBackupRestore(context)
                    index == profiles.size + 2 -> XtreamSmartChannelSettings.show(context)
                    else -> profiles.getOrNull(index)?.let { showProfileActions(context, it) }
                }
            }
            .setPositiveButton("Profil Ekle") { _, _ ->
                showEditor(context, null)
            }
            .setNeutralButton("M3U Listem") { _, _ ->
                showM3uManager(context)
            }
            .setNegativeButton("Kapat", null)
            .show()
    }


    private fun showBackupRestore(context: Context) {
        AlertDialog.Builder(context)
            .setTitle("IPTV Yedekleme")
            .setItems(
                arrayOf(
                    "Yedek oluştur • Panoya kopyala",
                    "Yedekten geri yükle • Panodan al"
                )
            ) { _, index ->
                when (index) {
                    0 -> {
                        AlertDialog.Builder(context)
                            .setTitle("Yedek güvenliği")
                            .setMessage(
                                "Yedek; IPTV kullanıcı adlarını, şifrelerini, sunucu adreslerini, " +
                                    "M3U kanallarını ve kategori tercihlerini içerir. Şifrelenmez. " +
                                    "Yalnızca güvenli bir yere kaydet ve kimseyle paylaşma."
                            )
                            .setPositiveButton("Yedeği kopyala") { _, _ ->
                                val backup = XtreamBackupStore.create(context)
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("Neon Xtream IPTV yedeği", backup)
                                )
                                Toast.makeText(
                                    context,
                                    "Yedek panoya kopyalandı. Güvenli bir yere kaydet.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            .setNegativeButton("İptal", null)
                            .show()
                    }
                    1 -> restoreBackupFromClipboard(context)
                }
            }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }

    private fun restoreBackupFromClipboard(context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(context, "Panoda geri yüklenecek bir yedek bulunamadı.", Toast.LENGTH_LONG).show()
            return
        }

        val summary = try {
            XtreamBackupStore.inspect(raw)
        } catch (error: Exception) {
            Toast.makeText(
                context,
                error.message ?: "Yedek dosyası okunamadı.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        AlertDialog.Builder(context)
            .setTitle("Yedek geri yüklensin mi?")
            .setMessage(
                "Yedekte ${summary.profileCount} IPTV profili, ${summary.playlistCount} kayıtlı M3U listesi, " +
                    "${summary.channelCount} M3U kanalı ve ${summary.hiddenCategoryCount} gizli kategori tercihi var.\n\n" +
                    "Bu işlem cihazdaki mevcut IPTV profillerini, M3U kanallarını ve kategori tercihlerini " +
                    "yedekteki verilerle değiştirir. Devam etmek istiyor musun?"
            )
            .setPositiveButton("Geri Yükle") { _, _ ->
                try {
                    XtreamBackupStore.restore(context, raw)
                    Toast.makeText(context, "IPTV yedeği geri yüklendi.", Toast.LENGTH_LONG).show()
                    show(context)
                } catch (error: Exception) {
                    Toast.makeText(
                        context,
                        error.message ?: "Yedek geri yüklenemedi.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun showHomeCategorySettings(context: Context) {
        val categories = LinkedHashMap<String, String>()
        val profile = XtreamProfileStore.active(context)
        val cachedXtream = profile?.let {
            XtreamHomeCategoryStore.cachedXtream(context, it.id)
        }.orEmpty()

        // First show the exact categories already used by the active profile's home page.
        profile?.let { activeProfile ->
            XtreamHomeCategoryStore.migrateLegacyXtream(context, activeProfile.id, cachedXtream)
            cachedXtream.forEach { name ->
                categories[XtreamHomeCategoryStore.xtreamKey(activeProfile.id, name)] =
                    "Canlı TV • $name"
            }
        }
        addM3uCategories(context, categories)

        if (cachedXtream.isNotEmpty() || profile == null) {
            showHomeCategoryDialog(context, categories, null, profile?.name)
            return
        }

        // No home-page cache exists yet (for example, settings were opened
        // before the first catalogue load). Fetch once and cache the result.
        Toast.makeText(context, "Ana sayfa kategorileri yükleniyor...", Toast.LENGTH_SHORT).show()
        Thread({
            var loadError: String? = null
            try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String): String {
                    val endpoint = profile.server.trimEnd('/') +
                        "/player_api.php?$credentials&action=${URLEncoder.encode(action, "UTF-8")}"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            throw IllegalStateException("$action HTTP $code yanıtı verdi.")
                        }
                        body.removePrefix("\uFEFF")
                    } finally {
                        connection.disconnect()
                    }
                }

                fun responseArray(raw: String, keys: List<String>): JSONArray? {
                    runCatching { JSONArray(raw) }.getOrNull()?.let { return it }
                    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
                    val containers = mutableListOf<JSONObject>()
                    containers.add(root)
                    root.optJSONObject("data")?.let(containers::add)
                    root.optJSONObject("result")?.let(containers::add)
                    root.optJSONObject("response")?.let(containers::add)
                    for (container in containers) {
                        for (key in keys) {
                            container.optJSONArray(key)?.let { return it }
                        }
                    }
                    root.optJSONArray("data")?.let { return it }
                    root.optJSONArray("result")?.let { return it }
                    return null
                }

                val categoryNamesById = LinkedHashMap<String, String>()
                val categoryRaw = runCatching { request("get_live_categories") }.getOrNull()
                val categoryArray = categoryRaw?.let {
                    responseArray(it, listOf("categories", "data", "results", "result", "items"))
                }
                if (categoryArray != null) {
                    for (index in 0 until categoryArray.length()) {
                        val item = categoryArray.optJSONObject(index) ?: continue
                        val id = item.optString("category_id")
                            .ifBlank { item.optString("categoryId") }
                            .ifBlank { item.optString("id") }
                            .trim()
                        val name = item.optString("category_name")
                            .ifBlank { item.optString("categoryName") }
                            .ifBlank { item.optString("name") }
                            .ifBlank { item.optString("title") }
                            .trim()
                        if (id.isNotBlank() && name.isNotBlank()) categoryNamesById[id] = name
                    }
                }

                // Populate the UI immediately from the categories endpoint. If the
                // channel endpoint is temporarily unavailable, users can still manage
                // the real category names instead of seeing a title with an empty list.
                XtreamHomeCategoryStore.migrateLegacyXtream(
                    context, profile.id, categoryNamesById.values
                )
                categoryNamesById.values.forEach { name ->
                    categories[XtreamHomeCategoryStore.xtreamKey(profile.id, name)] =
                        "Canlı TV • $name"
                }
                if (categoryNamesById.isNotEmpty()) {
                    XtreamHomeCategoryStore.rememberXtream(context, profile.id, categoryNamesById.values)
                }

                val streams = responseArray(
                    request("get_live_streams"),
                    listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
                ) ?: throw IllegalStateException("Sunucu canlı kanal listesi döndürmedi.")

                val displayedCategories = LinkedHashSet<String>()
                for (index in 0 until streams.length()) {
                    val item = streams.optJSONObject(index) ?: continue
                    val categoryId = item.optString("category_id")
                        .ifBlank { item.optString("categoryId") }
                        .trim()
                    val inlineName = item.optString("category_name")
                        .ifBlank { item.optString("categoryName") }
                        .ifBlank { item.optString("category_title") }
                        .ifBlank { item.optString("group-title") }
                        .ifBlank { item.optString("group") }
                        .trim()
                    displayedCategories.add(
                        categoryNamesById[categoryId]
                            ?: inlineName.takeIf { it.isNotBlank() }
                            ?: "Canlı TV"
                    )
                }
                val effectiveNames = displayedCategories.ifEmpty {
                    LinkedHashSet(categoryNamesById.values)
                }
                XtreamHomeCategoryStore.migrateLegacyXtream(
                    context, profile.id, effectiveNames
                )
                XtreamHomeCategoryStore.rememberXtream(context, profile.id, effectiveNames)
                effectiveNames.forEach { name ->
                    categories[XtreamHomeCategoryStore.xtreamKey(profile.id, name)] =
                        "Canlı TV • $name"
                }
            } catch (error: Exception) {
                loadError = error.message ?: "Canlı TV kategorileri sunucudan alınamadı."
            }

            addM3uCategories(context, categories)
            showHomeCategoryDialog(context, categories, loadError, profile.name)
        }, "XtreamHomeCategorySettings").apply {
            isDaemon = true
            start()
        }
    }

    private fun addM3uCategories(
        context: Context,
        categories: MutableMap<String, String>
    ) {
        XtreamM3uStore.all(context)
            .map { it.group.ifBlank { "Kendi M3U" } }
            .distinct()
            .forEach { group ->
                categories[XtreamHomeCategoryStore.m3uKey(group)] = "M3U • $group"
            }
    }

    private fun showHomeCategoryDialog(
        context: Context,
        categories: Map<String, String>,
        loadError: String?,
        profileName: String?
    ) {
        Handler(Looper.getMainLooper()).post {
            if (categories.isEmpty()) {
                val message = loadError
                    ?: "Henüz kategori bulunamadı. Önce Xtream IPTV ana sayfasını bir kez açıp kanalların yüklenmesini sağla."
                AlertDialog.Builder(context)
                    .setTitle("Ana Sayfa Kategorileri")
                    .setMessage(message)
                    .setPositiveButton("Tamam", null)
                    .show()
                return@post
            }

            val entries = categories.entries.sortedBy { it.value.lowercase() }
            val keys = entries.map { it.key }
            val hiddenBefore = XtreamHomeCategoryStore.hidden(context)
            val checkboxes = mutableListOf<CheckBox>()

            // Build a TV-friendly category list with a separate, high-contrast label.
            // Keeping the label outside the CheckBox avoids theme-specific compound-button
            // text rendering issues that can leave the dialog title visible but rows unreadable.
            fun px(value: Int): Int =
                (value * context.resources.displayMetrics.density).toInt()

            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(16), px(8), px(16), px(8))
                setBackgroundColor(Color.parseColor("#111923"))
            }
            val hint = TextView(context).apply {
                text = "İşaretli kategoriler ana sayfada görünür. Xtream kategori ayarları yalnızca " + (profileName ?: "aktif") + " profiline uygulanır; M3U grupları ortaktır. Kanallar silinmez."
                textSize = 14f
                setTextColor(Color.parseColor("#D7E0EA"))
                setPadding(px(4), px(8), px(4), px(16))
            }
            content.addView(
                hint,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            entries.forEachIndexed { index, entry ->
                val checkbox = CheckBox(context).apply {
                    text = ""
                    isChecked = entry.key !in hiddenBefore
                    isFocusable = true
                    isClickable = true
                    buttonTintList = ColorStateList.valueOf(Color.parseColor("#F4BF54"))
                    minWidth = px(48)
                    minHeight = px(48)
                    contentDescription = entry.value
                }
                checkboxes.add(checkbox)

                val label = TextView(context).apply {
                    text = entry.value
                    textSize = 16f
                    setTextColor(Color.parseColor("#F5F7FA"))
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(px(4), px(10), px(8), px(10))
                    isFocusable = false
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(3), px(8), px(3))
                    setBackgroundColor(
                        if (index % 2 == 0) Color.parseColor("#1A2532")
                        else Color.parseColor("#202C3A")
                    )
                    isFocusable = true
                    isClickable = true
                    contentDescription = entry.value
                    setOnClickListener { checkbox.isChecked = !checkbox.isChecked }
                }
                row.addView(
                    label,
                    LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                )
                row.addView(
                    checkbox,
                    LinearLayout.LayoutParams(px(52), px(52))
                )
                val rowParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(5) }
                content.addView(row, rowParams)
            }

            val scroll = ScrollView(context).apply {
                isFillViewport = false
                isScrollbarFadingEnabled = true
                addView(
                    content,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            val dialog = AlertDialog.Builder(context)
                .setTitle("Ana Sayfa Kategorileri • ${profileName ?: "M3U"} • ${keys.size}")
                .setView(scroll)
                .setPositiveButton("Kaydet", null)
                .setNeutralButton("Tümünü Göster", null)
                .setNegativeButton("İptal", null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    setTextColor(Color.parseColor("#F4BF54"))
                    setOnClickListener {
                        val currentKeys = keys.toSet()
                        val hidden = hiddenBefore.filterNot { it in currentKeys }.toMutableSet()
                        keys.forEachIndexed { index, key ->
                            if (!checkboxes[index].isChecked) hidden.add(key)
                        }
                        XtreamHomeCategoryStore.saveHidden(context, hidden)
                        Toast.makeText(
                            context,
                            "Ana sayfa kategori ayarları kaydedildi.",
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
                    setTextColor(Color.parseColor("#55D6BE"))
                    setOnClickListener {
                        val hidden = hiddenBefore.filterNot { it in keys.toSet() }.toSet()
                        XtreamHomeCategoryStore.saveHidden(context, hidden)
                        checkboxes.forEach { it.isChecked = true }
                        Toast.makeText(
                            context,
                            "Bu listedeki tüm kategoriler gösterilecek.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setTextColor(Color.parseColor("#A8B3C5"))
            }
            dialog.show()
            val metrics = context.resources.displayMetrics
            val maxWidth = px(680)
            val dialogWidth = (metrics.widthPixels * 0.9f).toInt()
                .coerceAtMost(maxWidth)
                .coerceAtLeast(px(280))
            val dialogHeight = (metrics.heightPixels * 0.82f).toInt()
                .coerceAtLeast(px(240))
            dialog.window?.setLayout(dialogWidth, dialogHeight)
        }
    }

    private fun showProfileActions(context: Context, profile: XtreamProfile) {
        val options = arrayOf(
            if (XtreamProfileStore.activeId(context) == profile.id) "Aktif profil (seçili)" else "Bu profili aktif et",
            "Profili düzenle",
            "Profili sil",
            "Abonelik bilgileri",
            "Bağlantıyı test et",
            "İlk 5 kanalın yayın adresini kontrol et",
            "Alan adı değişikliğini ara"
        )

        AlertDialog.Builder(context)
            .setTitle(profile.name)
            .setItems(options) { _, index ->
                when (index) {
                    0 -> {
                        XtreamProfileStore.setActive(context, profile.id)
                        Toast.makeText(context, "Aktif profil: ${profile.name}", Toast.LENGTH_SHORT).show()
                        show(context)
                    }
                    1 -> showEditor(context, profile)
                    2 -> confirmDelete(context, profile)
                    3 -> showAccountInfo(context, profile)
                    4 -> testConnection(context, profile)
                    5 -> testFirstChannels(context, profile)
                    6 -> detectDomainChange(context, profile)
                }
            }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }



    private fun showAccountInfo(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "Abonelik ve içerik istatistikleri alınıyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String? = null): String {
                    val actionQuery = action?.let {
                        "&action=${URLEncoder.encode(it, "UTF-8")}"
                    }.orEmpty()
                    val endpoint = profile.server.trimEnd('/') + "/player_api.php?$credentials$actionQuery"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        useCaches = false
                        setRequestProperty(
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                        )
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }

                    return try {
                        val code = connection.responseCode
                        if (code !in 200..299) {
                            throw IllegalStateException(
                                (action ?: "Hesap bilgisi") + " HTTP $code yanıtı verdi."
                            )
                        }
                        val size = connection.getHeaderFieldLong("Content-Length", -1L)
                        if (size > 12L * 1024L * 1024L) {
                            throw IllegalStateException("İstatistik yanıtı 12 MB sınırını aşıyor.")
                        }
                        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            val builder = StringBuilder()
                            val buffer = CharArray(8192)
                            while (true) {
                                val count = reader.read(buffer)
                                if (count < 0) break
                                if (builder.length + count > 12 * 1024 * 1024) {
                                    throw IllegalStateException("İstatistik yanıtı 12 MB sınırını aşıyor.")
                                }
                                builder.append(buffer, 0, count)
                            }
                            builder.toString().removePrefix("\uFEFF")
                        }
                    } finally {
                        connection.disconnect()
                    }
                }

                val root = runCatching { JSONObject(request()) }.getOrElse {
                    throw IllegalStateException("Sunucu abonelik bilgilerini JSON biçiminde göndermedi.")
                }
                val info = root.optJSONObject("user_info")
                    ?: throw IllegalStateException(
                        "Sunucu user_info alanını göndermedi. Bu sağlayıcı abonelik ayrıntılarını desteklemiyor olabilir."
                    )

                fun field(name: String): String {
                    val value = info.opt(name)
                    return if (value == null || value === JSONObject.NULL) "" else value.toString().trim()
                }

                fun countFromResponse(raw: String, kind: String): String {
                    val keys = when (kind) {
                        "live" -> listOf("streams", "live_streams", "channels", "items", "data", "results", "result")
                        "movie" -> listOf("movies", "vod_streams", "streams", "items", "data", "results", "result")
                        else -> listOf("series", "items", "data", "results", "result")
                    }
                    runCatching { JSONArray(raw) }.getOrNull()?.let { return it.length().toString() }
                    val rootObject = runCatching { JSONObject(raw) }.getOrNull()
                        ?: return "Desteklenmiyor"
                    val containers = mutableListOf<JSONObject>()
                    containers.add(rootObject)
                    listOf("data", "result", "response").forEach { key ->
                        rootObject.optJSONObject(key)?.let(containers::add)
                    }
                    for (container in containers) {
                        for (key in keys) {
                            container.optJSONArray(key)?.let { return it.length().toString() }
                        }
                        for (key in listOf("total_count", "total", "count", "total_items")) {
                            val value = container.opt(key)
                            if (value is Number) return value.toLong().coerceAtLeast(0L).toString()
                            if (value is String) value.toLongOrNull()?.let {
                                return it.coerceAtLeast(0L).toString()
                            }
                        }
                    }
                    return "Desteklenmiyor"
                }

                val auth = field("auth")
                val status = field("status").ifBlank {
                    if (auth == "0" || auth.equals("false", true)) "Giriş reddedildi" else "Belirtilmiyor"
                }

                val expirationRaw = field("exp_date")
                val expirationValue = expirationRaw.toLongOrNull()
                val expirationMillis = expirationValue?.takeIf { it > 0L }?.let {
                    if (it >= 100000000000L) it else it * 1000L
                }
                val expiration = when {
                    expirationRaw.isBlank() || expirationRaw.equals("null", true) ->
                        "Sunucu tarih bildirmedi"
                    expirationValue == 0L ->
                        "Tarih tanımlanmamış (sunucu 0 döndürdü)"
                    expirationMillis != null ->
                        runCatching {
                            SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale("tr", "TR"))
                                .format(Date(expirationMillis))
                        }.getOrDefault(expirationRaw)
                    else -> expirationRaw
                }
                val remainingDays = when {
                    expirationRaw.isBlank() || expirationRaw.equals("null", true) || expirationValue == 0L ->
                        "Belirtilmiyor"
                    expirationMillis == null -> "Hesaplanamadı"
                    expirationMillis <= System.currentTimeMillis() -> "Süresi dolmuş"
                    else -> {
                        val remainingMillis = expirationMillis - System.currentTimeMillis()
                        val dayMillis = 24L * 60L * 60L * 1000L
                        val days = (remainingMillis + dayMillis - 1L) / dayMillis
                        "$days gün"
                    }
                }

                // Some providers do not expose VOD or series endpoints. Each
                // statistic is isolated so a missing endpoint never hides account info.
                fun safeCount(action: String, kind: String): String =
                    runCatching { countFromResponse(request(action), kind) }
                        .getOrDefault("Alınamadı")

                val liveCount = safeCount("get_live_streams", "live")
                val movieCount = safeCount("get_vod_streams", "movie")
                val seriesCount = safeCount("get_series", "series")

                val maxConnections = field("max_connections").ifBlank { "Belirtilmiyor" }
                val activeConnections = field("active_cons").ifBlank { "Belirtilmiyor" }
                val trial = when (field("is_trial")) {
                    "1" -> "Deneme hesabı"
                    "0" -> "Standart abonelik"
                    else -> "Belirtilmiyor"
                }

                buildString {
                    append("Hesap durumu: ").append(status)
                    append("\nBitiş tarihi: ").append(expiration)
                    append("\nKalan süre: ").append(remainingDays)
                    append("\n\nİçerik istatistikleri")
                    append("\nCanlı kanal: ").append(liveCount)
                    append("\nFilm: ").append(movieCount)
                    append("\nDizi: ").append(seriesCount)
                    append("\n\nAynı anda kullanılabilecek bağlantı: ").append(maxConnections)
                    append("\nŞu an kullanılan bağlantı: ").append(activeConnections)
                    append("\nAbonelik türü: ").append(trial)
                    append("\n\nNot: Film ve dizi sayıları yalnızca istatistik içindir; eklenti canlı TV oynatımına odaklanır.")
                }
            } catch (_: UnknownHostException) {
                "Sunucu adresi bulunamadı. URL veya DNS hatalı."
            } catch (_: SocketTimeoutException) {
                "Sunucu zamanında yanıt vermedi."
            } catch (_: SSLException) {
                "HTTPS sertifika hatası. Sağlayıcının verdiği http/https adresini kontrol et."
            } catch (error: IllegalStateException) {
                error.message ?: "Abonelik bilgileri alınamadı."
            } catch (_: IOException) {
                "Sunucuya ağ bağlantısı kurulamadı."
            } catch (error: Exception) {
                "Abonelik bilgileri alınamadı (${error.javaClass.simpleName})."
            }

            Handler(Looper.getMainLooper()).post {
                AlertDialog.Builder(context)
                    .setTitle("Abonelik ve İstatistikler • ${profile.name}")
                    .setMessage(result + "\n\nNot: Bağlantı limiti, aynı anda açılabilen yayın sayısını belirtir.")
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }, "XtreamAccountInfo").apply {
            isDaemon = true
            start()
        }
    }

    private data class XtreamDomainCandidate(
        val server: String,
        val source: String
    )

    private data class XtreamDomainScanResult(
        val verifiedServer: String? = null,
        val source: String = "",
        val currentServerWorks: Boolean = false,
        val message: String = ""
    )

    /**
     * Converts a redirected player_api.php URL back to its Xtream base URL.
     * Credentials and query parameters are deliberately discarded.
     */
    private fun serverBaseFromApiUrl(raw: String): String? {
        return runCatching {
            val uri = URI(raw)
            val path = uri.path.orEmpty()
            val suffix = "/player_api.php"
            if (uri.scheme?.lowercase() !in setOf("http", "https") ||
                uri.host.isNullOrBlank() ||
                !path.lowercase().endsWith(suffix)
            ) return null
            val basePath = path.dropLast(suffix.length).trimEnd('/')
            URI(uri.scheme, null, uri.host, uri.port, basePath, null, null)
                .toASCIIString().trimEnd('/')
        }.getOrNull()
    }

    private fun domainHost(raw: String): String =
        runCatching { URI(raw).host.orEmpty().lowercase(java.util.Locale.ROOT) }
            .getOrDefault("")

    /**
     * Verify the candidate with the saved credentials. We only recommend a new
     * address when its player_api.php endpoint returns a valid Xtream login.
     */
    private fun verifyXtreamCandidate(profile: XtreamProfile, candidate: String): String? {
        val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
            "&password=${URLEncoder.encode(profile.password, "UTF-8")}"
        val endpoint = candidate.trimEnd('/') + "/player_api.php?" + credentials
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7000
            readTimeout = 9000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "application/json, text/plain, */*")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = runCatching { JSONObject(body.removePrefix("\uFEFF")) }.getOrNull() ?: return null
            val userInfo = root.optJSONObject("user_info") ?: return null
            val auth = userInfo.opt("auth")?.toString() ?: return null
            if (auth == "0" || auth.equals("false", true)) return null
            val status = userInfo.optString("status").lowercase()
            if (status in setOf("disabled", "expired", "banned", "inactive", "blocked")) return null

            val finalBase = serverBaseFromApiUrl(connection.url.toString()) ?: candidate
            if (domainHost(finalBase) == domainHost(profile.server)) null else finalBase
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun scanXtreamDomain(profile: XtreamProfile): XtreamDomainScanResult {
        val inputUri = runCatching { URI(profile.server) }.getOrNull()
            ?: return XtreamDomainScanResult(message = "Profilin kayıtlı sunucu adresi okunamadı.")
        val oldHost = inputUri.host.orEmpty().lowercase(java.util.Locale.ROOT)
        val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
            "&password=${URLEncoder.encode(profile.password, "UTF-8")}"
        val endpoint = profile.server.trimEnd('/') + "/player_api.php?" + credentials
        val candidates = linkedMapOf<String, String>()
        var currentServerWorks = false
        var responseNote = ""

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 9000
            readTimeout = 12000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "application/json, text/plain, */*")
        }

        try {
            val code = connection.responseCode
            val finalUrl = connection.url.toString()
            val redirectedBase = serverBaseFromApiUrl(finalUrl)
            if (redirectedBase != null &&
                domainHost(redirectedBase).isNotBlank() &&
                domainHost(redirectedBase) != oldHost
            ) {
                candidates[redirectedBase] = "Sunucu HTTP yönlendirmesi"
            }

            if (code in 200..299) {
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = runCatching { JSONObject(body.removePrefix("\uFEFF")) }.getOrNull()
                val userInfo = root?.optJSONObject("user_info")
                val auth = userInfo?.opt("auth")?.toString()
                currentServerWorks = auth != null && auth != "0" && !auth.equals("false", true)
                if (!currentServerWorks) {
                    responseNote = "Mevcut adres yanıt verdi ancak Xtream giriş bilgisi doğrulanamadı."
                }

                val info = root?.optJSONObject("server_info")
                val serverValue = info?.optString("url").orEmpty().trim()
                if (serverValue.isNotBlank()) {
                    val protocol = info?.optString("server_protocol")
                        ?.lowercase(java.util.Locale.ROOT)
                        ?.takeIf { it == "http" || it == "https" }
                        ?: inputUri.scheme.orEmpty()
                    val advertisedUri = runCatching {
                        URI(if (serverValue.contains("://")) serverValue else "$protocol://$serverValue")
                    }.getOrNull()
                    val advertisedHost = advertisedUri?.host.orEmpty().lowercase(java.util.Locale.ROOT)
                    if (advertisedUri != null && advertisedHost.isNotBlank() && advertisedHost != oldHost) {
                        val scheme = advertisedUri.scheme?.takeIf { it in setOf("http", "https") }
                            ?: protocol.ifBlank { "http" }
                        val path = advertisedUri.path.orEmpty().trimEnd('/')
                            .ifBlank { inputUri.path.orEmpty().trimEnd('/') }
                        val advertisedPort = advertisedUri.port.takeIf { it in 1..65535 }
                        val httpPort = info?.optString("port")?.toIntOrNull()?.takeIf { it in 1..65535 }
                        val httpsPort = info?.optString("https_port")?.toIntOrNull()?.takeIf { it in 1..65535 }
                        val ports = linkedSetOf<Int?>().apply {
                            if (advertisedPort != null) add(advertisedPort)
                            add(if (scheme == "https") httpsPort else httpPort)
                            add(null)
                        }
                        val schemes = linkedSetOf(scheme).apply {
                            add(if (scheme == "https") "http" else "https")
                        }
                        schemes.forEach { candidateScheme ->
                            ports.forEach { candidatePort ->
                                val candidate = runCatching {
                                    URI(
                                        candidateScheme,
                                        null,
                                        advertisedUri.host,
                                        candidatePort ?: -1,
                                        path,
                                        null,
                                        null
                                    ).toASCIIString().trimEnd('/')
                                }.getOrNull()
                                if (!candidate.isNullOrBlank()) {
                                    candidates.putIfAbsent(candidate, "Xtream server_info alanı")
                                }
                            }
                        }
                    }
                }
            } else {
                responseNote = "Mevcut sunucu HTTP $code yanıtı verdi."
            }
        } catch (error: Exception) {
            responseNote = when (error) {
                is UnknownHostException -> "Mevcut alan adı DNS üzerinden çözümlenemedi."
                is SocketTimeoutException -> "Mevcut sunucu zaman aşımına uğradı."
                is SSLException -> "Mevcut sunucuda HTTPS sertifika hatası var."
                else -> "Mevcut sunucuya erişilemedi (${error.javaClass.simpleName})."
            }
        } finally {
            connection.disconnect()
        }

        for ((candidate, source) in candidates) {
            val verified = verifyXtreamCandidate(profile, candidate)
            if (!verified.isNullOrBlank()) {
                return XtreamDomainScanResult(
                    verifiedServer = verified,
                    source = source,
                    currentServerWorks = currentServerWorks,
                    message = "Yeni alan adı bulundu ve kayıtlı IPTV hesabıyla doğrulandı."
                )
            }
        }

        return if (currentServerWorks) {
            XtreamDomainScanResult(
                currentServerWorks = true,
                message = "Mevcut alan adı çalışıyor. Sunucu farklı bir giriş alan adı bildirmedi."
            )
        } else {
            XtreamDomainScanResult(
                currentServerWorks = false,
                message = (responseNote.ifBlank { "Yeni alan adı bilgisi alınamadı." }) +
                    "\n\nSunucu tamamen kapalıysa yeni adresi eski sunucudan öğrenmek mümkün olmayabilir. " +
                    "Bu durumda sağlayıcının yeni Xtream adresini paylaşması gerekir. Yanlış adres tahmini yapılmadı."
            )
        }
    }

    private fun detectDomainChange(context: Context, profile: XtreamProfile) {
        Toast.makeText(
            context,
            "${profile.name}: yönlendirme ve yeni Xtream alan adı kontrol ediliyor...",
            Toast.LENGTH_LONG
        ).show()
        Thread({
            val result = runCatching { scanXtreamDomain(profile) }.getOrElse { error ->
                XtreamDomainScanResult(
                    message = error.message ?: "Alan adı kontrolü tamamlanamadı."
                )
            }
            Handler(Looper.getMainLooper()).post {
                val newServer = result.verifiedServer
                if (!newServer.isNullOrBlank()) {
                    AlertDialog.Builder(context)
                        .setTitle("Yeni Xtream alan adı bulundu")
                        .setMessage(
                            "Profil: ${profile.name}\n" +
                                "Eski adres: ${profile.server}\n" +
                                "Yeni adres: ${newServer}\n\n" +
                                "Kaynak: ${result.source}\n" +
                                "Kayıtlı kullanıcı bilgileri yeni adreste doğrulandı.\n\n" +
                                "Profili güncellemek için onay ver. Mevcut kullanıcı adı, şifre ve EPG adresi korunur."
                        )
                        .setPositiveButton("Profili güncelle") { _, _ ->
                            val updated = profile.copy(server = newServer)
                            val profiles = XtreamProfileStore.all(context).map {
                                if (it.id == profile.id) updated else it
                            }
                            XtreamProfileStore.save(context, profiles)
                            Toast.makeText(context, "Xtream sunucu adresi güncellendi.", Toast.LENGTH_LONG).show()
                            showProfileActions(context, updated)
                        }
                        .setNeutralButton("Adresi kopyala") { _, _ ->
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Xtream sunucu adresi", newServer))
                            Toast.makeText(context, "Yeni adres panoya kopyalandı.", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Şimdi değil", null)
                        .show()
                } else {
                    AlertDialog.Builder(context)
                        .setTitle("Xtream alan adı kontrolü")
                        .setMessage(result.message)
                        .setPositiveButton("Tamam", null)
                        .show()
                }
            }
        }, "XtreamDomainChangeScan").apply {
            isDaemon = true
            start()
        }
    }

    private fun testConnection(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "Giriş ve IPTV kanal listeleri kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String?): String {
                    val suffix = if (action.isNullOrBlank()) "" else "&action=${URLEncoder.encode(action, "UTF-8")}"
                    val endpoint = profile.server.trimEnd('/') + "/player_api.php?$credentials$suffix"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            val safeBody = body
                                .replace(profile.username, "[kullanıcı]", ignoreCase = true)
                                .replace(profile.password, "[şifre]", ignoreCase = true)
                                .replace(Regex("\\s+"), " ")
                                .trim()
                                .take(180)
                            val endpointName = if (action.isNullOrBlank()) {
                                "Giriş isteği"
                            } else {
                                action
                            }
                            throw IllegalStateException(
                                "$endpointName HTTP $code yanıtı verdi." +
                                    if (safeBody.isNotBlank()) " Sunucu yanıtı: $safeBody" else ""
                            )
                        }
                        body
                    } finally {
                        connection.disconnect()
                    }
                }

                val loginBody = request(null).removePrefix("\uFEFF")
                val login = runCatching { JSONObject(loginBody) }.getOrElse {
                    throw IllegalStateException("Giriş yanıtı Xtream JSON değil; sunucu adresini kontrol et.")
                }
                val info = login.optJSONObject("user_info")
                    ?: throw IllegalStateException("Sunucu giriş yaptı ancak user_info alanı göndermedi.")
                val auth = info.opt("auth")?.toString()
                    ?: throw IllegalStateException("Sunucu auth bilgisi göndermedi; kullanıcı doğrulanamadı.")
                if (auth == "0" || auth.equals("false", true)) {
                    throw IllegalStateException("Kullanıcı adı veya şifre sunucu tarafından reddedildi.")
                }
                val accountStatus = info.optString("status", "").lowercase()
                if (accountStatus in setOf("disabled", "expired", "banned", "inactive", "blocked")) {
                    throw IllegalStateException("IPTV hesabı aktif değil: $accountStatus.")
                }

                fun countArray(raw: String, action: String): Int {
                    val root = runCatching { JSONArray(raw) }.getOrNull()
                    if (root != null) return root.length()
                    val objectRoot = runCatching { JSONObject(raw) }.getOrNull()
                        ?: throw IllegalStateException("$action JSON liste döndürmedi.")
                    val keys = when (action) {
                        "get_live_categories" -> listOf("categories", "data", "results", "result", "items")
                        else -> listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
                    }
                    for (key in keys) {
                        objectRoot.optJSONArray(key)?.let { return it.length() }
                        objectRoot.optJSONObject("data")?.optJSONArray(key)?.let { return it.length() }
                    }
                    val msg = objectRoot.optString("message").ifBlank { objectRoot.optString("error") }
                    throw IllegalStateException(
                        msg.ifBlank { "$action yanıtında kanal/kategori listesi bulunamadı." }
                    )
                }

                val categoriesCount = countArray(request("get_live_categories"), "get_live_categories")
                val channelsCount = countArray(request("get_live_streams"), "get_live_streams")
                if (channelsCount == 0) {
                    throw IllegalStateException("Giriş başarılı; ancak sunucu get_live_streams ile hiç kanal göndermedi.")
                }
                "Giriş başarılı. Canlı kategori: $categoriesCount, kanal: $channelsCount. Ana sayfa API'si yanıt veriyor."
            } catch (_: UnknownHostException) {
                "Sunucu adresi bulunamadı. URL veya DNS hatalı."
            } catch (_: SocketTimeoutException) {
                "Sunucu zamanında yanıt vermedi."
            } catch (_: SSLException) {
                "HTTPS sertifika hatası. Sağlayıcının verdiği http/https adresini kontrol et."
            } catch (error: IllegalStateException) {
                error.message ?: "IPTV bağlantısı doğrulanamadı."
            } catch (_: IOException) {
                "Sunucuya ağ bağlantısı kurulamadı."
            } catch (error: Exception) {
                "Bağlantı testi başarısız: ${error.javaClass.simpleName}."
            }

            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            }
        }, "XtreamConnectionTest").apply {
            isDaemon = true
            start()
        }
    }

    private fun testFirstChannels(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "İlk 5 kanalın yayın adresleri kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val report = try {
                fun request(action: String): String {
                    val query = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                        "&password=${URLEncoder.encode(profile.password, "UTF-8")}" +
                        "&action=${URLEncoder.encode(action, "UTF-8")}"
                    val connection = (URL(profile.server.trimEnd('/') + "/player_api.php?" + query)
                        .openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 8000
                        readTimeout = 12000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) throw IllegalStateException("IPTV API HTTP $code yanıtı verdi.")
                        body.removePrefix("\uFEFF")
                    } finally {
                        connection.disconnect()
                    }
                }

                val loginRoot = runCatching {
                    val loginQuery = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                        "&password=${URLEncoder.encode(profile.password, "UTF-8")}"
                    val loginConnection = (URL(profile.server.trimEnd('/') + "/player_api.php?" + loginQuery)
                        .openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 8000
                        readTimeout = 12000
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                    }
                    try {
                        JSONObject(loginConnection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    } finally {
                        loginConnection.disconnect()
                    }
                }.getOrNull()
                val rawStreams = request("get_live_streams")
                val streams = runCatching { JSONArray(rawStreams) }.getOrNull()
                    ?: run {
                        val objectRoot = runCatching { JSONObject(rawStreams) }.getOrElse {
                            throw IllegalStateException("Sunucu canlı kanal listesini JSON olarak döndürmedi.")
                        }
                        objectRoot.optJSONArray("streams")
                            ?: objectRoot.optJSONArray("live_streams")
                            ?: objectRoot.optJSONArray("channels")
                            ?: objectRoot.optJSONArray("data")
                            ?: objectRoot.optJSONObject("data")?.optJSONArray("streams")
                            ?: throw IllegalStateException("Sunucu canlı kanal listesi göndermedi.")
                    }
                val allowed = loginRoot?.optJSONObject("user_info")?.optJSONArray("allowed_output_formats")
                val formats = buildList {
                    if (allowed != null) {
                        for (index in 0 until allowed.length()) {
                            val format = allowed.optString(index).lowercase().removePrefix(".")
                            if (format in setOf("ts", "m3u8") && format !in this) add(format)
                        }
                    }
                }.ifEmpty { listOf("ts", "m3u8") }

                val channels = buildList {
                    for (index in 0 until streams.length()) {
                        val item = streams.optJSONObject(index) ?: continue
                        val id = item.optString("stream_id").ifBlank { item.optString("id") }.trim()
                        if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]+"))) continue
                        val title = item.optString("name").ifBlank { "Kanal $id" }
                        val extension = item.optString("container_extension")
                            .ifBlank { formats.first() }
                            .lowercase()
                            .removePrefix(".")
                        val direct = item.optString("direct_source")
                            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                        add(Triple(id, title, direct ?: extension))
                        if (size >= 5) break
                    }
                }
                if (channels.isEmpty()) throw IllegalStateException("Test edilecek canlı kanal bulunamadı.")

                val user = Uri.encode(profile.username)
                val password = Uri.encode(profile.password)
                val output = mutableListOf<String>()
                var reachable = 0
                channels.forEach { (id, title, directOrExtension) ->
                    val candidates = linkedSetOf<String>()
                    if (directOrExtension.startsWith("http://", true) ||
                        directOrExtension.startsWith("https://", true)
                    ) candidates.add(directOrExtension)
                    val preferred = directOrExtension.takeIf {
                        !it.startsWith("http://", true) && !it.startsWith("https://", true) &&
                            it.matches(Regex("[A-Za-z0-9]{1,8}"))
                    }
                    (listOfNotNull(preferred) + formats).distinct().take(2).forEach { extension ->
                        candidates.add(
                            profile.server.trimEnd('/') + "/live/" + user + "/" +
                                password + "/" + id + "." + extension
                        )
                    }
                    val result = candidates.asSequence().map { candidate ->
                        val referer = runCatching {
                            URI(candidate).let { "${it.scheme}://${it.authority}/" }
                        }.getOrDefault(profile.server.trimEnd('/') + "/")
                        probeStreamUrl(candidate, referer, 4000)
                    }.firstOrNull { it.first }
                    if (result != null) {
                        reachable++
                        output.add("✓ $title — ${result.second}")
                    } else {
                        output.add("✗ $title — yanıt alınamadı")
                    }
                }
                "Kontrol edilen: ${channels.size} kanal\nUlaşılabilir: $reachable\n\n" +
                    output.joinToString("\n") +
                    "\n\nNot: Bu HTTP bağlantı testidir; gerçek oynatma/codec uyumluluğunu garanti etmez."
            } catch (error: Exception) {
                error.message ?: "Kanal testi tamamlanamadı."
            }

            Handler(Looper.getMainLooper()).post {
                AlertDialog.Builder(context)
                    .setTitle("İlk 5 Kanal • Yayın Kontrolü")
                    .setMessage(report)
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }, "XtreamFirstChannelsProbe").apply {
            isDaemon = true
            start()
        }
    }

    private fun confirmDelete(context: Context, profile: XtreamProfile) {
        AlertDialog.Builder(context)
            .setTitle("Profil silinsin mi?")
            .setMessage("\"${profile.name}\" hesabı ve cihazda saklanan giriş bilgileri silinecek.")
            .setPositiveButton("Sil") { _, _ ->
                XtreamProfileStore.delete(context, profile.id)
                Toast.makeText(context, "Profil silindi", Toast.LENGTH_SHORT).show()
                show(context)
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }


    private fun showM3uManager(context: Context) {
        val channels = XtreamM3uStore.all(context)
        val labels = channels.map { channel ->
            "${channel.group}  •  ${channel.name}"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Kendi M3U Listem • ${channels.size} kanal")
            .setItems(labels) { _, index ->
                channels.getOrNull(index)?.let { showM3uChannelActions(context, it) }
            }
            .setPositiveButton("Kanal Ekle") { _, _ ->
                showM3uEditor(context, null)
            }
            .setNeutralButton("İçe / Dışa Aktar") { _, _ ->
                showM3uImportExport(context)
            }
            .setNegativeButton("Geri") { _, _ ->
                show(context)
            }
            .show()
    }

    private fun showM3uImportExport(context: Context) {
        AlertDialog.Builder(context)
            .setTitle("M3U Liste İşlemleri")
            .setItems(
                arrayOf(
                    "Kayıtlı M3U listelerini yönet",
                    "İnternet adresinden yeni liste ekle",
                    "Panodan M3U içe aktar",
                    "M3U listesini panoya kopyala"
                )
            ) { _, index ->
                when (index) {
                    0 -> showM3uLists(context)
                    1 -> showM3uPlaylistEditor(context, null)
                    2 -> importM3uFromClipboard(context)
                    3 -> copyM3uToClipboard(context)
                }
            }
            .setNegativeButton("Geri") { _, _ -> showM3uManager(context) }
            .show()
    }

    private fun showM3uImportResult(context: Context, summary: XtreamM3uStore.ImportSummary) {
        AlertDialog.Builder(context)
            .setTitle("M3U İçe Aktarma Tamamlandı")
            .setMessage(
                "Eklenen kanal: ${summary.added}\n" +
                    "Tekrar eden kayıt: ${summary.duplicates}\n" +
                    "Geçersiz / atlanan kayıt: ${summary.invalid}"
            )
            .setPositiveButton("Tamam") { _, _ -> showM3uManager(context) }
            .show()
    }

    private fun importM3uFromClipboard(context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(context, "Panoda M3U listesi bulunamadı.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val summary = XtreamM3uStore.importText(context, raw)
            showM3uImportResult(context, summary)
        } catch (error: Exception) {
            Toast.makeText(context, error.message ?: "M3U listesi içe aktarılamadı.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showM3uLists(context: Context) {
        val playlists = XtreamM3uPlaylistStore.all(context)
        val labels = playlists.map { playlist ->
            val lastSync = if (playlist.lastSyncedAt > 0L) {
                SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale("tr", "TR"))
                    .format(Date(playlist.lastSyncedAt))
            } else {
                "Henüz güncellenmedi"
            }
            "${playlist.name}  •  ${playlist.channelCount} kanal  •  ${lastSync}"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Kayıtlı M3U Listeleri • ${playlists.size}")
            .setItems(labels) { _, index ->
                playlists.getOrNull(index)?.let { showM3uPlaylistActions(context, it) }
            }
            .setPositiveButton("Yeni Liste") { _, _ -> showM3uPlaylistEditor(context, null) }
            .setNeutralButton("Tümünü Güncelle") { _, _ -> syncAllM3uPlaylists(context) }
            .setNegativeButton("Geri") { _, _ -> showM3uImportExport(context) }
            .show()
    }

    private fun showM3uPlaylistActions(context: Context, playlist: XtreamM3uPlaylist) {
        val lastSync = if (playlist.lastSyncedAt > 0L) {
            SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale("tr", "TR"))
                .format(Date(playlist.lastSyncedAt))
        } else {
            "Henüz güncellenmedi"
        }
        AlertDialog.Builder(context)
            .setTitle(playlist.name)
            .setMessage(
                "Adres: ${playlist.url}\n" +
                    "Kanallar: ${playlist.channelCount}\n" +
                    "Son güncelleme: $lastSync"
            )
            .setItems(arrayOf("Şimdi güncelle", "Liste adını / adresini düzenle", "Listeyi sil")) { _, index ->
                when (index) {
                    0 -> syncM3uPlaylist(context, playlist)
                    1 -> showM3uPlaylistEditor(context, playlist)
                    2 -> AlertDialog.Builder(context)
                        .setTitle("M3U listesi silinsin mi?")
                        .setMessage(
                            "‘${playlist.name}’ listesine ait ${playlist.channelCount} kanal silinecek. " +
                                "Elle eklediğin kanallar ve diğer listeler korunacak."
                        )
                        .setPositiveButton("Sil") { _, _ ->
                            XtreamM3uStore.deletePlaylist(context, playlist.id)
                            Toast.makeText(context, "M3U listesi ve ona ait kanallar silindi.", Toast.LENGTH_LONG).show()
                            showM3uLists(context)
                        }
                        .setNegativeButton("Vazgeç", null)
                        .show()
                }
            }
            .setNegativeButton("Geri") { _, _ -> showM3uLists(context) }
            .show()
    }

    private fun downloadM3uText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 20000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "application/vnd.apple.mpegurl,audio/x-mpegurl,text/plain,*/*")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("M3U sunucusu HTTP $code yanıtı verdi.")
            }
            val size = connection.getHeaderFieldLong("Content-Length", -1L)
            if (size > 2_000_000L) throw IllegalStateException("M3U dosyası 2 MB sınırını aşıyor.")
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val builder = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (builder.length + count > 2_000_000) {
                        throw IllegalStateException("M3U dosyası 2 MB sınırını aşıyor.")
                    }
                    builder.append(buffer, 0, count)
                }
                builder.toString()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun showM3uPlaylistEditor(context: Context, existing: XtreamM3uPlaylist?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val nameField = EditText(context).apply {
            hint = "Liste adı (ör. Spor / Yerli Kanallar)"
            setText(existing?.name.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
        }
        val urlField = EditText(context).apply {
            hint = "https://ornek.com/playlist.m3u"
            setText(existing?.url.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        content.addView(nameField)
        content.addView(urlField)
        AlertDialog.Builder(context)
            .setTitle(if (existing == null) "M3U Listesi Ekle" else "M3U Listesini Düzenle")
            .setView(content)
            .setPositiveButton(if (existing == null) "Listeyi Ekle" else "Kaydet ve Güncelle") { _, _ ->
                val name = nameField.text.toString().trim()
                val url = urlField.text.toString().trim()
                val uri = runCatching { URI(url) }.getOrNull()
                if (name.isBlank() || name.length > 80) {
                    Toast.makeText(context, "1–80 karakter arasında liste adı gir.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (url.length > 2000 || uri == null ||
                    uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()
                ) {
                    Toast.makeText(context, "Geçerli bir http:// veya https:// M3U adresi gir.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (existing == null && XtreamM3uPlaylistStore.all(context).size >= 30) {
                    Toast.makeText(context, "En fazla 30 kayıtlı M3U listesi ekleyebilirsin.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val candidate = XtreamM3uPlaylist(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = name,
                    url = url,
                    lastSyncedAt = existing?.lastSyncedAt ?: 0L,
                    channelCount = existing?.channelCount ?: 0
                )
                Toast.makeText(context, "M3U listesi indiriliyor ve kaydediliyor...", Toast.LENGTH_SHORT).show()
                Thread({
                    val result = try {
                        val body = downloadM3uText(candidate.url)
                        val summary = XtreamM3uStore.importPlaylistText(
                            context, body, candidate.id, candidate.name
                        )
                        XtreamM3uPlaylistStore.upsert(
                            context,
                            candidate.copy(
                                lastSyncedAt = System.currentTimeMillis(),
                                channelCount = summary.added
                            )
                        )
                        summary
                    } catch (error: Exception) {
                        error
                    }
                    Handler(Looper.getMainLooper()).post {
                        if (result is XtreamM3uStore.ImportSummary) {
                            AlertDialog.Builder(context)
                                .setTitle(if (existing == null) "M3U Listesi Eklendi" else "M3U Listesi Güncellendi")
                                .setMessage(
                                    "Liste: $name\n" +
                                        "Güncel kanallar: ${result.added}\n" +
                                        "Diğer listelerde zaten bulunan: ${result.duplicates}\n" +
                                        "Geçersiz / atlanan: ${result.invalid}\n\n" +
                                        "Yalnızca bu listeye ait kanallar yenilendi. Elle eklediğin kanallar ve diğer M3U listeleri korundu."
                                )
                                .setPositiveButton("Tamam") { _, _ -> showM3uLists(context) }
                                .show()
                        } else {
                            Toast.makeText(
                                context,
                                (result as? Exception)?.message ?: "M3U listesi eklenemedi.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }, "XtreamM3uPlaylistSave").apply {
                    isDaemon = true
                    start()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun syncM3uPlaylist(context: Context, playlist: XtreamM3uPlaylist) {
        Toast.makeText(context, "${playlist.name} güncelleniyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val body = downloadM3uText(playlist.url)
                val summary = XtreamM3uStore.importPlaylistText(
                    context, body, playlist.id, playlist.name
                )
                XtreamM3uPlaylistStore.upsert(
                    context,
                    playlist.copy(
                        lastSyncedAt = System.currentTimeMillis(),
                        channelCount = summary.added
                    )
                )
                summary
            } catch (error: Exception) {
                error
            }
            Handler(Looper.getMainLooper()).post {
                if (result is XtreamM3uStore.ImportSummary) {
                    AlertDialog.Builder(context)
                        .setTitle("M3U Güncelleme Tamamlandı")
                        .setMessage(
                            "Liste: ${playlist.name}\n" +
                                "Güncel kanal: ${result.added}\n" +
                                "Diğer listelerde bulunan tekrarlar: ${result.duplicates}\n" +
                                "Geçersiz / atlanan: ${result.invalid}"
                        )
                        .setPositiveButton("Tamam") { _, _ -> showM3uLists(context) }
                        .show()
                } else {
                    AlertDialog.Builder(context)
                        .setTitle("M3U Güncellenemedi")
                        .setMessage(
                            (result as? Exception)?.message ?: "Liste indirilemedi. Önceki kanallar korunmuştur."
                        )
                        .setPositiveButton("Tamam", null)
                        .show()
                }
            }
        }, "XtreamM3uPlaylistSync").apply {
            isDaemon = true
            start()
        }
    }

    private fun syncAllM3uPlaylists(context: Context) {
        val playlists = XtreamM3uPlaylistStore.all(context)
        if (playlists.isEmpty()) {
            Toast.makeText(context, "Güncellenecek kayıtlı M3U listesi yok.", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(context, "${playlists.size} M3U listesi sırayla güncelleniyor...", Toast.LENGTH_LONG).show()
        Thread({
            var updated = 0
            val failures = mutableListOf<String>()
            playlists.forEach { playlist ->
                try {
                    val body = downloadM3uText(playlist.url)
                    val summary = XtreamM3uStore.importPlaylistText(
                        context, body, playlist.id, playlist.name
                    )
                    XtreamM3uPlaylistStore.upsert(
                        context,
                        playlist.copy(
                            lastSyncedAt = System.currentTimeMillis(),
                            channelCount = summary.added
                        )
                    )
                    updated++
                } catch (error: Exception) {
                    failures.add("${playlist.name}: ${error.message ?: "güncellenemedi"}")
                }
            }
            Handler(Looper.getMainLooper()).post {
                val message = buildString {
                    append("Başarılı: ").append(updated).append(" / ").append(playlists.size)
                    if (failures.isNotEmpty()) {
                        append("\n\nGüncellenemeyenler:\n")
                        append(failures.joinToString("\n"))
                    }
                }
                AlertDialog.Builder(context)
                    .setTitle("M3U Listeleri Güncelleme")
                    .setMessage(message)
                    .setPositiveButton("Tamam") { _, _ -> showM3uLists(context) }
                    .show()
            }
        }, "XtreamM3uPlaylistSyncAll").apply {
            isDaemon = true
            start()
        }
    }
    private fun copyM3uToClipboard(context: Context) {
        val channels = XtreamM3uStore.all(context)
        if (channels.isEmpty()) {
            Toast.makeText(context, "Kopyalanacak M3U kanalı yok.", Toast.LENGTH_SHORT).show()
            return
        }

        fun m3uAttribute(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "'").replace("\r", " ").replace("\n", " ")

        val playlist = buildString {
            append("#EXTM3U\n")
            channels.forEach { channel ->
                append("#EXTINF:-1")
                append(" tvg-name=\"").append(m3uAttribute(channel.name)).append("\"")
                if (channel.logo.isNotBlank()) {
                    append(" tvg-logo=\"").append(m3uAttribute(channel.logo)).append("\"")
                }
                append(" group-title=\"").append(m3uAttribute(channel.group)).append("\"")
                append(",").append(channel.name).append("\n")
                append(channel.url).append("\n")
            }
        }

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Xtream IPTV M3U", playlist))
        Toast.makeText(context, "M3U listesi panoya kopyalandı.", Toast.LENGTH_LONG).show()
    }

    private fun showM3uChannelActions(context: Context, channel: XtreamM3uChannel) {
        AlertDialog.Builder(context)
            .setTitle(channel.name)
            .setItems(arrayOf("Yayın URL'sini kontrol et", "Düzenle", "Sil")) { _, index ->
                when (index) {
                    0 -> testManualM3uChannel(context, channel)
                    1 -> showM3uEditor(context, channel)
                    2 -> AlertDialog.Builder(context)
                        .setTitle("Kanal silinsin mi?")
                        .setMessage(channel.name)
                        .setPositiveButton("Sil") { _, _ ->
                            XtreamM3uStore.delete(context, channel.id)
                            showM3uManager(context)
                        }
                        .setNegativeButton("Vazgeç", null)
                        .show()
                }
            }
            .setNegativeButton("Geri") { _, _ -> showM3uManager(context) }
            .show()
    }

    private fun probeStreamUrl(
        url: String,
        referer: String,
        timeoutMs: Int = 6000
    ): Pair<Boolean, String> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
                )
                setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "application/vnd.apple.mpegurl, audio/*, video/*, */*")
                setRequestProperty("Range", "bytes=0-1023")
                setRequestProperty("Connection", "close")
            }
            val code = connection.responseCode
            val contentType = connection.contentType.orEmpty().lowercase()
            if (code !in 200..299) {
                false to "HTTP $code"
            } else if (contentType.contains("text/html") ||
                contentType.contains("application/json") ||
                contentType.contains("text/xml")
            ) {
                false to "HTTP $code • web/JSON yanıtı"
            } else {
                val buffer = ByteArray(1024)
                val read = try {
                    connection.inputStream.use { it.read(buffer, 0, buffer.size) }
                } catch (_: Exception) {
                    -1
                }
                val preview = if (read > 0) {
                    String(buffer, 0, minOf(read, 128), Charsets.UTF_8).trimStart()
                } else ""
                val looksLikeHtml = preview.startsWith("<!doctype html", true) ||
                    preview.startsWith("<html", true)
                val isPlaylist = preview.startsWith("#EXTM3U", true) ||
                    contentType.contains("mpegurl")
                if (read <= 0 || looksLikeHtml) {
                    false to "HTTP $code • yayın verisi alınamadı"
                } else {
                    true to "HTTP $code • " + if (isPlaylist) "HLS/M3U8 yanıtı" else contentType.ifBlank { "veri alındı" }
                }
            }
        } catch (_: SocketTimeoutException) {
            false to "Zaman aşımı"
        } catch (_: UnknownHostException) {
            false to "DNS / sunucu bulunamadı"
        } catch (error: Exception) {
            false to "Bağlantı hatası (${error.javaClass.simpleName})"
        } finally {
            connection?.disconnect()
        }
    }

    private fun testManualM3uChannel(context: Context, channel: XtreamM3uChannel) {
        Toast.makeText(context, "Yayın adresi kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val referer = runCatching {
                URI(channel.url).let { "${it.scheme}://${it.authority}/" }
            }.getOrDefault("")
            val result = probeStreamUrl(channel.url, referer)
            Handler(Looper.getMainLooper()).post {
                AlertDialog.Builder(context)
                    .setTitle(if (result.first) "Yayın adresi yanıt verdi" else "Yayın adresi kontrolü başarısız")
                    .setMessage(
                        channel.name + "\n" + result.second +
                            "\n\nBu kontrol HTTP yanıtını doğrular; tam oynatma ve codec uyumluluğunu garanti etmez."
                    )
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }, "XtreamM3uProbe").apply {
            isDaemon = true
            start()
        }
    }

    private fun showM3uEditor(context: Context, existing: XtreamM3uChannel?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hintText: String, value: String, inputTypeValue: Int): EditText {
            val field = EditText(context).apply {
                hint = hintText
                setText(value)
                inputType = inputTypeValue
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            content.addView(field)
            return field
        }

        val nameField = addField(
            "Kanal adı",
            existing?.name.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        val urlField = addField(
            "Yayın URL'si (http:// veya https://)",
            existing?.url.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val logoField = addField(
            "Logo URL'si (isteğe bağlı)",
            existing?.logo.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val groupField = addField(
            "Liste / kategori adı",
            existing?.group ?: "Kendi M3U",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )

        val scroll = ScrollView(context).apply { addView(content) }
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "M3U Kanalı Ekle" else "M3U Kanalını Düzenle")
            .setView(scroll)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val channelName = nameField.text.toString().trim()
                val streamUrl = urlField.text.toString().trim()
                val logoUrl = logoField.text.toString().trim()
                val groupName = groupField.text.toString().trim().ifBlank { "Kendi M3U" }
                val uri = runCatching { URI(streamUrl) }.getOrNull()
                val logoUri = if (logoUrl.isBlank()) null else runCatching { URI(logoUrl) }.getOrNull()

                val error = when {
                    channelName.isBlank() -> "Kanal adı gir."
                    uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ->
                        "Geçerli bir http:// veya https:// yayın URL'si gir."
                    logoUrl.isNotBlank() &&
                        (logoUri == null || logoUri.scheme !in setOf("http", "https") || logoUri.host.isNullOrBlank()) ->
                        "Logo URL'si geçerli bir http:// veya https:// adresi olmalı."
                    else -> null
                }
                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                XtreamM3uStore.upsert(
                    context,
                    XtreamM3uChannel(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = channelName,
                        url = streamUrl,
                        logo = logoUrl,
                        group = groupName,
                        sourcePlaylistId = existing?.sourcePlaylistId
                    )
                )
                dialog.dismiss()
                Toast.makeText(context, "M3U kanalı kaydedildi.", Toast.LENGTH_SHORT).show()
                showM3uManager(context)
            }
        }
        dialog.show()
    }

    private fun showEditor(context: Context, existing: XtreamProfile?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hintText: String, value: String, inputTypeValue: Int): EditText {
            val field = EditText(context).apply {
                hint = hintText
                setText(value)
                inputType = inputTypeValue
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            content.addView(field)
            return field
        }

        val nameField = addField(
            "Profil adı (ör. Ev / Spor)",
            existing?.name.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        val serverField = addField(
            "Sunucu veya tam Xtream URL'si (tek parça bağlantı yapıştırabilirsin)",
            existing?.server.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val usernameField = addField(
            "Kullanıcı adı",
            existing?.username.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
        )
        val passwordField = addField(
            "Şifre",
            existing?.password.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        val epgUrlField = addField(
            "XMLTV EPG URL'si (isteğe bağlı, .xml veya .xml.gz)",
            existing?.epgUrl.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )

        serverField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val parsed = XtreamProfileStore.parseConnectionUrl(s?.toString().orEmpty()) ?: return
                if (usernameField.text.isNullOrBlank()) usernameField.setText(parsed.username)
                if (passwordField.text.isNullOrBlank()) passwordField.setText(parsed.password)
            }
        })

        val scroll = ScrollView(context).apply {
            addView(content)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Yeni IPTV Profili" else "Profili Düzenle")
            .setView(scroll)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawServer = serverField.text.toString().trim()
                val parsedConnection = XtreamProfileStore.parseConnectionUrl(rawServer)
                val server = XtreamProfileStore.normalizeServer(rawServer)
                val profileName = nameField.text.toString().trim().ifBlank {
                    runCatching { URI(server.orEmpty()).host.orEmpty() }.getOrDefault("")
                }
                val username = usernameField.text.toString().trim()
                    .ifBlank { parsedConnection?.username.orEmpty() }
                val password = passwordField.text.toString()
                    .ifBlank { parsedConnection?.password.orEmpty() }
                val epgUrl = epgUrlField.text.toString().trim()
                val epgUri = if (epgUrl.isBlank()) null else runCatching { URI(epgUrl) }.getOrNull()

                val error = when {
                    profileName.isBlank() -> "Profil adı otomatik oluşturulamadı; profil adı gir."
                    server == null -> "Geçerli bir http:// veya https:// sunucu adresi gir."
                    username.isBlank() -> "Kullanıcı adı gir."
                    password.isBlank() -> "Şifre gir."
                    epgUrl.isNotBlank() &&
                        (epgUri == null || epgUri.scheme !in setOf("http", "https") || epgUri.host.isNullOrBlank()) ->
                        "XMLTV EPG adresi geçerli bir http:// veya https:// URL olmalı."
                    else -> null
                }

                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val saved = XtreamProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = profileName,
                    server = server!!,
                    username = username,
                    password = password,
                    epgUrl = epgUrl
                )
                val profiles = XtreamProfileStore.all(context).toMutableList()
                val oldIndex = profiles.indexOfFirst { it.id == saved.id }
                if (oldIndex >= 0) profiles[oldIndex] = saved else profiles.add(saved)
                XtreamProfileStore.save(context, profiles)

                if (XtreamProfileStore.activeId(context).isNullOrBlank()) {
                    XtreamProfileStore.setActive(context, saved.id)
                }

                dialog.dismiss()
                Toast.makeText(context, "Profil kaydedildi", Toast.LENGTH_SHORT).show()
                show(context)
            }
        }
        dialog.show()
    }
}
