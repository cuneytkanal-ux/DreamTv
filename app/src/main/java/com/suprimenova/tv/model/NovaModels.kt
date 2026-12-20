package com.suprimenova.tv.model

import kotlinx.serialization.Serializable

@Serializable
data class CatalogItem(
    val id: String,
    val imdbId: String = "",
    val title: String,
    val type: String = "movie",
    val poster: String = "",
    val backdrop: String = "",
    val description: String = "",
    val year: String = "",
    val rating: String = "",
    val platformBadge: String = "",
    val inLocalArchive: Boolean = false
)

@Serializable
data class CatalogRowSection(
    val id: String,
    val title: String,
    val addonName: String,
    val platformTag: String = "GENEL",
    val mediaType: String = "movie",
    val items: List<CatalogItem> = emptyList()
)

@Serializable
data class InstalledAddonMeta(
    val manifestUrl: String,
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val description: String = "",
    val logo: String = "",
    val catalogCount: Int = 0,
    val catalogNames: List<String> = emptyList(),
    val hasStreams: Boolean = false,
    val hasSubtitles: Boolean = false,
    val isPlugin: Boolean = false,
    val enabled: Boolean = true
)

@Serializable
data class DiscoveredNasDevice(
    val host: String,
    val displayName: String,
    val deviceType: String = "NAS / Ağ Sunucusu"
)

@Serializable
data class NasFolderNode(
    val name: String,
    val isDirectory: Boolean,
    val relativePath: String,
    val streamUrl: String = "",
    val sizeLabel: String = "",
    val mediaKind: String = "VIDEO"
)

@Serializable
data class StreamSource(
    val title: String,
    val url: String = "",
    val infoHash: String = "",
    val fileIdx: Int = -1,
    val badge: String = "WEB",
    val priority: Int = 50,
    val headers: Map<String, String> = emptyMap(),
    val isTurkishDub: Boolean = false
)

@Serializable
data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String
)

@Serializable
data class SubtitleTrackInfo(
    val id: String,
    val label: String,
    val language: String,
    val downloadUrl: String,
    val source: String
)

@Serializable
data class M3uEntry(
    val name: String,
    val group: String,
    val logo: String,
    val url: String,
    val categoryType: String
)

@Serializable
data class MusicTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val coverUrl: String = "",
    val streamUrl: String,
    val sourceType: String = "LAN"
)

@Serializable
data class SmbShareConfig(
    val name: String,
    val host: String,
    val shareName: String,
    val username: String = "",
    val password: String = "",
    val folderPath: String = ""
)

@Serializable
data class NovaVaultConfig(
    val debridPriority: String = "TORBOX_FIRST",
    val torBoxApiKey: String = "",
    val realDebridToken: String = "",
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-2.5-flash",
    val tmdbApiKey: String = "",
    val subDlApiKey: String = "",
    val autoAiTranslateSubs: Boolean = true,
    val enableAiLiveDubbing: Boolean = false,
    val autoTrDubFallback: Boolean = true,
    val preferredDubVoice: String = "AUTO",
    val githubUpdateRepo: String = "",
    val githubUpdateToken: String = "",
    val nuvioBackendUrl: String = "https://api.nuvio.tv",
    val nuvioEmail: String = "",
    val nuvioAccessToken: String = "",
    val nuvioSyncStatus: String = "",
    val favoriteChannelUrls: List<String> = emptyList(),
    val addonUrls: List<String> = listOf(
        "https://7a82163c306e-stremio-streaming-catalog-addon.baby-beamup.club/manifest.json",
        "https://v3-cinemeta.strem.io/manifest.json",
        "https://torrentio.strem.fun/manifest.json",
        "https://opensubtitles-v3.strem.io/manifest.json"
    ),
    val nuvioPluginUrls: List<String> = emptyList(),
    val disabledAddonUrls: List<String> = emptyList(),
    val m3uUrls: List<String> = emptyList(),
    val musicPlaylistUrls: List<String> = emptyList(),
    val smbShares: List<SmbShareConfig> = emptyList()
)
