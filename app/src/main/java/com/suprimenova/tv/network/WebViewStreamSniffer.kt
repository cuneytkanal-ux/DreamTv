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

class WebViewStreamSniffer(private val uiContext: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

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
            low.contains(".css") || low.contains(".woff") || low.endsWith(".js") || low.endsWith(".ts")
        ) return false

        return low.contains(".m3u8") ||
            low.contains(".mp4") ||
            low.contains("/master.txt") ||
            low.contains("mpegurl") ||
            low.contains("/hls/")
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffSingleEmbed(target: EmbedTarget, timeoutMs: Long = 8500L): StreamSource? =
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

                cont.invokeOnCancellation { cleanupAndFinish(null) }

                mainHandler.post {
                    runCatching {
                        val wv = WebView(uiContext)
                        wv.layout(0, 0, 1280, 720)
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
                                    return WebResourceResponse(
                                        "text/plain",
                                        "UTF-8",
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }

                                if (!completed && isPlayableMediaUrl(reqUrl)) {
                                    val capturedHeaders = mutableMapOf(
                                        "User-Agent" to desktopUa,
                                        "Referer" to target.refererOrigin,
                                        "Origin" to target.refererOrigin.trimEnd('/')
                                    )
                                    val hdrMap = request?.requestHeaders
                                    if (hdrMap != null) {
                                        for ((k, v) in hdrMap) {
                                            if (!k.equals("Range", ignoreCase = true) &&
                                                !k.equals("X-Requested-With", ignoreCase = true) &&
                                                v.isNotBlank()
                                            ) {
                                                capturedHeaders[k] = v
                                            }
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
                                    "(function(){try{var b=document.querySelectorAll('button,.play,.vjs-big-play-button,.jw-icon-display');for(var i=0;i<b.length;i++){b[i].click();}var v=document.querySelectorAll('video');for(var j=0;j<v.length;j++){v[j].muted=true;v[j].play();}}catch(e){}})();",
                                    null
                                )
                            }
                        }

                        wv.loadUrl(
                            target.pageUrl,
                            mapOf("Referer" to target.refererOrigin, "X-Requested-With" to "")
                        )
                    }.onFailure {
                        cleanupAndFinish(null)
                    }
                }
            }
        }

    suspend fun sniffParallel(
        targets: List<EmbedTarget>,
        onFoundEach: suspend (StreamSource) -> Unit
    ): List<StreamSource> = coroutineScope {
        targets.take(4).map { target ->
            async(Dispatchers.IO) {
                val hit = sniffSingleEmbed(target, timeoutMs = 9000L)
                if (hit != null) {
                    withContext(Dispatchers.Main) { onFoundEach(hit) }
                }
                hit
            }
        }.awaitAll().filterNotNull()
    }
}
