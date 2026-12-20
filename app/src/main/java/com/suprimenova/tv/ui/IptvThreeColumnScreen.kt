package com.suprimenova.tv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.suprimenova.tv.model.M3uEntry
import kotlinx.coroutines.delay

@Composable
fun IptvThreeColumnScreen(
    channels: List<M3uEntry>,
    favoriteUrls: List<String>,
    onToggleFavorite: (String) -> Unit,
    createPlayer: () -> ExoPlayer,
    onBackToMenu: () -> Unit
) {
    val groupedChannels = remember(channels, favoriteUrls) {
        val map = LinkedHashMap<String, List<M3uEntry>>()
        map["TÜM KANALLAR"] = channels
        val favs = channels.filter { it.url in favoriteUrls }
        if (favs.isNotEmpty()) {
            map["★ FAVORİ KANALLAR"] = favs
        }
        channels.groupBy { it.group.trim().ifEmpty { "GENEL KANALLAR" } }
            .forEach { (grp, list) -> map[grp] = list }
        map
    }

    var selectedGroup by remember(groupedChannels.keys.size) {
        mutableStateOf(
            groupedChannels.keys.firstOrNull { it != "TÜM KANALLAR" && it != "★ FAVORİ KANALLAR" }
                ?: groupedChannels.keys.firstOrNull().orEmpty()
        )
    }
    var searchQuery by remember { mutableStateOf("") }
    var isFullScreen by remember { mutableStateOf(false) }
    var showOsdBanner by remember { mutableStateOf(true) }

    val activeChannelList = remember(selectedGroup, searchQuery, groupedChannels) {
        if (searchQuery.isNotBlank()) {
            channels.filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.group.contains(searchQuery, ignoreCase = true)
            }
        } else {
            groupedChannels[selectedGroup].orEmpty()
        }
    }

    var currentChannel by remember(channels.size) {
        mutableStateOf(activeChannelList.firstOrNull() ?: channels.firstOrNull())
    }

    val exoPlayer = remember { createPlayer() }
    DisposableEffect(Unit) {
        onDispose { exoPlayer.release() }
    }

    LaunchedEffect(currentChannel?.url) {
        currentChannel?.let { ch ->
            exoPlayer.setMediaItem(MediaItem.fromUri(ch.url))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            showOsdBanner = true
        }
    }

    LaunchedEffect(showOsdBanner, isFullScreen) {
        if (isFullScreen && showOsdBanner) {
            delay(4000)
            showOsdBanner = false
        }
    }

    fun switchChannel(delta: Int) {
        val list = activeChannelList.ifEmpty { channels }
        if (list.isEmpty()) return
        val curIdx = list.indexOfFirst { it.url == currentChannel?.url }
        val nextIdx = if (curIdx == -1) 0 else (curIdx + delta + list.size) % list.size
        currentChannel = list[nextIdx]
        showOsdBanner = true
    }

    if (channels.isEmpty()) {
        BackHandler { onBackToMenu() }
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xFF0E131F)),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Henüz M3U / IPTV Listesi Eklenmedi", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("'Nuvio & AI Kasası' sekmesinden QR kodla veya kumandayla M3U adresinizi ekleyin.", color = Color(0xFF94A3B8))
                Button(onClick = onBackToMenu, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF8E1B3E))) {
                    Text("← Ana Menüye Dön")
                }
            }
        }
        return
    }

    if (isFullScreen && currentChannel != null) {
        val fullFocusRequester = remember { FocusRequester() }
        BackHandler { isFullScreen = false }
        LaunchedEffect(Unit) {
            runCatching { fullFocusRequester.requestFocus() }
        }

        val currentNumber = activeChannelList.indexOfFirst { it.url == currentChannel?.url }
            .let { if (it >= 0) it + 1 else 1 }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .focusRequester(fullFocusRequester)
                .focusable()
                .onKeyEvent { event ->
                    if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                        when (event.nativeKeyEvent.keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                                switchChannel(-1); true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                                switchChannel(1); true
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                                exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L))
                                showOsdBanner = true
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                                exoPlayer.seekTo(exoPlayer.currentPosition + 10_000L)
                                showOsdBanner = true
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                                showOsdBanner = !showOsdBanner
                                true
                            }
                            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                                isFullScreen = false
                                true
                            }
                            else -> false
                        }
                    } else false
                }
                .clickable { showOsdBanner = !showOsdBanner }
        ) {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { player = exoPlayer; useController = false } },
                update = { it.player = exoPlayer },
                modifier = Modifier.fillMaxSize()
            )

            if (showOsdBanner) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 20.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xD90E131F))
                        .border(1.dp, Color(0xFF8E1B3E), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    IconButton(onClick = { switchChannel(-1) }) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Önceki Kanal", tint = Color.White)
                    }
                    IconButton(onClick = { exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)) }) {
                        Icon(Icons.Default.Replay10, contentDescription = "-10sn", tint = Color.White)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "$currentNumber • ${currentChannel?.name}",
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 16.sp
                        )
                        Text(
                            text = "${currentChannel?.group}  |  ▲/▼ Kanal Değiştir  •  ◄/► İleri/Geri Sar",
                            color = Color(0xFFFFC107),
                            fontSize = 11.sp
                        )
                    }
                    IconButton(onClick = { exoPlayer.seekTo(exoPlayer.currentPosition + 10_000L) }) {
                        Icon(Icons.Default.Forward10, contentDescription = "+10sn", tint = Color.White)
                    }
                    IconButton(onClick = { switchChannel(1) }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Sonraki Kanal", tint = Color.White)
                    }
                    IconButton(onClick = { isFullScreen = false }) {
                        Icon(Icons.Default.FullscreenExit, contentDescription = "Listeye Dön", tint = Color(0xFF22D3EE))
                    }
                }
            }
        }
        return
    }

    BackHandler { onBackToMenu() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E131F))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .background(Color(0xFF151C2C))
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(modifier = Modifier.width(105.dp)) {
                IptvControlButton(label = "← Menü", accent = Color(0xFF26334D), onClick = onBackToMenu)
            }
            Text(
                text = if (searchQuery.isNotBlank()) "Arama: \"$searchQuery\" (${activeChannelList.size})" else "$selectedGroup (${activeChannelList.size})",
                color = Color.White,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Kanal veya klasör ara...", color = Color(0xFF90A4AE), fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = Color(0xFF90A4AE)) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Temizle", tint = Color.White)
                        }
                    }
                },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFF8E1B3E),
                    unfocusedBorderColor = Color(0xFF2C3549)
                ),
                modifier = Modifier
                    .width(300.dp)
                    .height(48.dp)
            )
        }

        Row(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .weight(0.27f)
                    .fillMaxHeight()
                    .background(Color(0xFF111726))
            ) {
                val entries = groupedChannels.entries.toList()
                itemsIndexed(entries) { _, (groupName, list) ->
                    var focused by remember { mutableStateOf(false) }
                    val isSelected = groupName == selectedGroup && searchQuery.isBlank()
                    val bgColor = when {
                        focused -> Color(0xFFB71C4A)
                        isSelected -> Color(0xFF8E1B3E)
                        else -> Color.Transparent
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bgColor)
                            .border(
                                width = if (focused) 2.dp else 0.dp,
                                color = if (focused) Color(0xFF22D3EE) else Color.Transparent
                            )
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable {
                                searchQuery = ""
                                selectedGroup = groupName
                            }
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = groupName,
                            color = Color.White,
                            fontWeight = if (isSelected || focused) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = list.size.toString(),
                            color = Color(0xFFCFD8DC),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    HorizontalDivider(color = Color(0xFF1E2638), thickness = 1.dp)
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(0.35f)
                    .fillMaxHeight()
                    .background(Color(0xFF151D2E))
            ) {
                itemsIndexed(activeChannelList) { index, channel ->
                    var focused by remember { mutableStateOf(false) }
                    val isPlaying = currentChannel?.url == channel.url
                    val isFav = channel.url in favoriteUrls
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                when {
                                    focused -> Color(0xFF2D3C5E)
                                    isPlaying -> Color(0xFF23304C)
                                    else -> Color.Transparent
                                }
                            )
                            .border(
                                width = if (focused) 2.dp else if (isPlaying) 1.dp else 0.dp,
                                color = when {
                                    focused -> Color(0xFF22D3EE)
                                    isPlaying -> Color(0xFF8E1B3E)
                                    else -> Color.Transparent
                                }
                            )
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .clickable {
                                if (isPlaying) isFullScreen = true else currentChannel = channel
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${index + 1}",
                            color = if (isPlaying) Color(0xFFFFC107) else Color(0xFF90A4AE),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.width(36.dp)
                        )
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF0E131F)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (channel.logo.isNotBlank()) {
                                AsyncImage(
                                    model = channel.logo,
                                    contentDescription = channel.name,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().padding(3.dp)
                                )
                            } else {
                                Icon(Icons.Default.Tv, contentDescription = null, tint = Color.White)
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isFav) "★ ${channel.name}" else channel.name,
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (isPlaying) "▶ Canlı Yayında (Tam ekran için tekrar basın)" else channel.group,
                                color = if (isPlaying) Color(0xFF34D399) else Color(0xFF90A4AE),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    HorizontalDivider(color = Color(0xFF1E2638), thickness = 1.dp)
                }
            }

            Column(
                modifier = Modifier
                    .weight(0.38f)
                    .fillMaxHeight()
                    .background(Color(0xFF0E131F))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                var previewFocused by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black)
                        .border(
                            width = if (previewFocused) 3.dp else 1.dp,
                            color = if (previewFocused) Color(0xFF22D3EE) else Color(0xFF26334D),
                            shape = RoundedCornerShape(8.dp)
                        )
                        .onFocusChanged { previewFocused = it.isFocused }
                        .focusable()
                        .clickable { isFullScreen = true }
                ) {
                    AndroidView(
                        factory = { ctx -> PlayerView(ctx).apply { player = exoPlayer; useController = false } },
                        update = { it.player = exoPlayer },
                        modifier = Modifier.fillMaxSize()
                    )
                    Text(
                        text = "⛶ Tam Ekran",
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xAA000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        IptvControlButton("⏮ Önceki", Color(0xFF1E293B)) { switchChannel(-1) }
                    }
                    Box(modifier = Modifier.weight(1.1f)) {
                        IptvControlButton("⛶ Tam Ekran", Color(0xFF8E1B3E)) { isFullScreen = true }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        IptvControlButton("Sonraki ⏭", Color(0xFF1E293B)) { switchChannel(1) }
                    }
                }

                currentChannel?.let { ch ->
                    val isFav = ch.url in favoriteUrls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(ch.name, color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Klasör: ${ch.group}", color = Color(0xFF90A4AE), fontSize = 12.sp, maxLines = 1)
                        }
                        Box(modifier = Modifier.width(120.dp)) {
                            IptvControlButton(
                                label = if (isFav) "★ Favoride" else "☆ Favori Ekle",
                                accent = if (isFav) Color(0xFFB45309) else Color(0xFF1E293B),
                                onClick = { onToggleFavorite(ch.url) }
                            )
                        }
                    }
                }

                LinearProgressIndicator(
                    progress = { 0.55f },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = Color(0xFFFFC107),
                    trackColor = Color(0xFF26334D)
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF151D2E))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Kumanda Kısayolları", color = Color(0xFFFFC107), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    Text("• Kanal üzerine gelip OK'a 1 kez basınca sağda önizler, 2. kez basınca Tam Ekran açar.", color = Color(0xFFCFD8DC), fontSize = 11.sp)
                    Text("• Tam ekranda Yukarı/Aşağı (CH+/CH-) ile kanal değiştirebilir, Sol/Sağ ile ±10sn sarabilirsiniz.", color = Color(0xFFCFD8DC), fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun IptvControlButton(label: String, accent: Color, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) Color(0xFF7C3AED) else accent)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color(0xFF22D3EE) else Color(0xFF334155),
                shape = RoundedCornerShape(8.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Text(label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
    }
}
