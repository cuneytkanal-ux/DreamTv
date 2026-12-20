package com.suprimenova.tv.network

import com.suprimenova.tv.model.InstalledAddonMeta
import com.suprimenova.tv.model.NovaVaultConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class NuvioSyncResult(
    val success: Boolean,
    val message: String,
    val addonUrls: List<String> = emptyList(),
    val pluginUrls: List<String> = emptyList(),
    val accessToken: String = ""
)

class NuvioSyncEngine {
    companion object {
        const val OFFICIAL_NUVIO_ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJyb2xlIjoiYW5vbiIsImlzcyI6InN1cGFiYXNlIiwiaWF0IjoxNzgxNTIxMzQ2LCJleHAiOjE5MzkyMDEzNDZ9.tmQaj682pwzehpqlgCDMnySOqiUvpgRbrE43T4VJpDI"
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(16, TimeUnit.SECONDS)
        .readTimeout(22, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val userAgent = "NuvioTV/6.6 (Linux; Android 14; TV)"

    suspend fun loginAndSyncNuvio(
        email: String,
        password: String,
        backendUrl: String = "https://api.nuvio.tv"
    ): NuvioSyncResult = withContext(Dispatchers.IO) {
        val primaryBase = backendUrl.trim().trimEnd('/').ifEmpty { "https://api.nuvio.tv" }
        val candidateBases = listOf(primaryBase, "https://api.nuvio.tv").distinct()

        runCatching {
            var accessToken = ""
            var activeBase = primaryBase
            var activeAnonKey = OFFICIAL_NUVIO_ANON_KEY
            var lastError = "Giriş yapılamadı."

            val loginBodyStr = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString()

            for (base in candidateBases) {
                val anonKey = discoverNuvioAnonKey(base)
                val authEndpoints = listOf(
                    "$base/auth/v1/token?grant_type=password",
                    "$base/api/nuvio/auth/v1/token?grant_type=password",
                    "$base/api/auth/login"
                )

                for (endpoint in authEndpoints) {
                    runCatching {
                        val req = Request.Builder()
                            .url(endpoint)
                            .header("User-Agent", userAgent)
                            .header("Accept", "application/json")
                            .header("Content-Type", "application/json")
                            .header("apikey", anonKey)
                            .header("Authorization", "Bearer $anonKey")
                            .post(loginBodyStr.toRequestBody("application/json".toMediaType()))
                            .build()

                        client.newCall(req).execute().use { res ->
                            val raw = res.body?.string().orEmpty()
                            if (res.isSuccessful && raw.isNotBlank()) {
                                val obj = json.parseToJsonElement(raw).jsonObject
                                accessToken = obj["access_token"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["token"]?.jsonPrimitive?.contentOrNull
                                    ?: obj["data"]?.jsonObject?.get("accessToken")?.jsonPrimitive?.contentOrNull
                                    ?: ""
                            } else if (raw.isNotBlank()) {
                                runCatching {
                                    val errObj = json.parseToJsonElement(raw).jsonObject
                                    lastError = errObj["error_description"]?.jsonPrimitive?.contentOrNull
                                        ?: errObj["msg"]?.jsonPrimitive?.contentOrNull
                                        ?: errObj["message"]?.jsonPrimitive?.contentOrNull
                                        ?: "HTTP ${res.code}"
                                }
                            }
                        }
                    }
                    if (accessToken.isNotEmpty()) {
                        activeBase = base
                        activeAnonKey = anonKey
                        break
                    }
                }
                if (accessToken.isNotEmpty()) break
            }

            if (accessToken.isEmpty()) {
                return@withContext NuvioSyncResult(false, "Nuvio Giriş Hatası: $lastError")
            }

            fetchAddonsAndPluginsWithToken(activeBase, activeAnonKey, accessToken)
        }.getOrElse { e ->
            NuvioSyncResult(false, "Nuvio bağlantı hatası: ${e.localizedMessage}")
        }
    }

    suspend fun fetchAddonsAndPluginsWithToken(
        backendUrl: String,
        anonKeyInput: String = "",
        accessToken: String
    ): NuvioSyncResult = withContext(Dispatchers.IO) {
        val base = backendUrl.trim().trimEnd('/').ifEmpty { "https://api.nuvio.tv" }
        val anonKey = anonKeyInput.ifEmpty { discoverNuvioAnonKey(base) }

        var effectiveOwnerId = ""
        runCatching {
            val rpcReq = Request.Builder()
                .url("$base/rest/v1/rpc/get_sync_owner")
                .header("User-Agent", userAgent)
                .header("apikey", anonKey)
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(rpcReq).execute().use { res ->
                val raw = res.body?.string()?.trim().orEmpty().trim('"')
                if (res.isSuccessful && raw.length >= 20 && !raw.startsWith("{")) {
                    effectiveOwnerId = raw
                }
            }
        }

        val allEndpoints = buildList {
            add("$base/rest/v1/addons?select=*&order=sort_order.asc")
            add("$base/rest/v1/plugins?select=*&order=sort_order.asc")
            if (effectiveOwnerId.isNotEmpty()) {
                add("$base/rest/v1/addons?user_id=eq.$effectiveOwnerId&select=*&order=sort_order.asc")
                add("$base/rest/v1/plugins?user_id=eq.$effectiveOwnerId&select=*&order=sort_order.asc")
            }
            add("$base/auth/v1/user")
            add("$base/rest/v1/user_addons?select=*")
            add("$base/rest/v1/user_plugins?select=*")
            add("$base/rest/v1/repositories?select=*")
            add("$base/rest/v1/plugin_repositories?select=*")
            add("$base/rest/v1/sync_data?select=*")
            add("$base/rest/v1/user_settings?select=*")
            add("$base/rest/v1/profiles?select=*")
            add("$base/api/user/addons")
            add("$base/api/user/plugins")
        }

        val rawAddons = mutableListOf<String>()
        val rawPlugins = mutableListOf<String>()

        coroutineScope {
            val jobs = allEndpoints.map { url ->
                async {
                    runCatching {
                        val req = Request.Builder()
                            .url(url)
                            .header("User-Agent", userAgent)
                            .header("Accept", "application/json")
                            .header("apikey", anonKey)
                            .header("Authorization", "Bearer $accessToken")
                            .get()
                            .build()

                        client.newCall(req).execute().use { res ->
                            val raw = res.body?.string().orEmpty()
                            if (res.isSuccessful && raw.isNotBlank()) {
                                val el = json.parseToJsonElement(raw)
                                val localA = mutableListOf<String>()
                                val localP = mutableListOf<String>()
                                extractAddonsAndPlugins(el, localA, localP)
                                localA to localP
                            } else emptyList<String>() to emptyList<String>()
                        }
                    }.getOrDefault(emptyList<String>() to emptyList<String>())
                }
            }
            jobs.forEach { job ->
                val (a, p) = job.await()
                rawAddons.addAll(a)
                rawPlugins.addAll(p)
            }
        }

        val expandedPluginUrls = mutableListOf<String>()
        for (pUrl in rawPlugins.distinct()) {
            expandedPluginUrls.add(pUrl)
            runCatching {
                val res = syncCollectionOrBackupUrl(pUrl)
                rawAddons.addAll(res.addonUrls)
                expandedPluginUrls.addAll(res.pluginUrls)
            }
        }

        val normalizedAddons = rawAddons
            .map { normalizeManifestUrl(it) }
            .filter { it.startsWith("http") }
            .distinct()

        val normalizedPlugins = expandedPluginUrls
            .filter { it.startsWith("http") && it !in normalizedAddons }
            .distinct()

        val defaultCatalogs = listOf(
            "https://7a82163c306e-stremio-streaming-catalog-addon.baby-beamup.club/manifest.json",
            "https://v3-cinemeta.strem.io/manifest.json"
        )

        val totalFound = normalizedAddons.size + normalizedPlugins.size
        if (totalFound == 0) {
            NuvioSyncResult(
                success = true,
                message = "✓ Nuvio hesabına giriş başarılı! (Eklentiler & Pluginler menüsünden istediğiniz paketi ekleyebilirsiniz).",
                addonUrls = defaultCatalogs,
                pluginUrls = emptyList(),
                accessToken = accessToken
            )
        } else {
            NuvioSyncResult(
                success = true,
                message = "✓ Nuvio hesabınızdan ${normalizedAddons.size} Eklenti ve ${normalizedPlugins.size} Plugin çekildi!",
                addonUrls = (normalizedAddons + defaultCatalogs).distinct(),
                pluginUrls = normalizedPlugins,
                accessToken = accessToken
            )
        }
    }

    suspend fun syncCollectionOrBackupUrl(urlOrJson: String): NuvioSyncResult = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = urlOrJson.trim()
            if (trimmed.startsWith("nuvio://", ignoreCase = true)) {
                val httpUrl = trimmed.replaceFirst(Regex("^nuvio://", RegexOption.IGNORE_CASE), "https://")
                return@withContext syncCollectionOrBackupUrl(httpUrl)
            }
            if (trimmed.startsWith("stremio://", ignoreCase = true) || trimmed.contains("manifest.json")) {
                val fixed = normalizeManifestUrl(trimmed)
                val raw = runCatching {
                    client.newCall(Request.Builder().url(fixed).header("User-Agent", userAgent).build())
                        .execute().use { it.body?.string().orEmpty() }
                }.getOrDefault("")
                if (raw.isNotBlank()) {
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed is JsonObject && ("plugins" in parsed || "scrapers" in parsed || "providers" in parsed) && "resources" !in parsed && "catalogs" !in parsed) {
                        val aOut = mutableListOf<String>()
                        val pOut = mutableListOf<String>()
                        extractAddonsAndPlugins(parsed, aOut, pOut)
                        pOut.add(fixed)
                        return@withContext NuvioSyncResult(
                            true,
                            "✓ Nuvio Plugin deposu eklendi!",
                            addonUrls = aOut.map { normalizeManifestUrl(it) }.distinct(),
                            pluginUrls = pOut.distinct()
                        )
                    }
                }
                return@withContext NuvioSyncResult(true, "✓ Eklenti başarıyla eklendi!", addonUrls = listOf(fixed))
            }

            val raw = if (trimmed.startsWith("http")) {
                client.newCall(Request.Builder().url(trimmed).header("User-Agent", userAgent).build())
                    .execute().use { it.body?.string().orEmpty() }
            } else trimmed

            val foundAddons = mutableListOf<String>()
            val foundPlugins = mutableListOf<String>()
            extractAddonsAndPlugins(json.parseToJsonElement(raw), foundAddons, foundPlugins)
            if (trimmed.startsWith("http") && foundAddons.isEmpty()) foundPlugins.add(trimmed)

            val validAddons = foundAddons.map { normalizeManifestUrl(it) }.filter { it.startsWith("http") }.distinct()
            val validPlugins = foundPlugins.filter { it.startsWith("http") && it !in validAddons }.distinct()

            if (validAddons.isEmpty() && validPlugins.isEmpty()) {
                NuvioSyncResult(false, "Geçerli Nuvio eklenti veya plugin adresi bulunamadı.")
            } else {
                NuvioSyncResult(
                    true,
                    "✓ Paketten ${validAddons.size} eklenti ve ${validPlugins.size} plugin yüklendi!",
                    addonUrls = validAddons,
                    pluginUrls = validPlugins
                )
            }
        }.getOrElse { e ->
            NuvioSyncResult(false, "Paket okuma hatası: ${e.localizedMessage}")
        }
    }

    suspend fun inspectInstalledAddonsAndPlugins(vault: NovaVaultConfig): List<InstalledAddonMeta> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val addonJobs = vault.addonUrls.distinct().map { url ->
                    async { fetchSingleManifestMeta(url, isPlugin = false, enabled = url !in vault.disabledAddonUrls) }
                }
                val pluginJobs = vault.nuvioPluginUrls.distinct().map { url ->
                    async { fetchSingleManifestMeta(url, isPlugin = true, enabled = url !in vault.disabledAddonUrls) }
                }
                addonJobs.map { it.await() } + pluginJobs.map { it.await() }
            }
        }

    private fun fetchSingleManifestMeta(url: String, isPlugin: Boolean, enabled: Boolean): InstalledAddonMeta {
        return runCatching {
            val cleanUrl = if (isPlugin) url else normalizeManifestUrl(url)
            val raw = client.newCall(Request.Builder().url(cleanUrl).header("User-Agent", userAgent).build())
                .execute().use { if (it.isSuccessful) it.body?.string() else null }

            if (raw.isNullOrBlank()) {
                val fallbackName = cleanUrl.substringAfter("://").substringBefore("/").uppercase()
                return InstalledAddonMeta(url, fallbackName, fallbackName, description = cleanUrl, isPlugin = isPlugin, enabled = enabled)
            }

            val el = json.parseToJsonElement(raw)
            if (el is JsonObject) {
                val name = el["name"]?.jsonPrimitive?.contentOrNull
                    ?: el["repositoryName"]?.jsonPrimitive?.contentOrNull
                    ?: el["title"]?.jsonPrimitive?.contentOrNull
                    ?: url.substringAfter("://").substringBefore("/")
                val version = el["version"]?.jsonPrimitive?.contentOrNull ?: "1.0"
                val desc = el["description"]?.jsonPrimitive?.contentOrNull ?: ""
                val logo = el["logo"]?.jsonPrimitive?.contentOrNull ?: el["icon"]?.jsonPrimitive?.contentOrNull ?: ""

                val catalogsArr = el["catalogs"]?.jsonArray
                val nonSearchCatalogs = catalogsArr?.filter { c ->
                    val extras = c.jsonObject["extra"]?.jsonArray
                    val reqSearch = extras?.any { ex ->
                        ex.jsonObject["isRequired"]?.jsonPrimitive?.booleanOrNull == true
                    } ?: false
                    !reqSearch
                }.orEmpty()

                val catNames = nonSearchCatalogs.mapNotNull {
                    it.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: it.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                }.distinct().take(6)

                val resourcesStr = el["resources"]?.toString().orEmpty().lowercase()
                val pluginsArr = el["plugins"]?.jsonArray ?: el["scrapers"]?.jsonArray ?: el["providers"]?.jsonArray
                val detectedPlugin = isPlugin || pluginsArr != null

                InstalledAddonMeta(
                    manifestUrl = url,
                    id = el["id"]?.jsonPrimitive?.contentOrNull ?: name,
                    name = if (pluginsArr != null) "$name (${pluginsArr.size} Plugin)" else name,
                    version = version,
                    description = desc.ifEmpty { if (catNames.isNotEmpty()) "Kataloglar: ${catNames.joinToString(", ")}" else cleanUrl },
                    logo = logo,
                    catalogCount = nonSearchCatalogs.size,
                    catalogNames = catNames,
                    hasStreams = "stream" in resourcesStr || detectedPlugin,
                    hasSubtitles = "subtitle" in resourcesStr,
                    isPlugin = detectedPlugin,
                    enabled = enabled
                )
            } else {
                InstalledAddonMeta(url, url, url.substringAfter("://").substringBefore("/"), isPlugin = true, enabled = enabled)
            }
        }.getOrElse {
            InstalledAddonMeta(url, url, url.substringAfter("://").substringBefore("/"), description = url, isPlugin = isPlugin, enabled = enabled)
        }
    }

    private fun discoverNuvioAnonKey(base: String): String {
        if (base.contains("nuvio.tv", ignoreCase = true)) {
            return OFFICIAL_NUVIO_ANON_KEY
        }
        for (p in listOf("/.well-known/nuvio", "/api/config", "/config.json")) {
            runCatching {
                val req = Request.Builder().url("$base$p").header("User-Agent", userAgent).get().build()
                client.newCall(req).execute().use { res ->
                    val raw = res.body?.string() ?: return@use
                    if (res.isSuccessful && raw.isNotBlank()) {
                        val obj = json.parseToJsonElement(raw).jsonObject
                        val key = obj["anon_key"]?.jsonPrimitive?.contentOrNull
                            ?: obj["publishable_key"]?.jsonPrimitive?.contentOrNull
                            ?: obj["apikey"]?.jsonPrimitive?.contentOrNull
                            ?: obj["supabase_anon_key"]?.jsonPrimitive?.contentOrNull
                            ?: obj["anonKey"]?.jsonPrimitive?.contentOrNull
                            ?: obj["supabase"]?.jsonObject?.get("anon_key")?.jsonPrimitive?.contentOrNull
                        if (!key.isNullOrBlank()) return key
                    }
                }
            }
        }
        return OFFICIAL_NUVIO_ANON_KEY
    }

    private fun extractAddonsAndPlugins(
        element: JsonElement,
        addonsOut: MutableList<String>,
        pluginsOut: MutableList<String>
    ) {
        when (element) {
            is JsonArray -> element.forEach { extractAddonsAndPlugins(it, addonsOut, pluginsOut) }
            is JsonObject -> {
                val enabled = element["enabled"]?.jsonPrimitive?.booleanOrNull
                    ?: element["is_enabled"]?.jsonPrimitive?.booleanOrNull ?: true
                if (!enabled) return

                val isPluginTableObj = element.containsKey("repo_type")

                element["addon_base_url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { base ->
                    addonsOut.add(normalizeManifestUrl(base))
                }

                listOf(
                    "url", "transport_url", "transportUrl", "manifest_url", "manifestUrl",
                    "addon_url", "addonUrl", "repo_url", "repoUrl", "repository_url",
                    "plugin_url", "pluginUrl", "script_url", "scriptUrl", "source_url"
                ).forEach { key ->
                    val v = element[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (v.isNotEmpty()) {
                        when {
                            isPluginTableObj || key.contains("plugin", true) || key.contains("repo", true) -> {
                                pluginsOut.add(v.replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://"))
                            }
                            v.startsWith("stremio://", true) || v.contains("manifest.json") -> {
                                addonsOut.add(v)
                            }
                            v.startsWith("http") && (v.endsWith(".json") || v.endsWith(".js")) -> {
                                pluginsOut.add(v)
                            }
                            v.startsWith("http") && (key == "addon_url" || key == "addonUrl" || key == "transport_url" || key == "transportUrl") -> {
                                addonsOut.add(normalizeManifestUrl(v))
                            }
                        }
                    }
                }

                element.values.forEach { child ->
                    if (child is JsonPrimitive && child.isString) {
                        val s = child.content.trim()
                        if ((s.startsWith("{") && s.endsWith("}")) || (s.startsWith("[") && s.endsWith("]"))) {
                            runCatching { extractAddonsAndPlugins(json.parseToJsonElement(s), addonsOut, pluginsOut) }
                        }
                    } else {
                        extractAddonsAndPlugins(child, addonsOut, pluginsOut)
                    }
                }
            }
            else -> {}
        }
    }

    fun normalizeManifestUrl(raw: String): String {
        val clean = raw.trim().replaceFirst(Regex("^(stremio|nuvio)://", RegexOption.IGNORE_CASE), "https://")
        return if (clean.endsWith("/manifest.json") || clean.contains("manifest.json?")) clean
        else "${clean.trimEnd('/')}/manifest.json"
    }
}
