package com.suprimenova.tv.remote

import com.suprimenova.tv.data.VaultStore
import com.suprimenova.tv.model.SmbShareConfig
import com.suprimenova.tv.network.NuvioSyncEngine
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import java.net.NetworkInterface

class SuprimeNovaQrPortal(
    private val vaultStore: VaultStore,
    private val onConfigSaved: () -> Unit,
    port: Int = 8765
) : NanoHTTPD(port) {

    private val nuvioEngine = NuvioSyncEngine()

    override fun serve(session: IHTTPSession): Response {
        var savedBanner = ""
        if (session.method == Method.POST) {
            val bodyFiles = HashMap<String, String>()
            session.parseBody(bodyFiles)
            val p = session.parms

            var syncMsg = ""
            val nuvioEmail = p["nuvioEmail"].orEmpty().trim()
            val nuvioPass = p["nuvioPass"].orEmpty()
            val nuvioBackend = p["nuvioBackend"].orEmpty().trim().ifEmpty { "https://api.nuvio.tv" }

            if (nuvioEmail.isNotEmpty() && nuvioPass.isNotEmpty()) {
                val res = runBlocking {
                    nuvioEngine.loginAndSyncNuvio(nuvioEmail, nuvioPass, nuvioBackend)
                }
                syncMsg = " ${res.message}"
                if (res.success) {
                    vaultStore.update { cur ->
                        cur.copy(
                            nuvioBackendUrl = nuvioBackend,
                            nuvioEmail = nuvioEmail,
                            nuvioAccessToken = res.accessToken,
                            nuvioSyncStatus = res.message,
                            addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                            nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct()
                        )
                    }
                }
            }

            p["nuvioCollectionUrl"]?.takeIf { it.isNotBlank() }?.let { colUrl ->
                val res = runBlocking { nuvioEngine.syncCollectionOrBackupUrl(colUrl) }
                syncMsg += " ${res.message}"
                if (res.success) {
                    vaultStore.update { cur ->
                        cur.copy(
                            addonUrls = (res.addonUrls + cur.addonUrls).distinct(),
                            nuvioPluginUrls = (res.pluginUrls + cur.nuvioPluginUrls).distinct()
                        )
                    }
                }
            }

            vaultStore.update { cur ->
                cur.copy(
                    torBoxApiKey = p["torboxKey"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.torBoxApiKey,
                    realDebridToken = p["rdToken"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.realDebridToken,
                    debridPriority = p["priority"]?.takeIf { it.isNotBlank() } ?: cur.debridPriority,
                    geminiApiKey = p["geminiKey"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.geminiApiKey,
                    tmdbApiKey = p["tmdbKey"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.tmdbApiKey,
                    subDlApiKey = p["subdlKey"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.subDlApiKey,
                    autoAiTranslateSubs = p["autoTranslate"] == "on" || cur.autoAiTranslateSubs,
                    enableAiLiveDubbing = p["liveDub"] == "on",
                    githubUpdateRepo = p["githubRepo"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.githubUpdateRepo,
                    githubUpdateToken = p["githubToken"]?.takeIf { it.isNotBlank() }?.trim() ?: cur.githubUpdateToken
                )
            }

            p["m3uUrl"]?.takeIf { it.isNotBlank() }?.let { vaultStore.addM3u(it) }
            p["musicUrl"]?.takeIf { it.isNotBlank() }?.let { vaultStore.addMusicPlaylist(it) }

            val smbHost = p["smbHost"].orEmpty().trim()
            val smbShare = p["smbShare"].orEmpty().trim()
            if (smbHost.isNotEmpty() && smbShare.isNotEmpty()) {
                vaultStore.addSmbShare(
                    SmbShareConfig(
                        name = p["smbName"].orEmpty().ifBlank { smbShare },
                        host = smbHost,
                        shareName = smbShare,
                        username = p["smbUser"].orEmpty(),
                        password = p["smbPass"].orEmpty(),
                        folderPath = p["smbFolder"].orEmpty()
                    )
                )
            }
            onConfigSaved()
            savedBanner = "<div style='background:#065f46;color:#ecfdf5;padding:12px;border-radius:10px;margin-bottom:16px;font-weight:bold;'>✓ Ayarlar SuprimeNova v5.0 Kasasına kaydedildi!$syncMsg</div>"
        }

        val c = vaultStore.config.value
        val html = """
            <!DOCTYPE html>
            <html lang="tr">
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>SuprimeNova v5.0 — Nuvio, Eklenti & AI Kasası</title>
                <style>
                    body { background:#060814; color:#f8fafc; font-family:system-ui,-apple-system,sans-serif; padding:18px; max-width:620px; margin:auto; }
                    h1 { color:#a78bfa; font-size:24px; margin-bottom:4px; }
                    .sub { color:#94a3b8; font-size:13px; margin-bottom:18px; }
                    .card { background:#111627; border:1px solid #262f4d; border-radius:14px; padding:16px; margin-bottom:16px; }
                    .card h3 { margin-top:0; color:#38bdf8; font-size:16px; }
                    label { display:block; font-size:12px; color:#cbd5e1; margin-bottom:5px; }
                    input, select { width:100%; box-sizing:border-box; padding:10px; border-radius:8px; border:1px solid #334155; background:#090d1a; color:#fff; margin-bottom:12px; }
                    .chk { display:flex; align-items:center; gap:8px; margin-bottom:10px; }
                    .chk input { width:auto; margin:0; }
                    button { width:100%; padding:14px; border:none; border-radius:10px; background:linear-gradient(90deg,#7c3aed,#06b6d4); color:#fff; font-weight:800; font-size:16px; cursor:pointer; }
                    .status { font-size:12px; color:#34d399; margin-bottom:8px; }
                </style>
            </head>
            <body>
                <h1>✦ SuprimeNova v5.0 — Nuvio, Plugin & AI Kasası</h1>
                <div class="sub">Nuvio hesabınızla giriş yapın; tüm eklentileriniz, pluginleriniz ve platform kataloglarınız otomatik yüklensin.</div>
                $savedBanner
                <form method="POST" action="/">
                    <div class="card">
                        <h3>1. ☁ Nuvio Hesap Girişi & Eklenti/Plugin Senkronu</h3>
                        <div class="status">Nuvio: ${c.nuvioEmail.ifEmpty { "Giriş Yapılmadı" }} • Eklenti: ${c.addonUrls.size} • Plugin: ${c.nuvioPluginUrls.size}</div>
                        <label>Nuvio E-posta Adresi</label>
                        <input name="nuvioEmail" value="${c.nuvioEmail}" placeholder="ornek@eposta.com" />
                        <label>Nuvio Şifresi</label>
                        <input name="nuvioPass" type="password" placeholder="Nuvio hesap şifreniz" />
                        <label>Nuvio Sunucu Adresi</label>
                        <input name="nuvioBackend" value="${c.nuvioBackendUrl}" />
                        <label>Eklenti (manifest.json) veya Nuvio Plugin / Koleksiyon URL</label>
                        <input name="nuvioCollectionUrl" placeholder="https://.../manifest.json veya repo.json" />
                    </div>

                    <div class="card">
                        <h3>2. Çift Motorlu Debrid (TorBox + Real-Debrid)</h3>
                        <div class="status">TorBox [${if (c.torBoxApiKey.isNotEmpty()) "AKTİF ⚡" else "Yok"}] • Real-Debrid [${if (c.realDebridToken.isNotEmpty()) "AKTİF ⚡" else "Yok"}]</div>
                        <label>TorBox API Key</label>
                        <input name="torboxKey" placeholder="TorBox API anahtarınızı yapıştırın" />
                        <label>Real-Debrid API Token</label>
                        <input name="rdToken" placeholder="Real-Debrid API anahtarınızı yapıştırın" />
                        <label>Öncelikli Bulut Çözücü</label>
                        <select name="priority">
                            <option value="TORBOX_FIRST" ${if (c.debridPriority == "TORBOX_FIRST") "selected" else ""}>Önce TorBox ⚡, sonra Real-Debrid</option>
                            <option value="RD_FIRST" ${if (c.debridPriority == "RD_FIRST") "selected" else ""}>Önce Real-Debrid ⚡, sonra TorBox</option>
                        </select>
                    </div>

                    <div class="card">
                        <h3>3. Klasörlü IPTV (M3U) & Müzik Listeleri</h3>
                        <label>M3U / IPTV Listesi URL</label>
                        <input name="m3uUrl" placeholder="http://.../playlist.m3u" />
                        <label>Müzik Çalma Listesi URL (.m3u / .m3u8)</label>
                        <input name="musicUrl" placeholder="https://.../music.m3u8" />
                    </div>

                    <div class="card">
                        <h3>4. Gemini AI Altyazı & TMDB Türkçe Platform Afişleri</h3>
                        <label>Google Gemini API Key</label>
                        <input name="geminiKey" placeholder="AIzaSy..." />
                        <label>TMDB API Key (Türkçe Afiş & Resmi Platform Katalogları)</label>
                        <input name="tmdbKey" placeholder="TMDB v3 API Key" />
                        <label>SubDL API Key</label>
                        <input name="subdlKey" placeholder="SubDL API Key" />
                        <div class="chk">
                            <input type="checkbox" name="autoTranslate" ${if (c.autoAiTranslateSubs) "checked" else ""} />
                            <span>Türkçe altyazı yoksa Gemini AI ile otomatik çevir</span>
                        </div>
                        <div class="chk">
                            <input type="checkbox" name="liveDub" ${if (c.enableAiLiveDubbing) "checked" else ""} />
                            <span>Simültane Türkçe AI Sesli Dublaj</span>
                        </div>
                    </div>

                    <div class="card">
                        <h3>5. 🚀 GitHub Otomatik Uygulama Güncelleyici (OTA)</h3>
                        <div class="status">Güncelleme Deposu: ${c.githubUpdateRepo.ifEmpty { "Tanımlanmadı (Örn: kullaniciadi/SuprimeNova)" }}</div>
                        <label>GitHub Depo Adresi (kullaniciadi/SuprimeNova veya tam GitHub linki)</label>
                        <input name="githubRepo" value="${c.githubUpdateRepo}" placeholder="kullaniciadi/SuprimeNova" />
                        <label>GitHub Token (Yalnızca deponuz Private/Gizli ise gerekir, Public ise boş bırakın)</label>
                        <input name="githubToken" type="password" placeholder="ghp_... (İsteğe bağlı)" />
                    </div>

                    <button type="submit">SuprimeNova TV'ye Kaydet ve Senkronize Et</button>
                </form>
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    companion object {
        fun findLocalIpAddress(): String {
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr.hostAddress?.contains(':') == false) {
                            return addr.hostAddress ?: "127.0.0.1"
                        }
                    }
                }
            }
            return "127.0.0.1"
        }
    }
}
