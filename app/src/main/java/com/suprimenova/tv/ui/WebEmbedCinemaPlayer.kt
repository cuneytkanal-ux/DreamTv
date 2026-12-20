package com.suprimenova.tv.ui

import android.annotation.SuppressLint
import android.net.http.SslError
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import java.io.ByteArrayInputStream

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebEmbedCinemaPlayer(
    embedUrl: String,
    refererUrl: String,
    title: String,
    hasNextSource: Boolean,
    onUpgradeToExoPlayer: (directM3u8: String, headers: Map<String, String>) -> Unit,
    onSwitchNextSource: () -> Unit,
    onExit: () -> Unit
) {
    val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    val adDomains = remember {
        listOf(
            "doubleclick.net", "googlesyndication.com", "popads.net", "adsterra",
            "exoclick.com", "propellerads", "histats.com", "popcash.net",
            "aclib", "juicyads", "clickadu", "trafficjunky"
        )
    }

    var pageReady by remember(embedUrl) { mutableStateOf(false) }
    var loadProgress by remember(embedUrl) { mutableIntStateOf(10) }
    var upgraded by remember(embedUrl) { mutableStateOf(false) }
    var showOverlay by remember { mutableStateOf(true) }
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }

    BackHandler {
        runCatching {
            webViewInstance?.stopLoading()
            webViewInstance?.loadUrl("about:blank")
            webViewInstance?.destroy()
        }
        onExit()
    }

    LaunchedEffect(showOverlay, embedUrl) {
        if (showOverlay) {
            delay(5500L)
            showOverlay = false
        }
    }

    // Sayfa 3.5 saniye sonra bile onPageFinished tetiklemezse siyah perdeyi zorla kaldır ki arkadaki oynatıcı görünsün;
    // 16 saniye sonunda ilerleme hala %25 altındaysa (DNS engeli / ölü sunucu) otomatik sıradaki kaynağa geç!
    LaunchedEffect(embedUrl) {
        delay(3500L)
        if (loadProgress >= 30) {
            pageReady = true
        }
        delay(12500L)
        if (!pageReady && !upgraded && loadProgress < 30 && hasNextSource) {
            onSwitchNextSource()
        } else {
            pageReady = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(android.graphics.Color.BLACK)
                    isFocusable = true
                    isFocusableInTouchMode = true

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        userAgentString = desktopUa
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        setSupportMultipleWindows(true)
                        javaScriptCanOpenWindowsAutomatically = false
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            loadProgress = newProgress
                            if (newProgress >= 45) {
                                pageReady = true
                            }
                        }

                        // Yeni pencerede açılan pop-up reklamları yut
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val target = request?.url?.toString().orEmpty()
                            val low = target.lowercase()
                            if (!low.startsWith("http")) return true
                            // Sadece gerçek reklam domainlerini engelle; video CDN / iframe yönlendirmelerine İZİN VER!
                            if (adDomains.any { low.contains(it) }) return true
                            return false
                        }

                        @SuppressLint("WebViewClientOnReceivedSslError")
                        override fun onReceivedSslError(
                            view: WebView?,
                            handler: SslErrorHandler?,
                            error: SslError?
                        ) {
                            handler?.proceed()
                        }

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

                            // Doğrudan temiz .m3u8 veya .mp4 yakalanırsa Türkçe altyazılı ExoPlayer'a yükselt
                            val isDirectHlsOrMp4 = (low.contains(".m3u8") || low.contains(".mp4")) &&
                                !low.contains(".vtt") && !low.contains(".srt") &&
                                !low.endsWith(".js") && !low.endsWith(".ts") && !low.contains("ad")

                            if (!upgraded && isDirectHlsOrMp4) {
                                upgraded = true
                                val hdrs = mutableMapOf(
                                    "User-Agent" to desktopUa,
                                    "Referer" to (view?.url ?: refererUrl)
                                )
                                request?.requestHeaders?.forEach { (k, v) ->
                                    if (!k.equals("Range", true) && !k.equals("X-Requested-With", true) && v.isNotBlank()) {
                                        hdrs[k] = v
                                    }
                                }
                                CookieManager.getInstance().getCookie(reqUrl)?.takeIf { it.isNotBlank() }?.let {
                                    hdrs["Cookie"] = it
                                }
                                view?.post {
                                    runCatching {
                                        view.stopLoading()
                                        onUpgradeToExoPlayer(reqUrl, hdrs)
                                    }
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            pageReady = true
                            // Otomatik oynatmayı tetikle
                            view?.evaluateJavascript(
                                "(function(){try{document.body.style.backgroundColor='#000';document.body.style.margin='0';var b=document.querySelectorAll('button,.play,.vjs-big-play-button,.jw-icon-display,#play,[aria-label*=\"Play\"]');for(var i=0;i<b.length;i++){b[i].click();}var v=document.querySelectorAll('video');for(var j=0;j<v.length;j++){v[j].play();}}catch(e){}})();",
                                null
                            )
                        }
                    }

                    setOnKeyListener { v, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            when (keyCode) {
                                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU -> {
                                    showOverlay = !showOverlay
                                    true
                                }
                                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                    (v as? WebView)?.evaluateJavascript(
                                        "(function(){var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();}else{var b=document.querySelector('button,.play,.vjs-big-play-button,.jw-icon-display');if(b)b.click();}})();",
                                        null
                                    )
                                    showOverlay = true
                                    true
                                }
                                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                    (v as? WebView)?.evaluateJavascript(
                                        "(function(){var v=document.querySelector('video');if(v)v.currentTime+=15;})();",
                                        null
                                    )
                                    true
                                }
                                KeyEvent.KEYCODE_DPAD_LEFT -> {
                                    (v as? WebView)?.evaluateJavascript(
                                        "(function(){var v=document.querySelector('video');if(v)v.currentTime-=15;})();",
                                        null
                                    )
                                    true
                                }
                                else -> false
                            }
                        } else false
                    }

                    webViewInstance = this
                    requestFocus()
                    loadUrl(embedUrl, mapOf("Referer" to refererUrl))
                }
            }
        )

        if (!pageReady) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color(0xD9060814))
                    .padding(horizontal = 24.dp, vertical = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "⏳ $title bağlanıyor (%$loadProgress)...",
                        color = Color(0xFFFBBF24),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (hasNextSource) {
                        EmbedTopButton("⏭ Sıradaki Kaynak") { onSwitchNextSource() }
                    }
                }
            }
        }

        if (showOverlay) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color(0xCC0B0F1F))
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1)
                    Text("OK: Başlat/Duraklat • Sağ/Sol: ±15 sn • Yukarı: Barı Aç/Kapat", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (hasNextSource) {
                        EmbedTopButton("⏭ Başka Kaynak") { onSwitchNextSource() }
                    }
                    EmbedTopButton("✕ Kapat") {
                        runCatching {
                            webViewInstance?.stopLoading()
                            webViewInstance?.destroy()
                        }
                        onExit()
                    }
                }
            }
        }
    }
}

@Composable
private fun EmbedTopButton(label: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) Color(0xFF8B5CF6) else Color(0xFF1E293B))
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }
}
