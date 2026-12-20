package com.suprimenova.tv.network

import com.suprimenova.tv.model.CatalogItem
import com.suprimenova.tv.model.CatalogRowSection
import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.model.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class DualDebridAddonEngine {
    companion object {
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        private val VIDEO_EXTS = listOf(".mkv", ".mp4", ".avi", ".mov", ".m4v", ".webm", ".ts", ".m2ts")
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(18, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request()
            val updated = if (req.header("User-Agent") == null) {
                req.newBuilder().header("User-Agent", BROWSER_UA).build()
            } else req
            chain.proceed(updated)
        }
        .build()

    private val fastStreamClient = OkHttpClient.Builder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .callTimeout(5000, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchAllCatalogSections(
        vault: NovaVaultConfig,
        localVideoTitles: List<String>
    ): List<CatalogRowSection> = withContext(Dispatchers.IO) {
        val activeAddons = vault.addonUrls.filterNot { it in vault.disabledAddonUrls }.distinct()
        val sections = mutableListOf<CatalogRowSection>()

        if (vault.tmdbApiKey.isNotBlank()) {
            coroutineScope {
                val tmdbSpecs = listOf(
                    Triple("350", " Apple TV+", "APPLE_TV"),
                    Triple("8", "Netflix", "NETFLIX"),
                    Triple("337", "Disney+", "DISNEY"),
                    Triple("119", "Prime Video", "PRIME"),
                    Triple("1899", "Max (HBO)", "MAX")
                )
                val jobs = tmdbSpecs.flatMap { (provId, label, tag) ->
                    listOf("movie" to "Filmler", "series" to "Diziler").map { (mType, mLabel) ->
                        async {
                            val items = fetchTmdbProviderCatalog(vault.tmdbApiKey, mType, provId, label)
                                .map { markLocalArchive(it, localVideoTitles) }
                            if (items.isNotEmpty()) {
                                CatalogRowSection("tmdb_${provId}_$mType", "$label — $mLabel", "TMDB TR", tag, mType, items)
                            } else null
                        }
                    }
                }
                jobs.forEach { job -> job.await()?.let { sections.add(it) } }
            }
        }

        data class ManifestCatalogSpec(
            val baseUrl: String,
            val querySuffix: String,
            val addonName: String,
            val catType: String,
            val catId: String,
            val rawCatName: String
        )

        val discoveredSpecs = mutableListOf<ManifestCatalogSpec>()
        coroutineScope {
            val manifestJobs = activeAddons.map { rawUrl ->
                async {
                    runCatching {
                        val cleanUrl = rawUrl.trim().replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
                        val manifestUrl = if (cleanUrl.contains("manifest.json")) cleanUrl else "${cleanUrl.trimEnd('/')}/manifest.json"
                        val base = manifestUrl.substringBefore("/manifest.json").trimEnd('/')
                        val querySuffix = manifestUrl.substringAfter("manifest.json", "")

                        val body = client.newCall(Request.Builder().url(manifestUrl).build()).execute().use {
                            if (it.isSuccessful) it.body?.string() else null
                        } ?: return@runCatching emptyList<ManifestCatalogSpec>()

                        val root = json.parseToJsonElement(body).jsonObject
                        val addonName = root["name"]?.jsonPrimitive?.contentOrNull ?: "Eklenti"
                        val catalogs = root["catalogs"]?.jsonArray ?: return@runCatching emptyList()

                        catalogs.mapNotNull { cEl ->
                            val cObj = cEl.jsonObject
                            val cType = cObj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val cId = cObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val cName = cObj["name"]?.jsonPrimitive?.contentOrNull ?: cId

                            val extras = cObj["extra"]?.jsonArray
                            val requiresInput = extras?.any { ex ->
                                ex.jsonObject["isRequired"]?.jsonPrimitive?.booleanOrNull == true
                            } ?: false
                            if (requiresInput) return@mapNotNull null

                            ManifestCatalogSpec(base, querySuffix, addonName, cType, cId, cName)
                        }.take(16)
                    }.getOrDefault(emptyList())
                }
            }
            manifestJobs.forEach { discoveredSpecs.addAll(it.await()) }
        }

        coroutineScope {
            val rowJobs = discoveredSpecs.take(28).mapIndexed { idx, spec ->
                async {
                    runCatching {
                        val encodedCatId = URLEncoder.encode(spec.catId, "UTF-8").replace("+", "%20")
                        val url = "${spec.baseUrl}/catalog/${spec.catType}/$encodedCatId.json${spec.querySuffix}"
                        val body = client.newCall(Request.Builder().url(url).build()).execute().use {
                            if (it.isSuccessful) it.body?.string() else null
                        } ?: return@runCatching null

                        val metas = json.parseToJsonElement(body).jsonObject["metas"]?.jsonArray ?: return@runCatching null
                        val (platformTag, prettyPlatform, badgeText) = classifyPlatform(spec.catId, spec.rawCatName, spec.addonName)
                        val typeLabel = when (spec.catType.lowercase()) {
                            "movie" -> "Filmler"
                            "series", "tv" -> "Diziler"
                            "anime" -> "Anime"
                            else -> spec.catType.replaceFirstChar { it.uppercase() }
                        }

                        val items = metas.take(24).mapNotNull { el ->
                            val obj = el.jsonObject
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                ?: obj["imdb_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val itemType = obj["type"]?.jsonPrimitive?.contentOrNull ?: if (spec.catType == "series") "series" else "movie"
                            val poster = obj["poster"]?.jsonPrimitive?.contentOrNull ?: ""
                            if (poster.isBlank() && id.isBlank()) return@mapNotNull null
                            markLocalArchive(
                                CatalogItem(
                                    id = id,
                                    imdbId = if (id.startsWith("tt")) id else (obj["imdb_id"]?.jsonPrimitive?.contentOrNull ?: id),
                                    title = name,
                                    type = if (itemType == "series" || spec.catType == "series") "series" else "movie",
                                    poster = poster,
                                    backdrop = obj["background"]?.jsonPrimitive?.contentOrNull ?: "",
                                    description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
                                    year = obj["releaseInfo"]?.jsonPrimitive?.contentOrNull ?: obj["year"]?.jsonPrimitive?.contentOrNull ?: "",
                                    rating = obj["imdbRating"]?.jsonPrimitive?.contentOrNull ?: "",
                                    platformBadge = badgeText
                                ),
                                localVideoTitles
                            )
                        }

                        if (items.isEmpty()) return@runCatching null

                        val rowTitle = if (prettyPlatform != null) {
                            "$prettyPlatform — $typeLabel"
                        } else {
                            val cleanCat = spec.rawCatName.trim()
                            val prefix = if (spec.addonName.contains("Cinemeta", true)) "Vitrin" else spec.addonName
                            "$prefix • $cleanCat ($typeLabel)"
                        }

                        CatalogRowSection(
                            id = "row_${idx}_${spec.addonName}_${spec.catType}_${spec.catId}",
                            title = rowTitle,
                            addonName = spec.addonName,
                            platformTag = platformTag,
                            mediaType = if (spec.catType == "series") "series" else "movie",
                            items = items
                        )
                    }.getOrNull()
                }
            }
            rowJobs.forEach { job -> job.await()?.let { sections.add(it) } }
        }

        sections.distinctBy { it.title }.sortedBy { sec ->
            when (sec.platformTag) {
                "APPLE_TV" -> 1
                "NETFLIX" -> 2
                "DISNEY" -> 3
                "PRIME" -> 4
                "MAX" -> 5
                "EKLENTI" -> 6
                else -> 7
            }
        }
    }

    private fun classifyPlatform(catId: String, catName: String, addonName: String): Triple<String, String?, String> {
        val combined = "${catId.lowercase()} ${catName.lowercase()}"
        return when {
            catId.equals("apt", true) || "apple" in combined || "atvp" in combined ->
                Triple("APPLE_TV", " Apple TV+", "Apple TV+")
            catId.equals("nfx", true) || "netflix" in combined ->
                Triple("NETFLIX", "Netflix", "Netflix")
            catId.equals("dnp", true) || "disney" in combined ->
                Triple("DISNEY", "Disney+", "Disney+")
            catId.equals("amp", true) || "amazon" in combined || "prime" in combined ->
                Triple("PRIME", "Prime Video", "Prime")
            catId.equals("hbm", true) || "hbo" in combined || Regex("\\bmax\\b").containsMatchIn(combined) ->
                Triple("MAX", "Max (HBO)", "Max")
            catId.equals("mbi", true) || "mubi" in combined ->
                Triple("EKLENTI", "MUBI", "MUBI")
            catId.equals("pmp", true) || "paramount" in combined ->
                Triple("EKLENTI", "Paramount+", "Paramount+")
            catId.equals("pck", true) || "peacock" in combined ->
                Triple("EKLENTI", "Peacock", "Peacock")
            catId.equals("hlu", true) || "hulu" in combined ->
                Triple("EKLENTI", "Hulu", "Hulu")
            catId.equals("cru", true) || "crunchyroll" in combined ->
                Triple("EKLENTI", "Crunchyroll", "Anime")
            addonName.contains("Cinemeta", true) ->
                Triple("POPULER", null, "")
            else ->
                Triple("EKLENTI", null, addonName.take(12))
        }
    }

    private fun markLocalArchive(item: CatalogItem, localVideoTitles: List<String>): CatalogItem {
        val cleanTitle = item.title.lowercase().replace(Regex("[^a-z0-9ğüşıöç]"), "")
        val existsOnLan = localVideoTitles.any { lanName ->
            val cleanLan = lanName.lowercase().replace(Regex("[^a-z0-9ğüşıöç]"), "")
            cleanTitle.length >= 4 && cleanLan.contains(cleanTitle)
        }
        return item.copy(inLocalArchive = existsOnLan)
    }

    private fun fetchTmdbProviderCatalog(apiKey: String, type: String, providerId: String, badge: String): List<CatalogItem> {
        return runCatching {
            val media = if (type == "series") "tv" else "movie"
            val url = "https://api.themoviedb.org/3/discover/$media?api_key=$apiKey&language=tr-TR&sort_by=popularity.desc&watch_region=TR&with_watch_providers=$providerId&page=1"
            val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() } ?: return emptyList()
            val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
            results.take(14).mapNotNull { el ->
                val obj = el.jsonObject
                val tmdbId = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val posterPath = obj["poster_path"]?.jsonPrimitive?.contentOrNull ?: ""
                val backdropPath = obj["backdrop_path"]?.jsonPrimitive?.contentOrNull ?: ""
                val release = obj["release_date"]?.jsonPrimitive?.contentOrNull ?: obj["first_air_date"]?.jsonPrimitive?.contentOrNull ?: ""
                CatalogItem(
                    id = "tmdb:$tmdbId",
                    imdbId = "tmdb:$tmdbId",
                    title = title,
                    type = type,
                    poster = if (posterPath.isNotEmpty()) "https://image.tmdb.org/t/p/w500$posterPath" else "",
                    backdrop = if (backdropPath.isNotEmpty()) "https://image.tmdb.org/t/p/original$backdropPath" else "",
                    description = obj["overview"]?.jsonPrimitive?.contentOrNull ?: "",
                    year = release.take(4),
                    rating = obj["vote_average"]?.jsonPrimitive?.contentOrNull?.take(3) ?: "",
                    platformBadge = badge
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun ensureImdbId(item: CatalogItem, vault: NovaVaultConfig): String = withContext(Dispatchers.IO) {
        if (item.imdbId.startsWith("tt")) return@withContext item.imdbId
        if (item.imdbId.startsWith("tmdb:") && vault.tmdbApiKey.isNotBlank()) {
            val tmdbId = item.imdbId.removePrefix("tmdb:").toIntOrNull()
            if (tmdbId != null) {
                val resolved = runCatching {
                    val media = if (item.type == "series") "tv" else "movie"
                    val url = "https://api.themoviedb.org/3/$media/$tmdbId/external_ids?api_key=${vault.tmdbApiKey}"
                    val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() } ?: ""
                    json.parseToJsonElement(body).jsonObject["imdb_id"]?.jsonPrimitive?.contentOrNull ?: ""
                }.getOrDefault("")
                if (resolved.startsWith("tt")) return@withContext resolved
            }
        }
        runCatching {
            val encoded = URLEncoder.encode(item.title, "UTF-8")
            val url = "https://v3-cinemeta.strem.io/catalog/${item.type}/top/search=$encoded.json"
            val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() } ?: ""
            val metas = json.parseToJsonElement(body).jsonObject["metas"]?.jsonArray
            metas?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull ?: item.imdbId
        }.getOrDefault(item.imdbId)
    }

    suspend fun searchGlobalCatalog(
        query: String,
        vault: NovaVaultConfig,
        localVideoTitles: List<String>
    ): List<CatalogItem> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val results = mutableListOf<CatalogItem>()

        for (type in listOf("movie", "series")) {
            runCatching {
                val url = "https://v3-cinemeta.strem.io/catalog/$type/top/search=$encoded.json"
                val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() }
                    ?: return@runCatching
                val metas = json.parseToJsonElement(body).jsonObject["metas"]?.jsonArray ?: return@runCatching
                metas.take(15).forEach { el ->
                    val obj = el.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    results.add(
                        markLocalArchive(
                            CatalogItem(
                                id = id,
                                imdbId = id,
                                title = name,
                                type = type,
                                poster = obj["poster"]?.jsonPrimitive?.contentOrNull ?: "",
                                backdrop = obj["background"]?.jsonPrimitive?.contentOrNull ?: "",
                                description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
                                year = obj["releaseInfo"]?.jsonPrimitive?.contentOrNull ?: "",
                                rating = obj["imdbRating"]?.jsonPrimitive?.contentOrNull ?: ""
                            ),
                            localVideoTitles
                        )
                    )
                }
            }
        }
        results.distinctBy { it.id }
    }


    suspend fun fetchAllStreamsProgressive(
        vault: NovaVaultConfig,
        type: String,
        imdbId: String,
        itemTitle: String,
        season: Int = 1,
        episode: Int = 1,
        onBatchReady: (List<StreamSource>) -> Unit
    ): List<StreamSource> = withContext(Dispatchers.IO) {
        val cleanImdb = imdbId.substringBefore(":").trim()
        if (!cleanImdb.startsWith("tt")) return@withContext emptyList()
        val queryId = if (type == "series") "$cleanImdb:$season:$episode" else cleanImdb

        val liveCollected = java.util.Collections.synchronizedList(mutableListOf<StreamSource>())
        suspend fun emitNow() {
            val snap = synchronized(liveCollected) {
                liveCollected.distinctBy { it.url }.sortedBy { it.priority }
            }
            if (snap.isNotEmpty()) {
                withContext(Dispatchers.Main) { onBatchReady(snap) }
            }
        }

        fun isHeavyRemux(text: String): Boolean {
            val u = text.uppercase()
            return "REMUX" in u || "BDMV" in u || "TRUEHD" in u || "70 GB" in u || "80 GB" in u
        }

        fun isTurkishDubbedText(text: String): Boolean {
            val u = text.uppercase()
            val hasDubTag = "DUBLAJ" in u || "TR DUB" in u || "TR-DUB" in u ||
                "DUAL TR" in u || "TR DUAL" in u || "TR-EN" in u || "EN-TR" in u ||
                "TURKISH AUDIO" in u || "TURKCE SES" in u || "TÜRKÇE SES" in u
            val subOnly = "ALTYAZI" in u || "SUB ONLY" in u || "TR SUB" in u
            return hasDubTag && !subOnly
        }

        val tbKey = vault.torBoxApiKey.trim()
        val rdKey = vault.realDebridToken.trim()

        val fastBuiltInDebridAddons = buildList {
            if (tbKey.isNotBlank()) {
                add("https://stremio.torbox.app/$tbKey/manifest.json")
                add("https://torrentio.strem.fun/sort=qualitysize|debridoptions=nodownloadlinks|torbox=$tbKey/manifest.json")
            } else if (rdKey.isNotBlank()) {
                add("https://torrentio.strem.fun/sort=qualitysize|debridoptions=nodownloadlinks|realdebrid=$rdKey/manifest.json")
            }
        }

        val userAddons = (vault.addonUrls + vault.nuvioPluginUrls).filterNot { it in vault.disabledAddonUrls }.distinct()

        val effectiveAddons = (fastBuiltInDebridAddons + userAddons)
            .distinct()
            .ifEmpty {
                if (tbKey.isNotBlank() || rdKey.isNotBlank()) listOf("https://torrentio.strem.fun/manifest.json")
                else emptyList()
            }

        data class RawHashCand(val name: String, val desc: String, val hash: String, val fileIdx: Int)
        val rawHashes = java.util.Collections.synchronizedList(mutableListOf<RawHashCand>())

        coroutineScope {
            val cloudJob = async {
                if (tbKey.isNotBlank()) {
                    val hits = withTimeoutOrNull(3000L) {
                        runCatching { searchPersonalTorBoxCloud(tbKey, itemTitle) }.getOrDefault(emptyList())
                    }.orEmpty()
                    if (hits.isNotEmpty()) {
                        liveCollected.addAll(hits)
                        emitNow()
                    }
                }
            }

            val addonJobs = effectiveAddons.map { manifestUrl ->
                async {
                    withTimeoutOrNull(4500L) {
                        runCatching {
                            val cleanManifest = manifestUrl.replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
                            val base = if (cleanManifest.contains("/manifest.json")) cleanManifest.substringBefore("/manifest.json").trimEnd('/') else cleanManifest.trimEnd('/')
                            val queryPart = if (cleanManifest.contains("manifest.json")) cleanManifest.substringAfter("manifest.json", "") else ""
                            val encodedId = URLEncoder.encode(queryId, "UTF-8").replace("%3A", ":")
                            val streamUrl = "$base/stream/$type/$encodedId.json$queryPart"

                            val req = Request.Builder().url(streamUrl).header("User-Agent", BROWSER_UA).build()
                            val body = fastStreamClient.newCall(req).execute().use {
                                if (it.isSuccessful) it.body?.string() else null
                            } ?: return@runCatching

                            val arr = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray ?: return@runCatching
                            val immediateStreams = mutableListOf<StreamSource>()

                            arr.take(18).forEach { el ->
                                val obj = el.jsonObject
                                val rawName = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Debrid"
                                val cleanName = rawName.replace('\n', ' ').trim()
                                val rawDesc = obj["title"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["description"]?.jsonPrimitive?.contentOrNull
                                    ?: cleanName
                                val cleanTitle = rawDesc.replace('\n', ' ').trim()
                                val direct = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                val hash = obj["infoHash"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
                                val fileIdx = obj["fileIdx"]?.jsonPrimitive?.intOrNull ?: -1

                                if (direct.startsWith("http")) {
                                    val customHeaders = mutableMapOf<String, String>()
                                    obj["behaviorHints"]?.jsonObject?.get("proxyHeaders")?.jsonObject
                                        ?.get("request")?.jsonObject?.forEach { (k, v) ->
                                            v.jsonPrimitive.contentOrNull?.let { customHeaders[k] = it }
                                        }
                                    val combined = "$cleanName $cleanTitle $direct"
                                    val upper = combined.uppercase()
                                    val heavyPenalty = if (isHeavyRemux(upper)) 9 else 0
                                    val isTrDub = isTurkishDubbedText(combined)
                                    val trBonus = if (isTrDub) -5 else 0
                                    val (baseBadge, basePrio) = when {
                                        "TORBOX" in upper || "TB+" in upper || "stremio.torbox.app" in manifestUrl -> "TORBOX ⚡" to 3
                                        "RD+" in upper || "REALDEBRID" in upper -> "RD+ ⚡" to 4
                                        else -> "DEBRID ⚡" to 7
                                    }
                                    val dubSuffix = if (isTrDub) " • 🇹🇷 TR DUBLAJ" else ""
                                    val remuxSuffix = if (heavyPenalty > 0) " • REMUX" else ""
                                    immediateStreams.add(
                                        StreamSource(
                                            title = "$cleanName • $cleanTitle",
                                            url = direct,
                                            badge = "$baseBadge$remuxSuffix$dubSuffix",
                                            priority = (basePrio + heavyPenalty + trBonus).coerceAtLeast(1),
                                            headers = customHeaders,
                                            isTurkishDub = isTrDub
                                        )
                                    )
                                } else if (hash.isNotEmpty() && (tbKey.isNotBlank() || rdKey.isNotBlank())) {
                                    rawHashes.add(RawHashCand(cleanName, cleanTitle, hash, fileIdx))
                                }
                            }

                            if (immediateStreams.isNotEmpty()) {
                                liveCollected.addAll(immediateStreams)
                                emitNow()
                            }
                        }
                    }
                }
            }

            cloudJob.await()
            addonJobs.forEach { it.await() }

            val distinctHashes = synchronized(rawHashes) { rawHashes.distinctBy { "${it.hash}:${it.fileIdx}" }.take(12) }
            if (distinctHashes.isNotEmpty()) {
                val cachedSet = if (tbKey.isNotBlank()) {
                    withTimeoutOrNull(2500L) {
                        runCatching { checkTorBoxCachedHashes(tbKey, distinctHashes.map { it.hash }.distinct()) }.getOrDefault(emptySet())
                    }.orEmpty()
                } else emptySet()

                val extra = mutableListOf<StreamSource>()
                distinctHashes.forEach { cand ->
                    val isTrDub = isTurkishDubbedText("${cand.name} ${cand.desc}")
                    val dubSuffix = if (isTrDub) " • 🇹🇷 TR DUBLAJ" else ""
                    if (tbKey.isNotBlank()) {
                        val isInstant = cand.hash in cachedSet
                        extra.add(
                            StreamSource(
                                title = "${cand.name} • ${cand.desc}",
                                url = "torbox://${cand.hash}:${cand.fileIdx}",
                                badge = (if (isInstant) "TORBOX ⚡" else "TORBOX") + dubSuffix,
                                priority = if (isInstant) 6 else 22,
                                isTurkishDub = isTrDub
                            )
                        )
                    } else if (rdKey.isNotBlank()) {
                        extra.add(
                            StreamSource(
                                title = "${cand.name} • ${cand.desc}",
                                url = "rd://${cand.hash}:${cand.fileIdx}",
                                badge = "RD+$dubSuffix",
                                priority = 10,
                                isTurkishDub = isTrDub
                            )
                        )
                    }
                }
                if (extra.isNotEmpty()) {
                    liveCollected.addAll(extra)
                    emitNow()
                }
            }
        }

        synchronized(liveCollected) { liveCollected.distinctBy { it.url }.sortedBy { it.priority } }
    }

    suspend fun fetchAllStreams(
        vault: NovaVaultConfig,
        type: String,
        imdbId: String,
        itemTitle: String,
        season: Int = 1,
        episode: Int = 1
    ): List<StreamSource> = withContext(Dispatchers.IO) {
        if (imdbId.isBlank()) return@withContext emptyList()
        val queryId = if (type == "series" && !imdbId.contains(":")) "$imdbId:$season:$episode" else imdbId
        val collected = mutableListOf<StreamSource>()

        data class RawCandidate(
            val name: String,
            val desc: String,
            val directUrl: String,
            val infoHash: String,
            val fileIdx: Int,
            val headers: Map<String, String>
        )
        val candidates = mutableListOf<RawCandidate>()

        val effectiveAddons = (vault.addonUrls + vault.nuvioPluginUrls)
            .filterNot { it in vault.disabledAddonUrls }
            .distinct()
            .ifEmpty { listOf("https://torrentio.strem.fun/manifest.json") }

        coroutineScope {
            val personalCloudJob = async {
                if (vault.torBoxApiKey.isNotBlank()) {
                    withTimeoutOrNull(3500L) {
                        runCatching { searchPersonalTorBoxCloud(vault.torBoxApiKey, itemTitle) }.getOrDefault(emptyList())
                    } ?: emptyList()
                } else emptyList()
            }

            val addonJobs = effectiveAddons.map { manifestUrl ->
                async {
                    withTimeoutOrNull(4800L) {
                        runCatching {
                            val cleanManifest = manifestUrl.replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
                            val base = if (cleanManifest.contains("/manifest.json")) cleanManifest.substringBefore("/manifest.json").trimEnd('/') else cleanManifest.trimEnd('/')
                            val queryPart = if (cleanManifest.contains("manifest.json")) cleanManifest.substringAfter("manifest.json", "") else ""
                            val encodedId = URLEncoder.encode(queryId, "UTF-8").replace("%3A", ":")
                            val streamUrl = "$base/stream/$type/$encodedId.json$queryPart"
                            val req = Request.Builder().url(streamUrl).header("User-Agent", BROWSER_UA).build()
                            val body = fastStreamClient.newCall(req).execute().use {
                                if (it.isSuccessful) it.body?.string() else null
                            } ?: return@runCatching emptyList<RawCandidate>()

                        val arr = json.parseToJsonElement(body).jsonObject["streams"]?.jsonArray ?: return@runCatching emptyList()
                        arr.take(20).map { el ->
                            val obj = el.jsonObject
                            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "Nuvio"
                            val title = (obj["title"]?.jsonPrimitive?.contentOrNull
                                ?: obj["description"]?.jsonPrimitive?.contentOrNull ?: name).replace("\n", " • ")
                            val direct = obj["url"]?.jsonPrimitive?.contentOrNull ?: ""
                            val hash = obj["infoHash"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim() ?: ""
                            val fileIdx = obj["fileIdx"]?.jsonPrimitive?.intOrNull ?: -1

                            val customHeaders = mutableMapOf<String, String>()
                            obj["behaviorHints"]?.jsonObject
                                ?.get("proxyHeaders")?.jsonObject
                                ?.get("request")?.jsonObject
                                ?.forEach { (k, v) ->
                                    v.jsonPrimitive.contentOrNull?.let { customHeaders[k] = it }
                                }

                            RawCandidate(name, title, direct, hash, fileIdx, customHeaders)
                        }
                        }.getOrDefault(emptyList())
                    } ?: emptyList()
                }
            }
            collected.addAll(personalCloudJob.await())
            addonJobs.forEach { collectedCandidates -> candidates.addAll(collectedCandidates.await()) }
        }

        fun isHeavyRemux(text: String): Boolean {
            val u = text.uppercase()
            return "REMUX" in u || "BDMV" in u || "TRUEHD" in u || "DTS-HD" in u || "70 GB" in u || "80 GB" in u
        }

        fun isTurkishDubbedText(text: String): Boolean {
            val u = text.uppercase()
            val hasDubTag = "DUBLAJ" in u || "TR DUB" in u || "TR-DUB" in u ||
                "DUAL TR" in u || "TR DUAL" in u || "TR-EN" in u || "EN-TR" in u ||
                "TURKISH AUDIO" in u || "TURKCE SES" in u || "TÜRKÇE SES" in u ||
                Regex("\\bDUAL\\b.*\\b(TR|TUR|TURKISH)\\b").containsMatchIn(u)
            val subOnly = "ALTYAZI" in u || "SUB ONLY" in u || "TR SUB" in u || "MULTI-SUB" in u || "MULTISUB" in u
            return hasDubTag && !subOnly
        }

        candidates.filter { it.directUrl.isNotEmpty() }.forEach { c ->
            val combinedText = "${c.name} ${c.desc} ${c.directUrl}"
            val upper = combinedText.uppercase()
            val heavyPenalty = if (isHeavyRemux(upper)) 9 else 0
            val isTrDub = isTurkishDubbedText(combinedText)
            val trBonus = if (isTrDub) -5 else if ("TR" in upper || "TURK" in upper || "TÜRK" in upper) -2 else 0
            val (baseBadge, basePrio) = when {
                "TORBOX" in upper || "TB+" in upper -> "TORBOX ⚡" to 6
                "RD+" in upper || "REALDEBRID" in upper || "REAL-DEBRID" in upper -> "RD+ ⚡" to 7
                "DEBRID" in upper || "⚡" in upper -> "NUVIO ⚡" to 8
                else -> "NUVIO" to 25
            }
            val remuxSuffix = if (heavyPenalty > 0) " • REMUX" else ""
            val dubSuffix = if (isTrDub) " • 🇹🇷 TR DUBLAJ" else ""
            val finalBadge = "$baseBadge$remuxSuffix$dubSuffix"
            collected.add(
                StreamSource(
                    title = "${c.name.replace("\n", " ")} • ${c.desc}",
                    url = c.directUrl,
                    badge = finalBadge,
                    priority = (basePrio + heavyPenalty + trBonus).coerceAtLeast(1),
                    headers = c.headers,
                    isTurkishDub = isTrDub
                )
            )
        }

        val hashCandidates = candidates.filter { it.infoHash.isNotEmpty() }.distinctBy { "${it.infoHash}:${it.fileIdx}" }.take(12)
        val hashes = hashCandidates.map { it.infoHash }.distinct()
        val torboxCachedSet = if (vault.torBoxApiKey.isNotBlank() && hashes.isNotEmpty()) {
            withTimeoutOrNull(3500L) {
                runCatching { checkTorBoxCachedHashes(vault.torBoxApiKey, hashes) }.getOrDefault(emptySet())
            } ?: emptySet()
        } else emptySet()

        val torboxPriority = if (vault.debridPriority == "TORBOX_FIRST") 10 else 18
        val rdPriority = if (vault.debridPriority == "RD_FIRST") 10 else 18

        hashCandidates.forEach { cand ->
            val remuxPenalty = if (isHeavyRemux(cand.desc)) 9 else 0
            val isTrDub = isTurkishDubbedText("${cand.name} ${cand.desc}")
            val dubBonus = if (isTrDub) -5 else 0
            val dubSuffix = if (isTrDub) " • 🇹🇷 TR DUBLAJ" else ""
            if (vault.torBoxApiKey.isNotBlank()) {
                val isInstant = cand.infoHash in torboxCachedSet
                val label = if (isInstant) "TORBOX ⚡" else "TORBOX"
                val remuxPart = if (remuxPenalty > 0) " • REMUX" else ""
                val finalBadge = "$label$remuxPart$dubSuffix"
                collected.add(
                    StreamSource(
                        title = "[$finalBadge] ${cand.desc}",
                        url = "torbox://${cand.infoHash}:${cand.fileIdx}",
                        infoHash = cand.infoHash,
                        fileIdx = cand.fileIdx,
                        badge = finalBadge,
                        priority = ((if (isInstant) torboxPriority else torboxPriority + 12) + remuxPenalty + dubBonus).coerceAtLeast(2),
                        isTurkishDub = isTrDub
                    )
                )
            }
            if (vault.realDebridToken.isNotBlank()) {
                val remuxPart = if (remuxPenalty > 0) " • REMUX" else ""
                val finalBadge = "RD+ ⚡$remuxPart$dubSuffix"
                collected.add(
                    StreamSource(
                        title = "[$finalBadge] ${cand.desc}",
                        url = "rd://${cand.infoHash}:${cand.fileIdx}",
                        infoHash = cand.infoHash,
                        fileIdx = cand.fileIdx,
                        badge = finalBadge,
                        priority = (rdPriority + remuxPenalty + dubBonus).coerceAtLeast(2),
                        isTurkishDub = isTrDub
                    )
                )
            }
        }

        collected.sortedBy { it.priority }
    }

    suspend fun resolveStreamUrlOnDemand(source: StreamSource, vault: NovaVaultConfig): Pair<String?, String?> =
        withContext(Dispatchers.IO) {
            when {
                source.url.startsWith("torbox-cloud://") -> {
                    val parts = source.url.removePrefix("torbox-cloud://").split(":")
                    val tId = parts.getOrNull(0)?.toIntOrNull() ?: return@withContext null to "Geçersiz TorBox ID"
                    val fId = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    val dl = requestTorBoxDownloadLink(vault.torBoxApiKey.trim(), tId, fId)
                    if (dl != null) dl to null else null to "TorBox indirme bağlantısı alınamadı."
                }
                source.url.startsWith("torbox://") -> {
                    val payload = source.url.removePrefix("torbox://")
                    val hash = payload.substringBefore(":")
                    val fileIdx = payload.substringAfter(":", "-1").toIntOrNull() ?: -1
                    resolveWithTorBox(hash, fileIdx, vault.torBoxApiKey.trim())
                }
                source.url.startsWith("rd://") -> {
                    val payload = source.url.removePrefix("rd://")
                    val hash = payload.substringBefore(":")
                    val fileIdx = payload.substringAfter(":", "-1").toIntOrNull() ?: -1
                    resolveWithRealDebrid(hash, fileIdx, vault.realDebridToken.trim())
                }
                source.url.contains("real-debrid.com/d/", ignoreCase = true) && vault.realDebridToken.isNotBlank() -> {
                    val dl = unrestrictRealDebridLink(source.url, vault.realDebridToken.trim())
                    if (dl != null) dl to null else source.url to null
                }
                else -> source.url to null
            }
        }

    private fun checkTorBoxCachedHashes(apiKey: String, hashes: List<String>): Set<String> {
        return runCatching {
            val joined = hashes.take(25).joinToString(",")
            val url = "https://api.torbox.app/v1/api/torrents/checkcached?hash=$joined&format=list"
            val req = Request.Builder().url(url).header("Authorization", "Bearer ${apiKey.trim()}").build()
            val body = client.newCall(req).execute().use { it.body?.string() } ?: return emptySet()
            val root = json.parseToJsonElement(body).jsonObject["data"] ?: return emptySet()
            when (root) {
                is JsonArray -> root.mapNotNull { it.jsonObject["hash"]?.jsonPrimitive?.contentOrNull?.lowercase() }.toSet()
                is JsonObject -> root.keys.map { it.lowercase() }.toSet()
                else -> emptySet()
            }
        }.getOrDefault(emptySet())
    }

    private fun searchPersonalTorBoxCloud(apiKey: String, queryTitle: String): List<StreamSource> {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.torbox.app/v1/api/torrents/mylist?bypass_cache=true")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .build()
            val body = client.newCall(req).execute().use { it.body?.string() } ?: return emptyList()
            val data = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return emptyList()
            val cleanQuery = queryTitle.take(6).lowercase()
            val matches = mutableListOf<StreamSource>()
            for (el in data) {
                val obj = el.jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
                if (!name.lowercase().contains(cleanQuery)) continue
                val torrentId = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
                val files = obj["files"]?.jsonArray ?: continue
                val videoFiles = files.map { it.jsonObject }.filter { f ->
                    val fname = (f["name"]?.jsonPrimitive?.contentOrNull ?: f["short_name"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
                    VIDEO_EXTS.any { fname.endsWith(it) } && "sample" !in fname
                }.ifEmpty { files.map { it.jsonObject } }

                val biggestFile = videoFiles.maxByOrNull { it["size"]?.jsonPrimitive?.longOrNull ?: 0L } ?: continue
                val fileId = biggestFile["id"]?.jsonPrimitive?.intOrNull ?: 0
                matches.add(StreamSource("[TorBox Bulutum] $name", "torbox-cloud://$torrentId:$fileId", badge = "TORBOX ⚡", priority = 4))
            }
            matches
        }.getOrDefault(emptyList())
    }

    private suspend fun resolveWithTorBox(infoHash: String, fileIdx: Int, apiKey: String): Pair<String?, String?> {
        if (apiKey.isBlank()) return null to "TorBox API anahtarı boş."
        return runCatching {
            val magnet = "magnet:?xt=urn:btih:$infoHash"
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("magnet", magnet)
                .addFormDataPart("allow_zip", "false")
                .build()

            val createReq = Request.Builder()
                .url("https://api.torbox.app/v1/api/torrents/createtorrent")
                .header("Authorization", "Bearer $apiKey")
                .post(multipart)
                .build()

            val createBody = client.newCall(createReq).execute().use { it.body?.string() }
                ?: return null to "TorBox sunucusuna ulaşılamadı."
            val createRoot = json.parseToJsonElement(createBody).jsonObject
            val dataObj = createRoot["data"]?.jsonObject
            val torrentId = dataObj?.get("torrent_id")?.jsonPrimitive?.intOrNull
                ?: dataObj?.get("id")?.jsonPrimitive?.intOrNull
                ?: findTorBoxIdByHash(apiKey, infoHash)
                ?: return null to (createRoot["detail"]?.jsonPrimitive?.contentOrNull ?: "TorBox torrent oluşturulamadı.")

            var chosenFileId: Int? = null
            repeat(5) { attempt ->
                if (attempt > 0) delay(550)
                val listReq = Request.Builder()
                    .url("https://api.torbox.app/v1/api/torrents/mylist?id=$torrentId&bypass_cache=true")
                    .header("Authorization", "Bearer $apiKey")
                    .build()
                val listBody = client.newCall(listReq).execute().use { it.body?.string() }
                if (!listBody.isNullOrBlank()) {
                    val rootData = json.parseToJsonElement(listBody).jsonObject["data"]
                    val torrentObj = when (rootData) {
                        is JsonArray -> rootData.firstOrNull()?.jsonObject
                        is JsonObject -> rootData
                        else -> null
                    }
                    val files = torrentObj?.get("files")?.jsonArray?.map { it.jsonObject }.orEmpty()
                    if (files.isNotEmpty()) {
                        val videoFiles = files.filter { f ->
                            val fname = (f["name"]?.jsonPrimitive?.contentOrNull ?: f["short_name"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
                            VIDEO_EXTS.any { fname.endsWith(it) } && "sample" !in fname
                        }.ifEmpty { files }

                        val target = if (fileIdx >= 0 && fileIdx < files.size) {
                            files[fileIdx].takeIf { cand -> cand in videoFiles }
                                ?: videoFiles.maxByOrNull { it["size"]?.jsonPrimitive?.longOrNull ?: 0L }
                        } else {
                            videoFiles.maxByOrNull { it["size"]?.jsonPrimitive?.longOrNull ?: 0L }
                        }
                        chosenFileId = target?.get("id")?.jsonPrimitive?.intOrNull
                        if (chosenFileId != null) return@repeat
                    }
                }
            }

            val finalFileId = chosenFileId ?: return null to "Bu kaynak TorBox önbelleğinde hazır değil, lütfen ⚡ işaretli başka bir kaynak seçin."
            val dl = requestTorBoxDownloadLink(apiKey, torrentId, finalFileId)
            if (dl != null) dl to null else null to "TorBox akış linki oluşturulamadı."
        }.getOrElse { e ->
            null to "TorBox hatası: ${e.localizedMessage}"
        }
    }

    private fun findTorBoxIdByHash(apiKey: String, infoHash: String): Int? {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.torbox.app/v1/api/torrents/mylist?bypass_cache=true")
                .header("Authorization", "Bearer $apiKey")
                .build()
            val body = client.newCall(req).execute().use { it.body?.string() } ?: return null
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return null
            arr.firstOrNull {
                it.jsonObject["hash"]?.jsonPrimitive?.contentOrNull?.equals(infoHash, ignoreCase = true) == true
            }?.jsonObject?.get("id")?.jsonPrimitive?.intOrNull
        }.getOrNull()
    }

    private fun requestTorBoxDownloadLink(apiKey: String, torrentId: Int, fileId: Int): String? {
        val dlReq = Request.Builder()
            .url("https://api.torbox.app/v1/api/torrents/requestdl?token=$apiKey&torrent_id=$torrentId&file_id=$fileId&zip_link=false")
            .header("Authorization", "Bearer $apiKey")
            .build()
        val dlBody = client.newCall(dlReq).execute().use { it.body?.string() } ?: return null
        val root = json.parseToJsonElement(dlBody).jsonObject
        if (root["success"]?.jsonPrimitive?.booleanOrNull == false) return null
        return root["data"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
    }

    private suspend fun resolveWithRealDebrid(infoHash: String, fileIdx: Int, token: String): Pair<String?, String?> {
        if (token.isBlank()) return null to "Real-Debrid API anahtarı boş."
        return runCatching {
            val magnet = "magnet:?xt=urn:btih:$infoHash"
            val addReq = Request.Builder()
                .url("https://api.real-debrid.com/rest/1.0/torrents/addMagnet")
                .header("Authorization", "Bearer $token")
                .post(FormBody.Builder().add("magnet", magnet).build())
                .build()

            val addBody = client.newCall(addReq).execute().use { it.body?.string() }
                ?: return null to "Real-Debrid sunucusuna ulaşılamadı."
            val addJson = json.parseToJsonElement(addBody).jsonObject
            val torrentId = addJson["id"]?.jsonPrimitive?.contentOrNull
                ?: return null to (addJson["error"]?.jsonPrimitive?.contentOrNull ?: "Real-Debrid magnet eklenemedi.")

            val initialInfoBody = client.newCall(
                Request.Builder()
                    .url("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId")
                    .header("Authorization", "Bearer $token")
                    .build()
            ).execute().use { it.body?.string() }.orEmpty()

            var targetSelectedPos = 0
            val filesSelectionParam = if (initialInfoBody.isNotBlank()) {
                val filesArr = json.parseToJsonElement(initialInfoBody).jsonObject["files"]?.jsonArray?.map { it.jsonObject }.orEmpty()
                val videoFiles = filesArr.filter { f ->
                    val path = (f["path"]?.jsonPrimitive?.contentOrNull ?: "").lowercase()
                    VIDEO_EXTS.any { path.endsWith(it) } && "sample" !in path
                }.ifEmpty { filesArr }

                if (videoFiles.isEmpty()) {
                    "all"
                } else {
                    val desiredRdId = if (fileIdx >= 0) fileIdx + 1 else -1
                    val matched = videoFiles.firstOrNull { it["id"]?.jsonPrimitive?.intOrNull == desiredRdId }
                        ?: videoFiles.maxByOrNull { it["bytes"]?.jsonPrimitive?.longOrNull ?: 0L }
                    val chosenId = matched?.get("id")?.jsonPrimitive?.intOrNull
                    if (chosenId != null) {
                        targetSelectedPos = 0
                        chosenId.toString()
                    } else "all"
                }
            } else "all"

            client.newCall(
                Request.Builder()
                    .url("https://api.real-debrid.com/rest/1.0/torrents/selectFiles/$torrentId")
                    .header("Authorization", "Bearer $token")
                    .post(FormBody.Builder().add("files", filesSelectionParam).build())
                    .build()
            ).execute().close()

            var restrictedLink: String? = null
            var rdStatus = ""
            repeat(6) { attempt ->
                if (attempt > 0) delay(450)
                val infoBody = client.newCall(
                    Request.Builder()
                        .url("https://api.real-debrid.com/rest/1.0/torrents/info/$torrentId")
                        .header("Authorization", "Bearer $token")
                        .build()
                ).execute().use { it.body?.string() }.orEmpty()

                if (infoBody.isNotBlank()) {
                    val infoObj = json.parseToJsonElement(infoBody).jsonObject
                    rdStatus = infoObj["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val links = infoObj["links"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    if (links.isNotEmpty()) {
                        restrictedLink = links.getOrNull(targetSelectedPos) ?: links.first()
                        return@repeat
                    }
                }
            }

            val linkToUnrestrict = restrictedLink
                ?: return null to "Bu kaynak Real-Debrid önbelleğinde hazır değil (Durum: $rdStatus). Lütfen listeden başka bir kaynak seçin."

            val directDownload = unrestrictRealDebridLink(linkToUnrestrict, token)
            if (directDownload != null) directDownload to null else null to "Real-Debrid unrestrict işlemi başarısız oldu."
        }.getOrElse { e ->
            null to "Real-Debrid hatası: ${e.localizedMessage}"
        }
    }

    private fun unrestrictRealDebridLink(link: String, token: String): String? {
        val unBody = client.newCall(
            Request.Builder()
                .url("https://api.real-debrid.com/rest/1.0/unrestrict/link")
                .header("Authorization", "Bearer $token")
                .post(FormBody.Builder().add("link", link).build())
                .build()
        ).execute().use { it.body?.string() } ?: return null
        return json.parseToJsonElement(unBody).jsonObject["download"]?.jsonPrimitive?.contentOrNull
    }
}
