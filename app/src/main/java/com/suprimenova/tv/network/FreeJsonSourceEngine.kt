package com.suprimenova.tv.network

import com.suprimenova.tv.BuildConfig
import com.suprimenova.tv.model.CatalogItem
import com.suprimenova.tv.model.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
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

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class ProviderDef(
        val name: String,
        val baseUrl: String,
        val searchPath: String
    )

    private suspend fun loadProviders(): List<ProviderDef> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(BuildConfig.KAYNAKLAR_JSON_URL)
                .header("User-Agent", userAgent)
                .build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            val arr = json.parseToJsonElement(body).jsonObject["providers"]?.jsonArray ?: return@withContext emptyList()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                val base = obj["baseUrl"]?.jsonPrimitive?.contentOrNull?.trimEnd('/').orEmpty()
                if (!enabled || base.isBlank()) return@mapNotNull null
                ProviderDef(
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Ücretsiz Sunucu",
                    baseUrl = base,
                    searchPath = obj["searchPath"]?.jsonPrimitive?.contentOrNull ?: "/?s={query}"
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun unpackJs(packedJs: String): String {
        val rhino = Context.enter()
        return try {
            rhino.optimizationLevel = -1
            val scope = rhino.initStandardObjects()
            val script = packedJs.replaceFirst("eval(", "(")
            val res = rhino.evaluateString(scope, script, "DreamTvUnpack", 1, null)
            Context.toString(res)
        } catch (_: Exception) {
            ""
        } finally {
            Context.exit()
        }
    }

    private fun extractStreamsFromHtml(html: String, refererUrl: String, providerName: String): List<StreamSource> {
        val hits = mutableListOf<StreamSource>()
        val isDub = html.contains("dublaj", ignoreCase = true) || refererUrl.contains("dublaj", ignoreCase = true)
        val badgeLabel = if (isDub) "ÜCRETSİZ DUBLAJ" else "ÜCRETSİZ TR"
        val streamRegex = Regex("""https?://[^\s"'<>\\]+?\.(m3u8|mp4)(\?[^\s"'<>\\]*)?""")

        fun addHit(rawUrl: String, suffix: String = "") {
            val cleanUrl = rawUrl.replace("\\/", "/")
            hits.add(
                StreamSource(
                    title = "$providerName $suffix • ${if (isDub) "Türkçe Dublaj" else "Türkçe Altyazı"} (1080p)",
                    url = cleanUrl,
                    badge = badgeLabel,
                    priority = if (isDub) 92 else 88,
                    headers = mapOf("Referer" to refererUrl, "User-Agent" to userAgent),
                    isTurkishDub = isDub
                )
            )
        }

        streamRegex.findAll(html).forEach { addHit(it.value) }

        if (hits.isEmpty() && html.contains("eval(function(p,a,c,k,e,d)")) {
            val doc = Jsoup.parse(html)
            doc.select("script").forEach { sc ->
                val data = sc.data()
                if (data.contains("eval(function(p,a,c,k,e,d)")) {
                    val unpacked = unpackJs(data)
                    streamRegex.findAll(unpacked).forEach { addHit(it.value, "(JS)") }
                }
            }
        }
        return hits
    }

    private fun scrapeDetailAndIframes(detailUrl: String, providerName: String): List<StreamSource> {
        val collected = mutableListOf<StreamSource>()
        runCatching {
            val req = Request.Builder().url(detailUrl).header("User-Agent", userAgent).build()
            val html = client.newCall(req).execute().body?.string() ?: return emptyList()
            collected.addAll(extractStreamsFromHtml(html, detailUrl, providerName))

            if (collected.isEmpty()) {
                val doc = Jsoup.parse(html, detailUrl)
                val iframes = doc.select("iframe[src]")
                    .map { it.absUrl("src") }
                    .filter { it.startsWith("http") }
                    .take(4)

                for (iframeUrl in iframes) {
                    runCatching {
                        val iReq = Request.Builder()
                            .url(iframeUrl)
                            .header("User-Agent", userAgent)
                            .header("Referer", detailUrl)
                            .build()
                        val iHtml = client.newCall(iReq).execute().body?.string().orEmpty()
                        if (iHtml.isNotBlank()) {
                            collected.addAll(extractStreamsFromHtml(iHtml, iframeUrl, providerName))
                        }
                    }
                }
            }
        }
        return collected.distinctBy { it.url }
    }

    suspend fun searchFreeStreams(
        item: CatalogItem,
        season: Int,
        episode: Int
    ): List<StreamSource> = coroutineScope {
        val providers = loadProviders()
        if (providers.isEmpty()) return@coroutineScope emptyList()

        val cleanTitle = item.title.substringBefore("(").trim()
        val query = if (item.type == "series") {
            "$cleanTitle $season. sezon $episode. bolum"
        } else {
            cleanTitle
        }
        val encoded = URLEncoder.encode(query, "UTF-8")
        val titleToken = cleanTitle.split(" ").firstOrNull { it.length >= 3 } ?: cleanTitle

        providers.map { prov ->
            async(Dispatchers.IO) {
                runCatching {
                    val searchUrl = prov.baseUrl + prov.searchPath.replace("{query}", encoded)
                    val req = Request.Builder().url(searchUrl).header("User-Agent", userAgent).build()
                    val html = client.newCall(req).execute().body?.string() ?: return@async emptyList()
                    val doc = Jsoup.parse(html, prov.baseUrl)
                    val targetLink = doc.select("a[href]")
                        .firstOrNull { a ->
                            val txt = a.text()
                            val href = a.attr("href")
                            href != "#" && !href.contains("?s=") && txt.contains(titleToken, ignoreCase = true)
                        }?.absUrl("href") ?: return@async emptyList()

                    scrapeDetailAndIframes(targetLink, prov.name)
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten().distinctBy { it.url }
    }
}
