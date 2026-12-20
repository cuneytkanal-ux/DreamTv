package com.suprimenova.tv.player

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.suprimenova.tv.model.SubtitleCue
import com.suprimenova.tv.network.ExternalDubAudioHit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class SmartTurkishDubbingController(
    private val context: Context,
    private val mainPlayer: ExoPlayer
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cacheDir = File(context.cacheDir, "nova_dub_v66_cache").apply { mkdirs() }
    private val renderedFiles = ConcurrentHashMap<Int, File>()
    private val renderingIds = ConcurrentHashMap.newKeySet<Int>()
    private val pendingWavJobs = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    // ÖNEMLİ: handleAudioFocus = false -> Ana 4K video oynatıcı ile ses odağı kavgasını tamamen önler!
    private val speechAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
        .build()

    private val dubPlayer: ExoPlayer = ExoPlayer.Builder(context)
        .setAudioAttributes(speechAttrs, /* handleAudioFocus = */ false)
        .build()

    private var studioDubPlayer: ExoPlayer? = null
    var activeExternalStudioDub: ExternalDubAudioHit? = null
        private set
    var studioAudioDelayMs: Long = 0L

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    var voicePreference: String = "AUTO"
        private set

    init {
        dubPlayer.volume = 1.0f
        dubPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && activeExternalStudioDub == null) {
                    mainPlayer.volume = 1.0f
                }
            }
        })

        runCatching {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val res = tts?.setLanguage(Locale("tr", "TR"))
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.setLanguage(Locale.getDefault())
                    }
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            if (utteranceId?.startsWith("live_") == true && activeExternalStudioDub == null) {
                                mainHandler.post { mainPlayer.volume = 0.18f }
                            }
                        }

                        override fun onDone(utteranceId: String?) {
                            if (utteranceId != null) {
                                pendingWavJobs.remove(utteranceId)?.complete(true)
                                if (utteranceId.startsWith("live_") && activeExternalStudioDub == null) {
                                    mainHandler.post { mainPlayer.volume = 1.0f }
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (utteranceId != null) {
                                pendingWavJobs.remove(utteranceId)?.complete(false)
                                if (utteranceId.startsWith("live_") && activeExternalStudioDub == null) {
                                    mainHandler.post { mainPlayer.volume = 1.0f }
                                }
                            }
                        }
                    })
                    applyVoicePreference(voicePreference)
                    ttsReady = true
                }
            }
        }
    }

    /**
     * Dışarıdan bulunan stüdyo Türkçe dublaj akışını 4K görüntünün üzerine kilitler.
     * Ana videonun kendi İngilizce sesi 0f yapılır, harici Türkçe ses senkron çalar!
     */
    fun attachExternalStudioDub(hit: ExternalDubAudioHit) {
        stopAiDubbingOnly()
        releaseStudioDubPlayer()

        activeExternalStudioDub = hit
        studioAudioDelayMs = hit.audioDelayMs

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(hit.headers["User-Agent"] ?: "Mozilla/5.0 (Linux; Android 13) Chrome/124.0.0.0")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(30_000)
            .apply {
                if (hit.headers.isNotEmpty()) {
                    setDefaultRequestProperties(hit.headers)
                }
            }

        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, httpFactory))

        val extPlayer = ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ false
            )
            .build()

        extPlayer.trackSelectionParameters = extPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setPreferredAudioLanguage("tr")
            .build()

        val targetPos = (mainPlayer.currentPosition - studioAudioDelayMs).coerceAtLeast(0L)
        extPlayer.setMediaItem(MediaItem.fromUri(hit.url), targetPos)
        extPlayer.volume = 1.0f
        extPlayer.prepare()
        extPlayer.playWhenReady = mainPlayer.isPlaying

        studioDubPlayer = extPlayer
        mainPlayer.volume = 0f
    }

    fun detachExternalStudioDub() {
        activeExternalStudioDub = null
        releaseStudioDubPlayer()
        mainPlayer.volume = 1.0f
    }

    fun syncExternalStudioDubTick() {
        val ext = studioDubPlayer ?: return
        if (activeExternalStudioDub == null) return

        if (mainPlayer.volume > 0.01f) {
            mainPlayer.volume = 0f
        }

        val shouldPlay = mainPlayer.isPlaying && mainPlayer.playbackState == Player.STATE_READY
        if (ext.playWhenReady != shouldPlay) {
            ext.playWhenReady = shouldPlay
        }

        if (shouldPlay && ext.playbackState == Player.STATE_READY) {
            val expectedExtPos = (mainPlayer.currentPosition - studioAudioDelayMs).coerceAtLeast(0L)
            val drift = abs(ext.currentPosition - expectedExtPos)
            if (drift > 420L) {
                ext.seekTo(expectedExtPos)
            }
        }
    }

    fun applyVoicePreference(pref: String) {
        voicePreference = pref
        val engine = tts
        if (engine != null) {
            runCatching {
                if (pref == "FEMALE") engine.setPitch(1.12f) else engine.setPitch(0.95f)
                val trVoices = engine.voices?.filter {
                    it.locale.language.equals("tr", ignoreCase = true)
                }.orEmpty().sortedByDescending { it.quality }

                if (trVoices.isNotEmpty()) {
                    val chosen: Voice = when (pref) {
                        "FEMALE" -> trVoices.firstOrNull {
                            it.name.contains("female", true) || it.name.contains("tmf", true) || it.name.contains("emel", true)
                        } ?: trVoices.last()
                        else -> trVoices.firstOrNull {
                            it.name.contains("male", true) || it.name.contains("tmg", true) || it.name.contains("ahmet", true)
                        } ?: trVoices.first()
                    }
                    engine.voice = chosen
                }
            }
        }
        renderedFiles.clear()
        renderingIds.clear()
    }

    suspend fun preloadUpcomingCues(cues: List<SubtitleCue>, currentPosMs: Long) {
        if (activeExternalStudioDub != null) return
        val upcoming = cues.filter {
            it.endMs >= currentPosMs &&
                it.startMs <= currentPosMs + 24_000L &&
                !renderedFiles.containsKey(it.index)
        }.take(6)

        for (cue in upcoming) {
            if (!renderingIds.add(cue.index)) continue
            try {
                val cleanText = stripUntranslatedNoise(cue.text)
                if (cleanText.isNotEmpty()) {
                    val file = synthesizeBestTurkishAudio(cue.index, cleanText)
                    if (file != null && file.exists() && file.length() > 160L) {
                        renderedFiles[cue.index] = file
                    }
                }
            } finally {
                renderingIds.remove(cue.index)
            }
        }
    }

    private suspend fun synthesizeBestTurkishAudio(cueIndex: Int, text: String): File? = withContext(Dispatchers.IO) {
        val mp3Out = File(cacheDir, "gtts_${cueIndex}_${voicePreference}_${text.hashCode()}.mp3")
        if (mp3Out.exists() && mp3Out.length() > 160L) return@withContext mp3Out

        val mp3Bytes = withTimeoutOrNull(5_500L) {
            fetchGoogleTurkishTtsMp3(text)
        }
        if (mp3Bytes != null && mp3Bytes.size > 160) {
            mp3Out.writeBytes(mp3Bytes)
            return@withContext mp3Out
        }

        val wavOut = File(cacheDir, "sys_${cueIndex}_${voicePreference}_${text.hashCode()}.wav")
        if (wavOut.exists() && wavOut.length() > 160L) return@withContext wavOut
        if (synthesizeSystemWav(cueIndex, text, wavOut)) return@withContext wavOut
        null
    }

    private fun fetchGoogleTurkishTtsMp3(text: String): ByteArray? {
        return runCatching {
            val safeChunk = text.take(195)
            val encoded = URLEncoder.encode(safeChunk, "UTF-8")
            val urls = listOf(
                "https://translate.googleapis.com/translate_tts?ie=UTF-8&q=$encoded&tl=tr&client=tw-ob",
                "https://translate.google.com/translate_tts?ie=UTF-8&q=$encoded&tl=tr&client=gtx"
            )
            for (u in urls) {
                val req = Request.Builder()
                    .url(u)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/126.0.0.0 Safari/537.36")
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    if (res.isSuccessful) {
                        val bytes = res.body?.bytes()
                        if (bytes != null && bytes.size > 160) return bytes
                    }
                }
            }
            null
        }.getOrNull()
    }

    private suspend fun synthesizeSystemWav(cueIndex: Int, text: String, outFile: File): Boolean {
        val engine = tts ?: return false
        if (!ttsReady) return false
        val uttId = "synth_${cueIndex}_${System.nanoTime()}"
        val deferred = CompletableDeferred<Boolean>()
        pendingWavJobs[uttId] = deferred
        val res = engine.synthesizeToFile(text, Bundle(), outFile, uttId)
        if (res != TextToSpeech.SUCCESS) {
            pendingWavJobs.remove(uttId)
            return false
        }
        return withTimeoutOrNull(4_500L) { deferred.await() } == true && outFile.exists()
    }

    fun speakCueNow(cue: SubtitleCue) {
        if (activeExternalStudioDub != null) return
        val cleanText = stripUntranslatedNoise(cue.text)
        if (cleanText.isEmpty()) return

        val slotMs = (cue.endMs - cue.startMs).coerceAtLeast(900L)
        val estSpeechMs = (cleanText.length.coerceAtLeast(6) / 14.0f) * 1000f
        val adaptiveSpeed = if (estSpeechMs > slotMs) {
            (estSpeechMs / slotMs).coerceIn(1.05f, 1.25f)
        } else {
            1.04f
        }
        val pitchFactor = if (voicePreference == "FEMALE") 1.06f else 0.96f

        mainPlayer.volume = 0.18f
        val cachedFile = renderedFiles[cue.index]
        if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 160L) {
            dubPlayer.stop()
            dubPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(cachedFile)))
            dubPlayer.playbackParameters = PlaybackParameters(adaptiveSpeed, pitchFactor)
            dubPlayer.volume = 1.0f
            dubPlayer.prepare()
            dubPlayer.play()
        } else if (ttsReady) {
            tts?.setSpeechRate(adaptiveSpeed)
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            tts?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, "live_${cue.index}")
        } else {
            val fallbackUrl = "https://translate.googleapis.com/translate_tts?ie=UTF-8&q=${URLEncoder.encode(cleanText.take(190), "UTF-8")}&tl=tr&client=tw-ob"
            dubPlayer.stop()
            dubPlayer.setMediaItem(MediaItem.fromUri(fallbackUrl))
            dubPlayer.playbackParameters = PlaybackParameters(adaptiveSpeed, pitchFactor)
            dubPlayer.volume = 1.0f
            dubPlayer.prepare()
            dubPlayer.play()
        }
    }

    fun restoreVolumeIfIdle() {
        if (activeExternalStudioDub != null) return
        if (!dubPlayer.isPlaying && tts?.isSpeaking != true && mainPlayer.volume < 0.99f) {
            mainPlayer.volume = 1.0f
        }
    }

    fun stopAiDubbingOnly() {
        dubPlayer.stop()
        runCatching { tts?.stop() }
        if (activeExternalStudioDub == null) {
            mainPlayer.volume = 1.0f
        }
    }

    fun stopImmediately() {
        if (activeExternalStudioDub != null) {
            val ext = studioDubPlayer ?: return
            ext.seekTo((mainPlayer.currentPosition - studioAudioDelayMs).coerceAtLeast(0L))
            ext.playWhenReady = mainPlayer.isPlaying
            mainPlayer.volume = 0f
        } else {
            stopAiDubbingOnly()
        }
    }

    private fun releaseStudioDubPlayer() {
        runCatching {
            studioDubPlayer?.stop()
            studioDubPlayer?.release()
        }
        studioDubPlayer = null
    }

    fun release() {
        activeExternalStudioDub = null
        releaseStudioDubPlayer()
        stopAiDubbingOnly()
        dubPlayer.release()
        runCatching { tts?.shutdown() }
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun stripUntranslatedNoise(raw: String): String {
        return raw.replace("\n", " ")
            .replace(Regex("\\[[^\\]]*\\]"), "")
            .replace(Regex("\\([^)]*\\)"), "")
            .replace("♪", "")
            .trim()
    }
}
