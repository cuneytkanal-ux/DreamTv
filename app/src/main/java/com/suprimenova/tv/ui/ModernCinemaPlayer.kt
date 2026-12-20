package com.suprimenova.tv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.suprimenova.tv.ai.NovaSubtitleAndGeminiEngine
import com.suprimenova.tv.model.NovaVaultConfig
import com.suprimenova.tv.model.StreamSource
import com.suprimenova.tv.network.ExternalDubAudioHit
import com.suprimenova.tv.network.ExternalTurkishDubFinder
import com.suprimenova.tv.model.SubtitleCue
import com.suprimenova.tv.model.SubtitleTrackInfo
import com.suprimenova.tv.player.SmartTurkishDubbingController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class EmbeddedTrackOption(
    val id: String,
    val label: String,
    val languageCode: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean
)

@Composable
fun ModernCinemaPlayer(
    streamUrl: String,
    title: String,
    imdbId: String,
    mediaType: String,
    headers: Map<String, String>,
    vault: NovaVaultConfig,
    aiSubEngine: NovaSubtitleAndGeminiEngine,
    isKnownTurkishDubStream: Boolean = false,
    initialPositionMs: Long = 0L,
    alternativeTrDubStreams: List<StreamSource> = emptyList(),
    onSwitchToTrDubSource: (StreamSource, Long) -> Unit = { _, _ -> },
    onSaveDubVoicePref: (String) -> Unit = {},
    createPlayer: (Map<String, String>) -> ExoPlayer,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rootFocusRequester = remember { FocusRequester() }
    val playBtnFocusRequester = remember { FocusRequester() }

    var controlsVisible by remember { mutableStateOf(true) }
    var lastInteractionTick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }

    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var playerErrorMsg by remember { mutableStateOf<String?>(null) }
    var ioRetryCount by remember { mutableIntStateOf(0) }

    var audioTracks by remember { mutableStateOf<List<EmbeddedTrackOption>>(emptyList()) }
    var embeddedSubTracks by remember { mutableStateOf<List<EmbeddedTrackOption>>(emptyList()) }
    var onlineSubs by remember { mutableStateOf<List<SubtitleTrackInfo>>(emptyList()) }
    var loadingOnlineSubs by remember { mutableStateOf(false) }
    var selectedOnlineSubId by remember { mutableStateOf<String?>(null) }
    var activeExternalCues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var activeSubLanguage by remember { mutableStateOf("tr") }
    var subtitlesEnabled by remember { mutableStateOf(true) }
    var usingEmbeddedSub by remember { mutableStateOf(false) }
    var syncOffsetMs by remember { mutableLongStateOf(0L) }
    var toastBanner by remember { mutableStateOf<String?>(null) }
    var liveDubEnabled by remember(streamUrl) { mutableStateOf(false) }
    var autoDubEvaluated by remember(streamUrl) { mutableStateOf(false) }
    var selectedVoicePref by remember { mutableStateOf(vault.preferredDubVoice) }

    fun touchInteraction() {
        controlsVisible = true
        lastInteractionTick = System.currentTimeMillis()
    }

    fun cleanLanguageTitle(lang: String?, rawLabel: String?, index: Int): String {
        val code = lang?.lowercase()?.trim().orEmpty()
        val prettyLang = when (code) {
            "tr", "tur", "turkish" -> "🇹🇷 Türkçe"
            "en", "eng", "english" -> "🇬🇧 İngilizce"
            "de", "ger", "deu" -> "🇩🇪 Almanca"
            "fr", "fre", "fra" -> "🇫🇷 Fransızca"
            "es", "spa" -> "🇪🇸 İspanyolca"
            "it", "ita" -> "🇮🇹 İtalyanca"
            "ru", "rus" -> "🇷🇺 Rusça"
            "ja", "jpn" -> "🇯🇵 Japonca"
            "ko", "kor" -> "🇰🇷 Korece"
            "ar", "ara" -> "🇸🇦 Arapça"
            "pt", "por" -> "🇵🇹 Portekizce"
            "nl", "dut", "nld" -> "🇳🇱 Felemenkçe"
            "pl", "pol" -> "🇵🇱 Lehçe"
            "hi", "hin" -> "🇮🇳 Hintçe"
            "zh", "chi", "zho" -> "🇨🇳 Çince"
            "und", "" -> "🎬 Orijinal Dil"
            else -> runCatching {
                Locale(code).getDisplayLanguage(Locale("tr", "TR")).takeIf { it.isNotBlank() }
            }.getOrNull() ?: code.uppercase()
        }

        val safeShortHint = rawLabel?.trim()?.takeIf { lbl ->
            lbl.length in 2..24 &&
                lbl.count { it == '.' } < 2 &&
                !lbl.contains("2160p", true) &&
                !lbl.contains("1080p", true) &&
                !lbl.contains("bluray", true) &&
                !lbl.contains("remux", true) &&
                !lbl.equals(lang, true)
        }
        return if (safeShortHint != null) "$prettyLang ($safeShortHint)" else "$prettyLang — Kanal #${index + 1}"
    }

    fun refreshTracksFromPlayer(player: ExoPlayer) {
        runCatching {
            val tracks: Tracks = player.currentTracks
            val aList = mutableListOf<EmbeddedTrackOption>()
            val sList = mutableListOf<EmbeddedTrackOption>()

            tracks.groups.forEachIndexed { gIdx, group ->
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        for (tIdx in 0 until group.length) {
                            val fmt = group.getTrackFormat(tIdx)
                            val ch = when {
                                fmt.channelCount >= 8 -> "7.1 Surround"
                                fmt.channelCount >= 6 -> "5.1 Surround"
                                fmt.channelCount == 2 -> "Stereo"
                                else -> ""
                            }
                            val codec = when {
                                fmt.sampleMimeType?.contains("eac3") == true -> "Dolby Digital+"
                                fmt.sampleMimeType?.contains("ac3") == true -> "Dolby AC3"
                                fmt.sampleMimeType?.contains("truehd") == true -> "TrueHD"
                                fmt.sampleMimeType?.contains("dts") == true -> "DTS"
                                fmt.sampleMimeType?.contains("aac") == true -> "AAC"
                                else -> ""
                            }
                            val baseName = cleanLanguageTitle(fmt.language, fmt.label, aList.size)
                            val fullLabel = listOf(baseName, ch, codec).filter { it.isNotEmpty() }.joinToString(" • ")
                            aList.add(
                                EmbeddedTrackOption(
                                    id = "aud_${gIdx}_$tIdx",
                                    label = fullLabel,
                                    languageCode = fmt.language.orEmpty(),
                                    groupIndex = gIdx,
                                    trackIndex = tIdx,
                                    isSelected = group.isTrackSelected(tIdx)
                                )
                            )
                        }
                    }
                    C.TRACK_TYPE_TEXT -> {
                        for (tIdx in 0 until group.length) {
                            val fmt = group.getTrackFormat(tIdx)
                            val baseName = cleanLanguageTitle(fmt.language, fmt.label, sList.size)
                            sList.add(
                                EmbeddedTrackOption(
                                    id = "sub_${gIdx}_$tIdx",
                                    label = "$baseName (Gömülü)",
                                    languageCode = fmt.language.orEmpty(),
                                    groupIndex = gIdx,
                                    trackIndex = tIdx,
                                    isSelected = group.isTrackSelected(tIdx)
                                )
                            )
                        }
                    }
                }
            }
            audioTracks = aList
            embeddedSubTracks = sList
        }
    }

    var dubControllerRef by remember { mutableStateOf<SmartTurkishDubbingController?>(null) }

    val exoPlayer = remember(streamUrl) {
        createPlayer(headers).apply {
            trackSelectionParameters = trackSelectionParameters
                .buildUpon()
                .setPreferredTextLanguage("tr")
                .build()

            addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    refreshTracksFromPlayer(this@apply)
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                    if (!playing) {
                        dubControllerRef?.stopImmediately()
                    } else {
                        playerErrorMsg = null
                        ioRetryCount = 0
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        dubControllerRef?.stopImmediately()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    isBuffering = playbackState == Player.STATE_BUFFERING
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (ioRetryCount < 3) {
                        ioRetryCount += 1
                        val resumePos = currentPosition.coerceAtLeast(0L)
                        scope.launch {
                            delay(800L * ioRetryCount)
                            runCatching {
                                prepare()
                                if (resumePos > 1000L) seekTo(resumePos)
                                playWhenReady = true
                            }
                        }
                    } else {
                        playerErrorMsg = "Bağlantı kesildi (${error.errorCodeName}) — Alternatif kaynağı seçebilirsiniz."
                        controlsVisible = true
                    }
                }
            })
            if (initialPositionMs > 1500L) {
                setMediaItem(MediaItem.fromUri(streamUrl), initialPositionMs)
            } else {
                setMediaItem(MediaItem.fromUri(streamUrl))
            }
            prepare()
            playWhenReady = true
        }
    }

    val dubController = remember(exoPlayer) {
        SmartTurkishDubbingController(context, exoPlayer).apply {
            applyVoicePreference(selectedVoicePref)
        }.also { dubControllerRef = it }
    }

    DisposableEffect(exoPlayer) {
        onDispose {
            runCatching { dubController.release() }
            runCatching { exoPlayer.release() }
        }
    }

    val extDubFinder = remember { ExternalTurkishDubFinder() }
    var externalStudioHits by remember(imdbId, title) { mutableStateOf<List<ExternalDubAudioHit>>(emptyList()) }
    var searchingStudioDubs by remember(imdbId, title) { mutableStateOf(true) }
    var activeStudioHitId by remember(streamUrl) { mutableStateOf<String?>(null) }

    LaunchedEffect(imdbId, title) {
        searchingStudioDubs = true
        externalStudioHits = extDubFinder.searchExternalTurkishDubs(imdbId, title, mediaType)
        searchingStudioDubs = false
    }

    LaunchedEffect(activeStudioHitId) {
        while (activeStudioHitId != null) {
            dubController.syncExternalStudioDubTick()
            delay(420L)
        }
    }

    // 3 KATMANLI AKILLI TÜRKÇE DUBLAJ MOTORU:
    // 1. Gömülü TR ses kanalı varsa zorla seçer (DUAL dosyalarda İngilizcede kalmasını önler).
    // 2. Yoksa dışarıdan bulunan Stüdyo TR Dublaj sesini (dublaj_kaynaklari) 4K görüntünün üzerine bağlar.
    // 3. Hiçbir stüdyo dublajı yoksa Yapay Zeka Canlı Türkçe Dublajı otomatik devreye sokar!
    LaunchedEffect(audioTracks, activeExternalCues, externalStudioHits, searchingStudioDubs, streamUrl) {
        if (!autoDubEvaluated && !searchingStudioDubs) {
            delay(900L)
            refreshTracksFromPlayer(exoPlayer)
            val embeddedTr = audioTracks.firstOrNull {
                val c = it.languageCode.lowercase()
                c == "tr" || c == "tur" || c == "turkish" || it.label.contains("Türkçe", ignoreCase = true)
            } ?: if ((isKnownTurkishDubStream || title.contains("DUAL", true)) && audioTracks.size >= 2) {
                // Bazı DUAL riplerde 1. kanal 'en', 2. kanal dil kodu girilmemiş ('und') Türkçe dublajdır!
                audioTracks.firstOrNull { !it.languageCode.lowercase().startsWith("en") }
            } else null

            autoDubEvaluated = true
            activeStudioHitId = null
            liveDubEnabled = false
            dubController.detachExternalStudioDub()
            dubController.stopAiDubbingOnly()
            exoPlayer.volume = 1.0f
            subtitlesEnabled = true

            if (embeddedTr != null) {
                runCatching {
                    val grp = exoPlayer.currentTracks.groups.getOrNull(embeddedTr.groupIndex)
                    if (grp != null && embeddedTr.trackIndex < grp.length) {
                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, embeddedTr.trackIndex))
                            .build()
                        refreshTracksFromPlayer(exoPlayer)
                    }
                }
                toastBanner = "Gömülü Türkçe Ses + Altyazı Hazır"
            }
        }
    }

    BackHandler {
        when {
            showAudioDialog -> showAudioDialog = false
            showSubtitleDialog -> showSubtitleDialog = false
            controlsVisible -> controlsVisible = false
            else -> onBack()
        }
    }

    LaunchedEffect(controlsVisible, lastInteractionTick, showAudioDialog, showSubtitleDialog, isPlaying) {
        if (controlsVisible && !showAudioDialog && !showSubtitleDialog && isPlaying) {
            delay(4500)
            if (System.currentTimeMillis() - lastInteractionTick >= 4300) {
                controlsVisible = false
                runCatching { rootFocusRequester.requestFocus() }
            }
        }
    }

    LaunchedEffect(controlsVisible, showAudioDialog, showSubtitleDialog) {
        if (controlsVisible && !showAudioDialog && !showSubtitleDialog) {
            delay(45)
            runCatching { playBtnFocusRequester.requestFocus() }
        } else if (!controlsVisible) {
            runCatching { rootFocusRequester.requestFocus() }
        }
    }

    // Film başlar başlamaz altyazıları ara:
    // 1. Önce Türkçe SRT indir
    // 2. Türkçe SRT yoksa İngilizce SRT indir ve Gemini AI ile canlı Türkçe dublaj/altyazıya çevir
    // 3. Hiç altyazı yoksa Gemini AI ile video sesinden Türkçe SRT üret!
    LaunchedEffect(imdbId, title, streamUrl) {
        loadingOnlineSubs = true
        val found = aiSubEngine.searchSubtitles(imdbId, mediaType, vault, titleFallback = title)
        onlineSubs = found
        loadingOnlineSubs = false

        val firstTr = found.firstOrNull { it.language == "tr" }
        val firstEn = found.firstOrNull { it.language == "en" }

        if (firstTr != null) {
            val parsed = aiSubEngine.downloadAndParseSrt(firstTr.downloadUrl)
            if (parsed.isNotEmpty()) {
                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                usingEmbeddedSub = false
                subtitlesEnabled = true
                selectedOnlineSubId = firstTr.id
                activeSubLanguage = "tr"
                activeExternalCues = parsed
            }
        } else if (firstEn != null) {
            val parsedEn = aiSubEngine.downloadAndParseSrt(firstEn.downloadUrl)
            if (parsedEn.isNotEmpty()) {
                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                usingEmbeddedSub = false
                subtitlesEnabled = true
                selectedOnlineSubId = firstEn.id
                activeSubLanguage = "en"
                activeExternalCues = parsedEn
                if (vault.geminiApiKey.isNotBlank() && vault.autoAiTranslateSubs) {
                    toastBanner = "✦ Türkçe altyazı bulunamadı -> İngilizce altyazı Gemini AI ile Türkçeye çevriliyor..."
                }
            }
        } else if (vault.geminiApiKey.isNotBlank()) {
            val generated = aiSubEngine.generateSubtitlesFromStreamWithGemini(streamUrl, vault)
            if (generated.isNotEmpty()) {
                usingEmbeddedSub = false
                subtitlesEnabled = true
                activeSubLanguage = "tr"
                activeExternalCues = generated
                toastBanner = "✦ Gemini AI video sesinden Türkçe dublaj metni üretti!"
            }
        }
    }

    // İngilizce altyazı yüklendiyse izlenen saniyenin ilerisini Gemini AI ile anlık dublaj Türkçesine çevir!
    val translatedWindowAnchors = remember(streamUrl, selectedOnlineSubId) { ConcurrentHashMap.newKeySet<Int>() }
    LaunchedEffect(activeSubLanguage, selectedOnlineSubId, liveDubEnabled, vault.geminiApiKey) {
        if (activeSubLanguage == "en" && vault.geminiApiKey.isNotBlank()) {
            while (true) {
                val nowPos = exoPlayer.currentPosition - syncOffsetMs
                val upcomingWindow = activeExternalCues.filter {
                    it.endMs >= nowPos && it.startMs <= nowPos + 60_000L
                }.take(15)

                val anchor = upcomingWindow.firstOrNull()?.index
                if (anchor != null && translatedWindowAnchors.add(anchor)) {
                    val trMap = aiSubEngine.translateWindowForLiveDubbing(upcomingWindow, vault)
                    if (trMap.isNotEmpty()) {
                        activeExternalCues = activeExternalCues.map { orig ->
                            val trLine = trMap[orig.index]
                            if (!trLine.isNullOrBlank()) orig.copy(text = trLine) else orig
                        }
                    }
                }
                delay(4000L)
            }
        }
    }

    LaunchedEffect(toastBanner) {
        if (toastBanner != null) {
            delay(3200)
            toastBanner = null
        }
    }

    val cleanMovieTitle = remember(title) {
        title.substringBefore("•").trim().ifEmpty { title }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocusRequester)
            .focusable()
            .onKeyEvent { event ->
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    val code = event.nativeKeyEvent.keyCode
                    if (!controlsVisible) {
                        when (code) {
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                                exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L))
                                touchInteraction()
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                                exoPlayer.seekTo(exoPlayer.currentPosition + 10_000L)
                                touchInteraction()
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                                touchInteraction()
                                true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                touchInteraction()
                                true
                            }
                            else -> false
                        }
                    } else {
                        lastInteractionTick = System.currentTimeMillis()
                        false
                    }
                } else false
            }
            .clickable {
                if (controlsVisible) controlsVisible = false else touchInteraction()
            }
    ) {
        // 1. Donanım Hızlandırmalı Saf Video Yüzeyi
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    keepScreenOn = true
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Hafif & Yalıtılmış Altyazı + Ön-Bellekli AI Türkçe Dublaj Katmanı
        if ((subtitlesEnabled || liveDubEnabled) && !usingEmbeddedSub && activeExternalCues.isNotEmpty()) {
            IsolatedSubtitleOverlay(
                exoPlayer = exoPlayer,
                cues = activeExternalCues,
                syncOffsetMs = syncOffsetMs,
                controlsVisible = controlsVisible,
                showTextOnScreen = subtitlesEnabled,
                liveDubEnabled = liveDubEnabled,
                dubController = dubController,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        if (isBuffering) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier.align(Alignment.Center).size(44.dp)
            )
        }

        (playerErrorMsg ?: toastBanner)?.let { msg ->
            Text(
                text = msg,
                color = if (playerErrorMsg != null) Color(0xFFF87171) else Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xCC0F172A))
                    .padding(horizontal = 18.dp, vertical = 8.dp)
            )
        }

        // 3. IMG_5075 SADE İKON TABANLI MODERN ALT OYNATICI & SAĞ ÜST SAAT
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            IsolatedPlayerHudOverlay(
                exoPlayer = exoPlayer,
                movieTitle = cleanMovieTitle,
                isPlaying = isPlaying,
                subtitlesEnabled = subtitlesEnabled,
                liveDubActive = liveDubEnabled || activeStudioHitId != null,
                playBtnFocusRequester = playBtnFocusRequester,
                onUserInteract = { touchInteraction() },
                onTogglePlay = {
                    touchInteraction()
                    if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                },
                onOpenSubtitles = {
                    touchInteraction()
                    refreshTracksFromPlayer(exoPlayer)
                    showSubtitleDialog = true
                },
                onOpenAudio = {
                    touchInteraction()
                    refreshTracksFromPlayer(exoPlayer)
                    showAudioDialog = true
                },
                onSeekDelta = { deltaMs ->
                    touchInteraction()
                    exoPlayer.seekTo((exoPlayer.currentPosition + deltaMs).coerceAtLeast(0L))
                },
                onExit = onBack
            )
        }

        // 4. SES SİMGESİNE TIKLANDIĞINDA AÇILAN HİBRİT SES & TR DUBLAJ SEÇİM PENCERESİ
        if (showAudioDialog) {
            AlertDialog(
                onDismissRequest = { showAudioDialog = false; touchInteraction() },
                containerColor = Color(0xF20E1322),
                titleContentColor = Color.White,
                textContentColor = Color.White,
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.VolumeUp, contentDescription = null, tint = Color(0xFF22D3EE))
                        Text("Ses Dili & Hibrit Türkçe Dublaj", fontWeight = FontWeight.ExtraBold, fontSize = 19.sp)
                    }
                },
                text = {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 390.dp)) {
                        item {
                            TrackMenuOptionRow(
                                label = "🎬 Varsayılan Orijinal Ses (Yapay / Harici Dublajı Kapat)",
                                selected = !liveDubEnabled && activeStudioHitId == null
                            ) {
                                runCatching {
                                    activeStudioHitId = null
                                    liveDubEnabled = false
                                    dubController.detachExternalStudioDub()
                                    dubController.stopAiDubbingOnly()
                                    dubController.stopImmediately()
                                    exoPlayer.volume = 1.0f
                                    val origTrack = audioTracks.firstOrNull {
                                        val c = it.languageCode.lowercase()
                                        c.startsWith("en") || c == "und" || c.isBlank()
                                    } ?: audioTracks.firstOrNull()
                                    if (origTrack != null) {
                                        val grp = exoPlayer.currentTracks.groups.getOrNull(origTrack.groupIndex)
                                        if (grp != null && origTrack.trackIndex < grp.length) {
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                                .setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, origTrack.trackIndex))
                                                .build()
                                        }
                                    } else {
                                        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                            .buildUpon()
                                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                            .build()
                                    }
                                    refreshTracksFromPlayer(exoPlayer)
                                    toastBanner = "Orijinal Film Sesi Aktif"
                                }
                                showAudioDialog = false
                                touchInteraction()
                            }
                        }

                        if (audioTracks.isNotEmpty()) {
                            items(audioTracks, key = { it.id }) { track ->
                                TrackMenuOptionRow(
                                    label = track.label,
                                    selected = track.isSelected && !liveDubEnabled && activeStudioHitId == null
                                ) {
                                    runCatching {
                                        val group = exoPlayer.currentTracks.groups.getOrNull(track.groupIndex)
                                        if (group != null && track.trackIndex < group.length) {
                                            activeStudioHitId = null
                                            liveDubEnabled = false
                                            dubController.detachExternalStudioDub()
                                            dubController.stopAiDubbingOnly()
                                            dubController.stopImmediately()
                                            exoPlayer.volume = 1.0f
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex))
                                                .build()
                                            refreshTracksFromPlayer(exoPlayer)
                                            toastBanner = "Ses: ${track.label}"
                                        }
                                    }
                                    showAudioDialog = false
                                    touchInteraction()
                                }
                            }
                        }

                        // Dışarıdan Bulunan Harici Stüdyo Türkçe Dublaj Sesleri (4K Görüntüyü Bozmadan Üzerine Binerek Çalar!)
                        if (externalStudioHits.isNotEmpty()) {
                            item {
                                HorizontalDivider(color = Color(0xFF26334D), modifier = Modifier.padding(vertical = 4.dp))
                                Text(
                                    text = "🇹🇷 Dışarıdan Eşleşen Stüdyo Türkçe Dublaj Sesleri (${externalStudioHits.size})",
                                    color = Color(0xFF34D399),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            items(externalStudioHits, key = { it.id }) { hit ->
                                TrackMenuOptionRow(
                                    label = hit.label,
                                    selected = activeStudioHitId == hit.id
                                ) {
                                    activeStudioHitId = hit.id
                                    liveDubEnabled = false
                                    dubController.attachExternalStudioDub(hit)
                                    toastBanner = "🇹🇷 ${hit.label} 4K görüntünün üzerine bağlandı!"
                                    showAudioDialog = false
                                    touchInteraction()
                                }
                            }
                            if (activeStudioHitId != null) {
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Box(modifier = Modifier.weight(1f)) {
                                            TrackMenuOptionRow("Dublaj -250ms", false) {
                                                dubController.studioAudioDelayMs -= 250L
                                                dubController.syncExternalStudioDubTick()
                                                toastBanner = "Dublaj Senkronu: ${dubController.studioAudioDelayMs}ms"
                                            }
                                        }
                                        Box(modifier = Modifier.weight(1f)) {
                                            TrackMenuOptionRow("Dublaj +250ms", false) {
                                                dubController.studioAudioDelayMs += 250L
                                                dubController.syncExternalStudioDubTick()
                                                toastBanner = "Dublaj Senkronu: ${dubController.studioAudioDelayMs}ms"
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Eklentilerde Bulunan Hazır Türkçe Dublajlı Alternatif Akışlar
                        if (alternativeTrDubStreams.isNotEmpty()) {
                            item {
                                HorizontalDivider(color = Color(0xFF26334D), modifier = Modifier.padding(vertical = 4.dp))
                                Text(
                                    text = "🇹🇷 Alternatif Türkçe Dublajlı Video Akışları (${alternativeTrDubStreams.size})",
                                    color = Color(0xFF22D3EE),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            items(alternativeTrDubStreams.take(4)) { trSrc ->
                                TrackMenuOptionRow(
                                    label = "🇹🇷 ${trSrc.title}",
                                    selected = false
                                ) {
                                    val savedPos = exoPlayer.currentPosition.coerceAtLeast(0L)
                                    showAudioDialog = false
                                    activeStudioHitId = null
                                    liveDubEnabled = false
                                    dubController.detachExternalStudioDub()
                                    dubController.stopAiDubbingOnly()
                                    toastBanner = "⏳ Hazır Türkçe Dublaj akışına geçiliyor..."
                                    onSwitchToTrDubSource(trSrc, savedPos)
                                }
                            }
                        }

                        // Yapay Zeka Canlı Türkçe Dublaj + Seslendirmen Seçimi
                        item {
                            HorizontalDivider(color = Color(0xFF26334D), modifier = Modifier.padding(vertical = 4.dp))
                            TrackMenuOptionRow(
                                label = "🤖 Yapay Zeka Canlı Türkçe Dublaj (Otomatik Çeviri + Seslendirme)",
                                selected = liveDubEnabled
                            ) {
                                activeStudioHitId = null
                                dubController.detachExternalStudioDub()
                                liveDubEnabled = !liveDubEnabled
                                if (!liveDubEnabled) {
                                    dubController.stopAiDubbingOnly()
                                    dubController.stopImmediately()
                                    exoPlayer.volume = 1.0f
                                } else if (activeExternalCues.isEmpty()) {
                                    toastBanner = "⏳ Altyazı indiriliyor, birkaç saniye içinde AI Türkçe Dublaj başlayacak..."
                                } else {
                                    toastBanner = "🤖 AI Canlı Türkçe Dublaj Açıldı!"
                                }
                                showAudioDialog = false
                                touchInteraction()
                            }
                        }

                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(modifier = Modifier.weight(1f)) {
                                    TrackMenuOptionRow(
                                        label = "🎙 Erkek (Ahmet)",
                                        selected = selectedVoicePref != "FEMALE"
                                    ) {
                                        activeStudioHitId = null
                                        dubController.detachExternalStudioDub()
                                        selectedVoicePref = "MALE"
                                        dubController.applyVoicePreference("MALE")
                                        onSaveDubVoicePref("MALE")
                                        liveDubEnabled = true
                                        toastBanner = "🎙 AI Seslendirmen: Ahmet (Erkek Neural)"
                                    }
                                }
                                Box(modifier = Modifier.weight(1f)) {
                                    TrackMenuOptionRow(
                                        label = "🎙 Kadın (Emel)",
                                        selected = selectedVoicePref == "FEMALE"
                                    ) {
                                        activeStudioHitId = null
                                        dubController.detachExternalStudioDub()
                                        selectedVoicePref = "FEMALE"
                                        dubController.applyVoicePreference("FEMALE")
                                        onSaveDubVoicePref("FEMALE")
                                        liveDubEnabled = true
                                        toastBanner = "🎙 AI Seslendirmen: Emel (Kadın Neural)"
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showAudioDialog = false; touchInteraction() }) {
                        Text("Kapat", color = Color(0xFF22D3EE), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        // 5. ALTYAZI SİMGESİNE TIKLANDIĞINDA AÇILAN TÜRKÇE İNDİRİLEN & GÖMÜLÜ ALTYAZI SEÇİCİ
        if (showSubtitleDialog) {
            AlertDialog(
                onDismissRequest = { showSubtitleDialog = false; touchInteraction() },
                containerColor = Color(0xF20E1322),
                titleContentColor = Color.White,
                textContentColor = Color.White,
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Subtitles, contentDescription = null, tint = Color(0xFF22D3EE))
                        Text("Altyazı Seçimi (Türkçe & Gömülü)", fontWeight = FontWeight.ExtraBold, fontSize = 19.sp)
                    }
                },
                text = {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 390.dp)) {
                        item {
                            TrackMenuOptionRow(
                                label = "🚫 Altyazı Kapalı",
                                selected = !subtitlesEnabled
                            ) {
                                subtitlesEnabled = false
                                usingEmbeddedSub = false
                                selectedOnlineSubId = null
                                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                    .buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                    .build()
                                toastBanner = "Altyazı yazısı gizlendi"
                                showSubtitleDialog = false
                                touchInteraction()
                            }
                        }

                        item {
                            Text(
                                text = if (loadingOnlineSubs) "⏳ Türkçe Altyazılar İndiriliyor..." else "⬇ İndirilen Türkçe & Online Altyazılar (${onlineSubs.size})",
                                color = Color(0xFF34D399),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }

                        if (onlineSubs.isEmpty() && !loadingOnlineSubs) {
                            item {
                                Text("Online altyazı bulunamadı; aşağıdaki gömülü altyazıları kontrol edin.", color = Color(0xFF94A3B8), fontSize = 12.sp)
                            }
                        } else {
                            items(onlineSubs, key = { it.id }) { sub ->
                                val isChosen = subtitlesEnabled && !usingEmbeddedSub && selectedOnlineSubId == sub.id
                                TrackMenuOptionRow(
                                    label = sub.label,
                                    selected = isChosen
                                ) {
                                    showSubtitleDialog = false
                                    touchInteraction()
                                    toastBanner = "⏳ ${sub.label} yükleniyor..."
                                    scope.launch {
                                        val downloaded = aiSubEngine.downloadAndParseSrt(sub.downloadUrl)
                                        if (downloaded.isNotEmpty()) {
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                                .build()
                                            usingEmbeddedSub = false
                                            subtitlesEnabled = true
                                            selectedOnlineSubId = sub.id
                                            activeSubLanguage = sub.language
                                            syncOffsetMs = 0L
                                            activeExternalCues = downloaded
                                            toastBanner = "✓ ${sub.label} aktif (${downloaded.size} satır)"
                                        } else {
                                            toastBanner = "⚠ Bu altyazı dosyası okunamadı, listedeki diğer Türkçe altyazıyı seçin."
                                        }
                                    }
                                }
                            }
                        }

                        if (embeddedSubTracks.isNotEmpty()) {
                            item {
                                Text(
                                    text = "🎞 Film İçindeki Gömülü Altyazılar",
                                    color = Color(0xFF22D3EE),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                            items(embeddedSubTracks, key = { it.id }) { sub ->
                                TrackMenuOptionRow(
                                    label = sub.label,
                                    selected = subtitlesEnabled && usingEmbeddedSub && sub.isSelected
                                ) {
                                    runCatching {
                                        val group = exoPlayer.currentTracks.groups.getOrNull(sub.groupIndex)
                                        if (group != null && sub.trackIndex < group.length) {
                                            subtitlesEnabled = true
                                            usingEmbeddedSub = true
                                            selectedOnlineSubId = null
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, sub.trackIndex))
                                                .build()
                                            toastBanner = "💬 ${sub.label}"
                                        }
                                    }
                                    showSubtitleDialog = false
                                    touchInteraction()
                                }
                            }
                        }

                        item {
                            HorizontalDivider(color = Color(0xFF26334D), modifier = Modifier.padding(vertical = 6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(modifier = Modifier.weight(1f)) {
                                    TrackMenuOptionRow("Senkron -50ms", false) {
                                        syncOffsetMs -= 50L
                                        toastBanner = "Senkron: ${syncOffsetMs}ms"
                                    }
                                }
                                Box(modifier = Modifier.weight(1f)) {
                                    TrackMenuOptionRow("Sıfırla (${syncOffsetMs}ms)", false) {
                                        syncOffsetMs = 0L
                                    }
                                }
                                Box(modifier = Modifier.weight(1f)) {
                                    TrackMenuOptionRow("Senkron +50ms", false) {
                                        syncOffsetMs += 50L
                                        toastBanner = "Senkron: ${syncOffsetMs}ms"
                                    }
                                }
                            }
                        }

                        if (activeExternalCues.isNotEmpty() && vault.geminiApiKey.isNotBlank()) {
                            item {
                                TrackMenuOptionRow("✦ Seçili Altyazıyı Gemini AI ile Türkçeye Çevir", false) {
                                    showSubtitleDialog = false
                                    scope.launch {
                                        toastBanner = "✦ Gemini AI Türkçe çevirisi başladı..."
                                        aiSubEngine.translateCuesWithGemini(activeExternalCues, vault) {
                                            activeExternalCues = it
                                            activeSubLanguage = "tr"
                                        }
                                        toastBanner = "✦ Gemini AI çevirisi tamamlandı!"
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSubtitleDialog = false; touchInteraction() }) {
                        Text("Kapat", color = Color(0xFF22D3EE), fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
    }
}

@Composable
private fun IsolatedPlayerHudOverlay(
    exoPlayer: ExoPlayer,
    movieTitle: String,
    isPlaying: Boolean,
    subtitlesEnabled: Boolean,
    liveDubActive: Boolean,
    playBtnFocusRequester: FocusRequester,
    onUserInteract: () -> Unit,
    onTogglePlay: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onOpenAudio: () -> Unit,
    onSeekDelta: (Long) -> Unit,
    onExit: () -> Unit
) {
    var currentPosMs by remember { mutableLongStateOf(exoPlayer.currentPosition.coerceAtLeast(0L)) }
    var durationMs by remember { mutableLongStateOf(exoPlayer.duration.coerceAtLeast(0L)) }
    var nowClock by remember { mutableStateOf("") }
    var endClock by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            val dur = exoPlayer.duration.coerceAtLeast(0L)
            currentPosMs = pos
            durationMs = dur
            val now = System.currentTimeMillis()
            nowClock = sdf.format(Date(now))
            endClock = if (dur > pos) sdf.format(Date(now + (dur - pos))) else ""
            delay(500)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            horizontalAlignment = Alignment.End,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 26.dp, end = 34.dp)
        ) {
            Text(nowClock, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            if (endClock.isNotEmpty()) {
                Text("Bitiş saati: $endClock", color = Color(0xFFCBD5E1), fontSize = 11.sp)
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0xAD05070E), Color(0xEB05070E))
                    )
                )
                .padding(horizontal = 36.dp, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = movieTitle,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            var barFocused by remember { mutableStateOf(false) }
            val progress = if (durationMs > 0L) (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .onFocusChanged { barFocused = it.isFocused }
                    .focusable()
                    .onKeyEvent { ev ->
                        if (ev.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                            when (ev.nativeKeyEvent.keyCode) {
                                KeyEvent.KEYCODE_DPAD_LEFT -> { onSeekDelta(-15_000L); true }
                                KeyEvent.KEYCODE_DPAD_RIGHT -> { onSeekDelta(15_000L); true }
                                else -> false
                            }
                        } else false
                    },
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (barFocused) 7.dp else 4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0x88FFFFFF))
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .height(if (barFocused) 7.dp else 4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xFFE53935))
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CirclePlayerIconButton(
                        icon = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Duraklat" else "Oynat",
                        isPrimaryPlayButton = true,
                        focusRequester = playBtnFocusRequester,
                        onFocus = onUserInteract,
                        onClick = onTogglePlay
                    )

                    CirclePlayerIconButton(
                        icon = if (subtitlesEnabled) Icons.Default.Subtitles else Icons.Default.SubtitlesOff,
                        contentDescription = "Altyazılar",
                        activeDot = subtitlesEnabled,
                        onFocus = onUserInteract,
                        onClick = onOpenSubtitles
                    )

                    CirclePlayerIconButton(
                        icon = Icons.Default.VolumeUp,
                        contentDescription = "Ses & Türkçe Dublaj",
                        activeDot = liveDubActive,
                        onFocus = onUserInteract,
                        onClick = onOpenAudio
                    )

                    CirclePlayerIconButton(
                        icon = Icons.Default.Replay10,
                        contentDescription = "10 Saniye Geri",
                        onFocus = onUserInteract,
                        onClick = { onSeekDelta(-10_000L) }
                    )

                    CirclePlayerIconButton(
                        icon = Icons.Default.Forward10,
                        contentDescription = "10 Saniye İleri",
                        onFocus = onUserInteract,
                        onClick = { onSeekDelta(10_000L) }
                    )

                    CirclePlayerIconButton(
                        icon = Icons.Default.Close,
                        contentDescription = "Çıkış",
                        onFocus = onUserInteract,
                        onClick = onExit
                    )
                }

                Text(
                    text = "${formatTimeMs(currentPosMs)} / ${formatTimeMs(durationMs)}",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun IsolatedSubtitleOverlay(
    exoPlayer: ExoPlayer,
    cues: List<SubtitleCue>,
    syncOffsetMs: Long,
    controlsVisible: Boolean,
    showTextOnScreen: Boolean,
    liveDubEnabled: Boolean,
    dubController: SmartTurkishDubbingController,
    modifier: Modifier = Modifier
) {
    var activeLine by remember { mutableStateOf("") }
    var lastCueIdx by remember { mutableIntStateOf(-1) }

    // 22 saniye ilerideki Türkçe replikleri arka planda Neural MP3/WAV olarak önceden hazırla (0 gecikme!)
    LaunchedEffect(cues, syncOffsetMs, liveDubEnabled, dubController.voicePreference) {
        if (liveDubEnabled) {
            while (true) {
                if (exoPlayer.isPlaying) {
                    val adjPos = exoPlayer.currentPosition - syncOffsetMs
                    dubController.preloadUpcomingCues(cues, adjPos)
                }
                delay(1800L)
            }
        }
    }

    LaunchedEffect(cues, syncOffsetMs, liveDubEnabled) {
        while (true) {
            val adjPos = exoPlayer.currentPosition - syncOffsetMs
            val cue = findCueBinary(cues, adjPos)
            val newText = cue?.text.orEmpty()
            if (newText != activeLine) {
                activeLine = newText
            }
            if (liveDubEnabled) {
                if (cue != null && cue.index != lastCueIdx && exoPlayer.isPlaying) {
                    lastCueIdx = cue.index
                    dubController.speakCueNow(cue)
                } else if (cue == null) {
                    dubController.restoreVolumeIfIdle()
                }
            }
            delay(110L)
        }
    }

    if (showTextOnScreen && activeLine.isNotEmpty()) {
        Text(
            text = activeLine,
            color = Color.White,
            fontSize = 25.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            style = TextStyle(
                shadow = Shadow(
                    color = Color.Black,
                    offset = Offset(2f, 2f),
                    blurRadius = 8f
                )
            ),
            modifier = modifier
                .padding(
                    bottom = if (controlsVisible) 142.dp else 44.dp,
                    start = 64.dp,
                    end = 64.dp
                )
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x66000000))
                .padding(horizontal = 14.dp, vertical = 4.dp)
        )
    }
}

private fun findCueBinary(cues: List<SubtitleCue>, posMs: Long): SubtitleCue? {
    var low = 0
    var high = cues.lastIndex
    while (low <= high) {
        val mid = (low + high) ushr 1
        val c = cues[mid]
        when {
            posMs < c.startMs -> high = mid - 1
            posMs > c.endMs -> low = mid + 1
            else -> return c
        }
    }
    return null
}

@Composable
private fun CirclePlayerIconButton(
    icon: ImageVector,
    contentDescription: String,
    isPrimaryPlayButton: Boolean = false,
    activeDot: Boolean = false,
    focusRequester: FocusRequester? = null,
    onFocus: () -> Unit = {},
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val sizeDp = if (isPrimaryPlayButton) 52.dp else 42.dp
    val bgColor = when {
        focused -> Color.White
        isPrimaryPlayButton -> Color(0xE6FFFFFF)
        else -> Color(0x44FFFFFF)
    }
    val iconTint = when {
        focused || isPrimaryPlayButton -> Color(0xFF090D16)
        else -> Color.White
    }
    val reqMod = if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier

    Box(contentAlignment = Alignment.Center) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = reqMod
                .size(sizeDp)
                .clip(CircleShape)
                .background(bgColor)
                .border(
                    width = if (focused) 3.dp else 0.dp,
                    color = if (focused) Color(0xFF22D3EE) else Color.Transparent,
                    shape = CircleShape
                )
                .onFocusChanged {
                    focused = it.isFocused
                    if (it.isFocused) onFocus()
                }
                .focusable()
                .clickable { onClick() }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = iconTint,
                modifier = Modifier.size(if (isPrimaryPlayButton) 28.dp else 22.dp)
            )
        }
        if (activeDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF34D399))
            )
        }
    }
}

@Composable
private fun TrackMenuOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    focused -> Color(0xFF7C3AED)
                    selected -> Color(0xFF0E7490)
                    else -> Color(0xFF182036)
                }
            )
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color(0xFF22D3EE) else Color(0xFF2D3A5C),
                shape = RoundedCornerShape(10.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = if (selected || focused) FontWeight.ExtraBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null, tint = Color(0xFF34D399), modifier = Modifier.size(18.dp))
        }
    }
}

private fun formatTimeMs(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
