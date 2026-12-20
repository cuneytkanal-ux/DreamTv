package com.dreamtv.app.resolver

import com.dreamtv.app.data.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.mozilla.javascript.Context
import java.util.concurrent.TimeUnit

data class StreamSource(
    val name: String,
    val streamUrl: String,
    val quality: String = "1080p",
    val language: String = "Turkce Altyazi",
    val headers: Map<String, String> = emptyMap()
)

class SourceResolver {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Sifreli (eval(function(p,a,c,k,e,d)...)) JS oynatici kodlarini Rhino ile cozer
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

    // Sayfa icinden .m3u8 veya .mp4 akis linklerini cikarir
    suspend fun extractStreamsFromPage(pageUrl: String, sourceName: String): List<StreamSource> = withContext(Dispatchers.IO) {
        val found = mutableListOf<StreamSource>()
        try {
            val req = Request.Builder()
                .url(pageUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .build()
            val html = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()

            // 1. Dogrudan m3u8 / mp4 taramasi
            val regex = Regex("""https?://[^\s"'<>]+?\.(m3u8|mp4)(\?[^\s"'<>]*)?""")
            regex.findAll(html).forEach { match ->
                found.add(
                    StreamSource(
                        name = sourceName,
                        streamUrl = match.value,
                        headers = mapOf("Referer" to pageUrl)
                    )
                )
            }

            // 2. Sifreli JS (packer) varsa Rhino ile ac ve tekrar tara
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
                                    streamUrl = match.value,
                                    headers = mapOf("Referer" to pageUrl)
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        found.distinctBy { it.streamUrl }
    }

    // Secilen film/dizi icin kaynaklari paralel tarar
    suspend fun resolveSources(item: MediaItem): List<StreamSource> = withContext(Dispatchers.IO) {
        val results = mutableListOf<StreamSource>()
        // Dinamik kaynaklar.json baglandiginda buradaki saglayicilar otomatik dolacak.
        // Test ve dogrulama icin ornek acik HLS akisi:
        results.add(
            StreamSource(
                name = "DreamTv Test Sunucusu (HLS)",
                streamUrl = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                quality = "1080p",
                language = "Orijinal"
            )
        )
        results
    }
}
