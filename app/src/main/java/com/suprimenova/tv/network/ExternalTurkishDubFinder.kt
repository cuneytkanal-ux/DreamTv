package com.suprimenova.tv.network

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ExternalDubAudioHit(
    val id: String,
    val label: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val isPureAudioTrack: Boolean = false,
    val audioDelayMs: Long = 0L
)

class ExternalTurkishDubFinder {
    companion object {
        private const val DEFAULT_DUB_CONFIG_URL =
            "https://raw.githubusercontent.com/claaude8/dupiii/main/dublaj_kaynaklari.json"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    @Volatile
    private var cachedConfigRaw: String? = null

    suspend fun searchExternalTurkishDubs(
        imdbId: String,
        title: String,
        mediaType: String,
        season: Int = 1,
        episode: Int = 1
    ): List<ExternalDubAudioHit> = withContext(Dispatchers.IO) {
        val normImdb = imdbId.trim()
        val sNum = if (normImdb.count { it == ':' } >= 2) normImdb.split(":")[1].toIntOrNull() ?: season else season
        val eNum = if (normImdb.count { it == ':' } >= 2) normImdb.split(":")[2].toIntOrNull() ?: episode else episode
        val cleanImdb = normImdb.substringBefore(":").trim()
        val cleanTitle = title.substringBefore("•").replace(Regex("\\s*\\(\\d{4}\\)$"), "").trim()
        if (cleanImdb.isBlank() && cleanTitle.isBlank()) return@withContext emptyList()

        val configText = loadConfigJson() ?: return@withContext emptyList()
        val providers = runCatching {
            json.parseToJsonElement(configText).jsonObject["providers"]?.jsonArray
        }.getOrNull() ?: return@withContext emptyList()

        val isMovie = mediaType != "series"
        val baseVars = mapOf(
            "imdb" to cleanImdb,
            "title" to cleanTitle,
            "title_raw" to cleanTitle,
            "season" to sNum.toString(),
            "episode" to eNum.toString()
        )

        val hits = mutableListOf<ExternalDubAudioHit>()
        coroutineScope {
            val activeObjs = providers.map { it.jsonObject }.filter { pObj ->
                pObj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            }
            val jobs = activeObjs.map { pObj ->
                async<List<ExternalDubAudioHit>> {
                    runCatching { runProvider(pObj, isMovie, baseVars) }.getOrDefault(emptyList())
                }
            }
            for (job in jobs) {
                hits.addAll(job.await())
            }
        }

        hits.distinctBy { it.url }
    }

    private fun loadConfigJson(): String? {
        cachedConfigRaw?.let { return it }
        return runCatching {
            val req = Request.Builder()
                .url(DEFAULT_DUB_CONFIG_URL)
                .header("User-Agent", MOBILE_UA)
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(req).execute().use { res ->
                if (res.isSuccessful) {
                    res.body?.string()?.also { if (it.contains("providers")) cachedConfigRaw = it }
                } else null
            }
        }.getOrNull()
    }

    private fun runProvider(
        pObj: JsonObject,
        isMovie: Boolean,
        initialVars: Map<String, String>
    ): List<ExternalDubAudioHit> {
        val provId = pObj["id"]?.jsonPrimitive?.contentOrNull ?: "dub"
        val provLabel = pObj["label"]?.jsonPrimitive?.contentOrNull ?: "Türkçe Stüdyo Dublaj"
        val baseUrl = pObj["base"]?.jsonPrimitive?.contentOrNull?.trimEnd('/').orEmpty()
        val delayMs = pObj["audioDelayMs"]?.jsonPrimitive?.longOrNull ?: 0L
        val maxCand = pObj["maxCandidates"]?.jsonPrimitive?.intOrNull ?: 3

        val defaultHeaders = parseStringMap(pObj["headers"])
        val audioHeaders = parseStringMap(pObj["audioHeaders"]).ifEmpty { defaultHeaders }

        val targetBlock = pObj[if (isMovie) "movie" else "series"]?.jsonObject
            ?: pObj["search"]?.jsonObject

        val candidatePages = mutableListOf<String>()
        if (targetBlock != null) {
            val queries = targetBlock["queries"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: listOfNotNull(targetBlock["url"]?.jsonPrimitive?.contentOrNull)
            val pickPattern = targetBlock["pick"]?.jsonPrimitive?.contentOrNull

            for (qTemplate in queries) {
                val expanded = expandTemplate(qTemplate, initialVars + ("base" to baseUrl))
                if (expanded.contains("{")) continue
                val body = executeSearchRequest(expanded, baseUrl, defaultHeaders) ?: continue
                if (!pickPattern.isNullOrBlank()) {
                    val rx = runCatching { Regex(pickPattern, setOf(RegexOption.IGNORE_CASE)) }.getOrNull() ?: continue
                    rx.findAll(body).take(maxCand).forEach { m ->
                        val rawLink = (m.groups[1]?.value ?: m.value).replace("\\/", "/").trim()
                        val full = normalizeLink(rawLink, baseUrl)
                        if (full.startsWith("http")) candidatePages.add(full)
                    }
                } else if (expanded.startsWith("http")) {
                    candidatePages.add(expanded)
                }
                if (candidatePages.isNotEmpty()) break
            }
        }

        val stepsArr = (targetBlock?.get("steps")?.jsonArray ?: pObj["steps"]?.jsonArray) ?: return emptyList()
        if (candidatePages.isEmpty() && baseUrl.isNotEmpty()) {
            candidatePages.add(baseUrl)
        }

        val results = mutableListOf<ExternalDubAudioHit>()
        for ((idx, pageUrl) in candidatePages.distinct().take(maxCand).withIndex()) {
            val vars = initialVars.toMutableMap().apply {
                put("base", baseUrl)
                put("page", pageUrl)
                put("cur", pageUrl)
            }
            val resolved = runSteps(stepsArr, vars, defaultHeaders)
            if (resolved != null && resolved.first.startsWith("http")) {
                val finalHeaders = audioHeaders.toMutableMap().apply {
                    if ("Referer" !in keys && baseUrl.isNotEmpty()) put("Referer", "$baseUrl/")
                    if ("User-Agent" !in keys) put("User-Agent", MOBILE_UA)
                }
                results.add(
                    ExternalDubAudioHit(
                        id = "extdub_${provId}_$idx",
                        label = "🇹🇷 $provLabel (${provId.uppercase()})",
                        url = resolved.first,
                        headers = finalHeaders,
                        isPureAudioTrack = resolved.second,
                        audioDelayMs = delayMs
                    )
                )
            }
        }
        return results
    }

    private fun runSteps(
        steps: JsonArray,
        vars: MutableMap<String, String>,
        baseHeaders: Map<String, String>
    ): Pair<String, Boolean>? {
        var isSeparateAudio = false
        for (stepEl in steps) {
            val step = stepEl.jsonObject
            val op = step["op"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val fromKey = step["from"]?.jsonPrimitive?.contentOrNull ?: "cur"
            val asKey = step["as"]?.jsonPrimitive?.contentOrNull ?: "cur"
            val input = vars[fromKey].orEmpty()

            val output: String? = when (op) {
                "http_get" -> {
                    val rawTpl = step["url"]?.jsonPrimitive?.contentOrNull ?: input
                    val url = expandTemplate(rawTpl, vars)
                    if (!url.startsWith("http")) return null
                    val ref = step["referer"]?.jsonPrimitive?.contentOrNull?.let { expandTemplate(it, vars) }
                    val extraHdrs = parseStringMap(step["headers"]).mapValues { expandTemplate(it.value, vars) }
                    val merged = baseHeaders.toMutableMap().apply {
                        putAll(extraHdrs)
                        if (!ref.isNullOrBlank()) put("Referer", ref)
                    }
                    httpGetText(url, merged)
                }

                "regex", "match" -> {
                    val pat = step["pattern"]?.jsonPrimitive?.contentOrNull
                        ?: step["patterns"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
                        ?: return null
                    val grp = step["group"]?.jsonPrimitive?.intOrNull ?: 1
                    val opts = mutableSetOf<RegexOption>()
                    if (step["ignoreCase"]?.jsonPrimitive?.booleanOrNull == true) opts.add(RegexOption.IGNORE_CASE)
                    if (step["dotAll"]?.jsonPrimitive?.booleanOrNull != false) opts.add(RegexOption.DOT_MATCHES_ALL)
                    val m = Regex(pat, opts).find(input) ?: return null
                    (m.groups[grp]?.value ?: m.value).replace("\\/", "/").trim()
                }

                "replace" -> {
                    val pat = step["pattern"]?.jsonPrimitive?.contentOrNull ?: ""
                    val withStr = step["with"]?.jsonPrimitive?.contentOrNull ?: ""
                    input.replace(Regex(pat), withStr)
                }

                "base64" -> {
                    runCatching { String(Base64.decode(input.trim(), Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
                }

                "js_unpack" -> unpackDeanEdwards(input)

                "json_path" -> {
                    val path = step["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    extractJsonPath(input, path)
                }

                "hls_audio" -> {
                    val playlistUrl = vars["url"]?.takeIf { it.startsWith("http") }
                        ?: input.takeIf { it.startsWith("http") } ?: vars["cur"].orEmpty()
                    val playlistText = if (input.contains("#EXTM3U")) input else {
                        val ref = step["referer"]?.jsonPrimitive?.contentOrNull?.let { expandTemplate(it, vars) }
                        val h = baseHeaders.toMutableMap().apply { if (!ref.isNullOrBlank()) put("Referer", ref) }
                        httpGetText(playlistUrl, h) ?: return null
                    }
                    val extractedAudio = extractTurkishAudioFromHlsMaster(playlistText, playlistUrl)
                    if (extractedAudio != null) {
                        isSeparateAudio = true
                        extractedAudio
                    } else {
                        playlistUrl.takeIf { it.startsWith("http") }
                    }
                }

                "set" -> expandTemplate(step["value"]?.jsonPrimitive?.contentOrNull.orEmpty(), vars)

                else -> input
            }

            if (output == null) return null
            vars[asKey] = output
            vars["cur"] = output
        }

        val finalCandidate = normalizeLink(vars["cur"].orEmpty(), vars["base"].orEmpty())
        return if (finalCandidate.startsWith("http")) finalCandidate to isSeparateAudio else null
    }

    private fun extractTurkishAudioFromHlsMaster(m3u8Text: String, masterUrl: String): String? {
        val attrRegex = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")
        val mediaLines = m3u8Text.lines().filter { it.trim().startsWith("#EXT-X-MEDIA", ignoreCase = true) }
        var firstAudioUri: String? = null

        for (line in mediaLines) {
            val attrs = attrRegex.findAll(line).associate {
                it.groupValues[1].uppercase() to it.groupValues[2].trim('"')
            }
            if (attrs["TYPE"]?.uppercase() != "AUDIO") continue
            val uri = attrs["URI"] ?: continue
            val fullUri = resolveRelativeUrl(masterUrl, uri)
            if (firstAudioUri == null) firstAudioUri = fullUri

            val lang = attrs["LANGUAGE"]?.lowercase().orEmpty()
            val name = attrs["NAME"]?.lowercase().orEmpty()
            if (lang in listOf("tr", "tur", "turk") || "türk" in name || "turk" in name || "dublaj" in name) {
                return fullUri
            }
        }
        return firstAudioUri
    }

    private fun unpackDeanEdwards(htmlOrJs: String): String? {
        val rx = Regex("\\}\\(\\'(.*?)\\',\\s*(\\d+),\\s*(\\d+),\\s*\\'(.*?)\\'\\.split\\(\\'\\|\\'\\)", RegexOption.DOT_MATCHES_ALL)
        val m = rx.find(htmlOrJs) ?: return null
        val payload = m.groupValues[1]
        val radix = m.groupValues[2].toIntOrNull() ?: return null
        val symtab = m.groupValues[4].split("|")
        if (radix !in 2..62) return null

        fun encodeBase(num: Int, base: Int): String {
            val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            if (num == 0) return "0"
            var n = num
            val sb = StringBuilder()
            while (n > 0) {
                sb.append(chars[n % base])
                n /= base
            }
            return sb.reverse().toString()
        }

        var unpacked = payload
        for (i in symtab.indices.reversed()) {
            val word = symtab[i]
            if (word.isNotEmpty()) {
                val token = encodeBase(i, radix)
                unpacked = unpacked.replace(Regex("\\b${Regex.escape(token)}\\b"), Regex.escapeReplacement(word))
            }
        }
        return unpacked
    }

    private fun extractJsonPath(rawJson: String, path: String): String? {
        return runCatching {
            var cur: JsonElement = json.parseToJsonElement(rawJson)
            val tokenRx = Regex("([^.\\[\\]]+)|\\[(\\d+)\\]")
            for (m in tokenRx.findAll(path)) {
                val key = m.groupValues[1]
                val idx = m.groupValues[2]
                cur = if (key.isNotEmpty()) {
                    cur.jsonObject[key] ?: return null
                } else {
                    cur.jsonArray[idx.toInt()]
                }
            }
            cur.jsonPrimitive.contentOrNull
        }.getOrNull()
    }

    private fun executeSearchRequest(spec: String, baseUrl: String, headers: Map<String, String>): String? {
        return runCatching {
            if (spec.startsWith("POST ", ignoreCase = true)) {
                val rest = spec.substring(5).trim()
                val urlPart = rest.substringBefore(" ")
                val formPart = rest.substringAfter(" ", "")
                val formBuilder = FormBody.Builder()
                formPart.split("&").forEach { kv ->
                    val k = kv.substringBefore("=")
                    val v = kv.substringAfter("=", "")
                    if (k.isNotBlank()) formBuilder.add(k, v)
                }
                val req = Request.Builder()
                    .url(urlPart)
                    .header("User-Agent", MOBILE_UA)
                    .apply {
                        if (baseUrl.isNotEmpty()) header("Origin", baseUrl)
                        headers.forEach { (k, v) -> header(k, v) }
                    }
                    .post(formBuilder.build())
                    .build()
                client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
            } else {
                httpGetText(spec, headers)
            }
        }.getOrNull()
    }

    private fun httpGetText(url: String, headers: Map<String, String>): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_UA)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull()
    }

    private fun expandTemplate(template: String, vars: Map<String, String>): String {
        return Regex("\\{([A-Za-z_][A-Za-z0-9_]*)\\}").replace(template) { m ->
            val key = m.groupValues[1]
            val isUrlEncoded = key.endsWith("_enc")
            val realKey = if (isUrlEncoded) key.removeSuffix("_enc") else key
            val v = vars[realKey] ?: return@replace m.value
            if (template.startsWith("http") || isUrlEncoded) {
                if (realKey in setOf("base", "page", "cur", "url")) v
                else URLEncoder.encode(v, "UTF-8")
            } else v
        }
    }

    private fun normalizeLink(link: String, baseUrl: String): String {
        val t = link.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") && baseUrl.isNotEmpty() -> "${baseUrl.trimEnd('/')}$t"
            else -> t
        }
    }

    private fun resolveRelativeUrl(baseFileUrl: String, rel: String): String {
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        if (rel.startsWith("//")) return "https:$rel"
        val slashIdx = baseFileUrl.substringBefore("?").lastIndexOf('/')
        return if (slashIdx > 8) "${baseFileUrl.substring(0, slashIdx + 1)}$rel" else rel
    }

    private fun parseStringMap(el: JsonElement?): Map<String, String> {
        val obj = el as? JsonObject ?: return emptyMap()
        return obj.mapNotNull { (k, v) ->
            v.jsonPrimitive.contentOrNull?.let { k to it }
        }.toMap()
    }
}
