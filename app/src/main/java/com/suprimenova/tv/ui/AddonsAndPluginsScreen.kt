package com.suprimenova.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.suprimenova.tv.data.VaultStore
import com.suprimenova.tv.model.InstalledAddonMeta
import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.network.NuvioSyncEngine
import kotlinx.coroutines.launch

private data class RecommendedCatalogPack(val title: String, val subtitle: String, val url: String)

private val PRESET_PACKS = listOf(
    RecommendedCatalogPack(
        "Streaming Catalogs",
        "Apple TV+, Netflix, Disney+, Prime, Max",
        "https://7a82163c306e-stremio-streaming-catalog-addon.baby-beamup.club/manifest.json"
    ),
    RecommendedCatalogPack(
        "CyberFlix Katalog",
        "Tüm Dijital Platformlar & Anime",
        "https://cyberflix.elfhosted.com/manifest.json"
    ),
    RecommendedCatalogPack(
        "TMDB Katalog",
        "Popüler & Trend Film/Diziler",
        "https://94c8cb9f702d-tmdb-addon.baby-beamup.club/manifest.json"
    ),
    RecommendedCatalogPack(
        "MediaFusion",
        "Debrid & Canlı Spor Kaynakları",
        "https://mediafusion.elfhosted.com/manifest.json"
    ),
    RecommendedCatalogPack(
        "Comet Debrid",
        "Hızlı TorBox & Real-Debrid Arama",
        "https://comet.elfhosted.com/manifest.json"
    )
)

@Composable
fun AddonsAndPluginsScreen(
    vault: NovaVaultConfig,
    vaultStore: VaultStore,
    nuvioEngine: NuvioSyncEngine,
    onCatalogChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var installedList by remember { mutableStateOf<List<InstalledAddonMeta>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var statusText by remember { mutableStateOf("") }
    var showAddUrlDialog by remember { mutableStateOf(false) }
    var manualUrl by remember { mutableStateOf("") }

    fun reloadManifests() {
        loading = true
        scope.launch {
            installedList = nuvioEngine.inspectInstalledAddonsAndPlugins(vaultStore.config.value)
            loading = false
        }
    }

    LaunchedEffect(vault.addonUrls, vault.nuvioPluginUrls, vault.disabledAddonUrls) {
        reloadManifests()
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("🧩 Nuvio Eklentiler & Pluginler", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    text = "Yüklü eklentilerdeki tüm kataloglar (Apple TV+, Netflix, Disney+ vb.) Vitrin ve Sinema sekmesine otomatik kısım kısım gelir.",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AddonSmallBtn("☁ Nuvio Buluttan Çek", Color(0xFF0E7490)) {
                    if (vault.nuvioAccessToken.isBlank()) {
                        statusText = "Önce 'Nuvio & AI Kasası' sekmesinden Nuvio hesabınızla giriş yapın."
                    } else {
                        statusText = "⏳ Nuvio hesabınızdaki eklenti ve pluginler taranıyor..."
                        scope.launch {
                            val res = nuvioEngine.fetchAddonsAndPluginsWithToken(vault.nuvioBackendUrl, "", vault.nuvioAccessToken)
                            statusText = res.message
                            if (res.success) {
                                vaultStore.update { cur ->
                                    cur.copy(
                                        addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                                        nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct(),
                                        nuvioSyncStatus = res.message
                                    )
                                }
                                onCatalogChanged()
                            }
                        }
                    }
                }
                AddonSmallBtn("➕ Eklenti / Plugin URL Ekle", Color(0xFF7C3AED)) { showAddUrlDialog = true }
            }
        }

        if (statusText.isNotBlank()) {
            Text(statusText, color = Color(0xFFFFC107), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }

        Text("Tek Tıkla Platform Katalog & Plugin Paketleri:", color = Color(0xFF22D3EE), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(PRESET_PACKS) { pack ->
                val alreadyInstalled = pack.url in vault.addonUrls
                var focused by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .width(235.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (focused) Color(0xFF2B2563) else Color(0xFF13192E))
                        .border(1.dp, if (focused) Color(0xFF22D3EE) else Color(0xFF253052), RoundedCornerShape(12.dp))
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .clickable {
                            if (!alreadyInstalled) {
                                vaultStore.addAddon(pack.url)
                                statusText = "✓ ${pack.title} eklendi ve katalogları yüklendi!"
                                onCatalogChanged()
                            }
                        }
                        .padding(12.dp)
                ) {
                    Text(pack.title, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    Text(pack.subtitle, color = Color(0xFFCBD5E1), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (alreadyInstalled) "✓ Yüklü" else "+ Tek Tıkla Kur",
                        color = if (alreadyInstalled) Color(0xFF34D399) else Color(0xFF22D3EE),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Text("Yüklü Eklentilerim & Pluginlerim (${installedList.size}):", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)

        if (loading) {
            CircularProgressIndicator(color = Color(0xFF22D3EE))
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                items(installedList) { meta ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF11172A))
                            .border(1.dp, Color(0xFF24304E), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF1E293B)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (meta.logo.isNotBlank()) {
                                    AsyncImage(model = meta.logo, contentDescription = meta.name, modifier = Modifier.size(36.dp))
                                } else {
                                    Text(if (meta.isPlugin) "PLG" else "ADN", color = Color(0xFF22D3EE), fontSize = 11.sp, fontWeight = FontWeight.Black)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("${meta.name} (v${meta.version})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    if (meta.catalogCount > 0) {
                                        Text("${meta.catalogCount} Katalog", color = Color(0xFF34D399), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                    if (meta.hasStreams) {
                                        Text("Video Akışı", color = Color(0xFFA78BFA), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(meta.description, color = Color(0xFF94A3B8), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AddonSmallBtn("↑ Üste Al", Color(0xFF1E293B)) {
                                vaultStore.moveAddonToTop(meta.manifestUrl)
                                onCatalogChanged()
                            }
                            AddonSmallBtn(
                                label = if (meta.enabled) "✓ Aktif" else "Pasif",
                                bg = if (meta.enabled) Color(0xFF065F46) else Color(0xFF475569)
                            ) {
                                vaultStore.toggleAddonEnabled(meta.manifestUrl)
                                onCatalogChanged()
                            }
                            AddonSmallBtn("Sil", Color(0xFF7F1D1D)) {
                                vaultStore.removeAddon(meta.manifestUrl)
                                onCatalogChanged()
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddUrlDialog) {
        AlertDialog(
            onDismissRequest = { showAddUrlDialog = false },
            title = { Text("Eklenti (manifest.json) veya Nuvio Plugin Repo URL Ekle") },
            text = {
                OutlinedTextField(
                    value = manualUrl,
                    onValueChange = { manualUrl = it },
                    placeholder = { Text("https://.../manifest.json veya repo.json") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    showAddUrlDialog = false
                    scope.launch {
                        val res = nuvioEngine.syncCollectionOrBackupUrl(manualUrl)
                        statusText = res.message
                        if (res.success) {
                            vaultStore.update { cur ->
                                cur.copy(
                                    addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                                    nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct()
                                )
                            }
                            manualUrl = ""
                            onCatalogChanged()
                        }
                    }
                }) { Text("Ekle") }
            },
            dismissButton = {
                TextButton(onClick = { showAddUrlDialog = false }) { Text("İptal") }
            }
        )
    }
}

@Composable
private fun AddonSmallBtn(label: String, bg: Color, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) Color(0xFF7C3AED) else bg)
            .border(1.dp, if (focused) Color(0xFF22D3EE) else Color(0xFF334155), RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}
