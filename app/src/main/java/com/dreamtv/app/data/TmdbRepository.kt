package com.dreamtv.app.data

import com.dreamtv.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class MediaItem(
    val id: Int,
    val title: String,
    val originalTitle: String,
    val overview: String,
    val posterUrl: String,
    val backdropUrl: String,
    val year: String,
    val rating: Double,
    val isTv: Boolean
)

data class EpisodeItem(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val name: String,
    val overview: String,
    val stillUrl: String
)

class TmdbRepository {
    private val client = OkHttpClient()
    private val apiKey = BuildConfig.TMDB_API_KEY
    private val baseUrl = "https://api.themoviedb.org/3"

    suspend fun getTrending(): List<MediaItem> = fetchList("$baseUrl/trending/all/week?api_key=$apiKey&language=tr-TR")
    suspend fun getPopularMovies(): List<MediaItem> = fetchList("$baseUrl/movie/popular?api_key=$apiKey&language=tr-TR", forceTv = false)
    suspend fun getTopRatedMovies(): List<MediaItem> = fetchList("$baseUrl/movie/top_rated?api_key=$apiKey&language=tr-TR", forceTv = false)
    suspend fun getPopularSeries(): List<MediaItem> = fetchList("$baseUrl/tv/popular?api_key=$apiKey&language=tr-TR", forceTv = true)

    suspend fun search(query: String): List<MediaItem> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        return fetchList("$baseUrl/search/multi?api_key=$apiKey&language=tr-TR&query=$encoded")
    }

    suspend fun getSeasonCount(tvId: Int): Int = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("$baseUrl/tv/$tvId?api_key=$apiKey&language=tr-TR").build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext 1
            JSONObject(body).optInt("number_of_seasons", 1).coerceAtLeast(1)
        } catch (e: Exception) {
            1
        }
    }

    suspend fun getEpisodes(tvId: Int, seasonNumber: Int): List<EpisodeItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<EpisodeItem>()
        try {
            val req = Request.Builder()
                .url("$baseUrl/tv/$tvId/season/$seasonNumber?api_key=$apiKey&language=tr-TR")
                .build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            val episodes = JSONObject(body).optJSONArray("episodes") ?: return@withContext emptyList()
            for (i in 0 until episodes.length()) {
                val obj = episodes.getJSONObject(i)
                val still = obj.optString("still_path", "")
                list.add(
                    EpisodeItem(
                        seasonNumber = seasonNumber,
                        episodeNumber = obj.optInt("episode_number", i + 1),
                        name = obj.optString("name", "${i + 1}. Bolum"),
                        overview = obj.optString("overview", ""),
                        stillUrl = if (still.isNotEmpty()) "https://image.tmdb.org/t/p/w500$still" else ""
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        list
    }

    private suspend fun fetchList(url: String, forceTv: Boolean? = null): List<MediaItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<MediaItem>()
        try {
            val req = Request.Builder().url(url).build()
            val body = client.newCall(req).execute().body?.string() ?: return@withContext emptyList()
            val results = JSONObject(body).optJSONArray("results") ?: return@withContext emptyList()
            for (i in 0 until results.length()) {
                val obj = results.getJSONObject(i)
                val mediaType = obj.optString("media_type", "")
                if (mediaType == "person") continue
                val isTv = forceTv ?: (mediaType == "tv")
                val title = if (isTv) obj.optString("name") else obj.optString("title")
                val origTitle = if (isTv) obj.optString("original_name") else obj.optString("original_title")
                val date = if (isTv) obj.optString("first_air_date") else obj.optString("release_date")
                val poster = obj.optString("poster_path", "")
                val backdrop = obj.optString("backdrop_path", "")
                if (title.isNotEmpty() && poster.isNotEmpty()) {
                    list.add(
                        MediaItem(
                            id = obj.getInt("id"),
                            title = title,
                            originalTitle = origTitle,
                            overview = obj.optString("overview", "Aciklama bulunamadi."),
                            posterUrl = "https://image.tmdb.org/t/p/w500$poster",
                            backdropUrl = if (backdrop.isNotEmpty()) "https://image.tmdb.org/t/p/w1280$backdrop" else "https://image.tmdb.org/t/p/w500$poster",
                            year = date.take(4),
                            rating = obj.optDouble("vote_average", 0.0),
                            isTv = isTv
                        )
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        list
    }
}
