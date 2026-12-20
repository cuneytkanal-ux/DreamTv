package com.suprimenova.tv.network

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.suprimenova.tv.model.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

data class EmbedTarget(
    val name: String,
    val pageUrl: String,
    val refererOrigin: String
)

class WebViewStreamSniffer(private val appContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val adDomains = listOf(
        "doubleclick", "googlesyndication", "popads", "adsterra",
        "exoclick", "propellerads", "histats", "yandex", "analytics"
    )

    private fun isPlayableMediaUrl(url: String): Boolean {
        val low = url.lowercase()
        if (!low.startsWith("http")) return false
        if (adDomains.any { low.contains(it) }) return false
        if (low.contains(".vtt") || low.contains(".srt") || low.contains(".jpg") ||
            low.contains(".png") || low.contains(".gif") || low.contains(".svg") ||
            low.contains(".css") || low.contains(".woff")
        ) return false

        return low.contains(".m3u8") ||
            low.contains(".mp4") ||
            low.contains("/master.txt") ||
            low.contains("/playlist.m3u8") ||
            low.contains("mpegurl") ||
            (low.contains("/hls/") && !low.endsWith(".js") && !low.endsWith(".ts"))
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffSingleEmbed(target: EmbedTarget, timeoutMs: Long = 7500L): StreamSource? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                var webViewRef: WebView? = null
                var completed = false

                fun cleanupAndFinish(result: StreamSource?) {
                    if (completed) return
                    completed = true
                    mainHandler.post {
                        runCatching {
                            webViewRef?.stopLoading()
                            webViewRef?.loadUrl("about:blank")
                            webViewRef?.destroy()
                            webViewRef = null
                        }
                    }
                    if (cont.isActive) cont.resume(result)
                }

                cont.invokeOnCancellation {
                    cleanupAndFinish(null)
                }

                mainHandler.post {
                    runCatching {
                        val wv = WebView(appContext)
                        webViewRef = wv
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            userAgentString = desktopUa
                            blockNetworkImage = true
                        }

                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val reqUrl = request?.url?.toString().orEmpty()
                                if (reqUrl.isBlank()) return null

                                val low = reqUrl.lowercase()
                                if (adDomains.any { low.contains(it) }) {
                                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                                }

                                if (!completed && isPlayableMediaUrl(reqUrl)) {
                                    val capturedHeaders = mutableMapOf(
                                        "User-Agent" to desktopUa,
                                        "Referer" to target.refererOrigin,
                                        "Origin" to target.refererOrigin.trimEnd('/')
                                    )
                                    request?.requestHeaders?.forEach { (k, v) ->
                                        if (!k.equals("Range", true) && v.isNotBlank()) {
                                            capturedHeaders[k] = v
                                        }
                                    }
                                    CookieManager.getInstance().getCookie(reqUrl)?.takeIf { it.isNotBlank() }?.let {
                                        capturedHeaders["Cookie"] = it
                                    }

                                    cleanupAndFinish(
                                        StreamSource(
                                            title = "🌐 ${target.name} • Doğrudan Ücretsiz HD Akış",
                                            url = reqUrl,
                                            badge = "ÜCRETSİZ HD ⚡",
                                            priority = 93,
                                            headers = capturedHeaders,
                                            isTurkishDub = false
                                        )
                                    )
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                view?.evaluateJavascript(
                                    """
                                    (function(){
                                      try {
                                        var btns = document.querySelectorAll('button, .play, .vjs-big-play-button, .jw-icon-display, [aria-label*="Play"]');
                                        for(var i=0;i<btns.length;i++){ btns[i].click(); }
                                        var vids = document.querySelectorAll('video');
                                        for(var j=0;j<vids.length;j++){ vids[j].muted=true; vids[j].play(); }
                                      } catch(e){}
                                    })();
                                    """.trimIndent(),
                                    null
                                )
                            }
                        }

                        wv.loadUrl(target.pageUrl, mapOf("Referer" to target.refererOrigin))
                    }.onFailure {
                        cleanupAndFinish(null)
                    }
                }
            }
        }

    suspend fun sniffParallel(
        targets: List<EmbedTarget>,
        onFoundEach: (StreamSource) -> Unit
    ): List<StreamSource> = coroutineScope {
        targets.take(3).map { target ->
            async(Dispatchers.IO) {
                val hit = sniffSingleEmbed(target, timeoutMs = 8500L)
                if (hit != null) {
                    withContext(Dispatchers.Main) { onFoundEach(hit) }
                }
                hit
            }
        }.awaitAll().filterNotNull()
    }
}
