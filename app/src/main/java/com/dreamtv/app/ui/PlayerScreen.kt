package com.dreamtv.app.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.dreamtv.app.resolver.StreamSource

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    title: String,
    sources: List<StreamSource>,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var currentIndex by remember { mutableIntStateOf(0) }
    val currentSource = sources.getOrNull(currentIndex)

    val exoPlayer = remember(currentSource?.streamUrl) {
        val dataSourceFactory = DefaultHttpDataSource.Factory().apply {
            setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            currentSource?.headers?.let { setDefaultRequestProperties(it) }
        }
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build().apply {
                currentSource?.let {
                    setMediaItem(ExoMediaItem.fromUri(Uri.parse(it.streamUrl)))
                    prepare()
                    playWhenReady = true
                }
            }
    }

    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = true
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Ust kontrol bari (Sunucu degistirme & Geri)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(onClick = onBack) { Text("Geri") }
            Text(text = "$title  |  ${currentSource?.name ?: ""}", color = Color.White)
            if (sources.size > 1) {
                Button(onClick = { currentIndex = (currentIndex + 1) % sources.size }) {
                    Text("Sunucu Degistir (${currentIndex + 1}/${sources.size})")
                }
            }
        }
    }
}
