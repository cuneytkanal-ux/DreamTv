package com.suprimenova.tv.network

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.suprimenova.tv.BuildConfig
import com.suprimenova.tv.model.NovaVaultConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class OtaReleaseInfo(
    val remoteVersionCode: Int,
    val tagName: String,
    val releaseTitle: String,
    val downloadUrl: String,
    val changelog: String
)

class GitHubAutoUpdater {
    companion object {
        // GitHub Actions derleme sırasında GITHUB_REPOSITORY değerini buraya otomatik işleyebilir;
        // ayrıca kullanıcı QR Portal veya Nuvio Kasası'ndan istediği zaman "kullanici/SuprimeNova" olarak da girebilir.
        const val DEFAULT_GITHUB_REPO = "cuneytkanal-ux/DreamTv"
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeRepoSlug(raw: String): String {
        val clean = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = clean.split("/").filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else ""
    }

    suspend fun checkLatestRelease(vault: NovaVaultConfig): Result<OtaReleaseInfo?> = withContext(Dispatchers.IO) {
        val repoSlug = normalizeRepoSlug(vault.githubUpdateRepo.ifBlank { DEFAULT_GITHUB_REPO })
        if (repoSlug.isBlank()) {
            return@withContext Result.failure(IllegalStateException("GitHub depo adı girilmedi (Örn: kullaniciadi/SuprimeNova)."))
        }

        runCatching {
            val apiUrl = "https://api.github.com/repos/$repoSlug/releases/latest"
            val reqBuilder = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SuprimeNova-TV-Updater/${BuildConfig.VERSION_NAME}")

            if (vault.githubUpdateToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${vault.githubUpdateToken.trim()}")
            }

            val body = client.newCall(reqBuilder.build()).execute().use { res ->
                if (res.code == 404) return@runCatching null
                if (!res.isSuccessful) throw IllegalStateException("GitHub API yanıt kodu: HTTP ${res.code}")
                res.body?.string().orEmpty()
            }
            if (body.isBlank()) return@runCatching null

            val root = json.parseToJsonElement(body).jsonObject
            val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val relName = root["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { tagName } ?: tagName
            val notes = root["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val assets = root["assets"]?.jsonArray ?: return@runCatching null

            // Önce version.json dosyası varsa tam versionCode değerini oku
            var remoteCode = parseVersionCodeFromText("$tagName $relName $notes")
            val versionAssetUrl = assets.firstOrNull {
                it.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.equals("version.json", ignoreCase = true) == true
            }?.jsonObject?.get("browser_download_url")?.jsonPrimitive?.contentOrNull

            if (!versionAssetUrl.isNullOrBlank()) {
                runCatching {
                    val vReq = Request.Builder().url(versionAssetUrl).apply {
                        if (vault.githubUpdateToken.isNotBlank()) {
                            header("Authorization", "Bearer ${vault.githubUpdateToken.trim()}")
                        }
                    }.build()
                    val vBody = client.newCall(vReq).execute().use { if (it.isSuccessful) it.body?.string() else null }
                    if (!vBody.isNullOrBlank()) {
                        val vJson = json.parseToJsonElement(vBody).jsonObject
                        vJson["versionCode"]?.jsonPrimitive?.intOrNull?.let { remoteCode = it }
                    }
                }
            }

            val apkAssetObj = assets.map { it.jsonObject }.firstOrNull { obj ->
                obj["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".apk", ignoreCase = true) == true
            } ?: return@runCatching null

            // Özel (Private) repo ise API asset URL + octet-stream; açık (Public) repo ise doğrudan browser_download_url
            val apkDownloadUrl = if (vault.githubUpdateToken.isNotBlank()) {
                apkAssetObj["url"]?.jsonPrimitive?.contentOrNull
                    ?: apkAssetObj["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            } else {
                apkAssetObj["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }

            if (apkDownloadUrl.isBlank()) return@runCatching null

            val isNewer = if (remoteCode > 0) {
                remoteCode > BuildConfig.VERSION_CODE
            } else {
                tagName.isNotBlank() && !tagName.contains(BuildConfig.VERSION_NAME, ignoreCase = true)
            }

            if (isNewer) {
                OtaReleaseInfo(
                    remoteVersionCode = remoteCode.coerceAtLeast(BuildConfig.VERSION_CODE + 1),
                    tagName = tagName,
                    releaseTitle = relName,
                    downloadUrl = apkDownloadUrl,
                    changelog = notes.lines().firstOrNull { it.isNotBlank() }?.take(110).orEmpty()
                )
            } else null
        }
    }

    private fun parseVersionCodeFromText(text: String): Int {
        // Örn: build-12, code-12, vc12 veya v6.5-b12 etiketlerinden versionCode yakala
        Regex("(?:build|vc|versionCode)[-_:=\\s]*(\\d+)", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    suspend fun downloadUpdateApk(
        context: Context,
        release: OtaReleaseInfo,
        vault: NovaVaultConfig,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val outDir = File(context.cacheDir, "ota_updates").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            val apkFile = File(outDir, "SuprimeNova-${release.remoteVersionCode}.apk")

            val reqBuilder = Request.Builder()
                .url(release.downloadUrl)
                .header("User-Agent", "SuprimeNova-TV-Updater/${BuildConfig.VERSION_NAME}")

            if (vault.githubUpdateToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${vault.githubUpdateToken.trim()}")
                if (release.downloadUrl.contains("api.github.com/repos/")) {
                    reqBuilder.header("Accept", "application/octet-stream")
                }
            }

            client.newCall(reqBuilder.build()).execute().use { res ->
                if (!res.isSuccessful) throw IllegalStateException("APK indirilemedi (HTTP ${res.code})")
                val body = res.body ?: throw IllegalStateException("Boş APK yanıtı")
                val totalBytes = body.contentLength()
                var downloadedBytes = 0L
                var lastReportedPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var read = input.read(buffer)
                        while (read != -1) {
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            if (totalBytes > 0L) {
                                val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct)
                                }
                            }
                            read = input.read(buffer)
                        }
                        output.flush()
                    }
                }
            }

            if (!apkFile.exists() || apkFile.length() < 100_000L) {
                throw IllegalStateException("İndirilen APK dosyası eksik veya bozuk.")
            }
            apkFile
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): String? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
                return "Lütfen açılan ekranda SuprimeNova için 'Bilinmeyen uygulamaları yükle' iznini açıp tekrar 'Şimdi Güncelle'ye basın."
            }

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            null
        }.getOrElse { e ->
            "Kurulum başlatılamadı: ${e.localizedMessage}"
        }
    }
}
