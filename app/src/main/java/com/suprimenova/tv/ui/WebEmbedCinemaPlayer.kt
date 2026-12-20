package com.suprimenova.tv.ui

import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.CookieManager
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

    val adKeywords = remember {
        listOf(
            "doubleclick", "googlesyndication", "popads", "adsterra", "exoclick",
            "propellerads", "histats", "yandex", "analytics", "aclib", "popcash",
            "onclick", "bet", "casino", "tracker", "banner"
        )
    }

    var pageLoaded by remember(embedUrl) { mutableStateOf(false) }
    var upgraded by remember(embedUrl) { mutableStateOf(false) }
    var showOverlay by remember { mutableStateOf(true) }
    var countdownSec by remember(embedUrl) { mutableStateOf(15) }
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }

    BackHandler {
        webViewInstance?.stopLoading()
        webViewInstance?.destroy()
        onExit()
    }

    LaunchedEffect(showOverlay, embedUrl) {
        if (showOverlay) {
            delay(5000L)
            showOverlay = false
        }
    }

    LaunchedEffect(embedUrl) {
        countdownSec = 15
        while (countdownSec > 0 && !pageLoaded && !upgraded) {
            delay(1000L)
            countdownSec -= 1
        }
        if (!pageLoaded && !upgraded && hasNextSource) {
            onSwitchNextSource()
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
                        mediaPlaybackRequiresUserGesture = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        userAgentString = desktopUa
                        setSupportMultipleWindows(true)
                        javaScriptCanOpenWindowsAutomatically = false
                    }

                    webChromeClient = object : WebChromeClient() {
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
                            if (adKeywords.any { low.contains(it) }) return true
                            if (request?.isForMainFrame == true && pageLoaded) {
                                val sameHost = runCatching {
                                    android.net.Uri.parse(target).host == android.net.Uri.parse(embedUrl).host
                                }.getOrDefault(false)
                                if (!sameHost) return true
                            }
                            return false
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (reqUrl.isBlank()) return null
                            val low = reqUrl.lowercase()

                            if (adKeywords.any { low.contains(it) }) {
                                return WebResourceResponse(
                                    "text/plain",
                                    "UTF-8",
                                    ByteArrayInputStream(ByteArray(0))
                                )
                            }

                            val isDirectStream = (low.contains(".m3u8") || low.contains(".mp4") || low.contains("/master.txt")) &&
                                !low.contains(".vtt") && !low.contains(".srt") && !low.endsWith(".js") && !low.endsWith(".ts")

                            if (!upgraded && isDirectStream) {
                                upgraded = true
                                val hdrs = mutableMapOf(
                                    "User-Agent" to desktopUa,
                                    "Referer" to refererUrl,
                                    "Origin" to refererUrl.trimEnd('/')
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
                            pageLoaded = true
                            view?.evaluateJavascript(
                                "(function(){try{document.body.style.backgroundColor='#000';document.body.style.margin='0';var b=document.querySelectorAll('button,.play,.vjs-big-play-button,.jw-icon-display,[aria-label*=\"Play\"]');for(var i=0;i<b.length;i++){b[i].click();}var v=document.querySelectorAll('video');for(var j=0;j<v.length;j++){v[j].style.width='100vw';v[j].style.height='100vh';v[j].play();}}catch(e){}})();",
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
                                        "(function(){var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();}else{var b=document.querySelector('button,.play,.jw-icon-display');if(b)b.click();}})();",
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
                    loadUrl(embedUrl, mapOf("Referer" to refererUrl, "X-Requested-With" to ""))
                }
            },
            update = { wv ->
                if (wv.url != embedUrl && !pageLoaded) {
                    wv.loadUrl(embedUrl, mapOf("Referer" to refererUrl, "X-Requested-With" to ""))
                }
            }
        )

        if (!pageLoaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE6060814)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        "Ücretsiz akış bağlanıyor... ($countdownSec sn) • Açılmazsa otomatik sıradaki kaynağa geçer",
                        color = Color(0xFFFBBF24),
                        fontSize = 15.sp
                    )
                    if (hasNextSource) {
                        EmbedTopButton("⏭ Sıradaki Kaynağa Geç") { onSwitchNextSource() }
                    }
                }
            }
        }

        if (showOverlay) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xCC0B0F1F))
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
                    Text("OK: Oynat/Duraklat • Sağ/Sol: ±15 sn • Yukarı: Barı Göster/Gizle", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (hasNextSource) {
                        EmbedTopButton("⏭ Başka Kaynak") { onSwitchNextSource() }
                    }
                    EmbedTopButton("✕ Kapat") {
                        webViewInstance?.stopLoading()
                        webViewInstance?.destroy()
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
