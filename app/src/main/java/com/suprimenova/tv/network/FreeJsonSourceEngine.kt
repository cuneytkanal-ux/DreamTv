package com.suprimenova.tv.network

import android.content.Context
import com.suprimenova.tv.BuildConfig
import com.suprimenova.tv.model.CatalogItem
import com.suprimenova.tv.model.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

class FreeJsonSourceEngine {
    private val userAgent = DualDebridAddonEngine.BROWSER_UA
    private val json = Json { ignoreUnknownKeys = true }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class EmbedTemplate(
        val name: String,
        val movieUrl: String,
        val seriesUrl: String,
        val referer: String
    )

    private data class RemoteFreeConfig(
        val embeds: List<EmbedTemplate>,
        val httpAddons: List<String>,
        val directItems: JsonArray
    )

    private val defaultHttpAddons = listOf(
        "https://webstreamr.hayd.uk/manifest.json",
        "https://stremify.hayd.uk/manifest.json",
        "https://publicdomainmovies.strem.io/manifest.json"
    )

    private val defaultEmbeds = listOf(
        EmbedTemplate("VidLink Pro 1080p", "https://vidlink.pro/movie/{tmdb}?autoplay=true", "https://vidlink.pro/tv/{tmdb}/{s}/{e}?autoplay=true", "https://vidlink.pro/"),
        EmbedTemplate("VidSrc XYZ Global HD", "https://vidsrc.xyz/embed/movie/{imdb}", "https://vidsrc.xyz/embed/tv/{imdb}/{s}/{e}", "https://vidsrc.xyz/"),
        EmbedTemplate("SuperEmbed Direct HD", "https://multiembed.mov/directstream.php?video_id={imdb}", "https://multiembed.mov/directstream.php?video_id={imdb}&s={s}&e={e}", "https://multiembed.mov/"),
        EmbedTemplate("AutoEmbed Fast HLS", "https://player.autoembed.cc/embed/movie/{imdb}", "https://player.autoembed.cc/embed/tv/{imdb}/{s}/{e}", "https://player.autoembed.cc/")
    )

    @Volatile
    private var cachedConfig: RemoteFreeConfig? = null
    @Volatile
    private var lastConfigFetchMs: Long = 0L

    private suspend fun resolveTmdbFromImdb(imdbId: String, type: String): String = withContext(Dispatchers.IO) {
        if (!imdbId.startsWith("tt")) return@withContext ""
        runCatching {
            val url = "https://api.themoviedb.org/3/find/$imdbId?api_key=${BuildConfig.DEFAULT_TMDB_KEY}&external_source=imdb_id"
            val body = client.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
                ?: return@runCatching ""
            val root = json.parseToJsonElement(body).jsonObject
            val arrKey = if (type == "series") "tv_results" else "movie_results"
            val firstId = root[arrKey]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.intOrNull
                ?: root["movie_results"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.intOrNull
                ?: root["tv_results"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.intOrNull
            firstId?.toString().orEmpty()
        }.getOrDefault("")
    }

    private suspend fun loadRemoteConfig(): RemoteFreeConfig = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedConfig?.let { if (now - lastConfigFetchMs < 300_000L) return@withContext it }

        runCatching {
            val url = "${BuildConfig.KAYNAKLAR_JSON_URL}?t=${now / 300000}"
            val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
                ?: return@withContext (cachedConfig ?: RemoteFreeConfig(defaultEmbeds, defaultHttpAddons, JsonArray(emptyList())))

            val root = json.parseToJsonElement(body).jsonObject
            val parsedEmbeds = root["embedProviders"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val mUrl = o["movieUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val sUrl = o["seriesUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (mUrl.isBlank()) null else EmbedTemplate(
                    name = o["name"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz HD",
                    movieUrl = mUrl,
                    seriesUrl = sUrl.ifBlank { mUrl },
                    referer = o["referer"]?.jsonPrimitive?.contentOrNull ?: "https://google.com/"
                )
            }?.ifEmpty { defaultEmbeds } ?: defaultEmbeds

            val addons = (root["freeStremioHttpAddons"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.startsWith("http") }.orEmpty() + defaultHttpAddons).distinct()

            val direct = root["directStreams"]?.jsonArray ?: JsonArray(emptyList())
            RemoteFreeConfig(parsedEmbeds, addons, direct).also {
                cachedConfig = it
                lastConfigFetchMs = now
            }
        }.getOrDefault(cachedConfig ?: RemoteFreeConfig(defaultEmbeds, defaultHttpAddons, JsonArray(emptyList())))
    }

    suspend fun searchFreeStreamsProgressive(
        context: Context,
        item: CatalogItem,
        tmdbNumericId: String,
        originalTitle: String,
        season: Int,
        episode: Int,
        onPartialFound: (List<StreamSource>) -> Unit = {}
    ): List<StreamSource> = coroutineScope {
        val cleanImdb = item.imdbId.substringBefore(":").trim()
        var cleanTmdb = tmdbNumericId.ifBlank {
            when {
                item.id.startsWith("tmdb:") -> item.id.removePrefix("tmdb:").substringBefore(":").trim()
                item.imdbId.startsWith("tmdb:") -> item.imdbId.removePrefix("tmdb:").substringBefore(":").trim()
                else -> ""
            }
        }
        if (cleanTmdb.isBlank() && cleanImdb.startsWith("tt")) {
            cleanTmdb = withTimeoutOrNull(1800L) { resolveTmdbFromImdb(cleanImdb, item.type) }.orEmpty()
        }

        val collected = Collections.synchronizedList(mutableListOf<StreamSource>())

        suspend fun publishNow() {
            val snap = synchronized(collected) { collected.distinctBy { it.url }.sortedBy { it.priority } }
            if (snap.isNotEmpty()) {
                withContext(Dispatchers.Main) { onPartialFound(snap) }
            }
        }

        val cfg = loadRemoteConfig()

        // 1. Varsa doğrudan JSON akışları
        runCatching {
            cfg.directItems.forEach { el ->
                val obj = el.jsonObject
                val idMatch = obj["imdbId"]?.jsonPrimitive?.contentOrNull?.equals(cleanImdb, true) == true
                val streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (idMatch && streamUrl.startsWith("http")) {
                    val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz Doğrudan Akış"
                    collected.add(
                        StreamSource(
                            title = "${item.title} • $label",
                            url = streamUrl,
                            badge = "ÜCRETSİZ TR ⚡",
                            priority = 30,
                            headers = mapOf("User-Agent" to userAgent),
                            isTurkishDub = label.contains("dublaj", true)
                        )
                    )
                }
            }
        }

        // 2. Yedek Embed sunucularını alt sıraya (priority 60+) hemen hazırla
        cfg.embeds.forEachIndexed { idx, tpl ->
            val rawTpl = if (item.type == "series") tpl.seriesUrl else tpl.movieUrl
            val needsTmdb = rawTpl.contains("{tmdb}")
            val needsImdb = rawTpl.contains("{imdb}")
            if ((needsTmdb && cleanTmdb.isBlank()) || (needsImdb && !cleanImdb.startsWith("tt"))) {
                return@forEachIndexed
            }
            val finalPageUrl = rawTpl
                .replace("{tmdb}", cleanTmdb)
                .replace("{imdb}", cleanImdb)
                .replace("{s}", season.toString())
                .replace("{e}", episode.toString())

            collected.add(
                StreamSource(
                    title = "🌐 ${tpl.name} • Web Sinema Sunucusu #${idx + 1}",
                    url = "embed://$finalPageUrl",
                    badge = "ÜCRETSİZ WEB #${idx + 1}",
                    priority = 60 + idx,
                    headers = mapOf("Referer" to tpl.referer, "User-Agent" to userAgent),
                    isTurkishDub = false
                )
            )
        }
        publishNow()

        // 3. ASIL VİZYONA TARZI DOĞRUDAN EXOPLAYER AKIŞLARI (WebStreamr / Hayduk / Stremify HTTP HLS-MP4):
        //    Doğrudan .m3u8 / .mp4 linki ve proxyHeaders başlıklarını çekip EN ÜSTE (priority 35) koyar!
        if (cleanImdb.startsWith("tt") && cfg.httpAddons.isNotEmpty()) {
            val stremioType = if (item.type == "series") "series" else "movie"
            val rawQuery = if (stremioType == "series") "$cleanImdb:$season:$episode" else cleanImdb
            val encodedId = URLEncoder.encode(rawQuery, "UTF-8").replace("%3A", ":")

            cfg.httpAddons.map { manifestUrl ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(6500L) {
                        runCatching {
                            val base = manifestUrl.substringBefore("/manifest.json").trimEnd('/')
                            val req = Request.Builder()
                                .url("$base/stream/$stremioType/$encodedId.json")
                                .header("User-Agent", userAgent)
                                .build()
                            val body = client.newCall(req).execute().use {
                                if (it.isSuccessful) it.body?.string() else null
                            } ?: return@runCatching

                            val arr = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray ?: return@runCatching
                            val found = arr.mapNotNull { el ->
                                val sObj = el.jsonObject
                                val directUrl = sObj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                if (!directUrl.startsWith("http")) return@mapNotNull null

                                val customHeaders = mutableMapOf("User-Agent" to userAgent)
                                sObj["behaviorHints"]?.jsonObject
                                    ?.get("proxyHeaders")?.jsonObject
                                    ?.get("request")?.jsonObject?.forEach { (k, v) ->
                                        v.jsonPrimitive.contentOrNull?.let { customHeaders[k] = it }
                                    }

                                val sName = (sObj["name"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz Direct").replace('\n', ' ').trim()
                                val sTitle = (sObj["title"]?.jsonPrimitive?.contentOrNull
                                    ?: sObj["description"]?.jsonPrimitive?.contentOrNull
                                    ?: "Doğrudan ExoPlayer HD").replace('\n', ' ').trim()
                                val combined = "$sName $sTitle"
                                val isTr = combined.contains("TR", false) && (combined.contains("Dub", true) || combined.contains("Türk", true))
                                val qualityBadge = when {
                                    combined.contains("2160") || combined.contains("4K", true) -> "ÜCRETSİZ 4K ⚡"
                                    combined.contains("1080") -> "ÜCRETSİZ 1080P ⚡"
                                    else -> "ÜCRETSİZ DIRECT ⚡"
                                }

                                StreamSource(
                                    title = "⚡ $sName • $sTitle",
                                    url = directUrl,
                                    badge = qualityBadge,
                                    priority = if (qualityBadge.contains("1080") || qualityBadge.contains("4K")) 34 else 38,
                                    headers = customHeaders,
                                    isTurkishDub = isTr
                                )
                            }
                            if (found.isNotEmpty()) {
                                collected.addAll(found)
                                publishNow()
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        synchronized(collected) { collected.distinctBy { it.url }.sortedBy { it.priority } }
    }
}
