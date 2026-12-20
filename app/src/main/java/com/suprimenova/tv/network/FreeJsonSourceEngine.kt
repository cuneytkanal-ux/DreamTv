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
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class FreeJsonSourceEngine {
    private val userAgent = DualDebridAddonEngine.BROWSER_UA
    private val json = Json { ignoreUnknownKeys = true }

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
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

    private val defaultEmbeds = listOf(
        EmbedTemplate(
            name = "VidLink Pro 1080p",
            movieUrl = "https://vidlink.pro/movie/{tmdb}",
            seriesUrl = "https://vidlink.pro/tv/{tmdb}/{s}/{e}",
            referer = "https://vidlink.pro/"
        ),
        EmbedTemplate(
            name = "VidSrc CC HD",
            movieUrl = "https://vidsrc.cc/v2/embed/movie/{imdb}",
            seriesUrl = "https://vidsrc.cc/v2/embed/tv/{imdb}/{s}/{e}",
            referer = "https://vidsrc.cc/"
        ),
        EmbedTemplate(
            name = "AutoEmbed Global",
            movieUrl = "https://player.autoembed.cc/embed/movie/{imdb}",
            seriesUrl = "https://player.autoembed.cc/embed/tv/{imdb}/{s}/{e}",
            referer = "https://player.autoembed.cc/"
        )
    )

    @Volatile
    private var cachedConfig: RemoteFreeConfig? = null
    @Volatile
    private var lastConfigFetchMs: Long = 0L

    private suspend fun loadRemoteConfig(): RemoteFreeConfig = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedConfig?.let { if (now - lastConfigFetchMs < 300_000L) return@withContext it }

        runCatching {
            val url = "${BuildConfig.KAYNAKLAR_JSON_URL}?t=${now / 300000}"
            val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
                ?: return@withContext (cachedConfig ?: RemoteFreeConfig(defaultEmbeds, emptyList(), JsonArray(emptyList())))

            val root = json.parseToJsonElement(body).jsonObject
            val parsedEmbeds = root["embedProviders"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val mUrl = o["movieUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val sUrl = o["seriesUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (mUrl.isBlank()) null else EmbedTemplate(
                    name = o["name"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz HD",
                    movieUrl = mUrl,
                    seriesUrl = sUrl.ifBlank { mUrl },
                    referer = o["referer"]?.jsonPrimitive?.contentOrNull ?: mUrl.substringBefore("/embed")
                )
            }?.ifEmpty { defaultEmbeds } ?: defaultEmbeds

            val addons = root["freeStremioHttpAddons"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.startsWith("http") }.orEmpty()

            val direct = root["directStreams"]?.jsonArray ?: JsonArray(emptyList())
            RemoteFreeConfig(parsedEmbeds, addons, direct).also {
                cachedConfig = it
                lastConfigFetchMs = now
            }
        }.getOrDefault(cachedConfig ?: RemoteFreeConfig(defaultEmbeds, emptyList(), JsonArray(emptyList())))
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
        val cfg = loadRemoteConfig()
        val cleanImdb = item.imdbId.substringBefore(":").trim()
        val cleanTmdb = tmdbNumericId.ifBlank {
            if (item.id.startsWith("tmdb:")) item.id.removePrefix("tmdb:").trim() else ""
        }
        val collected = java.util.Collections.synchronizedList(mutableListOf<StreamSource>())

        runCatching {
            cfg.directItems.forEach { el ->
                val obj = el.jsonObject
                val idMatch = obj["imdbId"]?.jsonPrimitive?.contentOrNull?.equals(cleanImdb, true) == true
                val streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (idMatch && streamUrl.startsWith("http")) {
                    val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz Doğrudan Akış"
                    val hit = StreamSource(
                        title = "${item.title} • $label",
                        url = streamUrl,
                        badge = "ÜCRETSİZ TR ⚡",
                        priority = 96,
                        headers = mapOf("User-Agent" to userAgent),
                        isTurkishDub = label.contains("dublaj", true)
                    )
                    collected.add(hit)
                }
            }
            if (collected.isNotEmpty()) onPartialFound(collected.toList())
        }

        val httpJob = async(Dispatchers.IO) {
            if (!cleanImdb.startsWith("tt") || cfg.httpAddons.isEmpty()) return@async
            val stremioType = if (item.type == "series") "series" else "movie"
            val queryId = if (stremioType == "series") "$cleanImdb:$season:$episode" else cleanImdb

            cfg.httpAddons.map { manifestUrl ->
                async {
                    withTimeoutOrNull(5000L) {
                        runCatching {
                            val base = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
                            val req = Request.Builder().url("$base/stream/$stremioType/$queryId.json").header("User-Agent", userAgent).build()
                            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return@runCatching
                            val arr = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray ?: return@runCatching
                            val found = arr.mapNotNull { el ->
                                val sObj = el.jsonObject
                                val directUrl = sObj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                if (!directUrl.startsWith("http")) return@mapNotNull null
                                val sName = sObj["name"]?.jsonPrimitive?.contentOrNull?.replace("\n", " ") ?: "Ücretsiz Web"
                                val sTitle = (sObj["title"]?.jsonPrimitive?.contentOrNull ?: "Doğrudan Akış").replace("\n", " • ")
                                StreamSource(
                                    title = "$sName • $sTitle",
                                    url = directUrl,
                                    badge = "ÜCRETSİZ HD",
                                    priority = 88,
                                    headers = mapOf("User-Agent" to userAgent),
                                    isTurkishDub = false
                                )
                            }
                            if (found.isNotEmpty()) {
                                collected.addAll(found)
                                onPartialFound(collected.distinctBy { it.url })
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        val snifferJob = async(Dispatchers.IO) {
            val targets = cfg.embeds.mapNotNull { tpl ->
                val rawTpl = if (item.type == "series") tpl.seriesUrl else tpl.movieUrl
                if (rawTpl.contains("{tmdb}") && cleanTmdb.isBlank()) return@mapNotNull null
                if (rawTpl.contains("{imdb}") && !cleanImdb.startsWith("tt")) return@mapNotNull null

                val finalUrl = rawTpl
                    .replace("{tmdb}", cleanTmdb)
                    .replace("{imdb}", cleanImdb)
                    .replace("{s}", season.toString())
                    .replace("{e}", episode.toString())

                EmbedTarget(name = tpl.name, pageUrl = finalUrl, refererOrigin = tpl.referer)
            }

            if (targets.isNotEmpty()) {
                val sniffer = WebViewStreamSniffer(context.applicationContext)
                sniffer.sniffParallel(targets) { hit ->
                    collected.add(hit)
                    onPartialFound(collected.distinctBy { it.url })
                }
            }
        }

        httpJob.await()
        snifferJob.await()
        collected.distinctBy { it.url }.sortedByDescending { it.priority }
    }
}
