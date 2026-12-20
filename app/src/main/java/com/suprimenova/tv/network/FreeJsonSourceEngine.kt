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
        .connectTimeout(9, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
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

    private suspend fun loadProviders(): List<ProviderDef> = withContext(Dispatchers.IO) {
        runCatching {
            // Cache atlamak icin zaman damgasi ekle -> GitHub'da guncellenen kaynaklar.json aninda cekilir
            val freshUrl = "${BuildConfig.KAYNAKLAR_JSON_URL}?t=${System.currentTimeMillis() / 60000}"
            val req = Request.Builder().url(freshUrl).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            val root = json.parseToJsonElement(body).jsonObject
            val globalRegex = root["fallbackPattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val arr = root["providers"]?.jsonArray ?: return@withContext emptyList()

            arr.mapNotNull { el ->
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
        }.getOrDefault(emptyList())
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
        val b64Regex = Regex("""atob\(["']([A-Za-z0-9+/=]{20,})["']\)""")
        b64Regex.findAll(html).forEach { m ->
            runCatching {
                val decoded = String(Base64.decode(m.groupValues[1], Base64.DEFAULT))
                sb.append("\n").append(decoded)
            }
        }
        return sb.toString()
    }

    private fun extractStreamsFromHtml(html: String, refererUrl: String, prov: ProviderDef): List<StreamSource> {
        val hits = mutableListOf<StreamSource>()
        val isDub = html.contains("dublaj", ignoreCase = true) || refererUrl.contains("dublaj", ignoreCase = true)
        val badgeLabel = if (isDub) "ÜCRETSİZ DUBLAJ" else "ÜCRETSİZ TR"

        val directRegex = Regex("""https?:\\?/\\?/[^\s"'<>\\]+?\.(?:m3u8|mp4|txt)(?:\?[^\s"'<>\\]*)?""")
        val jwFileRegex = Regex("""["'](?:file|src|url)["']\s*:\s*["'](https?:[^"']+?(?:m3u8|mp4|master|index)[^"']*)["']""")

        fun registerUrl(raw: String, tag: String = "") {
            val clean = raw.replace("\\/", "/").trim()
            if (!clean.startsWith("http")) return
            if (clean.endsWith(".txt") && !clean.contains("master") && !clean.contains("m3u")) return
            hits.add(
                StreamSource(
                    title = "${prov.name} $tag • ${if (isDub) "Türkçe Dublaj" else "Türkçe Altyazı"}",
                    url = clean,
                    badge = badgeLabel,
                    priority = if (isDub) 92 else 88,
                    headers = mapOf(
                        "Referer" to refererUrl,
                        "Origin" to refererUrl.substringBefore("/", refererUrl),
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
        jwFileRegex.findAll(combinedPayload).forEach { registerUrl(it.groupValues[1], "(Player)") }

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

            if (collected.isEmpty()) {
                val doc = Jsoup.parse(html, detailUrl)
                val iframeUrls = doc.select(prov.iframeSelector).mapNotNull { el ->
                    el.absUrl("src").ifBlank { el.absUrl("data-src") }.ifBlank { el.absUrl("data-litespeed-src") }
                }.filter { it.startsWith("http") }.distinct().take(5)

                for (iframeUrl in iframeUrls) {
                    runCatching {
                        val iReq = Request.Builder()
                            .url(iframeUrl)
                            .header("User-Agent", userAgent)
                            .header("Referer", detailUrl)
                            .build()
                        val iHtml = client.newCall(iReq).execute().body?.string().orEmpty()
                        if (iHtml.isNotBlank()) {
                            collected.addAll(extractStreamsFromHtml(iHtml, iframeUrl, prov))
                        }
                    }
                }
            }
        }
        return collected.distinctBy { it.url }
    }

    suspend fun searchFreeStreams(item: CatalogItem, season: Int, episode: Int): List<StreamSource> = coroutineScope {
        val providers = loadProviders()
        if (providers.isEmpty()) return@coroutineScope emptyList()

        val cleanTitle = item.title.substringBefore("(").trim()
        val query = if (item.type == "series") "$cleanTitle $season. sezon $episode. bolum" else cleanTitle
        val encoded = URLEncoder.encode(query, "UTF-8")
        val tokens = cleanTitle.lowercase().split(" ").filter { it.length >= 3 }

        providers.map { prov ->
            async(Dispatchers.IO) {
                runCatching {
                    val searchUrl = prov.baseUrl + prov.searchPath.replace("{query}", encoded)
                    val req = Request.Builder().url(searchUrl).header("User-Agent", userAgent).build()
                    val html = client.newCall(req).execute().body?.string() ?: return@async emptyList()
                    val doc = Jsoup.parse(html, prov.baseUrl)
                    val targetLink = doc.select(prov.resultSelector)
                        .firstOrNull { a ->
                            val txt = (a.text() + " " + a.attr("title")).lowercase()
                            val href = a.attr("href")
                            href.length > 4 && !href.contains("?s=") && !href.contains("/arama") &&
                                (tokens.isEmpty() || tokens.any { txt.contains(it) })
                        }?.absUrl("href") ?: return@async emptyList()

                    scrapeDetailAndIframes(targetLink, prov)
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten().distinctBy { it.url }
    }
}
