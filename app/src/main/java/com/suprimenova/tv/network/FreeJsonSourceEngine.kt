package com.suprimenova.tv.network

import android.util.Base64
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
import org.jsoup.Jsoup
import org.mozilla.javascript.Context
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class FreeJsonSourceEngine {
    private val userAgent = DualDebridAddonEngine.BROWSER_UA
    private val json = Json { ignoreUnknownKeys = true }
    private val externalTrDubFinder = ExternalTurkishDubFinder()

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class ProviderDef(
        val name: String,
        val baseUrl: String,
        val searchPath: String,
        val resultSelector: String,
        val iframeSelector: String,
        val customRegex: String
    )

    private data class RemoteSourceConfig(
        val providers: List<ProviderDef>,
        val freeHttpAddons: List<String>
    )

    private val defaultFreeHttpAddons = listOf(
        "https://webstreamr.hayd.uk/manifest.json",
        "https://stremify.hayd.uk/manifest.json",
        "https://autostream.strem.io/manifest.json"
    )

    private suspend fun loadConfig(): RemoteSourceConfig = withContext(Dispatchers.IO) {
        runCatching {
            val freshUrl = "${BuildConfig.KAYNAKLAR_JSON_URL}?t=${System.currentTimeMillis() / 60000}"
            val req = Request.Builder().url(freshUrl).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext RemoteSourceConfig(emptyList(), defaultFreeHttpAddons)
            val root = json.parseToJsonElement(body).jsonObject
            val globalRegex = root["fallbackPattern"]?.jsonPrimitive?.contentOrNull.orEmpty()

            val httpAddons = root["freeStremioHttpAddons"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.startsWith("http") }
                ?.ifEmpty { defaultFreeHttpAddons } ?: defaultFreeHttpAddons

            val arr = root["providers"]?.jsonArray ?: JsonArray(emptyList())
            val provs = arr.mapNotNull { el ->
                val obj = el.jsonObject
                val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                val base = obj["baseUrl"]?.jsonPrimitive?.contentOrNull?.trimEnd('/').orEmpty()
                if (!enabled || base.isBlank()) return@mapNotNull null
                ProviderDef(
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz TR",
                    baseUrl = base,
                    searchPath = obj["searchPath"]?.jsonPrimitive?.contentOrNull ?: "/?s={query}",
                    resultSelector = obj["resultSelector"]?.jsonPrimitive?.contentOrNull?.ifBlank { "a[href]" } ?: "a[href]",
                    iframeSelector = obj["iframeSelector"]?.jsonPrimitive?.contentOrNull?.ifBlank { "iframe[src], iframe[data-src]" } ?: "iframe[src], iframe[data-src]",
                    customRegex = obj["streamRegex"]?.jsonPrimitive?.contentOrNull?.ifBlank { globalRegex } ?: globalRegex
                )
            }
            RemoteSourceConfig(provs, httpAddons)
        }.getOrDefault(RemoteSourceConfig(emptyList(), defaultFreeHttpAddons))
    }

    // KATMAN 1: Debrid gerektirmeyen ucretsiz dogrudan HTTP/HLS Stremio Web Akislari (TorBox olmadan aninda acar)
    private suspend fun fetchFreeDirectHttpAddonStreams(
        addons: List<String>,
        imdbId: String,
        mediaType: String,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val cleanImdb = imdbId.substringBefore(":").trim()
        if (!cleanImdb.startsWith("tt")) return@coroutineScope emptyList()

        val stremioType = if (mediaType == "series") "series" else "movie"
        val streamId = if (stremioType == "series") "$cleanImdb:$season:$episode" else cleanImdb

        addons.map { manifestUrl ->
            async(Dispatchers.IO) {
                runCatching {
                    val base = manifestUrl.removeSuffix("/manifest.json").trimEnd('/')
                    val url = "$base/stream/$stremioType/$streamId.json"
                    val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
                    val body = client.newCall(req).execute().body?.string() ?: return@async emptyList()
                    val streams = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray ?: return@async emptyList()

                    streams.mapNotNull { el ->
                        val sObj = el.jsonObject
                        val directUrl = sObj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        // Sadece TorBox/Torrent gerektirmeyen dogrudan HTTP(S) m3u8/mp4 linklerini al
                        if (!directUrl.startsWith("http://") && !directUrl.startsWith("https://")) return@mapNotNull null

                        val name = sObj["name"]?.jsonPrimitive?.contentOrNull?.replace("\n", " ")?.trim() ?: "Ücretsiz Web"
                        val title = sObj["title"]?.jsonPrimitive?.contentOrNull
                            ?: sObj["description"]?.jsonPrimitive?.contentOrNull
                            ?: "Doğrudan Ücretsiz Akış"
                        val flatTitle = "$name • ${title.replace("\n", " • ").trim()}"
                        val isTr = flatTitle.contains("TR", ignoreCase = false) ||
                            flatTitle.contains("turk", ignoreCase = true) ||
                            flatTitle.contains("dublaj", ignoreCase = true) ||
                            flatTitle.contains("🇹🇷")

                        val reqHeaders = mutableMapOf("User-Agent" to userAgent)
                        sObj["behaviorHints"]?.jsonObject?.get("proxyHeaders")?.jsonObject
                            ?.get("request")?.jsonObject?.forEach { (k, v) ->
                                v.jsonPrimitive.contentOrNull?.let { reqHeaders[k] = it }
                            }

                        StreamSource(
                            title = flatTitle,
                            url = directUrl,
                            badge = if (isTr) "ÜCRETSİZ TR" else "ÜCRETSİZ HD",
                            priority = if (isTr) 94 else 84,
                            headers = reqHeaders,
                            isTurkishDub = isTr
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
    }

    private fun unpackJs(packedJs: String): String {
        val rhino = Context.enter()
        return try {
            rhino.optimizationLevel = -1
            val scope = rhino.initStandardObjects()
            val script = packedJs.replaceFirst("eval(", "(")
            Context.toString(rhino.evaluateString(scope, script, "DreamTvUnpack", 1, null))
        } catch (_: Exception) {
            ""
        } finally {
            Context.exit()
        }
    }

    private fun decodeBase64Payloads(html: String): String {
        val sb = StringBuilder()
        val b64Regex = Regex("""(?:atob\(|data-frame=|data-src=|player_data\s*=\s*)["']([A-Za-z0-9+/=]{24,})["']""")
        b64Regex.findAll(html).forEach { m ->
            runCatching {
                val decoded = String(Base64.decode(m.groupValues[1], Base64.DEFAULT))
                if (decoded.contains("http") || decoded.contains("m3u8") || decoded.contains("iframe")) {
                    sb.append("\n").append(decoded)
                }
            }
        }
        return sb.toString()
    }

    private fun extractStreamsFromHtml(html: String, refererUrl: String, prov: ProviderDef): List<StreamSource> {
        val hits = mutableListOf<StreamSource>()
        val isDub = html.contains("dublaj", ignoreCase = true) || refererUrl.contains("dublaj", ignoreCase = true)
        val badgeLabel = if (isDub) "ÜCRETSİZ DUBLAJ" else "ÜCRETSİZ TR"

        val directRegex = Regex("""https?:\\?/\\?/[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        val jwFileRegex = Regex("""["'](?:file|src|url|videoUrl|hls)["']\s*:\s*["'](https?:[^"']+?(?:m3u8|mp4|master|index|playlist)[^"']*)["']""")

        fun registerUrl(raw: String, tag: String = "") {
            val clean = raw.replace("\\/", "/").trim()
            if (!clean.startsWith("http")) return
            if (clean.contains(".jpg") || clean.contains(".png") || clean.contains(".vtt") || clean.contains(".srt")) return
            val origin = runCatching {
                val parts = refererUrl.split("/")
                "${parts[0]}//${parts[2]}"
            }.getOrDefault(refererUrl)

            hits.add(
                StreamSource(
                    title = "${prov.name} $tag • ${if (isDub) "Türkçe Dublaj" else "Türkçe Altyazı / Orijinal"}",
                    url = clean,
                    badge = badgeLabel,
                    priority = if (isDub) 93 else 89,
                    headers = mapOf(
                        "Referer" to refererUrl,
                        "Origin" to origin,
                        "User-Agent" to userAgent
                    ),
                    isTurkishDub = isDub
                )
            )
        }

        val combinedPayload = buildString {
            append(html)
            append(decodeBase64Payloads(html))
            if (html.contains("eval(function(p,a,c,k,e,d)")) {
                Jsoup.parse(html).select("script").forEach { sc ->
                    if (sc.data().contains("eval(function(p,a,c,k,e,d)")) {
                        append("\n").append(unpackJs(sc.data()))
                    }
                }
            }
        }

        directRegex.findAll(combinedPayload).forEach { registerUrl(it.value) }
        jwFileRegex.findAll(combinedPayload).forEach { registerUrl(it.groupValues[1], "(HD)") }

        if (prov.customRegex.isNotBlank()) {
            runCatching {
                Regex(prov.customRegex).findAll(combinedPayload).forEach { m ->
                    val candidate = m.groupValues.drop(1).firstOrNull { it.startsWith("http") } ?: m.value
                    registerUrl(candidate)
                }
            }
        }
        return hits.distinctBy { it.url }
    }

    private fun scrapeDetailAndIframes(detailUrl: String, prov: ProviderDef): List<StreamSource> {
        val collected = mutableListOf<StreamSource>()
        runCatching {
            val req = Request.Builder().url(detailUrl).header("User-Agent", userAgent).build()
            val html = client.newCall(req).execute().body?.string() ?: return emptyList()
            collected.addAll(extractStreamsFromHtml(html, detailUrl, prov))

            val decodedExtra = decodeBase64Payloads(html)
            val doc = Jsoup.parse("$html\n$decodedExtra", detailUrl)
            val iframeUrls = mutableListOf<String>()

            doc.select(prov.iframeSelector).forEach { el ->
                val src = el.absUrl("src")
                    .ifBlank { el.absUrl("data-src") }
                    .ifBlank { el.absUrl("data-litespeed-src") }
                    .let { if (it.startsWith("//")) "https:$it" else it }
                if (src.startsWith("http")) iframeUrls.add(src)
            }

            // gomulu embed URL Kaliplari (vidmoly, closeload, rapidrame, filemoon, sibnet, ok.ru vb.)
            val embedRegex = Regex("""https?:\\?/\\?/(?:vidmoly|closeload|rapidrame|filemoon|streamwish|dood|luluvdo|sibnet|ok\.ru)[^\s"'<>\\]+""")
            embedRegex.findAll("$html\n$decodedExtra").forEach { m ->
                iframeUrls.add(m.value.replace("\\/", "/"))
            }

            for (iframeUrl in iframeUrls.distinct().take(6)) {
                runCatching {
                    val fixedUrl = if (iframeUrl.startsWith("//")) "https:$iframeUrl" else iframeUrl
                    val iReq = Request.Builder()
                        .url(fixedUrl)
                        .header("User-Agent", userAgent)
                        .header("Referer", detailUrl)
                        .build()
                    val iHtml = client.newCall(iReq).execute().body?.string().orEmpty()
                    if (iHtml.isNotBlank()) {
                        collected.addAll(extractStreamsFromHtml(iHtml, fixedUrl, prov))
                    }
                }
            }
        }
        return collected.distinctBy { it.url }
    }

    suspend fun searchFreeStreams(
        item: CatalogItem,
        originalTitle: String,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val cfg = loadConfig()
        val cleanTrTitle = item.title.substringBefore("(").trim()
        val cleanOrigTitle = originalTitle.substringBefore("(").trim()
        val cleanImdb = item.imdbId.substringBefore(":").trim()

        // KATMAN 1: SuprimeNova'daki Cloudflare'siz JSON API Turkce Dublaj Motorunu dogrudan Video Kaynagi olarak cagir!
        val trDubApiJob = async(Dispatchers.IO) {
            runCatching {
                externalTrDubFinder.searchExternalTurkishDubs(
                    imdbId = cleanImdb,
                    title = cleanOrigTitle.ifBlank { cleanTrTitle },
                    mediaType = item.type,
                    season = season,
                    episode = episode
                ).map { hit ->
                    StreamSource(
                        title = "🇹🇷 ${hit.label} • Ücretsiz Türkçe Dublaj / Akış",
                        url = hit.url,
                        badge = "ÜCRETSİZ DUBLAJ",
                        priority = 96,
                        headers = hit.headers.ifEmpty { mapOf("User-Agent" to userAgent) },
                        isTurkishDub = true
                    )
                }
            }.getOrDefault(emptyList())
        }

        // KATMAN 2: Debrid veya TorBox anahtari gerektirmeyen ucretsiz dogrudan HTTP Web Akis Eklentileri
        val freeHttpAddonsJob = async(Dispatchers.IO) {
            fetchFreeDirectHttpAddonStreams(
                addons = cfg.freeHttpAddons,
                imdbId = cleanImdb,
                mediaType = item.type,
                season = season,
                episode = episode
            )
        }

        // KATMAN 3: kaynaklar.json icindeki TR sitelerinde hem Turkce hem Orijinal Ingilizce baslikla arama
        val queriesToTry = listOfNotNull(
            cleanTrTitle.takeIf { it.isNotBlank() },
            cleanOrigTitle.takeIf { it.isNotBlank() && !it.equals(cleanTrTitle, ignoreCase = true) },
            cleanImdb.takeIf { it.startsWith("tt") }
        )

        val scraperJobs = cfg.providers.map { prov ->
            async(Dispatchers.IO) {
                val foundForProv = mutableListOf<StreamSource>()
                for (qBase in queriesToTry) {
                    if (foundForProv.isNotEmpty()) break
                    runCatching {
                        val fullQ = if (item.type == "series" && !qBase.startsWith("tt")) "$qBase $season. sezon $episode. bolum" else qBase
                        val encoded = URLEncoder.encode(fullQ, "UTF-8")
                        val searchUrl = prov.baseUrl + prov.searchPath.replace("{query}", encoded)
                        val req = Request.Builder().url(searchUrl).header("User-Agent", userAgent).build()
                        val html = client.newCall(req).execute().body?.string() ?: return@runCatching
                        val doc = Jsoup.parse(html, prov.baseUrl)
                        val allTokens = (cleanTrTitle.lowercase().split(" ") + cleanOrigTitle.lowercase().split(" "))
                            .filter { it.length >= 3 }
                            .distinct()

                        val candidateLinks = doc.select(prov.resultSelector)
                            .filter { a ->
                                val txt = (a.text() + " " + a.attr("title") + " " + a.attr("href")).lowercase()
                                val href = a.attr("href")
                                href.length > 5 &&
                                    !href.contains("?s=") &&
                                    !href.contains("/arama") &&
                                    !href.contains("/film-ara") &&
                                    !href.contains("/kategori/") &&
                                    !href.contains("/tur/") &&
                                    (allTokens.isEmpty() || allTokens.any { tok -> txt.contains(tok) })
                            }
                            .map { it.absUrl("href") }
                            .filter { it.startsWith("http") && it.trimEnd('/') != prov.baseUrl.trimEnd('/') }
                            .distinct()
                            .take(2)

                        for (link in candidateLinks) {
                            foundForProv.addAll(scrapeDetailAndIframes(link, prov))
                            if (foundForProv.isNotEmpty()) break
                        }
                    }
                }
                foundForProv
            }
        }

        val trHits = withTimeoutOrNull(10000L) { trDubApiJob.await() } ?: emptyList()
        val httpHits = withTimeoutOrNull(11000L) { freeHttpAddonsJob.await() } ?: emptyList()
        val webHits = scraperJobs.map { job -> withTimeoutOrNull(12000L) { job.await() } ?: emptyList() }.flatten()
        val allFree = trHits + httpHits + webHits
        allFree.distinctBy { it.url }.sortedByDescending { it.priority }
    }
}
