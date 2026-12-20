package com.suprimenova.tv

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.google.common.util.concurrent.MoreExecutors
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.suprimenova.tv.ai.NovaSubtitleAndGeminiEngine
import com.suprimenova.tv.data.VaultStore
import com.suprimenova.tv.model.*
import com.suprimenova.tv.network.DualDebridAddonEngine
import com.suprimenova.tv.network.GitHubAutoUpdater
import com.suprimenova.tv.network.OtaReleaseInfo
import com.suprimenova.tv.network.M3uAndMusicParser
import com.suprimenova.tv.network.NuvioSyncEngine
import com.suprimenova.tv.network.SmbLanArchiveManager
import com.suprimenova.tv.network.TmdbPlatformCatalogEngine
import com.suprimenova.tv.network.FreeJsonSourceEngine
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import com.suprimenova.tv.player.MusicPlaybackService
import com.suprimenova.tv.remote.SuprimeNovaQrPortal
import com.suprimenova.tv.ui.AddonsAndPluginsScreen
import com.suprimenova.tv.ui.IptvThreeColumnScreen
import com.suprimenova.tv.ui.ModernCinemaPlayer
import com.suprimenova.tv.ui.WebEmbedCinemaPlayer
import com.suprimenova.tv.ui.NasDiscoveryScreen
import kotlinx.coroutines.launch

fun createNovaExoPlayer(
    context: Context,
    customHeaders: Map<String, String> = emptyMap()
): ExoPlayer {
    // Doğrudan HTTP/1.1 soket akışı: TorBox & Real-Debrid CDN'lerindeki HTTP/2 kopmalarını (ERROR_CODE_IO_UNSPECIFIED) önler!
    val httpFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(customHeaders["User-Agent"] ?: DualDebridAddonEngine.BROWSER_UA)
        .setAllowCrossProtocolRedirects(true)
        .setKeepPostFor302Redirects(true)
        .setConnectTimeoutMs(30_000)
        .setReadTimeoutMs(60_000)
        .apply {
            if (customHeaders.isNotEmpty()) {
                setDefaultRequestProperties(customHeaders)
            }
        }

    val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)

    // Donanım çözücü zorlanırsa (HEVC 10-bit / TrueHD / DTS) çökmeden ve takılmadan yedek çözücüye geç
    val renderersFactory = DefaultRenderersFactory(context)
        .setEnableDecoderFallback(true)
        .setEnableAudioFloatOutput(false)
        .setEnableAudioTrackPlaybackParams(false)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

    // TV Box RAM taşmasını (kapanmaları) önleyen 44 MB tavanlı akıcı önbellek kontrolü
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            15_000, // minBufferMs
            40_000, // maxBufferMs
            1_500,  // bufferForPlaybackMs (hızlı ilk açılış)
            3_000   // bufferForPlaybackAfterRebufferMs
        )
        .setTargetBufferBytes(44 * 1024 * 1024)
        .setPrioritizeTimeOverSizeThresholds(false)
        .build()

    val audioAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    return ExoPlayer.Builder(context, renderersFactory)
        .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttrs, true)
        .setHandleAudioBecomingNoisy(true)
        .build()
}

class MainActivity : ComponentActivity() {
    private lateinit var vaultStore: VaultStore
    private var qrPortal: SuprimeNovaQrPortal? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Arka plan ağ / SMB / NSD iş parçacıklarındaki anlık hataların uygulamayı kapatmasını engelle
            if (thread.name != "main") {
                throwable.printStackTrace()
            } else {
                prevHandler?.uncaughtException(thread, throwable)
            }
        }
        vaultStore = VaultStore(this)
        val debridEngine = DualDebridAddonEngine()
        val nuvioEngine = NuvioSyncEngine()
        val aiSubEngine = NovaSubtitleAndGeminiEngine()
        val m3uParser = M3uAndMusicParser()
        val smbManager = SmbLanArchiveManager()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8B5CF6),
                    secondary = Color(0xFF22D3EE),
                    background = Color(0xFF060814),
                    surface = Color(0xFF111627)
                )
            ) {
                SuprimeNovaTvRoot(
                    vaultStore = vaultStore,
                    debridEngine = debridEngine,
                    nuvioEngine = nuvioEngine,
                    aiSubEngine = aiSubEngine,
                    m3uParser = m3uParser,
                    smbManager = smbManager,
                    onEnsureQrPortal = { onSaved ->
                        if (qrPortal == null) {
                            qrPortal = SuprimeNovaQrPortal(vaultStore, onSaved, 8765).also {
                                runCatching { it.start() }
                            }
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        qrPortal?.stop()
        super.onDestroy()
    }
}

enum class NovaTab(val title: String) {
    SEARCH("⌕ Ara"),
    HOME("✦ Vitrin"),
    CINEMA("🎬 Platformlar & Katalog"),
    ADDONS("🧩 Eklentiler & Pluginler"),
    LIVE_TV("📺 Canlı TV (IPTV)"),
    LAN_ARCHIVE("🖥 Ev Arşivim (NAS)"),
    MUSIC("♫ Müzik & Hi-Fi"),
    VAULT("☁ Nuvio & AI Kasası")
}

data class ActivePlaybackSession(
    val streamUrl: String,
    val title: String,
    val imdbId: String,
    val mediaType: String,
    val headers: Map<String, String> = emptyMap(),
    val isKnownTurkishDub: Boolean = false,
    val resumePositionMs: Long = 0L,
    val fallbackQueue: List<StreamSource> = emptyList(),
    val currentQueueIndex: Int = 0
)

@Composable
fun SuprimeNovaLogoMark(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val grad = Brush.linearGradient(
            colors = listOf(Color(0xFFFF172B), Color(0xFFD91B7A), Color(0xFF7B1FFF)),
            start = Offset(0f, 0f),
            end = Offset(w, h)
        )
        val strokeD = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val dPath = Path().apply {
            moveTo(w * 0.18f, h * 0.42f)
            lineTo(w * 0.18f, h * 0.14f)
            lineTo(w * 0.52f, h * 0.14f)
            cubicTo(w * 0.78f, h * 0.14f, w * 0.90f, h * 0.30f, w * 0.90f, h * 0.50f)
            cubicTo(w * 0.90f, h * 0.70f, w * 0.78f, h * 0.86f, w * 0.52f, h * 0.86f)
            lineTo(w * 0.18f, h * 0.86f)
            lineTo(w * 0.18f, h * 0.70f)
            cubicTo(w * 0.18f, h * 0.58f, w * 0.28f, h * 0.53f, w * 0.38f, h * 0.48f)
        }
        drawPath(path = dPath, brush = grad, style = strokeD)

        val playPath = Path().apply {
            moveTo(w * 0.39f, h * 0.32f)
            lineTo(w * 0.69f, h * 0.50f)
            lineTo(w * 0.39f, h * 0.68f)
            close()
        }
        drawPath(
            path = playPath,
            brush = grad,
            style = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun SuprimeNovaTvRoot(
    vaultStore: VaultStore,
    debridEngine: DualDebridAddonEngine,
    nuvioEngine: NuvioSyncEngine,
    aiSubEngine: NovaSubtitleAndGeminiEngine,
    m3uParser: M3uAndMusicParser,
    smbManager: SmbLanArchiveManager,
    onEnsureQrPortal: (() -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vault by vaultStore.config.collectAsState()

    var currentTab by remember { mutableStateOf(NovaTab.HOME) }
    var catalogSections by remember { mutableStateOf<List<CatalogRowSection>>(emptyList()) }
    var loadingCatalogs by remember { mutableStateOf(true) }
    var lanVideos by remember { mutableStateOf<List<StreamSource>>(emptyList()) }
    var liveChannels by remember { mutableStateOf<List<M3uEntry>>(emptyList()) }
    var musicTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }

    var heroItem by remember { mutableStateOf<CatalogItem?>(null) }
    var selectedItem by remember { mutableStateOf<CatalogItem?>(null) }
    var selectedSeason by remember { mutableIntStateOf(1) }
    var selectedEpisode by remember { mutableIntStateOf(1) }
    var itemStreams by remember { mutableStateOf<List<StreamSource>>(emptyList()) }
    var loadingStreams by remember { mutableStateOf(false) }
    var resolvingStreamMsg by remember { mutableStateOf<String?>(null) }

    var activeSession by remember { mutableStateOf<ActivePlaybackSession?>(null) }
    var nowPlayingTrack by remember { mutableStateOf<MusicTrack?>(null) }

    val otaUpdater = remember { GitHubAutoUpdater() }
    val tmdbPlatformEngine = remember { TmdbPlatformCatalogEngine() }
    val freeJsonEngine = remember { FreeJsonSourceEngine() }
    var availableOtaRelease by remember { mutableStateOf<OtaReleaseInfo?>(null) }
    var otaDownloadPct by remember { mutableIntStateOf(-1) }
    var otaBannerNotice by remember { mutableStateOf<String?>(null) }
    var otaDismissedForSession by remember { mutableStateOf(false) }

    LaunchedEffect(vault.githubUpdateRepo) {
        if (vault.githubUpdateRepo.isNotBlank() || GitHubAutoUpdater.DEFAULT_GITHUB_REPO.isNotBlank()) {
            otaUpdater.checkLatestRelease(vault).getOrNull()?.let { rel ->
                availableOtaRelease = rel
                otaDismissedForSession = false
            }
        }
    }

    var musicController by remember { mutableStateOf<MediaController?>(null) }
    DisposableEffect(Unit) {
        val token = SessionToken(context, ComponentName(context, MusicPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({ runCatching { musicController = future.get() } }, MoreExecutors.directExecutor())
        onDispose { musicController?.release() }
    }

    fun refreshEverything() {
        scope.launch {
            loadingCatalogs = true
            val (smbVids, smbTracks) = smbManager.scanLanArchive(vault.smbShares)
            lanVideos = smbVids
            val lanNames = smbVids.map { it.title }

            val builtInRows = tmdbPlatformEngine.fetchBuiltInPlatformSections(vault, lanNames)
            val addonRows = debridEngine.fetchAllCatalogSections(vault, lanNames)
            val allRows = builtInRows + addonRows
            catalogSections = allRows
            if (heroItem == null) {
                heroItem = allRows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
            }
            loadingCatalogs = false

            val allM3u = vault.m3uUrls.flatMap { m3uParser.parseM3uUrl(it) }
            liveChannels = allM3u.filter { it.categoryType != "MUSIC" }
            val radioTracks = allM3u.filter { it.categoryType == "MUSIC" }.mapIndexed { i, e ->
                MusicTrack("radio_$i", e.name, e.group, "M3U Radyo", e.logo, e.url, "M3U")
            }
            val onlinePlaylists = vault.musicPlaylistUrls.flatMap { m3uParser.fetchOnlineMusicPlaylist(it) }
            musicTracks = smbTracks + onlinePlaylists + radioTracks
        }
    }

    LaunchedEffect(vault) {
        onEnsureQrPortal { refreshEverything() }
        refreshEverything()
    }

    var streamFetchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun loadItemStreams(item: CatalogItem, season: Int = 1, episode: Int = 1) {
        streamFetchJob?.cancel()
        selectedItem = item
        itemStreams = emptyList()
        resolvingStreamMsg = null
        loadingStreams = true
        streamFetchJob = scope.launch {
            val tmdbNumericId = when {
                item.id.startsWith("tmdb:") -> item.id.removePrefix("tmdb:").substringBefore(":").trim()
                item.imdbId.startsWith("tmdb:") -> item.imdbId.removePrefix("tmdb:").substringBefore(":").trim()
                else -> ""
            }

            val (origTitle, tmdbImdb) = if (!item.imdbId.startsWith("tt") && tmdbNumericId.isNotBlank()) {
                kotlinx.coroutines.withTimeoutOrNull(2200L) {
                    tmdbPlatformEngine.fetchOriginalTitleAndImdb("tmdb:$tmdbNumericId", item.type, vault)
                } ?: ("" to "")
            } else ("" to "")

            val fastImdb = when {
                item.imdbId.startsWith("tt") -> item.imdbId
                tmdbImdb.startsWith("tt") -> tmdbImdb
                else -> kotlinx.coroutines.withTimeoutOrNull(2200L) {
                    debridEngine.ensureImdbId(item, vault)
                }.orEmpty()
            }

            val updatedItem = if (fastImdb.isNotBlank()) item.copy(imdbId = fastImdb) else item
            selectedItem = updatedItem

            val cleanKey = updatedItem.title.take(6)
            val matchingLan = lanVideos.filter { it.title.contains(cleanKey, ignoreCase = true) }

            val liveMap = java.util.concurrent.ConcurrentHashMap<String, StreamSource>()
            matchingLan.forEach { liveMap[it.url] = it }
            if (liveMap.isNotEmpty()) {
                itemStreams = liveMap.values.sortedBy { it.priority }
            }

            fun mergeAndPublish(batch: List<StreamSource>) {
                var changed = false
                batch.forEach { s ->
                    if (liveMap.putIfAbsent(s.url, s) == null) changed = true
                }
                if (changed) {
                    itemStreams = liveMap.values.sortedBy { it.priority }
                }
            }

            val hasDebridAccount = vault.torBoxApiKey.isNotBlank() || vault.realDebridToken.isNotBlank() ||
                vault.addonUrls.isNotEmpty() || vault.nuvioPluginUrls.isNotEmpty()

            kotlinx.coroutines.coroutineScope {
                val cloudJob = launch {
                    if (fastImdb.startsWith("tt") && hasDebridAccount) {
                        debridEngine.fetchAllStreamsProgressive(
                            vault = vault,
                            type = updatedItem.type,
                            imdbId = fastImdb,
                            itemTitle = updatedItem.title,
                            season = season,
                            episode = episode,
                            onBatchReady = { batch -> mergeAndPublish(batch) }
                        )
                    }
                }
                val freeJob = launch {
                    freeJsonEngine.searchFreeStreamsProgressive(
                        context = context,
                        item = updatedItem,
                        tmdbNumericId = tmdbNumericId,
                        originalTitle = origTitle,
                        season = season,
                        episode = episode,
                        onPartialFound = { batch -> mergeAndPublish(batch) }
                    )
                }
                cloudJob.join()
                freeJob.join()
            }
            itemStreams = liveMap.values.sortedBy { it.priority }
            loadingStreams = false
        }
    }

    // ÜST BARSIZ, OTOMATİK GİZLENEN ALT PLAYER (HİBRİT TR DUBLAJ + SES DİLİ & ALTYAZI DİLİ SEÇİMLİ)
    if (activeSession != null) {
        val sess = activeSession!!
        val altTrDubSources = remember(itemStreams, sess.streamUrl) {
            itemStreams.filter { it.isTurkishDub && it.url != sess.streamUrl }
        }
        val hasNextInQueue = sess.currentQueueIndex + 1 < sess.fallbackQueue.size

        fun trySwitchNextInSession(reason: String) {
            val nextIndex = sess.currentQueueIndex + 1
            if (nextIndex >= sess.fallbackQueue.size) {
                activeSession = null
                resolvingStreamMsg = "⚠ $reason"
                return
            }
            scope.launch {
                var switched = false
                for (idx in nextIndex until sess.fallbackQueue.size) {
                    val nextCand = sess.fallbackQueue[idx]
                    val baseTitle = sess.title.substringBefore("•").trim()
                    if (nextCand.url.startsWith("embed://")) {
                        activeSession = sess.copy(
                            streamUrl = nextCand.url,
                            title = "$baseTitle • ${nextCand.badge}",
                            headers = nextCand.headers,
                            isKnownTurkishDub = nextCand.isTurkishDub,
                            currentQueueIndex = idx
                        )
                        switched = true
                        break
                    } else {
                        val (resUrl, _) = debridEngine.resolveStreamUrlOnDemand(nextCand, vault)
                        if (!resUrl.isNullOrBlank()) {
                            activeSession = sess.copy(
                                streamUrl = resUrl,
                                title = "$baseTitle • ${nextCand.badge}",
                                headers = nextCand.headers,
                                isKnownTurkishDub = nextCand.isTurkishDub,
                                currentQueueIndex = idx
                            )
                            switched = true
                            break
                        }
                    }
                }
                if (!switched) {
                    activeSession = null
                    resolvingStreamMsg = "⚠ Yedek kaynaklar da yanıt vermedi ($reason)"
                }
            }
        }

        if (sess.streamUrl.startsWith("embed://")) {
            val realEmbedPage = sess.streamUrl.removePrefix("embed://")
            val ref = sess.headers["Referer"] ?: "https://google.com/"
            WebEmbedCinemaPlayer(
                embedUrl = realEmbedPage,
                refererUrl = ref,
                title = sess.title,
                hasNextSource = hasNextInQueue,
                onUpgradeToExoPlayer = { directM3u8, capturedHeaders ->
                    activeSession = sess.copy(
                        streamUrl = directM3u8,
                        headers = capturedHeaders
                    )
                },
                onSwitchNextSource = {
                    trySwitchNextInSession("Ücretsiz sunucu yanıt vermedi")
                },
                onExit = {
                    activeSession = null
                }
            )
        } else {
            ModernCinemaPlayer(
            streamUrl = sess.streamUrl,
            title = sess.title,
            imdbId = sess.imdbId,
            mediaType = sess.mediaType,
            headers = sess.headers,
            vault = vault,
            aiSubEngine = aiSubEngine,
            isKnownTurkishDubStream = sess.isKnownTurkishDub,
            initialPositionMs = sess.resumePositionMs,
            alternativeTrDubStreams = altTrDubSources,
            onSwitchToTrDubSource = { trSrc, savedPosMs ->
                scope.launch {
                    val (resolvedUrl, _) = debridEngine.resolveStreamUrlOnDemand(trSrc, vault)
                    if (!resolvedUrl.isNullOrBlank()) {
                        activeSession = sess.copy(
                            streamUrl = resolvedUrl,
                            title = "${sess.title.substringBefore("•").trim()} • ${trSrc.badge}",
                            headers = trSrc.headers,
                            isKnownTurkishDub = true,
                            resumePositionMs = savedPosMs
                        )
                    }
                }
            },
            onSaveDubVoicePref = { pref ->
                vaultStore.update { it.copy(preferredDubVoice = pref) }
            },
            createPlayer = { hdrs -> createNovaExoPlayer(context, hdrs) },
            onStreamFailed = { err -> trySwitchNextInSession(err) },
            onBack = { activeSession = null }
        )
        }
    
        return@SuprimeNovaTvRoot
    }

    if (currentTab == NovaTab.LIVE_TV && selectedItem == null) {
        LaunchedEffect(Unit) { musicController?.pause() }
        IptvThreeColumnScreen(
            channels = liveChannels,
            favoriteUrls = vault.favoriteChannelUrls,
            onToggleFavorite = { url ->
                vaultStore.update { cur ->
                    val nextFavs = if (url in cur.favoriteChannelUrls) cur.favoriteChannelUrls - url else cur.favoriteChannelUrls + url
                    cur.copy(favoriteChannelUrls = nextFavs)
                }
            },
            createPlayer = { createNovaExoPlayer(context) },
            onBackToMenu = { currentTab = NovaTab.HOME }
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF060814))) {
        heroItem?.backdrop?.takeIf { it.isNotEmpty() }?.let { bgUrl ->
            val bgReq = remember(bgUrl) {
                ImageRequest.Builder(context).data(bgUrl).size(1280, 720).crossfade(false).build()
            }
            AsyncImage(
                model = bgReq,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color(0xF5060814), Color(0xD9060814), Color(0x99060814))
                        )
                    )
            )
        }

        Row(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .width(248.dp)
                    .fillMaxHeight()
                    .background(Color(0xDE0B0F1E))
                    .padding(vertical = 18.dp, horizontal = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    ) {
                        SuprimeNovaLogoMark(modifier = Modifier.size(32.dp))
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Row { Text("Dream", color = Color(0xFFFF1E38), fontSize = 18.sp, fontWeight = FontWeight.Black); Text("Tv", color = Color(0xFF9333EA), fontSize = 18.sp, fontWeight = FontWeight.Black) }
                            Text("v${BuildConfig.VERSION_NAME.substringBefore("-")} • CinemaPro • OtoOTA", color = Color(0xFF22D3EE), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    NovaTab.entries.forEach { tab ->
                        NovaMenuButton(
                            label = tab.title,
                            selected = currentTab == tab,
                            onClick = {
                                selectedItem = null
                                currentTab = tab
                            }
                        )
                    }
                }

                nowPlayingTrack?.let { trk ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF1E1B4B))
                            .padding(10.dp)
                    ) {
                        Text("♫ Arka Planda Çalıyor", color = Color(0xFF22D3EE), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        Text(trk.title, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(trk.artist, color = Color(0xFFCBD5E1), fontSize = 11.sp, maxLines = 1)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(22.dp)
            ) {
                if (availableOtaRelease != null && !otaDismissedForSession) {
                    val rel = availableOtaRelease!!
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xEB112239))
                            .border(1.5.dp, Color(0xFF22D3EE), RoundedCornerShape(12.dp))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "🚀 Yeni Güncelleme Hazır: ${rel.releaseTitle} (Yapı #${rel.remoteVersionCode})",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                            val subInfo = when {
                                otaBannerNotice != null -> otaBannerNotice!!
                                otaDownloadPct >= 0 -> "GitHub üzerinden APK indiriliyor... %$otaDownloadPct"
                                rel.changelog.isNotBlank() -> rel.changelog
                                else -> "Ayarlarınız silinmeden doğrudan üzerine güncellenir."
                            }
                            Text(subInfo, color = Color(0xFF34D399), fontSize = 12.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        if (otaDownloadPct in 0..99) {
                            CircularProgressIndicator(
                                color = Color(0xFF22D3EE),
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(28.dp)
                            )
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PlayerChipButton("⬇ Şimdi İndir & Kur", isSelected = true) {
                                    otaBannerNotice = null
                                    otaDownloadPct = 0
                                    scope.launch {
                                        val dlRes = otaUpdater.downloadUpdateApk(context, rel, vault) { pct ->
                                            otaDownloadPct = pct
                                        }
                                        otaDownloadPct = -1
                                        dlRes.onSuccess { apkFile ->
                                            val warn = otaUpdater.launchApkInstaller(context, apkFile)
                                            otaBannerNotice = warn ?: "✓ Kurulum ekranı açıldı, kumandayla 'Yükle / Güncelle'ye basın."
                                        }.onFailure { err ->
                                            otaBannerNotice = "⚠ İndirme hatası: ${err.localizedMessage}"
                                        }
                                    }
                                }
                                PlayerChipButton("Sonra") {
                                    otaDismissedForSession = true
                                }
                            }
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                if (selectedItem != null) {
                    UnifiedSourceSelectionScreen(
                        hasDebridConfigured = vault.torBoxApiKey.isNotBlank() || vault.realDebridToken.isNotBlank(),
                        item = selectedItem!!,
                        season = selectedSeason,
                        episode = selectedEpisode,
                        onSeasonEpisodeChange = { s, e ->
                            selectedSeason = s
                            selectedEpisode = e
                            loadItemStreams(selectedItem!!, s, e)
                        },
                        streams = itemStreams,
                        loading = loadingStreams,
                        resolvingMsg = resolvingStreamMsg,
                        onSelectSource = { src ->
                            scope.launch {
                                val sameCategoryPool = itemStreams.filter {
                                    val srcIsFree = src.url.startsWith("embed://") || src.badge.contains("ÜCRETSİZ", true) || src.badge.contains("YEREL", true)
                                    val candIsFree = it.url.startsWith("embed://") || it.badge.contains("ÜCRETSİZ", true) || it.badge.contains("YEREL", true)
                                    srcIsFree == candIsFree
                                }.ifEmpty { itemStreams }

                                val startIdx = sameCategoryPool.indexOfFirst { it.url == src.url }.coerceAtLeast(0)
                                val orderedQueue = sameCategoryPool.drop(startIdx) + sameCategoryPool.take(startIdx)

                                var launched = false
                                for ((qIdx, candidate) in orderedQueue.withIndex()) {
                                    if (qIdx > 0) {
                                        resolvingStreamMsg = "⚠ Önceki kaynak açılmadı -> ${candidate.badge} ile devam ediliyor..."
                                    } else {
                                        resolvingStreamMsg = "⏳ ${candidate.badge} akışı hazırlanıyor..."
                                    }

                                    if (candidate.url.startsWith("embed://")) {
                                        resolvingStreamMsg = null
                                        musicController?.pause()
                                        activeSession = ActivePlaybackSession(
                                            streamUrl = candidate.url,
                                            title = "${selectedItem!!.title} • ${candidate.badge}",
                                            imdbId = selectedItem!!.imdbId,
                                            mediaType = selectedItem!!.type,
                                            headers = candidate.headers,
                                            isKnownTurkishDub = candidate.isTurkishDub,
                                            fallbackQueue = orderedQueue,
                                            currentQueueIndex = qIdx
                                        )
                                        launched = true
                                        break
                                    }

                                    val (resolvedUrl, _) = debridEngine.resolveStreamUrlOnDemand(candidate, vault)
                                    if (!resolvedUrl.isNullOrBlank()) {
                                        resolvingStreamMsg = null
                                        musicController?.pause()
                                        activeSession = ActivePlaybackSession(
                                            streamUrl = resolvedUrl,
                                            title = "${selectedItem!!.title} • ${candidate.badge}",
                                            imdbId = selectedItem!!.imdbId,
                                            mediaType = selectedItem!!.type,
                                            headers = candidate.headers,
                                            isKnownTurkishDub = candidate.isTurkishDub,
                                            fallbackQueue = orderedQueue,
                                            currentQueueIndex = qIdx
                                        )
                                        launched = true
                                        break
                                    }
                                }
                                if (!launched) {
                                    resolvingStreamMsg = "⚠ Denenen kaynaklar şu an yanıt vermedi, başka sekme deneyin."
                                }
                            }
                        },
                        onBack = { selectedItem = null }
                    )
                } else {
                    when (currentTab) {
                        NovaTab.SEARCH -> {
                            SearchCatalogScreen(
                                debridEngine = debridEngine,
                                vault = vault,
                                localVideoTitles = lanVideos.map { it.title },
                                onFocusPoster = { heroItem = it },
                                onOpenItem = {
                                    selectedSeason = 1; selectedEpisode = 1
                                    loadItemStreams(it, 1, 1)
                                }
                            )
                        }

                        NovaTab.HOME -> {
                            MultiSectionCatalogShowcase(
                                hero = heroItem,
                                sections = catalogSections,
                                loading = loadingCatalogs,
                                showPlatformFilterBar = true,
                                onFocusPoster = { heroItem = it },
                                onOpenItem = {
                                    selectedSeason = 1; selectedEpisode = 1
                                    loadItemStreams(it, 1, 1)
                                },
                                onOpenAddonsTab = { currentTab = NovaTab.ADDONS }
                            )
                        }

                        NovaTab.CINEMA -> {
                            MultiSectionCatalogShowcase(
                                hero = heroItem,
                                sections = catalogSections,
                                loading = loadingCatalogs,
                                showPlatformFilterBar = true,
                                onFocusPoster = { heroItem = it },
                                onOpenItem = {
                                    selectedSeason = 1; selectedEpisode = 1
                                    loadItemStreams(it, 1, 1)
                                },
                                onOpenAddonsTab = { currentTab = NovaTab.ADDONS }
                            )
                        }

                        NovaTab.ADDONS -> {
                            AddonsAndPluginsScreen(
                                vault = vault,
                                vaultStore = vaultStore,
                                nuvioEngine = nuvioEngine,
                                onCatalogChanged = { refreshEverything() }
                            )
                        }

                        NovaTab.LAN_ARCHIVE -> {
                            NasDiscoveryScreen(
                                vault = vault,
                                vaultStore = vaultStore,
                                smbManager = smbManager,
                                onPlayVideo = { url, name ->
                                    musicController?.pause()
                                    activeSession = ActivePlaybackSession(url, name, "", "movie")
                                },
                                onPlayAudio = { url, name ->
                                    val trk = MusicTrack("nas_direct", name, "Ev Arşivi (NAS)", "", "", url, "LAN")
                                    nowPlayingTrack = trk
                                    val mediaItem = MediaItem.Builder()
                                        .setUri(url)
                                        .setMediaMetadata(MediaMetadata.Builder().setTitle(name).setArtist("NAS").build())
                                        .build()
                                    musicController?.setMediaItem(mediaItem)
                                    musicController?.prepare()
                                    musicController?.play()
                                },
                                onSharesUpdated = { refreshEverything() }
                            )
                        }

                        NovaTab.MUSIC -> {
                            MusicCenterScreen(
                                tracks = musicTracks,
                                nowPlaying = nowPlayingTrack,
                                onPlay = { track ->
                                    nowPlayingTrack = track
                                    val mediaItem = MediaItem.Builder()
                                        .setUri(track.streamUrl)
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(track.title)
                                                .setArtist(track.artist)
                                                .build()
                                        )
                                        .build()
                                    musicController?.setMediaItem(mediaItem)
                                    musicController?.prepare()
                                    musicController?.play()
                                },
                                onStop = {
                                    musicController?.pause()
                                    nowPlayingTrack = null
                                }
                            )
                        }

                        NovaTab.VAULT -> {
                            AccountAndAiVaultScreen(
                                vault = vault,
                                vaultStore = vaultStore,
                                nuvioEngine = nuvioEngine,
                                otaUpdater = otaUpdater,
                                onUpdateFound = { rel ->
                                    availableOtaRelease = rel
                                    otaDismissedForSession = false
                                },
                                onRefreshRequested = { refreshEverything() }
                            )
                        }

                        NovaTab.LIVE_TV -> {}
                    }
                }
                }
            }
        }
    }
}

@Composable
fun MultiSectionCatalogShowcase(
    hero: CatalogItem?,
    sections: List<CatalogRowSection>,
    loading: Boolean,
    showPlatformFilterBar: Boolean,
    onFocusPoster: (CatalogItem) -> Unit,
    onOpenItem: (CatalogItem) -> Unit,
    onOpenAddonsTab: () -> Unit
) {
    var selectedFilter by remember { mutableStateOf("TUMU") }

    val filterOptions = listOf(
        "TUMU" to "✦ Tüm Kataloglar",
        "APPLE_TV" to " Apple TV+",
        "NETFLIX" to "Netflix",
        "DISNEY" to "Disney+",
        "PRIME" to "Prime Video",
        "MAX" to "Max (HBO)",
        "MOVIE" to "Sadece Filmler",
        "SERIES" to "Sadece Diziler",
        "EKLENTI" to "Özel Eklenti Katalogları"
    )

    val filteredSections = remember(sections, selectedFilter) {
        when (selectedFilter) {
            "TUMU" -> sections
            "MOVIE" -> sections.filter { it.mediaType == "movie" }
            "SERIES" -> sections.filter { it.mediaType == "series" }
            else -> sections.filter { it.platformTag == selectedFilter }
        }
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (showPlatformFilterBar) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Kataloglar & Dijital Platformlar (${filteredSections.size} Bölüm)",
                            color = Color.White,
                            fontSize = 23.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        PlayerChipButton("🧩 Eklenti & Katalog Yönet") { onOpenAddonsTab() }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(filterOptions) { (key, label) ->
                            val isSelected = selectedFilter == key
                            PlayerChipButton(
                                label = if (isSelected) "✓ $label" else label,
                                isSelected = isSelected
                            ) { selectedFilter = key }
                        }
                    }
                }
            }
        } else {
            item {
                hero?.let {
                    Column(modifier = Modifier.fillMaxWidth(0.80f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(it.title, color = Color.White, fontSize = 29.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (it.platformBadge.isNotEmpty()) {
                                Text(
                                    text = it.platformBadge,
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFF7C3AED))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            if (it.inLocalArchive) {
                                Text(
                                    text = "NAS ARŞİVİNDE",
                                    color = Color(0xFF060814),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Black,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFF34D399))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = listOfNotNull(
                                it.year.takeIf { y -> y.isNotEmpty() },
                                it.rating.takeIf { r -> r.isNotEmpty() }?.let { r -> "★ $r" },
                                "Apple TV+ • Netflix • Disney+ • Nuvio Eklentileri"
                            ).joinToString("   •   "),
                            color = Color(0xFF22D3EE),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(it.description, color = Color(0xFFCBD5E1), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (loading && filteredSections.isEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(color = Color(0xFF22D3EE), modifier = Modifier.size(26.dp))
                    Text("Yüklü eklentilerdeki tüm platform katalogları kısım kısım yükleniyor...", color = Color(0xFFCBD5E1))
                }
            }
        } else if (filteredSections.isEmpty()) {
            item {
                Text(
                    "Bu filtrede katalog bulunamadı. Sol menüdeki '🧩 Eklentiler & Pluginler' sekmesinden tek tıkla katalog paketi ekleyebilirsiniz.",
                    color = Color(0xFF94A3B8)
                )
            }
        } else {
            items(filteredSections, key = { it.id }) { sec ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(sec.title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = sec.addonName,
                            color = Color(0xFF22D3EE),
                            fontSize = 11.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(Color(0xFF162038))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(sec.items) { item ->
                            NovaPosterCard(item = item, onFocus = { onFocusPoster(item) }, onClick = { onOpenItem(item) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SearchCatalogScreen(
    debridEngine: DualDebridAddonEngine,
    vault: NovaVaultConfig,
    localVideoTitles: List<String>,
    onFocusPoster: (CatalogItem) -> Unit,
    onOpenItem: (CatalogItem) -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<CatalogItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Film & Dizi Ara (Tüm Platformlar + Nuvio + NAS + Debrid)", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Film veya dizi adı yazın...") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Box(modifier = Modifier.width(150.dp)) {
                NovaMenuButton(
                    label = "⌕ Ara",
                    selected = true,
                    onClick = {
                        searching = true
                        scope.launch {
                            val tmdbHits = TmdbPlatformCatalogEngine().searchTmdb(query, vault, localVideoTitles)
                            val addonHits = debridEngine.searchGlobalCatalog(query, vault, localVideoTitles)
                            results = (tmdbHits + addonHits).distinctBy { it.title.lowercase() }
                            searching = false
                        }
                    }
                )
            }
        }

        if (searching) {
            CircularProgressIndicator(color = Color(0xFF22D3EE))
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                items(results) { item ->
                    NovaPosterCard(item = item, onFocus = { onFocusPoster(item) }, onClick = { onOpenItem(item) })
                }
            }
        }
    }
}

@Composable
fun NovaMenuButton(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> Color(0xFF7C3AED)
        selected -> Color(0xFF1E2642)
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Text(
            text = label,
            color = if (focused || selected) Color.White else Color(0xFF94A3B8),
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp,
            maxLines = 1
        )
    }
}

@Composable
fun NovaPosterCard(item: CatalogItem, onFocus: () -> Unit, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .width(138.dp)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocus()
            }
            .focusable()
            .clickable { onClick() }
    ) {
        Box {
            val context = LocalContext.current
            val posterRequest = remember(item.poster) {
                ImageRequest.Builder(context)
                    .data(item.poster)
                    .size(280, 420)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = posterRequest,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .height(202.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .border(
                        width = if (focused) 3.dp else 0.dp,
                        color = if (focused) Color(0xFF22D3EE) else Color.Transparent,
                        shape = RoundedCornerShape(12.dp)
                    )
                    .background(Color(0xFF161E31))
            )
            if (item.platformBadge.isNotEmpty()) {
                Text(
                    text = item.platformBadge,
                    color = Color.White,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xCC0F172A))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
            if (item.inLocalArchive) {
                Text(
                    text = "NAS",
                    color = Color(0xFF060814),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xFF34D399))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = item.title,
            color = if (focused) Color.White else Color(0xFF94A3B8),
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun NovaActionRowCard(title: String, badge: String, badgeColor: Color = Color(0xFF22D3EE), onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) Color(0xFF2B2563) else Color(0xFF13192E))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color(0xFF22D3EE) else Color(0xFF253052),
                shape = RoundedCornerShape(12.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = badge,
            color = Color(0xFF060814),
            fontSize = 11.sp,
            fontWeight = FontWeight.ExtraBold,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(badgeColor)
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(title, color = Color.White, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun UnifiedSourceSelectionScreen(
    hasDebridConfigured: Boolean = true,
    item: CatalogItem,
    season: Int,
    episode: Int,
    onSeasonEpisodeChange: (Int, Int) -> Unit,
    streams: List<StreamSource>,
    loading: Boolean,
    resolvingMsg: String?,
    onSelectSource: (StreamSource) -> Unit,
    onBack: () -> Unit
) {
    BackHandler { onBack() }

    val freeStreams = remember(streams) {
        streams.filter { s ->
            val b = s.badge.uppercase()
            b.contains("ÜCRETSİZ") || b.contains("UCRETSIZ") || b.contains("FREE") || b.contains("EV") || b.contains("NAS")
        }
    }
    val debridStreams = remember(streams) {
        streams.filterNot { s ->
            val b = s.badge.uppercase()
            b.contains("ÜCRETSİZ") || b.contains("UCRETSIZ") || b.contains("FREE") || b.contains("EV") || b.contains("NAS")
        }
    }

    var selectedSourceTab by remember(item.id, hasDebridConfigured) { mutableStateOf(if (hasDebridConfigured) "DEBRID" else "FREE") }
    var userManuallyPickedTab by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(freeStreams.size, debridStreams.size) {
        if (!userManuallyPickedTab && debridStreams.isEmpty() && freeStreams.isNotEmpty()) {
            selectedSourceTab = "FREE"
        }
    }

    val displayedStreams = if (selectedSourceTab == "FREE") freeStreams else debridStreams

    Column(modifier = Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PlayerChipButton("← Geri") { onBack() }
            Text(item.title, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(4.dp))
        Text(item.description, color = Color(0xFFCBD5E1), fontSize = 13.sp, maxLines = 2)

        if (item.type == "series") {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Sezon / Bölüm:", color = Color(0xFF22D3EE), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                PlayerChipButton("Sezon -") { if (season > 1) onSeasonEpisodeChange(season - 1, 1) }
                Text("S$season", color = Color.White, fontWeight = FontWeight.ExtraBold)
                PlayerChipButton("Sezon +") { onSeasonEpisodeChange(season + 1, 1) }
                Spacer(Modifier.width(8.dp))
                PlayerChipButton("Bölüm -") { if (episode > 1) onSeasonEpisodeChange(season, episode - 1) }
                Text("B$episode", color = Color.White, fontWeight = FontWeight.ExtraBold)
                PlayerChipButton("Bölüm +") { onSeasonEpisodeChange(season, episode + 1) }
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val instantBest = displayedStreams.firstOrNull() ?: streams.firstOrNull()
            if (instantBest != null) {
                PlayerChipButton(
                    label = "▶ Hemen Oynat (${instantBest.badge})",
                    isSelected = true
                ) {
                    onSelectSource(instantBest)
                }
            }

            PlayerChipButton(
                label = "⚡ Debrid & TorBox (${debridStreams.size})",
                isSelected = selectedSourceTab == "DEBRID"
            ) {
                userManuallyPickedTab = true
                selectedSourceTab = "DEBRID"
            }

            PlayerChipButton(
                label = "🟢 Ücretsiz & Yerel (${freeStreams.size})",
                isSelected = selectedSourceTab == "FREE"
            ) {
                userManuallyPickedTab = true
                selectedSourceTab = "FREE"
            }

            if (loading) {
                Spacer(Modifier.width(6.dp))
                CircularProgressIndicator(
                    color = Color(0xFF22D3EE),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        resolvingMsg?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                text = it,
                color = if (it.startsWith("⚠")) Color(0xFFF87171) else Color(0xFF34D399),
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(10.dp))

        if (loading && displayedStreams.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(color = Color(0xFF22D3EE), modifier = Modifier.size(26.dp))
                Text(
                    if (selectedSourceTab == "FREE") "Ücretsiz kaynaklar (kaynaklar.json & açık akışlar) taranıyor..."
                    else "TorBox & Debrid bulut kaynakları getiriliyor...",
                    color = Color(0xFFCBD5E1)
                )
            }
        } else if (displayedStreams.isEmpty()) {
            Text(
                if (selectedSourceTab == "FREE")
                    "Bu içerik için ücretsiz/yerel akış bulunamadı. Üstten '⚡ Debrid & TorBox (${debridStreams.size})' sekmesine geçebilirsiniz."
                else
                    "Debrid kaynağı bulunamadı. Üstten '🟢 Ücretsiz & Yerel (${freeStreams.size})' sekmesine geçebilir veya Kasa'dan TorBox anahtarınızı kontrol edebilirsiniz.",
                color = Color(0xFF94A3B8)
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(displayedStreams) { src ->
                    val bColor = when {
                        src.badge.contains("ÜCRETSİZ") -> Color(0xFF10B981)
                        src.isTurkishDub -> Color(0xFF10B981)
                        src.badge.contains("EV") -> Color(0xFF34D399)
                        src.badge.contains("TORBOX") -> Color(0xFF22D3EE)
                        src.badge.contains("RD") -> Color(0xFFA78BFA)
                        else -> Color(0xFFFBBF24)
                    }
                    NovaActionRowCard(title = src.title, badge = src.badge, badgeColor = bColor, onClick = { onSelectSource(src) })
                }
            }
        }
    }
}

@Composable
fun MusicCenterScreen(
    tracks: List<MusicTrack>,
    nowPlaying: MusicTrack?,
    onPlay: (MusicTrack) -> Unit,
    onStop: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Müzik Platformu & NAS Hi-Fi Ses Arşivi", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
            if (nowPlaying != null) {
                Box(modifier = Modifier.width(190.dp)) {
                    NovaMenuButton(label = "■ Müziği Durdur", selected = true, onClick = onStop)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (tracks.isEmpty()) {
            Text(
                "NAS cihazınızı '🖥 Ev Arşivim (NAS)' sekmesinden bağladığınızda FLAC/MP3 müzikleriniz buraya otomatik gelir.",
                color = Color(0xFF94A3B8)
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(tracks) { trk ->
                    NovaActionRowCard(title = "${trk.title} — ${trk.artist}", badge = trk.sourceType, onClick = { onPlay(trk) })
                }
            }
        }
    }
}

@Composable
fun AccountAndAiVaultScreen(
    vault: NovaVaultConfig,
    vaultStore: VaultStore,
    nuvioEngine: NuvioSyncEngine,
    otaUpdater: GitHubAutoUpdater,
    onUpdateFound: (OtaReleaseInfo) -> Unit,
    onRefreshRequested: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val ip = remember { SuprimeNovaQrPortal.findLocalIpAddress() }
    val portalUrl = "http://$ip:8765"
    val qrBitmap = remember(portalUrl) { createQrBitmap(portalUrl, 340) }

    var showNuvioDialog by remember { mutableStateOf(false) }
    var showKeysDialog by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf(vault.nuvioSyncStatus) }

    var nuvioEmail by remember(vault.nuvioEmail) { mutableStateOf(vault.nuvioEmail) }
    var nuvioPass by remember { mutableStateOf("") }
    var nuvioBackend by remember(vault.nuvioBackendUrl) { mutableStateOf(vault.nuvioBackendUrl) }

    var torboxInput by remember(vault.torBoxApiKey) { mutableStateOf(vault.torBoxApiKey) }
    var rdInput by remember(vault.realDebridToken) { mutableStateOf(vault.realDebridToken) }
    var geminiInput by remember(vault.geminiApiKey) { mutableStateOf(vault.geminiApiKey) }
    var githubRepoInput by remember(vault.githubUpdateRepo) { mutableStateOf(vault.githubUpdateRepo) }
    var m3uInput by remember { mutableStateOf("") }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(26.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (qrBitmap != null) {
            Image(
                bitmap = qrBitmap.asImageBitmap(),
                contentDescription = "SuprimeNova QR",
                modifier = Modifier
                    .size(220.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(12.dp)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.weight(1f)) {
            Text("Nuvio Hesabı & AI Kasası", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
            Text("Telefonunuzla QR kodu okutun veya tarayıcıdan şu adrese girip hesaplarınızı yönetin:", color = Color(0xFFCBD5E1), fontSize = 13.sp)
            Text(portalUrl, color = Color(0xFF22D3EE), fontSize = 20.sp, fontWeight = FontWeight.Black)

            Text(
                text = "• Nuvio: ${vault.nuvioEmail.ifEmpty { "Giriş Yapılmadı" }}  |  Eklenti: ${vault.addonUrls.size}  |  Plugin: ${vault.nuvioPluginUrls.size}",
                color = Color(0xFF38BDF8),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text("• TorBox: ${if (vault.torBoxApiKey.isNotEmpty()) "Aktif ⚡" else "Eklenmedi"}  |  Real-Debrid: ${if (vault.realDebridToken.isNotEmpty()) "Aktif ⚡" else "Eklenmedi"}", color = Color(0xFF34D399), fontSize = 13.sp)
            Text("• IPTV M3U: ${vault.m3uUrls.size}  |  Bağlı NAS Klasörü: ${vault.smbShares.size}", color = Color(0xFFA78BFA), fontSize = 13.sp)

            if (statusNotice.isNotBlank()) {
                Text(statusNotice, color = Color(0xFFFFC107), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }

            Text(
                text = "• Kurulu Sürüm: v${BuildConfig.VERSION_NAME} (Yapı #${BuildConfig.VERSION_CODE})  |  GitHub OTA: ${vault.githubUpdateRepo.ifEmpty { GitHubAutoUpdater.DEFAULT_GITHUB_REPO.ifEmpty { "Ayarlanmadı" } }}",
                color = Color(0xFF34D399),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(modifier = Modifier.width(235.dp)) {
                    NovaMenuButton("☁ Nuvio Hesabı Giriş", true) { showNuvioDialog = true }
                }
                Box(modifier = Modifier.width(215.dp)) {
                    NovaMenuButton("✎ Debrid / GitHub / AI", false) { showKeysDialog = true }
                }
                Box(modifier = Modifier.width(215.dp)) {
                    NovaMenuButton("🚀 Güncelleme Kontrol", false) {
                        statusNotice = "⏳ GitHub üzerinden yeni sürüm kontrol ediliyor..."
                        scope.launch {
                            val res = otaUpdater.checkLatestRelease(vault)
                            res.onSuccess { rel ->
                                if (rel != null) {
                                    statusNotice = "🚀 Yeni sürüm bulundu: ${rel.releaseTitle}! Üstteki çubuktan kurabilirsiniz."
                                    onUpdateFound(rel)
                                } else {
                                    statusNotice = "✓ Uygulamanız güncel (v${BuildConfig.VERSION_NAME})."
                                }
                            }.onFailure { err ->
                                statusNotice = "⚠ ${err.localizedMessage}"
                            }
                        }
                    }
                }
            }
            if (vault.nuvioAccessToken.isNotEmpty()) {
                Box(modifier = Modifier.width(265.dp)) {
                    NovaMenuButton("↻ Nuvio Eklenti & Plugin Yenile", false) {
                        statusNotice = "⏳ Nuvio bulutundan eklentiler ve pluginler çekiliyor..."
                        scope.launch {
                            val res = nuvioEngine.fetchAddonsAndPluginsWithToken(vault.nuvioBackendUrl, "", vault.nuvioAccessToken)
                            statusNotice = res.message
                            if (res.success) {
                                vaultStore.update { cur ->
                                    cur.copy(
                                        addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                                        nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct(),
                                        nuvioSyncStatus = res.message
                                    )
                                }
                                onRefreshRequested()
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNuvioDialog) {
        AlertDialog(
            onDismissRequest = { showNuvioDialog = false },
            title = { Text("☁ Nuvio Hesabıyla Giriş & Eklenti/Plugin Çekme") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = nuvioEmail, onValueChange = { nuvioEmail = it }, label = { Text("Nuvio E-posta") }, singleLine = true)
                    OutlinedTextField(
                        value = nuvioPass,
                        onValueChange = { nuvioPass = it },
                        label = { Text("Nuvio Şifre") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                    OutlinedTextField(value = nuvioBackend, onValueChange = { nuvioBackend = it }, label = { Text("Nuvio Sunucu (https://api.nuvio.tv)") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    showNuvioDialog = false
                    statusNotice = "⏳ Nuvio hesabına giriş yapılıyor ve tüm eklenti/pluginler çekiliyor..."
                    scope.launch {
                        val res = nuvioEngine.loginAndSyncNuvio(nuvioEmail, nuvioPass, nuvioBackend)
                        statusNotice = res.message
                        if (res.success) {
                            vaultStore.update { cur ->
                                cur.copy(
                                    nuvioEmail = nuvioEmail.trim(),
                                    nuvioBackendUrl = nuvioBackend.trim(),
                                    nuvioAccessToken = res.accessToken,
                                    nuvioSyncStatus = res.message,
                                    addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                                    nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct()
                                )
                            }
                            onRefreshRequested()
                        }
                    }
                }) { Text("Giriş Yap & Senkronize Et") }
            },
            dismissButton = {
                TextButton(onClick = { showNuvioDialog = false }) { Text("İptal") }
            }
        )
    }

    if (showKeysDialog) {
        AlertDialog(
            onDismissRequest = { showKeysDialog = false },
            title = { Text("Debrid, M3U IPTV & Gemini AI Anahtarları") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = torboxInput, onValueChange = { torboxInput = it }, label = { Text("TorBox API Key") }, singleLine = true)
                    OutlinedTextField(value = rdInput, onValueChange = { rdInput = it }, label = { Text("Real-Debrid API Token") }, singleLine = true)
                    OutlinedTextField(value = m3uInput, onValueChange = { m3uInput = it }, label = { Text("Yeni M3U IPTV URL Ekle") }, singleLine = true)
                    OutlinedTextField(value = geminiInput, onValueChange = { geminiInput = it }, label = { Text("Gemini AI API Key") }, singleLine = true)
                    OutlinedTextField(value = githubRepoInput, onValueChange = { githubRepoInput = it }, label = { Text("GitHub OTA Depo (kullaniciadi/SuprimeNova)") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    vaultStore.update {
                        it.copy(
                            torBoxApiKey = torboxInput.trim(),
                            realDebridToken = rdInput.trim(),
                            geminiApiKey = geminiInput.trim(),
                            githubUpdateRepo = githubRepoInput.trim(),
                            m3uUrls = if (m3uInput.isNotBlank()) (it.m3uUrls + m3uInput.trim()).distinct() else it.m3uUrls
                        )
                    }
                    m3uInput = ""
                    showKeysDialog = false
                    onRefreshRequested()
                }) { Text("Kaydet") }
            },
            dismissButton = {
                TextButton(onClick = { showKeysDialog = false }) { Text("İptal") }
            }
        )
    }
}

@Composable
fun PlayerChipButton(label: String, isSelected: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    focused -> Color(0xFF7C3AED)
                    isSelected -> Color(0xFF0E7490)
                    else -> Color(0xFF1E293B)
                }
            )
            .border(1.dp, if (focused || isSelected) Color(0xFF22D3EE) else Color(0xFF334155), RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

fun createQrBitmap(content: String, size: Int): Bitmap? {
    return runCatching {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
        bmp
    }.getOrNull()
}
