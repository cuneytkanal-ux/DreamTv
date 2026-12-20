package com.suprimenova.tv.network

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
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class RemoteFreeConfig(
        val httpAddons: List<String>,
        val directItems: JsonArray
    )

    private val defaultAddons = listOf(
        "https://publicdomainmovies.strem.io/manifest.json",
        "https://stremify.hayd.uk/manifest.json",
        "https://nuviostreams.hayd.uk/manifest.json"
    )

    private suspend fun loadRemoteConfig(): RemoteFreeConfig = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${BuildConfig.KAYNAKLAR_JSON_URL}?t=${System.currentTimeMillis() / 120000}"
            val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
                ?: return@withContext RemoteFreeConfig(defaultAddons, JsonArray(emptyList()))
            val root = json.parseToJsonElement(body).jsonObject
            val addons = root["freeStremioHttpAddons"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.startsWith("http") }
                ?.ifEmpty { defaultAddons } ?: defaultAddons
            val direct = root["directStreams"]?.jsonArray ?: JsonArray(emptyList())
            RemoteFreeConfig(addons, direct)
        }.getOrDefault(RemoteFreeConfig(defaultAddons, JsonArray(emptyList())))
    }

    suspend fun searchFreeStreams(
        item: CatalogItem,
        originalTitle: String,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val cfg = loadRemoteConfig()
        val cleanImdb = item.imdbId.substringBefore(":").trim()
        val results = mutableListOf<StreamSource>()

        // 1. kaynaklar.json icinde dogrudan tanimli m3u8/mp4 akislari (imdbId veya baslik eslesmesi)
        runCatching {
            cfg.directItems.forEach { el ->
                val obj = el.jsonObject
                val idMatch = obj["imdbId"]?.jsonPrimitive?.contentOrNull?.equals(cleanImdb, ignoreCase = true) == true
                val titleVal = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val titleMatch = titleVal.isNotBlank() && (
                    titleVal.equals(item.title, ignoreCase = true) ||
                        (originalTitle.isNotBlank() && titleVal.equals(originalTitle, ignoreCase = true))
                    )
                val streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if ((idMatch || titleMatch) && streamUrl.startsWith("http")) {
                    val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz Doğrudan Akış"
                    val isDub = label.contains("dublaj", ignoreCase = true) || label.contains("TR", ignoreCase = false)
                    results.add(
                        StreamSource(
                            title = "${item.title} • $label",
                            url = streamUrl,
                            badge = if (isDub) "ÜCRETSİZ DUBLAJ" else "ÜCRETSİZ HD",
                            priority = 95,
                            headers = mapOf("User-Agent" to userAgent),
                            isTurkishDub = isDub
                        )
                    )
                }
            }
        }

        // 2. Acik HTTP Stremio/Nuvio akis eklentileri (Debrid gerektirmeyen dogrudan HTTP URL donenler)
        if (cleanImdb.startsWith("tt")) {
            val stremioType = if (item.type == "series") "series" else "movie"
            val queryId = if (stremioType == "series") "$cleanImdb:$season:$episode" else cleanImdb

            val addonHits = cfg.httpAddons.map { manifestUrl ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(8500L) {
                        runCatching {
                            val base = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
                            val streamEndpoint = "$base/stream/$stremioType/$queryId.json"
                            val req = Request.Builder().url(streamEndpoint).header("User-Agent", userAgent).build()
                            val body = client.newCall(req).execute().use { res ->
                                val cType = res.header("Content-Type").orEmpty()
                                if (res.isSuccessful) res.body?.string()?.takeIf { it.trimStart().startsWith("{") || cType.contains("json", true) } else null
                            } ?: return@runCatching emptyList<StreamSource>()

                            val streamsArr = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray
                                ?: return@runCatching emptyList<StreamSource>()

                            streamsArr.mapNotNull { el ->
                                val sObj = el.jsonObject
                                val directUrl = sObj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                val externalUrl = sObj["externalUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                if (!directUrl.startsWith("http://") && !directUrl.startsWith("https://")) return@mapNotNull null
                                if (externalUrl.isNotBlank() && directUrl == externalUrl) return@mapNotNull null

                                val sName = sObj["name"]?.jsonPrimitive?.contentOrNull?.replace("\n", " ")?.trim() ?: "Ücretsiz Web"
                                val sTitle = (sObj["title"]?.jsonPrimitive?.contentOrNull
                                    ?: sObj["description"]?.jsonPrimitive?.contentOrNull
                                    ?: "Doğrudan HTTP Akışı").replace("\n", " • ").trim()

                                val reqHeaders = mutableMapOf("User-Agent" to userAgent)
                                sObj["behaviorHints"]?.jsonObject?.get("proxyHeaders")?.jsonObject
                                    ?.get("request")?.jsonObject?.forEach { (k, v) ->
                                        v.jsonPrimitive.contentOrNull?.let { reqHeaders[k] = it }
                                    }

                                val combined = "$sName • $sTitle"
                                val isTr = combined.contains("dublaj", true) || combined.contains("turk", true) || combined.contains("🇹🇷")

                                StreamSource(
                                    title = combined,
                                    url = directUrl,
                                    badge = if (isTr) "ÜCRETSİZ TR" else "ÜCRETSİZ HD",
                                    priority = if (isTr) 92 else 85,
                                    headers = reqHeaders,
                                    isTurkishDub = isTr
                                )
                            }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }.awaitAll().flatten()

            results.addAll(addonHits)
        }

        results.distinctBy { it.url }.sortedByDescending { it.priority }
    }
}
