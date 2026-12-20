package com.suprimenova.tv.ai

import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.model.SubtitleCue
import com.suprimenova.tv.model.SubtitleTrackInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

class NovaSubtitleAndGeminiEngine {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }
    private val cueCache = ConcurrentHashMap<String, List<SubtitleCue>>()
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) SuprimeNova/6.0"

    suspend fun searchSubtitles(
        imdbId: String,
        type: String,
        vault: NovaVaultConfig,
        titleFallback: String = ""
    ): List<SubtitleTrackInfo> = withContext(Dispatchers.IO) {
        val list = mutableListOf<SubtitleTrackInfo>()
        var effectiveImdb = imdbId.trim()

        // IMDb ID yoksa film adından otomatik bul (NAS veya direkt akışlarda da Türkçe altyazı indirilebilsin)
        if (!effectiveImdb.startsWith("tt") && titleFallback.isNotBlank()) {
            val cleanTitle = titleFallback.substringBefore("•").substringBefore("(").substringBefore("[").trim()
            effectiveImdb = resolveImdbFromTitle(cleanTitle, if (type == "series") "series" else "movie")
        }
        if (effectiveImdb.isBlank()) return@withContext list

        val normType = if (type == "series") "series" else "movie"
        val encodedId = URLEncoder.encode(effectiveImdb, "UTF-8").replace("%3A", ":")

        // 1. OpenSubtitles v3 (Ücretsiz & Hızlı Türkçe/İngilizce SRT Havuzu)
        runCatching {
            val url = "https://opensubtitles-v3.strem.io/subtitles/$normType/$encodedId.json"
            val body = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null }
            val subs = body?.let { json.parseToJsonElement(it).jsonObject["subtitles"]?.jsonArray }
            var trCounter = 1
            var enCounter = 1
            subs?.forEachIndexed { idx, el ->
                val obj = el.jsonObject
                val lang = obj["lang"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
                val dl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (dl.startsWith("http") && lang in listOf("tur", "tr", "turkish", "eng", "en", "english")) {
                    val isTr = lang.startsWith("t")
                    val num = if (isTr) trCounter++ else enCounter++
                    list.add(
                        SubtitleTrackInfo(
                            id = "osv3_$idx",
                            label = if (isTr) "🇹🇷 Türkçe İndirilen Altyazı #$num (OpenSubtitles)"
                            else "🇬🇧 İngilizce Altyazı #$num (AI Çeviriye Uygun)",
                            language = if (isTr) "tr" else "en",
                            downloadUrl = dl,
                            source = "OpenSubtitles"
                        )
                    )
                }
            }
        }

        // 2. Kullanıcının Nuvio/Stremio eklentilerindeki diğer altyazı sağlayıcıları
        val subtitleAddons = vault.addonUrls
            .filterNot { it in vault.disabledAddonUrls || it.contains("opensubtitles-v3") || it.contains("cinemeta") || it.contains("torrentio") }
            .take(4)

        for (manifestUrl in subtitleAddons) {
            runCatching {
                val base = manifestUrl.replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
                    .substringBefore("/manifest.json").trimEnd('/')
                val url = "$base/subtitles/$normType/$encodedId.json"
                val body = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return@runCatching
                val subs = json.parseToJsonElement(body).jsonObject["subtitles"]?.jsonArray ?: return@runCatching
                subs.take(10).forEachIndexed { idx, el ->
                    val obj = el.jsonObject
                    val lang = obj["lang"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                    val dl = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (dl.startsWith("http") && (lang.startsWith("tur") || lang == "tr" || lang.startsWith("en"))) {
                        val isTr = lang.startsWith("t")
                        list.add(
                            SubtitleTrackInfo(
                                id = "addon_${base.hashCode()}_$idx",
                                label = if (isTr) "🇹🇷 Türkçe Altyazı #${idx + 1} (Eklenti)" else "🇬🇧 İngilizce Altyazı #${idx + 1} (Eklenti)",
                                language = if (isTr) "tr" else "en",
                                downloadUrl = dl,
                                source = "Addon"
                            )
                        )
                    }
                }
            }
        }

        // 3. SubDL API (Varsa)
        if (vault.subDlApiKey.isNotBlank()) {
            runCatching {
                val imdbOnly = effectiveImdb.substringBefore(":")
                val url = "https://api.subdl.com/api/v1/subtitles?api_key=${vault.subDlApiKey}&imdb_id=$imdbOnly&languages=TR,EN"
                val body = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null }
                val subs = body?.let { json.parseToJsonElement(it).jsonObject["subtitles"]?.jsonArray }
                subs?.take(8)?.forEachIndexed { idx, el ->
                    val obj = el.jsonObject
                    val lang = obj["language"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "TR"
                    val subPath = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
                    val releaseName = obj["release_name"]?.jsonPrimitive?.contentOrNull ?: "SubDL"
                    val isTr = lang.startsWith("T")
                    list.add(
                        SubtitleTrackInfo(
                            id = "subdl_$idx",
                            label = if (isTr) "🇹🇷 Türkçe — $releaseName" else "🇬🇧 İngilizce — $releaseName",
                            language = if (isTr) "tr" else "en",
                            downloadUrl = if (subPath.startsWith("http")) subPath else "https://dl.subdl.com$subPath",
                            source = "SubDL"
                        )
                    )
                }
            }
        }

        list.distinctBy { it.downloadUrl }.sortedBy { if (it.language == "tr") 0 else 1 }
    }

    private fun resolveImdbFromTitle(title: String, type: String): String {
        if (title.length < 2) return ""
        return runCatching {
            val encoded = URLEncoder.encode(title, "UTF-8")
            val url = "https://v3-cinemeta.strem.io/catalog/$type/top/search=$encoded.json"
            val body = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
                .execute().use { it.body?.string() }.orEmpty()
            val metas = json.parseToJsonElement(body).jsonObject["metas"]?.jsonArray
            metas?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("")
    }

    suspend fun downloadAndParseSrt(url: String): List<SubtitleCue> = withContext(Dispatchers.IO) {
        cueCache[url]?.let { return@withContext it }
        runCatching {
            val rawBytes = client.newCall(Request.Builder().url(url).header("User-Agent", userAgent).build())
                .execute().use { res ->
                    if (!res.isSuccessful) return@withContext emptyList()
                    res.body?.bytes()
                } ?: return@withContext emptyList()

            if (rawBytes.isEmpty() || rawBytes.size > 5 * 1024 * 1024) return@withContext emptyList()

            val unpackedBytes = unpackArchiveIfNeeded(rawBytes)
            val decodedText = decodeSmartTurkishCharset(unpackedBytes)
            val parsed = parseSrtText(decodedText)
            if (parsed.isNotEmpty()) {
                cueCache[url] = parsed
            }
            parsed
        }.getOrDefault(emptyList())
    }

    private fun unpackArchiveIfNeeded(bytes: ByteArray): ByteArray {
        return runCatching {
            // GZIP (.gz) kontrolü
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                return@runCatching GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            }
            // ZIP (.zip - SubDL) kontrolü
            if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val n = entry.name.lowercase()
                        if (!entry.isDirectory && (n.endsWith(".srt") || n.endsWith(".vtt") || n.endsWith(".sub"))) {
                            return@runCatching zis.readBytes()
                        }
                        entry = zis.nextEntry
                    }
                }
            }
            bytes
        }.getOrDefault(bytes)
    }

    private fun decodeSmartTurkishCharset(bytes: ByteArray): String {
        // UTF-8 BOM kontrolü
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // UTF-16 LE/BE BOM kontrolü
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // Geçerli UTF-8 mi kontrol et; değilse Türkçe Windows-1254 / ISO-8859-9 ile çöz!
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            val trCharset = runCatching { Charset.forName("windows-1254") }
                .getOrElse { runCatching { Charset.forName("ISO-8859-9") }.getOrDefault(Charsets.UTF_8) }
            String(bytes, trCharset)
        }
    }

    fun parseSrtText(raw: String): List<SubtitleCue> {
        val cleanRaw = raw.replace("\uFEFF", "").replace("\r\n", "\n").replace("\r", "\n").trim()
        val blocks = cleanRaw.split(Regex("\n\n+"))
        val cues = mutableListOf<SubtitleCue>()
        val timeRegex = Regex("(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})")

        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeLineIdx == -1) continue
            val m = timeRegex.find(lines[timeLineIdx]) ?: continue
            val h1 = m.groupValues[1].ifEmpty { "0" }
            val h2 = m.groupValues[5].ifEmpty { "0" }
            val startMs = toMillis(h1, m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val endMs = toMillis(h2, m.groupValues[6], m.groupValues[7], m.groupValues[8])
            val text = lines.drop(timeLineIdx + 1)
                .joinToString("\n")
                .replace(Regex("<[^>]*>"), "")
                .replace(Regex("\\{\\\\[^}]*\\}"), "")
                .trim()
            if (text.isNotBlank()) {
                cues.add(SubtitleCue(cues.size + 1, startMs, endMs, text))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun toMillis(h: String, m: String, s: String, ms: String): Long {
        return (h.toLongOrNull() ?: 0L) * 3600_000L +
            (m.toLongOrNull() ?: 0L) * 60_000L +
            (s.toLongOrNull() ?: 0L) * 1000L +
            (ms.toLongOrNull() ?: 0L)
    }

    suspend fun translateCuesWithGemini(
        cues: List<SubtitleCue>,
        vault: NovaVaultConfig,
        onProgress: (List<SubtitleCue>) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (vault.geminiApiKey.isBlank() || cues.isEmpty()) return@withContext
        val mutableResult = cues.toMutableList()

        cues.chunked(40).forEach { batch ->
            runCatching {
                val numberedInput = batch.joinToString("\n") { "${it.index}|||${it.text.replace("\n", " ")}" }
                val prompt = """
                    Sen profesyonel bir sinema çevirmenisin. Aşağıdaki 'ID|||Metin' formatındaki film altyazı satırlarını doğal, akıcı Türkiye Türkçesine çevir.
                    Kurallar:
                    1. Her satırın başındaki 'ID|||' numarasını birebir koru.
                    2. Yalnızca çevrilmiş 'ID|||Çeviri' satırlarını döndür.
                    
                    $numberedInput
                """.trimIndent()

                val responseText = callGeminiGenerateText(vault.geminiApiKey, vault.geminiModel, prompt)
                val map = responseText.lines().mapNotNull { line ->
                    val parts = line.split("|||")
                    if (parts.size == 2) parts[0].trim().toIntOrNull()?.to(parts[1].trim()) else null
                }.toMap()

                batch.forEach { orig ->
                    val tr = map[orig.index]
                    if (!tr.isNullOrBlank()) {
                        val pos = mutableResult.indexOfFirst { it.index == orig.index }
                        if (pos >= 0) mutableResult[pos] = orig.copy(text = tr)
                    }
                }
                onProgress(mutableResult.toList())
            }
        }
    }

    suspend fun generateSubtitlesFromStreamWithGemini(
        streamUrl: String,
        vault: NovaVaultConfig
    ): List<SubtitleCue> = withContext(Dispatchers.IO) {
        if (vault.geminiApiKey.isBlank()) return@withContext emptyList()
        runCatching {
            val req = Request.Builder().url(streamUrl).header("Range", "bytes=0-2621439").build()
            val bytes = client.newCall(req).execute().use { it.body?.bytes() } ?: return@withContext emptyList()
            val b64 = Base64.getEncoder().encodeToString(bytes)

            val payload = buildJsonObject {
                putJsonArray("contents") {
                    addJsonObject {
                        putJsonArray("parts") {
                            addJsonObject {
                                put("text", "Bu medya kesitindeki konuşmaları dinle ve doğrudan standart .SRT formatında zaman damgalı Türkçe altyazı olarak yaz. Yalnızca geçerli SRT blokları döndür.")
                            }
                            addJsonObject {
                                putJsonObject("inline_data") {
                                    put("mime_type", "video/mp4")
                                    put("data", b64)
                                }
                            }
                        }
                    }
                }
            }

            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/${vault.geminiModel}:generateContent?key=${vault.geminiApiKey}"
            val resBody = client.newCall(
                Request.Builder().url(endpoint).post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            ).execute().use { it.body?.string() } ?: return@withContext emptyList()

            parseSrtText(extractGeminiCandidateText(resBody))
        }.getOrDefault(emptyList())
    }

    suspend fun translateWindowForLiveDubbing(
        windowCues: List<SubtitleCue>,
        vault: NovaVaultConfig
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        if (vault.geminiApiKey.isBlank() || windowCues.isEmpty()) return@withContext emptyMap()
        runCatching {
            val numberedInput = windowCues.joinToString("\n") { cue ->
                val durSec = String.format(java.util.Locale.US, "%.1f", ((cue.endMs - cue.startMs).coerceAtLeast(800L)) / 1000.0)
                "${cue.index}|||${durSec}sn|||${cue.text.replace("\n", " ")}"
            }
            val prompt = """
                Sen profesyonel bir Türkçe sinema dublaj yönetmenisin.
                Aşağıdaki 'ID|||Süre|||Metin' satırlarını verilen saniye süresini AŞMAYACAK kısalıkta, doğal ve akıcı konuşma Türkçesine çevir.
                Kurallar:
                1. Yalnızca 'ID|||Türkçe Dublaj Repliği' formatında çıktı döndür.
                2. Parantez içi efekt yazıları ([music], (sighs), [laughs] vb.) varsa tamamen sil.

                $numberedInput
            """.trimIndent()

            val responseText = callGeminiGenerateText(vault.geminiApiKey, vault.geminiModel, prompt)
            responseText.lines().mapNotNull { line ->
                val parts = line.split("|||")
                if (parts.size >= 2) {
                    val id = parts[0].trim().toIntOrNull()
                    val tr = parts.last().trim()
                    if (id != null && tr.isNotBlank()) id to tr else null
                } else null
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun callGeminiGenerateText(apiKey: String, model: String, prompt: String): String {
        val payload = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") { addJsonObject { put("text", prompt) } }
                }
            }
        }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val resBody = client.newCall(
            Request.Builder().url(endpoint).post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        ).execute().use { it.body?.string() } ?: return ""
        return extractGeminiCandidateText(resBody)
    }

    private fun extractGeminiCandidateText(rawJson: String): String {
        return runCatching {
            json.parseToJsonElement(rawJson)
                .jsonObject["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull ?: ""
        }.getOrDefault("")
    }
}
