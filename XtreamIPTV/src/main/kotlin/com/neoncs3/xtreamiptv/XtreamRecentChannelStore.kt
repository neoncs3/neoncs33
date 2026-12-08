package com.neoncs3.xtreamiptv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Recently opened live channels for the Xtream IPTV provider.
 * Only the last ten channel references are kept.
 */
internal data class XtreamRecentChannel(
    val key: String,
    val kind: String,
    val name: String,
    val poster: String = "",
    val profileId: String = "",
    val streamId: String = "",
    val extension: String = "ts",
    val directSource: String = "",
    val epgId: String = "",
    val m3uChannelId: String = "",
    val playedAt: Long = System.currentTimeMillis()
)

internal object XtreamRecentChannelStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val RECENT_KEY = "recent_live_channels"
    private const val MAX_ITEMS = 10

    fun all(context: Context): List<XtreamRecentChannel> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(RECENT_KEY, "[]") ?: "[]"

        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val key = item.optString("key").trim()
                    val kind = item.optString("kind").trim()
                    val name = item.optString("name").trim()
                    if (key.isBlank() || name.isBlank() || kind !in setOf("live", "m3u")) continue
                    add(
                        XtreamRecentChannel(
                            key = key,
                            kind = kind,
                            name = name,
                            poster = item.optString("poster"),
                            profileId = item.optString("profile_id"),
                            streamId = item.optString("stream_id"),
                            extension = item.optString("extension").ifBlank { "ts" },
                            directSource = item.optString("direct_source"),
                            epgId = item.optString("epg_id"),
                            m3uChannelId = item.optString("m3u_channel_id"),
                            playedAt = item.optLong("played_at", 0L)
                        )
                    )
                }
            }.sortedByDescending { it.playedAt }.take(MAX_ITEMS)
        }.getOrDefault(emptyList())
    }

    fun record(context: Context, channel: XtreamRecentChannel) {
        if (channel.key.isBlank() || channel.name.isBlank()) return
        val next = listOf(channel.copy(playedAt = System.currentTimeMillis())) +
            all(context).filterNot { it.key == channel.key }
        val array = JSONArray()
        next.take(MAX_ITEMS).forEach { item ->
            array.put(
                JSONObject()
                    .put("key", item.key)
                    .put("kind", item.kind)
                    .put("name", item.name)
                    .put("poster", item.poster)
                    .put("profile_id", item.profileId)
                    .put("stream_id", item.streamId)
                    .put("extension", item.extension)
                    .put("direct_source", item.directSource)
                    .put("epg_id", item.epgId)
                    .put("m3u_channel_id", item.m3uChannelId)
                    .put("played_at", item.playedAt)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(RECENT_KEY, array.toString())
            .apply()
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(RECENT_KEY)
            .apply()
    }
}
