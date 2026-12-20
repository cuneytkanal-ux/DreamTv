package com.suprimenova.tv.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suprimenova.tv.data.VaultStore
import com.suprimenova.tv.model.DiscoveredNasDevice
import com.suprimenova.tv.model.NasFolderNode
import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.model.SmbShareConfig
import com.suprimenova.tv.network.SmbLanArchiveManager
import kotlinx.coroutines.launch

@Composable
fun NasDiscoveryScreen(
    vault: NovaVaultConfig,
    vaultStore: VaultStore,
    smbManager: SmbLanArchiveManager,
    onPlayVideo: (url: String, title: String) -> Unit,
    onPlayAudio: (url: String, title: String) -> Unit,
    onSharesUpdated: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var discoveredDevices by remember { mutableStateOf<List<DiscoveredNasDevice>>(emptyList()) }
    var scanningNetwork by remember { mutableStateOf(false) }
    var loginTargetDevice by remember { mutableStateOf<DiscoveredNasDevice?>(null) }
    var usernameInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var manualShareInput by remember { mutableStateOf("") }
    var connectingMsg by remember { mutableStateOf<String?>(null) }

    var activeShareIndex by remember { mutableIntStateOf(-1) }
    var currentSubPath by remember { mutableStateOf("") }
    var folderNodes by remember { mutableStateOf<List<NasFolderNode>>(emptyList()) }
    var loadingFolder by remember { mutableStateOf(false) }

    fun scanHomeNetwork() {
        scanningNetwork = true
        scope.launch {
            discoveredDevices = smbManager.discoverNetworkDevices(context)
            scanningNetwork = false
        }
    }

    fun openShareFolder(shareIdx: Int, subPath: String) {
        val cfg = vaultStore.config.value.smbShares.getOrNull(shareIdx) ?: return
        activeShareIndex = shareIdx
        currentSubPath = subPath
        loadingFolder = true
        scope.launch {
            val res = smbManager.browseShareDirectory(cfg, shareIdx, subPath, vaultStore.config.value.smbShares)
            folderNodes = res.getOrDefault(emptyList())
            if (res.isFailure) {
                connectingMsg = "⚠ Klasör okunamadı: ${res.exceptionOrNull()?.localizedMessage}"
            }
            loadingFolder = false
        }
    }

    LaunchedEffect(Unit) {
        scanHomeNetwork()
    }

    if (activeShareIndex >= 0) {
        BackHandler {
            if (currentSubPath.isNotEmpty()) {
                val parent = currentSubPath.substringBeforeLast('\\', "")
                openShareFolder(activeShareIndex, parent)
            } else {
                activeShareIndex = -1
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("🖥 Ev Arşivim — Otomatik Ağ & NAS Gezgini", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    "Ağınızdaki NAS, PC ve Modem USB diskleri otomatik bulunur; cihaza tıklayıp kullanıcı adı ve şifrenizi girmeniz yeterlidir.",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
            }
            NasPillBtn(if (scanningNetwork) "⏳ Ağ Taranıyor..." else "↻ Ağdaki Cihazları Tara", Color(0xFF0E7490)) {
                if (!scanningNetwork) scanHomeNetwork()
            }
        }

        connectingMsg?.let {
            Text(it, color = if (it.startsWith("⚠")) Color(0xFFF87171) else Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }

        if (activeShareIndex >= 0 && activeShareIndex < vault.smbShares.size) {
            val activeShare = vault.smbShares[activeShareIndex]
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                NasPillBtn("← Geri", Color(0xFF1E293B)) {
                    if (currentSubPath.isNotEmpty()) {
                        openShareFolder(activeShareIndex, currentSubPath.substringBeforeLast('\\', ""))
                    } else {
                        activeShareIndex = -1
                    }
                }
                Text(
                    text = "📂 ${activeShare.name} / ${currentSubPath.replace('\\', '/')}",
                    color = Color(0xFF22D3EE),
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }

            if (loadingFolder) {
                CircularProgressIndicator(color = Color(0xFF22D3EE))
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    items(folderNodes) { node ->
                        var focused by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (focused) Color(0xFF2B2563) else Color(0xFF13192E))
                                .border(1.dp, if (focused) Color(0xFF22D3EE) else Color(0xFF253052), RoundedCornerShape(10.dp))
                                .onFocusChanged { focused = it.isFocused }
                                .focusable()
                                .clickable {
                                    when {
                                        node.isDirectory -> openShareFolder(activeShareIndex, node.relativePath)
                                        node.mediaKind == "AUDIO" -> onPlayAudio(node.streamUrl, node.name)
                                        else -> onPlayVideo(node.streamUrl, node.name)
                                    }
                                }
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon = when {
                                node.isDirectory -> "📁"
                                node.mediaKind == "AUDIO" -> "🎵"
                                else -> "🎬"
                            }
                            Text(
                                text = "$icon  ${node.name}",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (node.sizeLabel.isNotEmpty()) {
                                Text(node.sizeLabel, color = Color(0xFF34D399), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
            return@Column
        }

        Text("Ağda Gözüken NAS & Bilgisayarlar:", color = Color(0xFF22D3EE), fontSize = 15.sp, fontWeight = FontWeight.Bold)
        if (scanningNetwork && discoveredDevices.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(color = Color(0xFF22D3EE), modifier = Modifier.size(22.dp))
                Text("Ev ağınızdaki NAS ve bilgisayarlar aranıyor...", color = Color(0xFFCBD5E1))
            }
        } else if (discoveredDevices.isEmpty()) {
            Text(
                "Henüz açık SMB cihazı bulunamadı. NAS cihazınızın açık ve TV ile aynı ağda olduğundan emin olup 'Ağdaki Cihazları Tara' tuşuna basın.",
                color = Color(0xFF94A3B8),
                fontSize = 13.sp
            )
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(discoveredDevices) { dev ->
                    var focused by remember { mutableStateOf(false) }
                    Column(
                        modifier = Modifier
                            .width(245.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (focused) Color(0xFF2B2563) else Color(0xFF13192E))
                            .border(2.dp, if (focused) Color(0xFF22D3EE) else Color(0xFF253052), RoundedCornerShape(12.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable {
                                usernameInput = ""
                                passwordInput = ""
                                manualShareInput = ""
                                loginTargetDevice = dev
                            }
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("🖥 ${dev.displayName}", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(dev.deviceType, color = Color(0xFF94A3B8), fontSize = 11.sp)
                        Text("Giriş yapıp açmak için tıklayın →", color = Color(0xFF34D399), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (vault.smbShares.isNotEmpty()) {
            Text("Bağlı NAS Klasörlerim (Açmak için tıklayın):", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                items(vault.smbShares.indices.toList()) { idx ->
                    val sh = vault.smbShares[idx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF11172A))
                            .border(1.dp, Color(0xFF24304E), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("📂 ${sh.name}  (${sh.shareName})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text("Cihaz: ${sh.host} • Kullanıcı: ${sh.username.ifEmpty { "Misafir" }}", color = Color(0xFF94A3B8), fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NasPillBtn("Klasörü Aç", Color(0xFF065F46)) { openShareFolder(idx, "") }
                            NasPillBtn("Kaldır", Color(0xFF7F1D1D)) {
                                vaultStore.removeSmbShare(sh)
                                onSharesUpdated()
                            }
                        }
                    }
                }
            }
        }
    }

    loginTargetDevice?.let { target ->
        AlertDialog(
            onDismissRequest = { loginTargetDevice = null },
            title = { Text("🖥 ${target.displayName} Cihazına Bağlan") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Giriş bilgilerinizi yazın; paylaşılan klasörler otomatik bulunup açılacaktır (Şifresiz/Misafir ise boş bırakabilirsiniz).",
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8)
                    )
                    OutlinedTextField(value = usernameInput, onValueChange = { usernameInput = it }, label = { Text("NAS Kullanıcı Adı") }, singleLine = true)
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text("NAS Şifresi") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = manualShareInput,
                        onValueChange = { manualShareInput = it },
                        label = { Text("Klasör Adı (İsteğe bağlı - Boşsa otomatik bulur)") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val dev = target
                    loginTargetDevice = null
                    connectingMsg = "⏳ ${dev.displayName} cihazına bağlanılıyor ve klasörler açılıyor..."
                    scope.launch {
                        if (manualShareInput.isNotBlank()) {
                            vaultStore.addSmbShare(
                                SmbShareConfig(
                                    name = "${dev.displayName} • ${manualShareInput.trim()}",
                                    host = dev.host,
                                    shareName = manualShareInput.trim(),
                                    username = usernameInput.trim(),
                                    password = passwordInput
                                )
                            )
                            connectingMsg = "✓ ${dev.displayName} bağlandı!"
                            onSharesUpdated()
                            val newIdx = vaultStore.config.value.smbShares.lastIndex
                            if (newIdx >= 0) openShareFolder(newIdx, "")
                        } else {
                            val res = smbManager.authenticateAndDiscoverShares(dev.host, usernameInput.trim(), passwordInput)
                            val shares = res.getOrDefault(emptyList())
                            if (shares.isNotEmpty()) {
                                shares.forEach { shName ->
                                    vaultStore.addSmbShare(
                                        SmbShareConfig(
                                            name = "${dev.displayName} • $shName",
                                            host = dev.host,
                                            shareName = shName,
                                            username = usernameInput.trim(),
                                            password = passwordInput
                                        )
                                    )
                                }
                                connectingMsg = "✓ ${dev.displayName} üzerinde ${shares.size} paylaşım klasörü bulundu ve açıldı!"
                                onSharesUpdated()
                                val firstIdx = vaultStore.config.value.smbShares.indexOfFirst { it.host == dev.host }
                                if (firstIdx >= 0) openShareFolder(firstIdx, "")
                            } else {
                                connectingMsg = "⚠ Giriş başarısız veya açık paylaşım bulunamadı (${res.exceptionOrNull()?.localizedMessage ?: "Kullanıcı adı/şifreyi kontrol edin"})."
                            }
                        }
                    }
                }) { Text("Bağlan ve Aç") }
            },
            dismissButton = {
                TextButton(onClick = { loginTargetDevice = null }) { Text("İptal") }
            }
        )
    }
}

@Composable
private fun NasPillBtn(label: String, bg: Color, onClick: () -> Unit) {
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
