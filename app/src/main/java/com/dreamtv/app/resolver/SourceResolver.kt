package com.dreamtv.app.resolver

import com.dreamtv.app.data.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.mozilla.javascript.Context
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

enum class AudioPolicy {
    ORIGINAL_SUB,
    TURKISH_DUB
}

data class ProviderConfig(
    val name: String,
    val baseUrl: String,
    val searchPath: String,
    val enabled: Boolean
)

data class StreamSource(
    val name: String,
    val streamUrl: String,
    val quality: String = "1080p",
    val language: String = "Turkce Altyazi",
    val isDub: Boolean = false,
    val headers: Map<String, String> = emptyMap()
)

class SourceResolver {
    private val configUrl = "https://raw.githubusercontent.com/cuneytkanal-ux/DreamTv/main/kaynaklar.json"
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private suspend fun fetchProviders(): List<ProviderConfig> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ProviderConfig>()
        try {
            val req = Request.Builder().url(configUrl).header("User-Agent", userAgent).build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            val arr = JSONObject(body).optJSONArray("providers") ?: return@withContext emptyList()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val enabled = obj.optBoolean("enabled", true)
                if (enabled) {
                    list.add(
                        ProviderConfig(
                            name = obj.optString("name", "Sunucu ${i + 1}"),
                            baseUrl = obj.optString("baseUrl", "").trimEnd('/'),
                            searchPath = obj.optString("searchPath", "/?s={query}"),
                            enabled = enabled
                        )
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        list
    }

    fun unpackJs(packedJs: String): String {
        val rhino = Context.enter()
        return try {
            rhino.optimizationLevel = -1
            val scope = rhino.initStandardObjects()
            val script = packedJs.replaceFirst("eval(", "(")
            val result = rhino.evaluateString(scope, script, "DreamTvUnpacker", 1, null)
            Context.toString(result)
        } catch (e: Exception) {
            ""
        } finally {
            Context.exit()
        }
    }

    private fun extractUrlsFromHtml(html: String, pageUrl: String, sourceName: String): List<StreamSource> {
        val found = mutableListOf<StreamSource>()
        val isDub = html.contains("dublaj", ignoreCase = true) || pageUrl.contains("dublaj", ignoreCase = true)
        val langLabel = if (isDub) "Turkce Dublaj" else "Turkce Altyazi"
        val regex = Regex("""https?://[^\s"'<>\\]+?\.(m3u8|mp4)(\?[^\s"'<>\\]*)?""")

        regex.findAll(html).forEach { match ->
            found.add(
                StreamSource(
                    name = sourceName,
                    streamUrl = match.value.replace("\\/", "/"),
                    language = langLabel,
                    isDub = isDub,
                    headers = mapOf("Referer" to pageUrl, "User-Agent" to userAgent)
                )
            )
        }

        if (found.isEmpty() && html.contains("eval(function(p,a,c,k,e,d)")) {
            val doc = Jsoup.parse(html)
            doc.select("script").forEach { script ->
                val data = script.data()
                if (data.contains("eval(function(p,a,c,k,e,d)")) {
                    val unpacked = unpackJs(data)
                    regex.findAll(unpacked).forEach { match ->
                        found.add(
                            StreamSource(
                                name = "$sourceName (JS)",
                                streamUrl = match.value.replace("\\/", "/"),
                                language = langLabel,
                                isDub = isDub,
                                headers = mapOf("Referer" to pageUrl, "User-Agent" to userAgent)
                            )
                        )
                    }
                }
            }
        }
        return found
    }

    suspend fun scrapePageAndIframes(pageUrl: String, sourceName: String): List<StreamSource> = withContext(Dispatchers.IO) {
        val results = mutableListOf<StreamSource>()
        try {
            val req = Request.Builder().url(pageUrl).header("User-Agent", userAgent).build()
            val html = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            results.addAll(extractUrlsFromHtml(html, pageUrl, sourceName))

            // Eger dogrudan link yoksa sayfadaki iframe'lerin icine gir
            if (results.isEmpty()) {
                val doc = Jsoup.parse(html, pageUrl)
                val iframes = doc.select("iframe[src]").map { it.absUrl("src") }.filter { it.startsWith("http") }.take(3)
                for (iframeUrl in iframes) {
                    try {
                        val iReq = Request.Builder()
                            .url(iframeUrl)
                            .header("User-Agent", userAgent)
                            .header("Referer", pageUrl)
                            .build()
                        val iHtml = client.newCall(iReq).execute().body?.string() ?: continue
                        results.addAll(extractUrlsFromHtml(iHtml, iframeUrl, sourceName))
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        results.distinctBy { it.streamUrl }
    }

    suspend fun resolveSources(
        item: MediaItem,
        season: Int? = null,
        episode: Int? = null,
        policy: AudioPolicy = AudioPolicy.ORIGINAL_SUB
    ): List<StreamSource> = coroutineScope {
        val providers = fetchProviders()
        val queryText = if (season != null && episode != null) {
            "${item.title} ${season}. sezon ${episode}. bolum"
        } else {
            item.title
        }
        val encodedQuery = URLEncoder.encode(queryText, "UTF-8")

        val dynamicResults = providers.map { provider ->
            async(Dispatchers.IO) {
                try {
                    val searchUrl = provider.baseUrl + provider.searchPath.replace("{query}", encodedQuery)
                    val req = Request.Builder().url(searchUrl).header("User-Agent", userAgent).build()
                    val html = client.newCall(req).execute().body?.string() ?: return@async emptyList()
                    val doc = Jsoup.parse(html, provider.baseUrl)
                    val firstMatch = doc.select("a[href]")
                        .firstOrNull { a ->
                            val text = a.text()
                            text.contains(item.title, ignoreCase = true) || text.contains(item.originalTitle, ignoreCase = true)
                        }?.absUrl("href") ?: return@async emptyList()

                    scrapePageAndIframes(firstMatch, provider.name)
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten().toMutableList()

        // Ses politikasina gore sirala
        val sorted = if (policy == AudioPolicy.TURKISH_DUB) {
            dynamicResults.sortedByDescending { it.isDub }
        } else {
            dynamicResults.sortedBy { it.isDub }
        }.toMutableList()

        // Aktif kaynak yoksa test akisi ekle ki oynatici dogrulanabilsin
        if (sorted.isEmpty()) {
            sorted.add(
                StreamSource(
                    name = "DreamTv Test Akisi (kaynaklar.json aktif degil)",
                    streamUrl = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                    quality = "1080p",
                    language = "Demo"
                )
            )
        }
        sorted
    }
}
