package com.music.echo.extensions

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.music.innertube.models.Artist
import com.music.innertube.models.SongItem
import dagger.hilt.android.qualifiers.ApplicationContext
import echo.music.iad1tya.LocalDatabase
import echo.music.iad1tya.utils.dataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder

@Serializable
data class AddonEndpoint(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true
)

@Serializable
data class AddonSearchResponse(
    val tracks: List<AddonTrack> = emptyList()
)

@Serializable
data class AddonTrack(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val duration: Int? = null,
    val artworkURL: String? = null,
    val albumArtworkURL: String? = null
)

@Serializable
data class AddonStreamResponse(
    val url: String = "",
    val format: String = "",
    val quality: String = "",
    val streamQuality: String = "",
    val audioQuality: String = "",
    val codec: String? = null
)

@Serializable
data class AddonManifest(
    val id: String = "",
    val name: String = "",
    val version: String = ""
)

@Singleton
class ExtensionManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    /**
     * Addon requests run inside the player's blocking resolve path, so a
     * configured-but-unreachable host must fail fast instead of stacking several
     * default 10s timeouts per base and delaying the YouTube fallback.
     */
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .fastFallback(true)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                val system = try {
                    okhttp3.Dns.SYSTEM.lookup(hostname)
                } catch (e: Exception) {
                    emptyList()
                }
                if (hostname.endsWith(".vercel.app", ignoreCase = true)) {
                    val vercelIps = listOfNotNull(
                        runCatching { java.net.InetAddress.getByName("76.76.21.21") }.getOrNull(),
                        runCatching { java.net.InetAddress.getByName("76.76.21.22") }.getOrNull()
                    )
                    return (vercelIps + system).distinct()
                }
                return system.ifEmpty { okhttp3.Dns.SYSTEM.lookup(hostname) }
            }
        })
        .build()
    private val ADDONS_KEY = stringPreferencesKey("extensions_addons_list")
    private val json = Json { ignoreUnknownKeys = true }

    /** When the host last answered 429/503, "too many requests right now". */
    @Volatile
    private var lastRateLimitAtMs = 0L

    /**
     * True while the add-on host is still pacing requests. A lookup while it is would only extend
     * the pacing window, and the song can play from YouTube at once instead.
     */
    fun isPacing(now: Long = System.currentTimeMillis()): Boolean =
        lastRateLimitAtMs != 0L && now - lastRateLimitAtMs < RATE_LIMIT_COOLDOWN_MS

    /** The host answered 429/503: recorded once, so the caller can skip it for a while. */
    @androidx.annotation.VisibleForTesting
    internal fun noteRateLimit(code: Int, now: Long = System.currentTimeMillis()) {
        lastRateLimitAtMs = now
        android.util.Log.i("ExtensionManager", "Add-on host is pacing requests (HTTP $code)")
    }

    private fun isPacingStatus(code: Int): Boolean = code == 429 || code == 503

    fun sanitizeUrl(url: String): String {
        var u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "https://$u"
        }
        u = u.removeSuffix("/")
        if (u.endsWith("/manifest.json", ignoreCase = true)) {
            u = u.substringBeforeLast("/manifest.json")
        }
        return u.removeSuffix("/")
    }

    suspend fun getAddons(): List<AddonEndpoint> {
        val jsonStr = context.dataStore.data.map { it[ADDONS_KEY] }.first() ?: "[]"
        val saved = try {
            json.decodeFromString<List<AddonEndpoint>>(jsonStr).map {
                it.copy(url = sanitizeUrl(it.url))
            }
        } catch (e: Exception) {
            emptyList()
        }
        val builtin = saved.find { it.id == JioSaavnExtension.ID } ?: JioSaavnExtension.createEndpoint(enabled = true)
        val others = saved.filter { it.id != JioSaavnExtension.ID }
        return listOf(builtin) + others
    }

    suspend fun hasEnabledAddons(): Boolean = getAddons().any { it.enabled }

    suspend fun fetchAddonName(baseUrl: String): String? = withContext(Dispatchers.IO) {
        try {
            val manifestUrl = "${baseUrl.removeSuffix("/")}/manifest.json"
            val request = Request.Builder().url(manifestUrl).build()
            val response = httpClient.newCall(request).execute()
            response.use { res ->
                val body = res.body?.string()
                if (res.isSuccessful && !body.isNullOrEmpty()) {
                    val manifest = json.decodeFromString<AddonManifest>(body)
                    if (manifest.name.isNotBlank()) return@withContext manifest.name
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("ExtensionManager", "Could not fetch manifest for $baseUrl: ${e.message}")
        }
        null
    }

    suspend fun addAddon(endpoint: AddonEndpoint) {
        val sanitizedUrl = sanitizeUrl(endpoint.url)
        val resolvedName = if (endpoint.name.isBlank()) {
            fetchAddonName(sanitizedUrl) ?: "Custom Addon"
        } else {
            endpoint.name
        }
        val current = getAddons().toMutableList()
        current.add(endpoint.copy(name = resolvedName, url = sanitizedUrl))
        context.dataStore.edit {
            it[ADDONS_KEY] = json.encodeToString(current)
        }
    }
    
    suspend fun toggleAddon(id: String, enabled: Boolean) {
        val current = getAddons().map { if (it.id == id) it.copy(enabled = enabled) else it }
        context.dataStore.edit {
            it[ADDONS_KEY] = json.encodeToString(current)
        }
    }

    suspend fun removeAddon(id: String) {
        if (id == JioSaavnExtension.ID) return
        val current = getAddons().filter { it.id != id }
        context.dataStore.edit {
            it[ADDONS_KEY] = json.encodeToString(current)
        }
    }

    private fun baseUrlFor(addon: AddonEndpoint): String = sanitizeUrl(addon.url)

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    /**
     * Robust addon-track parsing. The public track id itself is base64url and
     * contains `_`/`-`, so a naive split("_") breaks. Match by addon id prefix.
     */
    private fun findAddonForFullId(
        fullId: String,
        addons: List<AddonEndpoint>
    ): Pair<AddonEndpoint, String>? {
        if (!fullId.startsWith("addon_")) return null
        val rest = fullId.removePrefix("addon_")
        // Longest addon-id match first so similar prefixes don't collide.
        for (addon in addons.sortedByDescending { it.id.length }) {
            if (rest == addon.id) return addon to ""
            if (rest.startsWith(addon.id + "_")) {
                return addon to rest.removePrefix(addon.id + "_")
            }
        }
        return null
    }


    private fun selectBestMatch(
        tracks: List<AddonTrack>,
        title: String,
        artist: String,
durationMs: Long?,
  ): AddonTrack? =
    TrackMatcher.selectBestMatch(
      candidates =
        tracks
          .filter { it.id.isNotBlank() && it.title.isNotBlank() }
          .map { TrackMatcher.MatchCandidate(it, it.title, it.artist, it.duration) },
      title = title,
      artist = artist,
      durationMs = durationMs,
    )

    suspend fun search(query: String): List<SongItem> = withContext(Dispatchers.IO) {
        val addons = getAddons().filter { it.enabled }
        val results = mutableListOf<SongItem>()
        
        // Search built-in JioSaavn extension if enabled
        if (addons.any { it.id == JioSaavnExtension.ID }) {
            results.addAll(JioSaavnExtension.search(query))
        }

        val remoteAddons = addons.filter { it.id != JioSaavnExtension.ID }
        for (addon in remoteAddons) {
            try {
                val baseUrl = baseUrlFor(addon)
                val searchUrl = "${baseUrl.removeSuffix("/")}/search?q=${encodeQuery(query)}"
                val request = Request.Builder().url(searchUrl).build()
                val response = httpClient.newCall(request).execute()
                val body = response.body?.string()
                
                if (response.isSuccessful && !body.isNullOrEmpty()) {
                    val addonResponse: AddonSearchResponse = json.decodeFromString(body)
                    val addonResults = addonResponse.tracks
                    results.addAll(addonResults.map { 
                        SongItem(
                            id = "addon_${addon.id}_${it.id}",
                            title = it.title,
                            artists = listOf(Artist(name = it.artist, id = null)),
                            thumbnail = it.artworkURL ?: it.albumArtworkURL ?: "",
                            duration = it.duration
                        )
                    })
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        results
    }

    suspend fun getStreamUrl(fullId: String): String? = withContext(Dispatchers.IO) {
        if (fullId.startsWith("addon_${JioSaavnExtension.ID}_")) {
            val trackId = fullId.removePrefix("addon_${JioSaavnExtension.ID}_")
            return@withContext JioSaavnExtension.resolveDirectTrack(trackId)?.url
        }
        // fullId format: addon_{addonId}_{trackId}; trackId itself may contain "_".
        val addons = getAddons().filter { it.enabled }
        val (addon, trackId) = findAddonForFullId(fullId, addons) ?: return@withContext null
        if (trackId.isBlank()) return@withContext null
        
        try {
            val baseUrl = baseUrlFor(addon)
            // BitChord contract is /stream/:id (path param), not /stream?id=.
            // Encoded as a single path segment so ? # / in ids can't split the URL.
            val streamUrlReq = "${baseUrl.removeSuffix("/")}/stream/${Uri.encode(trackId)}?quality=LOSSLESS"
            val request = Request.Builder().url(streamUrlReq).build()
            val response = httpClient.newCall(request).execute()
            val body = response.body?.string()
            
            if (response.isSuccessful && !body.isNullOrEmpty()) {
                val streamRes: AddonStreamResponse = json.decodeFromString(body)
                return@withContext streamRes.url
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        null
    }

private fun cleanTitleForSearch(title: String): String = TrackMatcher.cleanTitleForSearch(title)

  /**
   * Resolves a playable add-on stream for the requested track.
   *
   * When [preferredAddonId] identifies an enabled provider, only that provider is queried. A
   * missing or disabled preferred provider is treated as Automatic and searches all enabled
   * providers. A miss returns null rather than silently selecting a different source.
   */
  suspend fun resolveStream(
    title: String?,
    artist: String?,
    duration: Long?,
    videoId: String,
    preferredAddonId: String? = null,
  ): AddonStreamResponse? =
    withContext(Dispatchers.IO) {
      val addons = getAddons().filter { it.enabled }
      val preferredAddon = addons.firstOrNull { it.id == preferredAddonId }
      val selectedAddons = if (preferredAddon == null) addons else listOf(preferredAddon)
      if (selectedAddons.isEmpty()) return@withContext null
        if (videoId.startsWith("addon_")) {
            if (videoId.startsWith("addon_${JioSaavnExtension.ID}_")) {
                val trackId = videoId.removePrefix("addon_${JioSaavnExtension.ID}_")
                return@withContext JioSaavnExtension.resolveDirectTrack(trackId)
            }
            val (targetAddon, trackId) = findAddonForFullId(videoId, addons)
                ?: return@withContext null
            if (trackId.isBlank()) return@withContext null
            val baseUrl = baseUrlFor(targetAddon)
            val streamUrlReq = "${baseUrl.removeSuffix("/")}/stream/${Uri.encode(trackId)}?quality=LOSSLESS"
            val streamReq = Request.Builder().url(streamUrlReq).build()
            val streamRes = httpClient.newCall(streamReq).execute()
            val streamBody = streamRes.body?.string()
            if (streamRes.isSuccessful && !streamBody.isNullOrEmpty()) {
                return@withContext json.decodeFromString<AddonStreamResponse>(streamBody)
            }
            return@withContext null
        }
        if (title == null || artist == null) return@withContext null

        val candidateQueries = TrackMatcher.buildSearchQueries(title, artist)

      for (addon in selectedAddons) {
            if (addon.id == JioSaavnExtension.ID) {
                val saavnRes = JioSaavnExtension.resolveStream(title, artist, duration?.div(1000L)?.toInt())
                if (saavnRes != null) return@withContext saavnRes
                continue
            }
            val baseUrl = baseUrlFor(addon)
            // The BitChord contract also exposes isolated source prefixes (/a, /b, /c).
            // Those can 502 when one upstream is cold or down, while the root
            // provider races all backends, so fall back to it before giving up
            // and letting playback drop to YouTube (Opus).
            val searchBases = buildList {
                add(baseUrl)
                val hostRoot = stripSourcePrefix(baseUrl)
                if (hostRoot != null) {
                    BASE_ALTERNATIVES.forEach { alternative ->
                        val candidate = hostRoot + alternative
                        if (candidate != baseUrl && candidate !in this) add(candidate)
                    }
                }
            }
            for (searchBase in searchBases) {
                var match: AddonTrack? = null
                for ((query, _, _) in candidateQueries) {
                    android.util.Log.e("ExtensionManager", "Searching addon $searchBase for $query")
                    val searchUrl = "${searchBase.removeSuffix("/")}/search?q=${encodeQuery(query)}"
                    val searchResponse = try {
                        httpClient.newCall(Request.Builder().url(searchUrl).build()).execute()
                    } catch (e: Exception) {
                        if (isHostUnreachable(e)) {
                            android.util.Log.e("ExtensionManager", "Addon connection failed for $searchBase", e)
                            break
                        }
                        android.util.Log.e("ExtensionManager", "Addon request failed for $searchBase", e)
                        continue
                    }

                    val currentMatch = try {
                        searchResponse.use { response ->
                            val body = response.body?.string()
                            if (!response.isSuccessful || body.isNullOrEmpty()) {
                                android.util.Log.e("ExtensionManager", "Search failed: ${response.code} from $searchBase")
                                null
                            } else {
                                selectBestMatch(
                                    json.decodeFromString<AddonSearchResponse>(body).tracks,
                                    title,
                                    artist,
                                    duration,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("ExtensionManager", "Addon response failed for $searchBase", e)
                        null
                    }

                    if (currentMatch != null) {
                        match = currentMatch
                        break
                    }
                }

                if (match == null) {
                    android.util.Log.e("ExtensionManager", "No reliable addon match for $title - $artist on $searchBase")
                    continue
                }

                android.util.Log.e("ExtensionManager", "Matched track: ${match.title} by ${match.artist}. Fetching stream...")
                val streamUrlReq = "${searchBase.removeSuffix("/")}/stream/${Uri.encode(match.id)}?quality=LOSSLESS"
                val streamResponse = try {
                    httpClient.newCall(Request.Builder().url(streamUrlReq).build()).execute()
                } catch (e: Exception) {
                    if (isHostUnreachable(e)) {
                        // A connection-level failure applies to every base on the same
                        // host, so retrying the other prefixes only adds timeouts
                        // before playback can fall back. Stop here.
                        android.util.Log.e("ExtensionManager", "Addon stream connection failed for $searchBase", e)
                        break
                    }
                    android.util.Log.e("ExtensionManager", "Addon stream request failed for $searchBase", e)
                    continue
                }
                val streamData = try {
                    streamResponse.use { streamRes ->
                        val streamBody = streamRes.body?.string()
                        if (streamRes.isSuccessful && !streamBody.isNullOrEmpty()) {
                            android.util.Log.e("ExtensionManager", "Stream response: $streamBody")
                            json.decodeFromString<AddonStreamResponse>(streamBody)
                        } else {
                            android.util.Log.e("ExtensionManager", "Stream request failed: ${streamRes.code} ${streamRes.message}")
                            null
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("ExtensionManager", "Addon stream response failed for $searchBase", e)
                    null
                }

                if (streamData != null) return@withContext streamData
            }
        }
        null
    }

    /**
     * True when [e], thrown by `Call.execute()`, means the host itself could not be
     * reached (DNS, refused, no route, connect timeout). Only these apply to every
     * base on the same host; read timeouts, TLS and protocol errors come from a
     * reachable server and may not affect the other prefixes.
     */
    private fun isHostUnreachable(e: Exception): Boolean = when (e) {
        is java.net.UnknownHostException,
        is java.net.ConnectException,
        is java.net.NoRouteToHostException -> true
        // OkHttp reports a connect timeout as SocketTimeoutException("connect timed out"),
        // the same type as a read timeout, so tell them apart by message.
        is java.net.SocketTimeoutException -> e.message?.contains("connect", ignoreCase = true) == true
        else -> false
    }

    /**
     * Removes a trailing BitChord source prefix ("/a", "/b", "/c") from a base URL.
     *
     * Only the last path segment is considered: a plain substring search would
     * also match inside the scheme ("https://host" contains "/a" in "//a…"), which
     * truncated the URL to "https:/" and produced unusable candidates.
     */
    private fun stripSourcePrefix(baseUrl: String): String? {
        val trimmed = baseUrl.removeSuffix("/")
        val lastSlash = trimmed.lastIndexOf('/')
        if (lastSlash < 0) return null
        val schemeEnd = trimmed.indexOf("://")
        // Do not treat the scheme separator as a path segment boundary.
        if (schemeEnd >= 0 && lastSlash <= schemeEnd + 2) return null
        val lastSegment = trimmed.substring(lastSlash + 1)
        return if (SOURCE_PREFIXES.contains(lastSegment)) {
            trimmed.substring(0, lastSlash)
        } else {
            null
        }
    }

    private companion object {
    /** How long the add-on host is left alone after it answered 429/503. */
    const val RATE_LIMIT_COOLDOWN_MS = 2 * 60_000L

        /** Isolated BitChord source prefixes tried when the configured one fails. */
        val BASE_ALTERNATIVES = listOf("", "/c", "/a")
        val SOURCE_PREFIXES = setOf("a", "b", "c")

    }
}