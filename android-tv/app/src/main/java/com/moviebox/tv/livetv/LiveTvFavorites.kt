package com.moviebox.tv.livetv

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val PREFS = "livetv_prefs"
private const val KEYS = "favorite_channels"
private const val INFO = "favorite_channel_info"

internal fun channelIdentityKey(channel: UnifiedChannel): String =
    "${channel.id}|${channel.streamUrl}|${channel.name}"

data class LiveFavorite(val key: String, val channel: UnifiedChannel, val country: String)

private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

private fun readInfo(context: Context): JSONObject =
    runCatching { JSONObject(prefs(context).getString(INFO, "{}") ?: "{}") }.getOrDefault(JSONObject())

/** Saves channel details so Home can show and play favourites without opening the grid. */
internal fun rememberFavoriteChannels(context: Context, channels: List<UnifiedChannel>, country: String) {
    if (channels.isEmpty()) return
    val info = readInfo(context)
    for (ch in channels) {
        info.put(
            channelIdentityKey(ch),
            JSONObject().put("country", country).put("channel", serializeUnifiedChannels(listOf(ch)))
        )
    }
    prefs(context).edit().putString(INFO, info.toString()).apply()
}

fun liveFavorites(context: Context): List<LiveFavorite> {
    val keys = prefs(context).getStringSet(KEYS, emptySet()).orEmpty()
    val info = readInfo(context)
    val currentCountry = prefs(context).getString("selected_country_code", "IN_GEO") ?: "IN_GEO"
    return keys.mapNotNull { key ->
        val saved = info.optJSONObject(key)
        val channel = saved?.let {
            runCatching { parseUnifiedChannels(it.getString("channel")).firstOrNull() }.getOrNull()
        } ?: run {
            // Favourites made before details were saved: rebuild what the key holds.
            val id = key.substringBefore('|')
            val name = key.substringAfterLast('|')
            val url = key.substringAfter('|').substringBeforeLast('|')
            if (url.isBlank() || name.isBlank()) null else UnifiedChannel(id = id, name = name, streamUrl = url)
        }
        channel?.let { LiveFavorite(key, it, saved?.optString("country") ?: currentCountry) }
    }.sortedBy { it.channel.name.lowercase() }
}

fun removeLiveFavorite(context: Context, key: String) {
    val keys = prefs(context).getStringSet(KEYS, emptySet()).orEmpty() - key
    val info = readInfo(context).apply { remove(key) }
    prefs(context).edit().putStringSet(KEYS, keys).putString(INFO, info.toString()).apply()
}

/** Prefers an up-to-date copy of the channel, because stream links and cookies expire. */
internal suspend fun freshChannel(context: Context, favorite: LiveFavorite): UnifiedChannel =
    withContext(Dispatchers.IO) {
        fun find(list: List<UnifiedChannel>) =
            list.firstOrNull { channelIdentityKey(it) == favorite.key }
                ?: list.firstOrNull { it.id == favorite.channel.id && it.name == favorite.channel.name }

        val cached = getCachedChannels(context, favorite.country)
        if (cached.isFresh) find(cached.channels)?.let { return@withContext it }
        val fetched = try {
            val name = if (favorite.country == "AF") "AnyFilm TV" else
                prefs(context).getString("selected_country_name", "") ?: ""
            fetchChannelsForCountry(favorite.country, name).also {
                saveChannelsToCache(context, favorite.country, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        find(fetched) ?: find(cached.channels) ?: favorite.channel
    }
