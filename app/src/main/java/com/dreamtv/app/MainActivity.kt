package com.dreamtv.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.dreamtv.app.data.MediaItem
import com.dreamtv.app.data.TmdbRepository
import com.dreamtv.app.resolver.SourceResolver
import com.dreamtv.app.resolver.StreamSource
import com.dreamtv.app.ui.PlayerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF0B0D14))) {
                DreamTvApp()
            }
        }
    }
}

@Composable
fun DreamTvApp() {
    val repo = remember { TmdbRepository() }
    val resolver = remember { SourceResolver() }
    val scope = rememberCoroutineScope()

    var trending by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var popularMovies by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var topRated by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var popularSeries by remember { mutableStateOf<List<MediaItem>>(emptyList()) }

    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<MediaItem>>(emptyList()) }

    var playingItem by remember { mutableStateOf<MediaItem?>(null) }
    var playingSources by remember { mutableStateOf<List<StreamSource>>(emptyList()) }
    var isResolving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        trending = repo.getTrending()
        popularMovies = repo.getPopularMovies()
        topRated = repo.getTopRatedMovies()
        popularSeries = repo.getPopularSeries()
    }

    if (playingItem != null && playingSources.isNotEmpty()) {
        PlayerScreen(
            title = playingItem!!.title,
            sources = playingSources,
            onBack = {
                playingItem = null
                playingSources = emptyList()
            }
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0B0D14))) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "DreamTv",
                        color = Color(0xFFE50914),
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Film veya dizi ara...") },
                            singleLine = true,
                            modifier = Modifier.width(300.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            scope.launch {
                                if (searchQuery.isNotBlank()) {
                                    searchResults = repo.search(searchQuery)
                                }
                            }
                        }) { Text("Ara") }
                    }
                }
            }

            if (searchResults.isNotEmpty()) {
                item {
                    MediaRow("Arama Sonuclari", searchResults) { item ->
                        scope.launch {
                            isResolving = true
                            playingSources = resolver.resolveSources(item)
                            playingItem = item
                            isResolving = false
                        }
                    }
                }
            }

            item {
                MediaRow("Bu Hafta Trend", trending) { item ->
                    scope.launch {
                        isResolving = true
                        playingSources = resolver.resolveSources(item)
                        playingItem = item
                        isResolving = false
                    }
                }
            }

            item {
                MediaRow("Populer Filmler", popularMovies) { item ->
                    scope.launch {
                        isResolving = true
                        playingSources = resolver.resolveSources(item)
                        playingItem = item
                        isResolving = false
                    }
                }
            }

            item {
                MediaRow("Populer Diziler", popularSeries) { item ->
                    scope.launch {
                        isResolving = true
                        playingSources = resolver.resolveSources(item)
                        playingItem = item
                        isResolving = false
                    }
                }
            }

            item {
                MediaRow("IMDB En Iyi 250", topRated) { item ->
                    scope.launch {
                        isResolving = true
                        playingSources = resolver.resolveSources(item)
                        playingItem = item
                        isResolving = false
                    }
                }
            }
        }

        if (isResolving) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xAA000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color(0xFFE50914))
                    Spacer(Modifier.height(12.dp))
                    Text("Kaynak hazirlaniyor...", color = Color.White, fontSize = 18.sp)
                }
            }
        }
    }
}

@Composable
fun MediaRow(title: String, items: List<MediaItem>, onSelect: (MediaItem) -> Unit) {
    if (items.isEmpty()) return
    Column {
        Text(
            text = title,
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 12.dp)
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(items) { item ->
                Column(
                    modifier = Modifier
                        .width(135.dp)
                        .clickable { onSelect(item) }
                ) {
                    AsyncImage(
                        model = item.posterUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .clip(RoundedCornerShape(10.dp))
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = item.title,
                        color = Color.White,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${item.year} • ★ ${String.format("%.1f", item.rating)}",
                        color = Color.Gray,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}
