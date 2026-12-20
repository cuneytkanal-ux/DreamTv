package com.dreamtv.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.dreamtv.app.data.EpisodeItem
import com.dreamtv.app.data.MediaItem
import com.dreamtv.app.data.TmdbRepository
import com.dreamtv.app.resolver.AudioPolicy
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
    var audioPolicy by remember { mutableStateOf(AudioPolicy.ORIGINAL_SUB) }

    var selectedItem by remember { mutableStateOf<MediaItem?>(null) }
    var playingTitle by remember { mutableStateOf<String?>(null) }
    var playingSources by remember { mutableStateOf<List<StreamSource>>(emptyList()) }
    var isResolving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        trending = repo.getTrending()
        popularMovies = repo.getPopularMovies()
        topRated = repo.getTopRatedMovies()
        popularSeries = repo.getPopularSeries()
    }

    if (playingTitle != null && playingSources.isNotEmpty()) {
        PlayerScreen(
            title = playingTitle!!,
            sources = playingSources,
            onBack = {
                playingTitle = null
                playingSources = emptyList()
            }
        )
        return
    }

    if (selectedItem != null) {
        DetailScreen(
            item = selectedItem!!,
            repo = repo,
            isResolving = isResolving,
            onBack = { selectedItem = null },
            onPlay = { season, episode ->
                scope.launch {
                    isResolving = true
                    playingSources = resolver.resolveSources(selectedItem!!, season, episode, audioPolicy)
                    playingTitle = if (season != null && episode != null) {
                        "${selectedItem!!.title} - S${season}E${episode}"
                    } else {
                        selectedItem!!.title
                    }
                    isResolving = false
                }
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = {
                            audioPolicy = if (audioPolicy == AudioPolicy.ORIGINAL_SUB) {
                                AudioPolicy.TURKISH_DUB
                            } else {
                                AudioPolicy.ORIGINAL_SUB
                            }
                        }) {
                            Text(
                                text = if (audioPolicy == AudioPolicy.ORIGINAL_SUB) "Ses: Altyazi Oncelikli" else "Ses: Dublaj Oncelikli",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Film veya dizi ara...") },
                            singleLine = true,
                            modifier = Modifier.width(240.dp)
                        )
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
                item { MediaRow("Arama Sonuclari", searchResults) { selectedItem = it } }
            }
            item { MediaRow("Bu Hafta Trend", trending) { selectedItem = it } }
            item { MediaRow("Populer Filmler", popularMovies) { selectedItem = it } }
            item { MediaRow("Populer Diziler", popularSeries) { selectedItem = it } }
            item { MediaRow("IMDB En Iyi 250", topRated) { selectedItem = it } }
        }
    }
}

@Composable
fun DetailScreen(
    item: MediaItem,
    repo: TmdbRepository,
    isResolving: Boolean,
    onBack: () -> Unit,
    onPlay: (Int?, Int?) -> Unit
) {
    var seasonCount by remember { mutableIntStateOf(1) }
    var selectedSeason by remember { mutableIntStateOf(1) }
    var episodes by remember { mutableStateOf<List<EpisodeItem>>(emptyList()) }

    LaunchedEffect(item.id) {
        if (item.isTv) {
            seasonCount = repo.getSeasonCount(item.id)
            episodes = repo.getEpisodes(item.id, 1)
        }
    }

    LaunchedEffect(selectedSeason) {
        if (item.isTv) {
            episodes = repo.getEpisodes(item.id, selectedSeason)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0B0D14))) {
        AsyncImage(
            model = item.backdropUrl,
            contentDescription = item.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xAA0B0D14), Color(0xF20B0D14))
                    )
                )
        )

        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onBack) { Text("Geri") }
                Text(text = item.title, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text(text = "${item.year}  •  ★ ${String.format("%.1f", item.rating)}", color = Color(0xFFFFC107), fontSize = 16.sp)
            }

            Text(
                text = item.overview,
                color = Color(0xFFDDDDDD),
                fontSize = 15.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(0.75f)
            )

            if (!item.isTv) {
                Button(
                    onClick = { onPlay(null, null) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914))
                ) {
                    Text("Oynat", fontSize = 18.sp, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
                }
            } else {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items((1..seasonCount).toList()) { s ->
                        Button(
                            onClick = { selectedSeason = s },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (selectedSeason == s) Color(0xFFE50914) else Color(0xFF222533)
                            )
                        ) {
                            Text("$s. Sezon")
                        }
                    }
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(episodes) { ep ->
                        var focused by remember { mutableStateOf(false) }
                        Column(
                            modifier = Modifier
                                .width(220.dp)
                                .scale(if (focused) 1.05f else 1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF181B26))
                                .border(
                                    width = if (focused) 3.dp else 1.dp,
                                    color = if (focused) Color(0xFFE50914) else Color(0xFF2A2E3F),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .onFocusChanged { focused = it.isFocused }
                                .focusable()
                                .clickable { onPlay(ep.seasonNumber, ep.episodeNumber) }
                                .padding(10.dp)
                        ) {
                            Text(
                                text = "${ep.episodeNumber}. ${ep.name}",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = ep.overview.ifEmpty { "Bolumu oynatmak icin tikla" },
                                color = Color.Gray,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        if (isResolving) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0xBB000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color(0xFFE50914))
                    Spacer(Modifier.height(12.dp))
                    Text("Kaynaklar taraniyor...", color = Color.White, fontSize = 18.sp)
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
        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(items) { item ->
                var isFocused by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .width(138.dp)
                        .scale(if (isFocused) 1.07f else 1f)
                        .onFocusChanged { isFocused = it.isFocused }
                        .focusable()
                        .clickable { onSelect(item) }
                ) {
                    AsyncImage(
                        model = item.posterUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(204.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                width = if (isFocused) 3.dp else 0.dp,
                                color = if (isFocused) Color(0xFFE50914) else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = item.title,
                        color = if (isFocused) Color(0xFFE50914) else Color.White,
                        fontSize = 13.sp,
                        fontWeight = if (isFocused) FontWeight.Bold else FontWeight.Normal,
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
