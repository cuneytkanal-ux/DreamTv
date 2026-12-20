package com.suprimenova.tv.data

import android.content.Context
import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.model.SmbShareConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class VaultStore(context: Context) {
    private val prefs = context.getSharedPreferences("suprimenova_vault_v3", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val _config = MutableStateFlow(ensureDefaultPlatformCatalog(load()))
    val config: StateFlow<NovaVaultConfig> = _config

    private fun load(): NovaVaultConfig {
        val raw = prefs.getString("vault_json", null) ?: return NovaVaultConfig()
        return runCatching { json.decodeFromString<NovaVaultConfig>(raw) }.getOrDefault(NovaVaultConfig())
    }

    private fun ensureDefaultPlatformCatalog(cfg: NovaVaultConfig): NovaVaultConfig {
        val streamingCatalog = "https://7a82163c306e-stremio-streaming-catalog-addon.baby-beamup.club/manifest.json"
        return if (cfg.addonUrls.none { it.contains("streaming-catalog") || it.contains("cyberflix") }) {
            cfg.copy(addonUrls = listOf(streamingCatalog) + cfg.addonUrls)
        } else cfg
    }

    fun update(block: (NovaVaultConfig) -> NovaVaultConfig) {
        val next = block(_config.value)
        prefs.edit().putString("vault_json", json.encodeToString(next)).apply()
        _config.value = next
    }

    fun addAddon(url: String) = update {
        val clean = url.trim().replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
        if (clean.isEmpty() || clean in it.addonUrls) it else it.copy(addonUrls = it.addonUrls + clean)
    }

    fun removeAddon(url: String) = update {
        it.copy(
            addonUrls = it.addonUrls.filterNot { u -> u == url },
            nuvioPluginUrls = it.nuvioPluginUrls.filterNot { u -> u == url },
            disabledAddonUrls = it.disabledAddonUrls.filterNot { u -> u == url }
        )
    }

    fun toggleAddonEnabled(url: String) = update {
        val nextDisabled = if (url in it.disabledAddonUrls) it.disabledAddonUrls - url else it.disabledAddonUrls + url
        it.copy(disabledAddonUrls = nextDisabled)
    }

    fun moveAddonToTop(url: String) = update {
        if (url in it.addonUrls) {
            it.copy(addonUrls = listOf(url) + it.addonUrls.filterNot { u -> u == url })
        } else it
    }

    fun addM3u(url: String) = update {
        val clean = url.trim()
        if (clean.isEmpty() || clean in it.m3uUrls) it else it.copy(m3uUrls = it.m3uUrls + clean)
    }

    fun addMusicPlaylist(url: String) = update {
        val clean = url.trim()
        if (clean.isEmpty() || clean in it.musicPlaylistUrls) it else it.copy(musicPlaylistUrls = it.musicPlaylistUrls + clean)
    }

    fun addSmbShare(share: SmbShareConfig) = update {
        val exists = it.smbShares.any { s ->
            s.host.equals(share.host, ignoreCase = true) &&
                s.shareName.equals(share.shareName, ignoreCase = true) &&
                s.folderPath.equals(share.folderPath, ignoreCase = true)
        }
        if (exists) {
            it.copy(
                smbShares = it.smbShares.map { s ->
                    if (s.host.equals(share.host, ignoreCase = true) && s.shareName.equals(share.shareName, ignoreCase = true)) share else s
                }
            )
        } else {
            it.copy(smbShares = it.smbShares + share)
        }
    }

    fun removeSmbShare(share: SmbShareConfig) = update {
        it.copy(
            smbShares = it.smbShares.filterNot { s ->
                s.host.equals(share.host, ignoreCase = true) && s.shareName.equals(share.shareName, ignoreCase = true)
            }
        )
    }
}
