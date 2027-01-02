package com.moviebox.tv.backend.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AcraApplication
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.moviebox.tv.backend.BackendProvider
import com.moviebox.tv.backend.NetworkModule
import dalvik.system.DexClassLoader
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

data class StoredCsRepo(
    val name: String,
    val url: String,
    val description: String = "",
    val pluginCount: Int = 0
)

data class StoredCsPlugin(
    val internalName: String,
    val name: String,
    val url: String,
    val repoUrl: String,
    val version: Int = 1,
    val description: String = "",
    val language: String = "en",
    val tvTypes: List<String> = emptyList(),
    var installed: Boolean = false,
    var enabled: Boolean = false,
    var localFile: String = ""
)

/**
 * Manages CloudStream 3 repositories (`repo.json` / `plugins.json` / `cloudstreamrepo://`)
 * and dynamically loads `.cs3` plugin DEX archives into [BackendProvider] instances.
 */
class CloudStreamManager(
    private val appContext: Context,
    private val configDir: File,
    private val filesDir: File,
    private val cacheDir: File
) {
    private val lock = Any()
    private val reposFile = File(configDir, "cloudstream_repos.json")
    private val pluginsFile = File(configDir, "cloudstream_plugins.json")
    private val pluginsDir = File(filesDir, "cloudstream/plugins").apply { mkdirs() }
    private val dexCacheDir = File(cacheDir, "cloudstream_dex").apply { mkdirs() }

    private val loadedPlugins = LinkedHashMap<String, Plugin>()
    private val loadedProviders = LinkedHashMap<String, List<CloudStreamProviderAdapter>>()
    private val lastLoadErrors = LinkedHashMap<String, String>()
    private val installLock = Any()
    private var pluginCache: List<StoredCsPlugin>? = null

    init {
        AcraApplication.context = appContext
    }

    companion object {
        internal fun candidateUrls(url: String): List<String> {
            val mirror = rawGithubToJsDelivr(url)
            // Prefer jsDelivr CDN first because raw.githubusercontent.com frequently times out on some ISPs.
            return if (mirror != null && mirror != url) listOf(mirror, url) else listOf(url)
        }

        private fun rawGithubToJsDelivr(url: String): String? {
            val prefix = "https://raw.githubusercontent.com/"
            if (!url.startsWith(prefix, ignoreCase = true)) return null
            val rest = url.substring(prefix.length)
            val parts = rest.split('/')
            if (parts.size < 4) return null
            val owner = parts[0]
            val repo = parts[1]
            val branch: String
            val path: String
            if (parts.size >= 6 && parts[2] == "refs" && (parts[3] == "heads" || parts[3] == "tags")) {
                branch = parts[4]
                path = parts.drop(5).joinToString("/")
            } else {
                branch = parts[2]
                path = parts.drop(3).joinToString("/")
            }
            if (owner.isBlank() || repo.isBlank() || branch.isBlank() || path.isBlank()) return null
            return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/$path"
        }

        fun normalizeRepoUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return when {
                trimmed.startsWith("cloudstreamrepo://", ignoreCase = true) ->
                    "https://" + trimmed.substring("cloudstreamrepo://".length).trimStart('/')
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                else -> "https://$trimmed"
            }
        }

        fun parsePluginsJsonArray(jsonText: String, repoUrl: String): List<StoredCsPlugin> {
            val out = mutableListOf<StoredCsPlugin>()
            val trimmed = jsonText.trim()
            if (!trimmed.startsWith("[")) return out
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "").trim()
                val internal = o.optString("internalName", o.optString("name", "")).trim()
                if (url.isEmpty() || internal.isEmpty()) continue
                val status = o.optInt("status", 1)
                if (status == 0) continue
                val types = mutableListOf<String>()
                val tArr = o.optJSONArray("tvTypes")
                if (tArr != null) {
                    for (j in 0 until tArr.length()) {
                        val t = tArr.optString(j).trim()
                        if (t.isNotEmpty()) types.add(t)
                    }
                }
                out.add(
                    StoredCsPlugin(
                        internalName = internal,
                        name = o.optString("name", internal).ifBlank { internal },
                        url = url,
                        repoUrl = repoUrl,
                        version = o.optInt("version", 1),
                        description = o.optString("description", ""),
                        language = o.optString("language", "en").ifBlank { "en" },
                        tvTypes = types
                    )
                )
            }
            return out
        }

        fun parseRepoManifest(jsonText: String, fallbackUrl: String): Triple<String, String, List<String>> {
            val obj = JSONObject(jsonText.trim())
            val name = obj.optString("name", "").trim()
                .ifBlank { fallbackUrl.substringAfter("://").substringBefore("/") }
            val desc = obj.optString("description", "").trim()
            val lists = mutableListOf<String>()
            val arr = obj.optJSONArray("pluginLists")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.isNotEmpty()) lists.add(u)
                }
            }
            return Triple(name, desc, lists)
        }
    }

    fun normalizeRepoUrl(raw: String): String = Companion.normalizeRepoUrl(raw)

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    }

    fun loadRepos(): MutableList<StoredCsRepo> = synchronized(lock) {
        val out = mutableListOf<StoredCsRepo>()
        if (!reposFile.exists()) return out
        runCatching {
            val arr = JSONArray(reposFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "").trim()
                if (url.isEmpty()) continue
                out.add(
                    StoredCsRepo(
                        name = o.optString("name", url),
                        url = url,
                        description = o.optString("description", ""),
                        pluginCount = o.optInt("plugin_count", 0)
                    )
                )
            }
        }
        out
    }

    private fun saveReposLocked(repos: List<StoredCsRepo>) {
        val arr = JSONArray()
        for (r in repos) {
            arr.put(JSONObject().apply {
                put("name", r.name)
                put("url", r.url)
                put("description", r.description)
                put("plugin_count", r.pluginCount)
            })
        }
        writeAtomically(reposFile, arr.toString(2))
    }

    fun loadPlugins(): MutableList<StoredCsPlugin> = synchronized(lock) {
        pluginCache?.let { cached -> return cached.mapTo(mutableListOf()) { it.copy() } }
        val out = mutableListOf<StoredCsPlugin>()
        if (!pluginsFile.exists()) return out
        runCatching {
            val arr = JSONArray(pluginsFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val internal = o.optString("internal_name", "").trim()
                val url = o.optString("url", "").trim()
                if (internal.isEmpty() || url.isEmpty()) continue
                val types = mutableListOf<String>()
                val tArr = o.optJSONArray("tv_types")
                if (tArr != null) {
                    for (j in 0 until tArr.length()) {
                        val t = tArr.optString(j).trim()
                        if (t.isNotEmpty()) types.add(t)
                    }
                }
                val localPath = o.optString("local_file", "")
                // Only load code from the private plugin folder, even if a restored backup says otherwise.
                val fileExists = localPath.isNotBlank() && File(localPath).isFile &&
                    File(localPath).canonicalFile.parentFile == pluginsDir.canonicalFile
                out.add(
                    StoredCsPlugin(
                        internalName = internal,
                        name = o.optString("name", internal),
                        url = url,
                        repoUrl = o.optString("repo_url", ""),
                        version = o.optInt("version", 1),
                        description = o.optString("description", ""),
                        language = o.optString("language", "en"),
                        tvTypes = types,
                        installed = o.optBoolean("installed", false) && fileExists,
                        enabled = o.optBoolean("enabled", false) && fileExists,
                        localFile = if (fileExists) localPath else ""
                    )
                )
            }
        }
        pluginCache = out.map { it.copy() }
        out
    }

    private fun savePluginsLocked(plugins: List<StoredCsPlugin>) {
        val arr = JSONArray()
        for (p in plugins) {
            arr.put(JSONObject().apply {
                put("internal_name", p.internalName)
                put("name", p.name)
                put("url", p.url)
                put("repo_url", p.repoUrl)
                put("version", p.version)
                put("description", p.description)
                put("language", p.language)
                put("tv_types", JSONArray(p.tvTypes))
                put("installed", p.installed)
                put("enabled", p.enabled)
                put("local_file", p.localFile)
            })
        }
        writeAtomically(pluginsFile, arr.toString(2))
        pluginCache = null
    }

    fun parsePluginsJsonArray(jsonText: String, repoUrl: String): List<StoredCsPlugin> =
        Companion.parsePluginsJsonArray(jsonText, repoUrl)

    fun parseRepoManifest(jsonText: String, fallbackUrl: String): Triple<String, String, List<String>> =
        Companion.parseRepoManifest(jsonText, fallbackUrl)

    internal fun candidateUrls(url: String): List<String> = Companion.candidateUrls(url)

    private fun fetchText(url: String): String {
        var lastErr: Throwable? = null
        for (candidate in candidateUrls(url)) {
            val req = Request.Builder()
                .url(candidate)
                .header("User-Agent", NetworkModule.CHROME_UA)
                .header("Accept", "application/json, text/plain, */*")
                .build()
            val text = runCatching {
                NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code} fetching $candidate")
                    }
                    resp.body?.string().orEmpty()
                }
            }.onFailure { lastErr = it }.getOrNull()
            if (text != null) return text
        }
        throw (lastErr ?: IllegalStateException("Could not fetch $url"))
    }

    /**
     * Adds a CloudStream repository (`repo.json`, `plugins.json`, or `cloudstreamrepo://`)
     * or installs a direct `.cs3` plugin URL.
     */
    fun addRepositoryOrPlugin(rawUrl: String): Pair<Boolean, String> {
        val url = normalizeRepoUrl(rawUrl)
        if (url.isEmpty()) return false to "Empty repository or plugin URL."

        if (url.substringBefore('?').endsWith(".cs3", ignoreCase = true)) {
            return installDirectCs3(url)
        }

        val body = runCatching { fetchText(url) }.getOrElse {
            return false to (it.message ?: "Could not fetch repository.")
        }.trim()

        var repoName = url.substringAfter("://").substringBefore("/")
        var repoDesc = ""
        val discovered = mutableListOf<StoredCsPlugin>()

        if (body.startsWith("{")) {
            val (name, desc, pluginLists) = runCatching { parseRepoManifest(body, url) }.getOrElse {
                return false to "Invalid CloudStream repo.json format."
            }
            repoName = name
            repoDesc = desc
            for (listUrl in pluginLists) {
                val listText = runCatching { fetchText(normalizeRepoUrl(listUrl)) }.getOrNull() ?: continue
                runCatching { discovered.addAll(parsePluginsJsonArray(listText, url)) }
            }
        } else if (body.startsWith("[")) {
            runCatching { discovered.addAll(parsePluginsJsonArray(body, url)) }.onFailure {
                return false to "Invalid CloudStream plugins.json format."
            }
        } else {
            return false to "URL did not return a valid CloudStream repo.json or plugins.json."
        }

        if (discovered.isEmpty()) {
            return false to "Repository '$repoName' returned 0 active plugins."
        }

        val updates = mutableListOf<StoredCsPlugin>()
        synchronized(lock) {
            val repos = loadRepos()
            repos.removeAll { it.url.equals(url, ignoreCase = true) }
            repos.add(StoredCsRepo(repoName, url, repoDesc, discovered.size))
            saveReposLocked(repos)

            val existing = loadPlugins()
            val byKey = existing.associateBy { it.internalName.lowercase(Locale.US) }.toMutableMap()
            for (p in discovered) {
                val k = p.internalName.lowercase(Locale.US)
                val prev = byKey[k]
                if (prev != null) {
                    val newer = prev.installed && p.version > prev.version
                    if (newer) updates.add(p.copy(enabled = prev.enabled))
                    byKey[k] = p.copy(
                        // Stays on the old version until the new file is really installed.
                        version = if (prev.installed) prev.version else p.version,
                        installed = prev.installed,
                        enabled = prev.enabled,
                        localFile = prev.localFile
                    )
                } else {
                    byKey[k] = p
                }
            }
            savePluginsLocked(byKey.values.sortedBy { it.name.lowercase(Locale.US) })
        }

        for (u in updates) installPlugin(u.internalName, u)

        return true to "Added repository '$repoName' (${discovered.size} plugins available)."
    }

    private fun installDirectCs3(url: String): Pair<Boolean, String> {
        val rawName = url.substringAfterLast('/').substringBefore('?').removeSuffix(".cs3")
            .ifBlank { "plugin_${System.currentTimeMillis()}" }
        val entry = StoredCsPlugin(
            internalName = rawName,
            name = rawName,
            url = url,
            repoUrl = "direct"
        )
        synchronized(lock) {
            val plugins = loadPlugins()
            plugins.removeAll { it.internalName.equals(rawName, ignoreCase = true) }
            plugins.add(entry)
            savePluginsLocked(plugins)
        }
        return installPlugin(rawName)
    }

    fun removeRepository(repoUrl: String): Pair<Boolean, String> {
        synchronized(lock) {
            val repos = loadRepos()
            val removed = repos.removeAll { it.url.equals(repoUrl, ignoreCase = true) }
            if (!removed) return false to "Repository not found."
            saveReposLocked(repos)

            val plugins = loadPlugins()
            val toRemove = plugins.filter { it.repoUrl.equals(repoUrl, ignoreCase = true) }
            for (p in toRemove) {
                unloadPluginLocked(p.internalName)
                if (p.localFile.isNotBlank()) runCatching { File(p.localFile).delete() }
            }
            plugins.removeAll { it.repoUrl.equals(repoUrl, ignoreCase = true) }
            savePluginsLocked(plugins)
        }
        return true to "Repository removed."
    }

    /** Re-downloads plugins lost in a restore, then picks up newer versions from every repo. */
    fun refreshInstalled() {
        val missing = synchronized(lock) {
            runCatching {
                val arr = JSONArray(pluginsFile.readText())
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .filter { it.optBoolean("installed") && !File(it.optString("local_file")).isFile }
                    .map { it.optString("internal_name") }
            }.getOrDefault(emptyList())
        }
        missing.forEach { runCatching { installPlugin(it) } }
        loadRepos().forEach { runCatching { addRepositoryOrPlugin(it.url) } }
    }

    fun installPlugin(internalName: String, update: StoredCsPlugin? = null): Pair<Boolean, String> =
        synchronized(installLock) { installLocked(internalName, update) }

    private fun installLocked(internalName: String, update: StoredCsPlugin?): Pair<Boolean, String> {
        val target = update ?: synchronized(lock) {
            loadPlugins().firstOrNull {
                it.internalName.equals(internalName, ignoreCase = true) ||
                    it.name.equals(internalName, ignoreCase = true)
            }
        } ?: return false to "Plugin '$internalName' not found."

        val safeFile = target.internalName.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".cs3"
        val destFile = File(pluginsDir, safeFile)
        val tmpFile = File(pluginsDir, "$safeFile.tmp")

        val downloadErr = runCatching {
            var downloadedBytes: ByteArray? = null
            var lastDlErr: Throwable? = null
            for (candidate in candidateUrls(target.url)) {
                val req = Request.Builder()
                    .url(candidate)
                    .header("User-Agent", NetworkModule.CHROME_UA)
                    .build()
                val bytes = runCatching {
                    NetworkModule.sharedClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        resp.body?.bytes() ?: throw IllegalStateException("Empty plugin download")
                    }
                }.onFailure { lastDlErr = it }.getOrNull()
                if (bytes != null) {
                    downloadedBytes = bytes
                    break
                }
            }
            tmpFile.writeBytes(downloadedBytes ?: throw (lastDlErr ?: IllegalStateException("Download failed")))
            // Validate ZIP structure contains classes.dex
            ZipFile(tmpFile).use { zip ->
                val hasDex = zip.getEntry("classes.dex") != null
                if (!hasDex) throw IllegalStateException("Invalid .cs3 archive: missing classes.dex")
            }
            if (destFile.exists()) {
                destFile.setWritable(true)
                destFile.delete()
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            destFile.setReadOnly()
        }.exceptionOrNull()

        if (downloadErr != null) {
            runCatching { tmpFile.delete() }
            return false to "Failed to install ${target.name}: ${downloadErr.message ?: "download error"}"
        }

        val loadResult = synchronized(lock) {
            val candidate = target.copy(installed = true, enabled = true, localFile = destFile.absolutePath)
            val res = loadSinglePluginLocked(candidate)
            val list = loadPlugins()
            val updated = list.map { p ->
                if (p.internalName.equals(target.internalName, ignoreCase = true)) {
                    val keepOff = update != null && !update.enabled
                    if (keepOff) unloadPluginLocked(target.internalName)
                    p.copy(
                        installed = true,
                        enabled = res.first && !keepOff,
                        localFile = destFile.absolutePath,
                        version = target.version,
                        url = target.url
                    )
                } else p
            }
            savePluginsLocked(updated)
            res
        }

        return if (loadResult.first) {
            true to "Installed & loaded ${target.name} (${loadResult.second})."
        } else {
            false to "Downloaded ${target.name}, but failed to load: ${loadResult.second}"
        }
    }

    fun togglePlugin(internalName: String): Pair<Boolean, String> {
        val current = synchronized(lock) {
            loadPlugins().firstOrNull {
                it.internalName.equals(internalName, ignoreCase = true) ||
                    it.name.equals(internalName, ignoreCase = true)
            }
        } ?: return false to "Plugin not found."

        if (!current.installed) {
            return installPlugin(current.internalName)
        }

        val newEnabled = !current.enabled
        val loadErr: String? = synchronized(lock) {
            val list = loadPlugins()
            if (newEnabled) {
                val res = loadSinglePluginLocked(current.copy(enabled = true))
                val updated = list.map { p ->
                    if (p.internalName.equals(current.internalName, ignoreCase = true)) {
                        p.copy(enabled = res.first)
                    } else p
                }
                savePluginsLocked(updated)
                if (res.first) null else res.second
            } else {
                unloadPluginLocked(current.internalName)
                val updated = list.map { p ->
                    if (p.internalName.equals(current.internalName, ignoreCase = true)) {
                        p.copy(enabled = false)
                    } else p
                }
                savePluginsLocked(updated)
                null
            }
        }
        return if (loadErr != null) {
            false to "Failed to enable ${current.name}: $loadErr"
        } else {
            true to "${current.name}: ${if (newEnabled) "Enabled" else "Disabled"}"
        }
    }

    fun removePlugin(internalName: String): Pair<Boolean, String> {
        synchronized(lock) {
            val list = loadPlugins()
            val found = list.firstOrNull {
                it.internalName.equals(internalName, ignoreCase = true) ||
                    it.name.equals(internalName, ignoreCase = true)
            } ?: return false to "Plugin not found."

            unloadPluginLocked(found.internalName)
            if (found.localFile.isNotBlank()) {
                runCatching {
                    val f = File(found.localFile)
                    f.setWritable(true)
                    f.delete()
                }
            }
            val updated = if (found.repoUrl == "direct") {
                list.filterNot { it.internalName.equals(found.internalName, ignoreCase = true) }
            } else {
                list.map { p ->
                    if (p.internalName.equals(found.internalName, ignoreCase = true)) {
                        p.copy(installed = false, enabled = false, localFile = "")
                    } else p
                }
            }
            savePluginsLocked(updated)
            return true to "Uninstalled ${found.name}."
        }
    }

    fun loadAllInstalledPlugins() {
        synchronized(lock) {
            val plugins = loadPlugins()
            for (p in plugins) {
                if (p.installed && p.enabled && p.localFile.isNotBlank()) {
                    runCatching { loadSinglePluginLocked(p) }
                }
            }
        }
    }

    fun activeProviders(): List<BackendProvider> = synchronized(lock) {
        // Lazily load any installed & enabled plugins that haven't been loaded yet.
        val plugins = loadPlugins()
        for (p in plugins) {
            val key = p.internalName.lowercase(Locale.US)
            if (p.installed && p.enabled && p.localFile.isNotBlank() &&
                !loadedProviders.containsKey(key) && !lastLoadErrors.containsKey(key)
            ) {
                runCatching { loadSinglePluginLocked(p) }
            }
        }
        loadedProviders.values.flatten()
    }

    fun lastErrorFor(internalName: String): String? = synchronized(lock) {
        lastLoadErrors[internalName.lowercase(Locale.US)]
    }

    private fun unloadPluginLocked(internalName: String) {
        val key = internalName.lowercase(Locale.US)
        loadedPlugins.remove(key)?.let { plugin ->
            com.lagradost.cloudstream3.utils.ExtractorRegistry.extractors.removeAll(plugin.registeredExtractors.toSet())
            runCatching { plugin.beforeUnload() }
        }
        loadedProviders.remove(key)?.forEach { adapter ->
            APIHolder.allProviders.remove(adapter.api)
        }
        lastLoadErrors.remove(key)
    }

    private fun loadSinglePluginLocked(pluginInfo: StoredCsPlugin): Pair<Boolean, String> {
        val key = pluginInfo.internalName.lowercase(Locale.US)
        unloadPluginLocked(pluginInfo.internalName)

        val file = File(pluginInfo.localFile)
        if (!file.isFile) {
            lastLoadErrors[key] = "Missing .cs3 file"
            return false to "Missing .cs3 file"
        }
        runCatching { file.setReadOnly() }

        return runCatching {
            val pluginClassName = readManifestClassName(file)
                ?: throw IllegalStateException("manifest.json missing pluginClassName")

            val pluginDexDir = File(dexCacheDir, key).apply { mkdirs() }
            val loader = DexClassLoader(
                file.absolutePath,
                pluginDexDir.absolutePath,
                null,
                appContext.classLoader
            )

            val clazz = loader.loadClass(pluginClassName)
            if (!Plugin::class.java.isAssignableFrom(clazz) &&
                !clazz.isAnnotationPresent(CloudstreamPlugin::class.java)
            ) {
                throw IllegalStateException("$pluginClassName is not a CloudStream Plugin")
            }

            val beforeApis = APIHolder.allProviders.toSet()
            val instance = clazz.getDeclaredConstructor().newInstance() as Plugin
            instance.load(appContext)

            val discoveredApis = (instance.registeredApis + APIHolder.allProviders.filter { it !in beforeApis })
                .distinctBy { it.name.trim().lowercase(Locale.US) }

            val adapters = discoveredApis.map { api ->
                CloudStreamProviderAdapter(api, "${pluginInfo.internalName}_${api.name}")
            }
            val count = adapters.size
            val extCount = instance.registeredExtractors.size
            if (count == 0 && extCount == 0) {
                val msg = "Plugin loaded but registered 0 providers"
                lastLoadErrors[key] = msg
                return@runCatching false to msg
            }

            loadedPlugins[key] = instance
            loadedProviders[key] = adapters
            lastLoadErrors.remove(key)
            true to "$count provider(s), $extCount extractor(s)"
        }.getOrElse { err ->
            val msg = err.message ?: err.javaClass.simpleName
            lastLoadErrors[key] = msg
            false to msg
        }
    }

    private fun readManifestClassName(cs3File: File): String? {
        ZipFile(cs3File).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: return null
            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            return obj.optString("pluginClassName", "").trim().ifBlank { null }
        }
    }
}
