package com.suprimenova.tv.network

import com.suprimenova.tv.BuildConfig
import com.suprimenova.tv.model.CatalogItem
import com.suprimenova.tv.model.CatalogRowSection
import com.suprimenova.tv.model.NovaVaultConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class TmdbPlatformCatalogEngine {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private fun resolveApiKey(vault: NovaVaultConfig): String = vault.tmdbApiKey.ifBlank { BuildConfig.DEFAULT_TMDB_KEY }

    suspend fun fetchBuiltInPlatformSections(
        vault: NovaVaultConfig,
        localVideoTitles: List<String>
    ): List<CatalogRowSection> = coroutineScope {
        val key = resolveApiKey(vault)
        val specs = listOf(
            SectionSpec("dtv_trending", "🔥 Bu Hafta Trend Filmler", "DreamTv", "TUMU", "movie",
                "https://api.themoviedb.org/3/trending/movie/week?api_key=$key&language=tr-TR", "Trend"),
            SectionSpec("dtv_netflix_m", "Netflix Popüler Filmler", "DreamTv Platform", "NETFLIX", "movie",
                "https://api.themoviedb.org/3/discover/movie?api_key=$key&language=tr-TR&watch_region=TR&with_watch_providers=8&sort_by=popularity.desc", "Netflix"),
            SectionSpec("dtv_netflix_s", "Netflix Popüler Diziler", "DreamTv Platform", "NETFLIX", "series",
                "https://api.themoviedb.org/3/discover/tv?api_key=$key&language=tr-TR&with_networks=213&sort_by=popularity.desc", "Netflix"),
            SectionSpec("dtv_disney_m", "Disney+ Filmler", "DreamTv Platform", "DISNEY", "movie",
                "https://api.themoviedb.org/3/discover/movie?api_key=$key&language=tr-TR&watch_region=TR&with_watch_providers=337&sort_by=popularity.desc", "Disney+"),
            SectionSpec("dtv_disney_s", "Disney+ Orijinal Diziler", "DreamTv Platform", "DISNEY", "series",
                "https://api.themoviedb.org/3/discover/tv?api_key=$key&language=tr-TR&with_networks=2739&sort_by=popularity.desc", "Disney+"),
            SectionSpec("dtv_prime_m", "Prime Video Filmler", "DreamTv Platform", "PRIME", "movie",
                "https://api.themoviedb.org/3/discover/movie?api_key=$key&language=tr-TR&watch_region=TR&with_watch_providers=119&sort_by=popularity.desc", "Prime"),
            SectionSpec("dtv_prime_s", "Prime Video Diziler", "DreamTv Platform", "PRIME", "series",
                "https://api.themoviedb.org/3/discover/tv?api_key=$key&language=tr-TR&with_networks=1024&sort_by=popularity.desc", "Prime"),
            SectionSpec("dtv_apple_s", " Apple TV+ Orijinal Diziler", "DreamTv Platform", "APPLE_TV", "series",
                "https://api.themoviedb.org/3/discover/tv?api_key=$key&language=tr-TR&with_networks=2552&sort_by=popularity.desc", "Apple TV+"),
            SectionSpec("dtv_max_s", "Max (HBO) Diziler", "DreamTv Platform", "MAX", "series",
                "https://api.themoviedb.org/3/discover/tv?api_key=$key&language=tr-TR&with_networks=49|3186&sort_by=popularity.desc", "Max")
        )

        specs.map { spec ->
            async(Dispatchers.IO) {
                val items = fetchItems(spec.url, spec.mediaType, spec.badge, localVideoTitles)
                if (items.isNotEmpty()) CatalogRowSection(spec.id, spec.title, spec.addonName, spec.platformTag, spec.mediaType, items) else null
            }
        }.awaitAll().filterNotNull()
    }

    suspend fun searchTmdb(query: String, vault: NovaVaultConfig, localVideoTitles: List<String>): List<CatalogItem> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val key = resolveApiKey(vault)
        val enc = URLEncoder.encode(query.trim(), "UTF-8")
        fetchItems("https://api.themoviedb.org/3/search/multi?api_key=$key&language=tr-TR&query=$enc", "auto", "DreamTv", localVideoTitles)
    }


    suspend fun fetchOriginalTitleAndImdb(rawId: String, mediaType: String, vault: NovaVaultConfig): Pair<String, String> = withContext(Dispatchers.IO) {
        if (!rawId.startsWith("tmdb:")) return@withContext ("" to "")
        val numId = rawId.removePrefix("tmdb:").trim()
        val key = resolveApiKey(vault)
        val endpoint = if (mediaType == "series") "tv" else "movie"
        runCatching {
            val req = Request.Builder()
                .url("https://api.themoviedb.org/3/$endpoint/$numId?api_key=$key&append_to_response=external_ids")
                .build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext ("" to "")
            val obj = json.parseToJsonElement(body).jsonObject
            val origTitle = (if (mediaType == "series") obj["original_name"] else obj["original_title"])?.jsonPrimitive?.contentOrNull.orEmpty()
            val imdb = obj["external_ids"]?.jsonObject?.get("imdb_id")?.jsonPrimitive?.contentOrNull.orEmpty()
            origTitle to imdb
        }.getOrDefault("" to "")
    }

    suspend fun resolveImdbFromTmdbId(rawId: String, mediaType: String, vault: NovaVaultConfig): String = withContext(Dispatchers.IO) {
        if (!rawId.startsWith("tmdb:")) return@withContext ""
        val numId = rawId.removePrefix("tmdb:").trim()
        val key = resolveApiKey(vault)
        val endpoint = if (mediaType == "series") "tv" else "movie"
        runCatching {
            val req = Request.Builder().url("https://api.themoviedb.org/3/$endpoint/$numId/external_ids?api_key=$key").build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext ""
            json.parseToJsonElement(body).jsonObject["imdb_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("")
    }

    private fun fetchItems(url: String, defaultType: String, badge: String, localVideoTitles: List<String>): List<CatalogItem> {
        return runCatching {
            val req = Request.Builder().url(url).build()
            val body = client.newCall(req).execute().body?.string() ?: return emptyList()
            val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
            results.mapNotNull { el ->
                val obj = el.jsonObject
                val mTypeRaw = obj["media_type"]?.jsonPrimitive?.contentOrNull ?: ""
                if (mTypeRaw == "person") return@mapNotNull null
                val isSeries = when (defaultType) {
                    "series" -> true
                    "movie" -> false
                    else -> mTypeRaw == "tv"
                }
                val tmdbId = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val title = (if (isSeries) obj["name"] else obj["title"])?.jsonPrimitive?.contentOrNull.orEmpty()
                val posterPath = obj["poster_path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (title.isBlank() || posterPath.isBlank()) return@mapNotNull null
                val backdropPath = obj["backdrop_path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val date = (if (isSeries) obj["first_air_date"] else obj["release_date"])?.jsonPrimitive?.contentOrNull.orEmpty()
                val vote = obj["vote_average"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                val desc = obj["overview"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cleanKey = title.take(6)
                val inNas = cleanKey.length >= 4 && localVideoTitles.any { it.contains(cleanKey, ignoreCase = true) }

                CatalogItem(
                    id = "tmdb:$tmdbId",
                    imdbId = "",
                    title = title,
                    type = if (isSeries) "series" else "movie",
                    poster = "https://image.tmdb.org/t/p/w500$posterPath",
                    backdrop = if (backdropPath.isNotEmpty()) "https://image.tmdb.org/t/p/w1280$backdropPath" else "https://image.tmdb.org/t/p/w500$posterPath",
                    description = desc.ifBlank { "Türkçe özet mevcut değil." },
                    year = date.take(4),
                    rating = if (vote > 0) String.format("%.1f", vote) else "",
                    platformBadge = badge,
                    inLocalArchive = inNas
                )
            }
        }.getOrDefault(emptyList())
    }

    private data class SectionSpec(
        val id: String, val title: String, val addonName: String,
        val platformTag: String, val mediaType: String, val url: String, val badge: String
    )
}
