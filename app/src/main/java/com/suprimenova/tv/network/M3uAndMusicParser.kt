package com.suprimenova.tv.network

import com.suprimenova.tv.model.M3uEntry
import com.suprimenova.tv.model.MusicTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class M3uAndMusicParser {
    private val client = OkHttpClient()

    suspend fun parseM3uUrl(url: String): List<M3uEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val content = client.newCall(Request.Builder().url(url).build()).execute().body?.string()
                ?: return@withContext emptyList()
            parseRawM3u(content)
        }.getOrDefault(emptyList())
    }

    fun parseRawM3u(raw: String): List<M3uEntry> {
        val entries = mutableListOf<M3uEntry>()
        var currentName = "Kanal"
        var currentGroup = "Genel"
        var currentLogo = ""

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXTINF:", ignoreCase = true)) {
                currentName = trimmed.substringAfterLast(",", "Medya").trim()
                currentGroup = Regex("group-title=\"([^\"]*)\"")
                    .find(trimmed)?.groupValues?.getOrNull(1) ?: "Genel"
                currentLogo = Regex("tvg-logo=\"([^\"]*)\"")
                    .find(trimmed)?.groupValues?.getOrNull(1) ?: ""
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val lower = trimmed.lowercase()
                val gLower = currentGroup.lowercase()
                val category = when {
                    lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".aac") ||
                        "radyo" in gLower || "radio" in gLower || "music" in gLower || "müzik" in gLower -> "MUSIC"
                    lower.endsWith(".mkv") || lower.endsWith(".mp4") || "film" in gLower || "vod" in gLower -> "VOD"
                    else -> "LIVE"
                }
                entries.add(M3uEntry(currentName, currentGroup, currentLogo, trimmed, category))
            }
        }
        return entries
    }

    suspend fun fetchOnlineMusicPlaylist(url: String): List<MusicTrack> = withContext(Dispatchers.IO) {
        parseM3uUrl(url).mapIndexed { idx, item ->
            MusicTrack(
                id = "pl_${idx}_${item.name.hashCode()}",
                title = item.name,
                artist = item.group.ifEmpty { "SuprimeNova Liste" },
                coverUrl = item.logo,
                streamUrl = item.url,
                sourceType = "PLAYLIST"
            )
        }
    }
}
