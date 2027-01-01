package com.moviebox.tv.core.util

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.moviebox.tv.BuildConfig
import com.moviebox.tv.core.network.NetworkModule
import com.moviebox.tv.core.theme.AppTheme
import com.moviebox.tv.core.theme.ThemeViews
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Coroutine-based GitHub Releases self-updater (MrGodFavourite/MovieBox-Tv).
 * Fixes legacy regex tag parsing (handles both v<run> and semver tags),
 * ties all work to the Activity's lifecycleScope, and verifies APK integrity before install.
 */
class UpdateManager(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope
) {
    companion object {
        private const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/MrGodFavourite/MovieBox-Tv/releases/latest"
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val PREF_LAST_CHECK = "last_update_check_ms"
        private const val PREF_SKIPPED_TAG = "skipped_release_tag"

        /**
         * Parses a release tag or title into a comparable version.
         * Supports `v123` (CI run number) AND semver `v0.2.1` cleanly.
         */
        fun parseReleaseTag(tag: String, title: String = ""): ParsedReleaseVersion? {
            val clean = tag.trim()
            // Exact CI run tag: v123 or 123
            Regex("""^v?(\d+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)?.let { m ->
                val run = m.groupValues[1].toIntOrNull() ?: return null
                return ParsedReleaseVersion(runNumber = run, semver = extractSemver(title))
            }
            // Semver tag: v0.2.1 or 0.2.1-beta
            extractSemver(clean)?.let { sem ->
                val buildInTitle = Regex("""\(build\s+(\d+)\)""", RegexOption.IGNORE_CASE)
                    .find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                return ParsedReleaseVersion(runNumber = buildInTitle, semver = sem)
            }
            return null
        }

        fun extractSemver(text: String): Triple<Int, Int, Int>? {
            val m = Regex("""(\d+)\.(\d+)\.(\d+)""").find(text) ?: return null
            val maj = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: return null
            val pat = m.groupValues[3].toIntOrNull() ?: return null
            return Triple(maj, min, pat)
        }

        fun isRemoteNewer(
            remote: ParsedReleaseVersion,
            currentVersionName: String,
            currentRunNumber: Int
        ): Boolean {
            if (currentRunNumber > 0 && remote.runNumber > 0) {
                if (remote.runNumber != currentRunNumber) {
                    return remote.runNumber > currentRunNumber
                }
            }
            val localSem = extractSemver(currentVersionName)
            val remoteSem = remote.semver
            if (localSem != null && remoteSem != null) {
                if (remoteSem.first != localSem.first) return remoteSem.first > localSem.first
                if (remoteSem.second != localSem.second) return remoteSem.second > localSem.second
                if (remoteSem.third != localSem.third) return remoteSem.third > localSem.third
            }
            return currentRunNumber <= 0 && remote.runNumber > 0 && remoteSem == null
        }
    }

    data class ParsedReleaseVersion(
        val runNumber: Int,
        val semver: Triple<Int, Int, Int>?
    )

    private data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long
    )

    private data class ReleaseInfo(
        val tagName: String,
        val version: ParsedReleaseVersion,
        val title: String,
        val notes: String,
        val asset: ReleaseAsset
    )

    private var activeJob: Job? = null
    @Volatile
    private var activeCall: Call? = null
    @Volatile
    private var pendingInstallApk: File? = null
    private var progressDialog: AlertDialog? = null

    fun checkForUpdates(manual: Boolean) {
        if (activeJob?.isActive == true) return
        val currentRun = BuildConfig.RELEASE_RUN_NUMBER
        if (!manual) {
            if (currentRun <= 0) return
            val lastCheck = prefs.getLong(PREF_LAST_CHECK, 0L)
            if (System.currentTimeMillis() - lastCheck < CHECK_INTERVAL_MS) return
        } else {
            Toast.makeText(activity, "Checking for updates...", Toast.LENGTH_SHORT).show()
        }

        activeJob = scope.launch {
            try {
                val release = withContext(Dispatchers.IO) { fetchLatestRelease() }
                prefs.edit().putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply()

                if (release == null) {
                    if (manual) toast("Could not check for updates right now.")
                    return@launch
                }

                if (!isRemoteNewer(release.version, BuildConfig.VERSION_NAME, currentRun)) {
                    if (manual) {
                        val verLabel = if (currentRun > 0) {
                            "v${BuildConfig.VERSION_NAME} (#$currentRun)"
                        } else {
                            "v${BuildConfig.VERSION_NAME}"
                        }
                        toast("MovieBox is up to date ($verLabel).")
                    }
                    return@launch
                }

                if (!manual && prefs.getString(PREF_SKIPPED_TAG, null) == release.tagName) {
                    return@launch
                }

                if (!activity.isFinishing && !activity.isDestroyed) {
                    showUpdatePrompt(release, manual)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (manual) toast("Update check failed. Check your internet connection.")
            }
        }
    }

    fun onResume() {
        val apk = pendingInstallApk ?: return
        if (!apk.isFile) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchInstallerIntent(apk)
        }
    }

    fun cancel() {
        activeCall?.cancel()
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        runCatching {
            if (progressDialog?.isShowing == true) progressDialog?.dismiss()
        }
        progressDialog = null
    }

    private suspend fun fetchLatestRelease(): ReleaseInfo? {
        val req = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "MovieBox-Tv/${BuildConfig.VERSION_NAME}")
            .build()

        var lastError: Exception? = null
        for (attempt in 1..2) {
            try {
                val call = NetworkModule.sharedClient.newCall(req)
                activeCall = call
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return null

                    val json = JSONObject(body)
                    val tag = json.optString("tag_name", "").trim()
                    val title = json.optString("name", tag).trim().ifEmpty { tag }
                    val parsedVer = parseReleaseTag(tag, title) ?: return null
                    val notes = json.optString("body", "").trim()
                    val assetsArr = json.optJSONArray("assets") ?: return null

                    val apkAssets = ArrayList<ReleaseAsset>()
                    for (i in 0 until assetsArr.length()) {
                        val item = assetsArr.optJSONObject(i) ?: continue
                        val name = item.optString("name", "")
                        val url = item.optString("browser_download_url", "")
                        val size = item.optLong("size", -1L)
                        if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                            apkAssets.add(ReleaseAsset(name, url, size))
                        }
                    }
                    val chosen = selectBestApkAsset(apkAssets) ?: return null
                    return ReleaseInfo(tag, parsedVer, title, notes, chosen)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
                if (attempt < 2) delay(600L)
            } finally {
                activeCall = null
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    private fun selectBestApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        if (assets.isEmpty()) return null
        val supportedAbis = Build.SUPPORTED_ABIS ?: emptyArray()
        for (abi in supportedAbis) {
            val match = assets.firstOrNull { it.name.contains(abi, ignoreCase = true) }
            if (match != null) return match
        }
        return assets.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: assets.firstOrNull { it.name.contains("release", ignoreCase = true) }
            ?: assets.first()
    }

    private fun showUpdatePrompt(release: ReleaseInfo, manual: Boolean) {
        val sizeStr = if (release.asset.sizeBytes > 0) {
            Formatter.formatShortFileSize(activity, release.asset.sizeBytes)
        } else "unknown size"
        val notesSnippet = release.notes
            .takeIf { it.isNotBlank() }
            ?.let { if (it.length > 400) it.take(400) + "..." else it }
        val message = buildString {
            append("${release.title}\n")
            append("Package: ${release.asset.name} ($sizeStr)")
            if (!notesSnippet.isNullOrBlank()) append("\n\n$notesSnippet")
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("Update available (${release.tagName})")
            .setMessage(message)
            .setPositiveButton("Update now") { _, _ -> downloadAndInstall(release) }
            .setNegativeButton("Later", null)
        if (!manual) {
            builder.setNeutralButton("Skip this version") { _, _ ->
                prefs.edit().putString(PREF_SKIPPED_TAG, release.tagName).apply()
            }
        }
        ThemeViews.showStyledDialog(activity, builder)
    }

    private fun downloadAndInstall(release: ReleaseInfo) {
        val spec = AppTheme.current
        val pad = ThemeViews.dp(activity, 20)

        val statusTv = TextView(activity).apply {
            text = "Starting download..."
            setTextColor(spec.text)
            textSize = 14f
            setPadding(0, 0, 0, ThemeViews.dp(activity, 10))
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = release.asset.sizeBytes <= 0
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, ThemeViews.dp(activity, 14), pad, ThemeViews.dp(activity, 10))
            addView(statusTv)
            addView(bar)
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Downloading ${release.tagName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                cancel()
            }
            .create()
        ThemeViews.styleDialogWindow(activity, dlg)
        progressDialog?.dismiss()
        progressDialog = dlg
        dlg.show()

        activeJob = scope.launch {
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val tmpFile = File(updatesDir, "moviebox-update.apk.tmp")
            val outFile = File(updatesDir, "moviebox-update.apk")
            try {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(release.asset.downloadUrl)
                        .header("User-Agent", "MovieBox-Tv/${BuildConfig.VERSION_NAME}")
                        .build()
                    val call = NetworkModule.sharedClient.newCall(req)
                    activeCall = call

                    call.execute().use { resp ->
                        if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
                        val body = resp.body ?: throw Exception("Empty response")
                        val total = if (body.contentLength() > 0) body.contentLength() else release.asset.sizeBytes

                        body.byteStream().use { input ->
                            FileOutputStream(tmpFile).use { output ->
                                val buf = ByteArray(16 * 1024)
                                var downloaded = 0L
                                var lastUi = 0L
                                while (isActive) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    val now = System.currentTimeMillis()
                                    if (now - lastUi >= 120L) {
                                        lastUi = now
                                        val snap = downloaded
                                        withContext(Dispatchers.Main) {
                                            if (total > 0) {
                                                val pct = ((snap * 100L) / total).toInt().coerceIn(0, 100)
                                                bar.isIndeterminate = false
                                                bar.progress = pct
                                                statusTv.text = "${Formatter.formatShortFileSize(activity, snap)} / ${Formatter.formatShortFileSize(activity, total)} ($pct%)"
                                            } else {
                                                bar.isIndeterminate = true
                                                statusTv.text = "Downloaded ${Formatter.formatShortFileSize(activity, snap)}..."
                                            }
                                        }
                                    }
                                }
                                output.flush()
                            }
                        }
                    }

                    // Verify APK integrity (ZIP header + expected size if known)
                    if (!verifyApkFile(tmpFile, release.asset.sizeBytes)) {
                        throw Exception("Downloaded APK failed integrity verification")
                    }

                    if (outFile.exists()) outFile.delete()
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                }

                runCatching { if (dlg.isShowing) dlg.dismiss() }
                progressDialog = null
                if (!activity.isFinishing && !activity.isDestroyed) {
                    installApk(outFile)
                }
            } catch (e: CancellationException) {
                tmpFile.delete()
                runCatching { if (dlg.isShowing) dlg.dismiss() }
                progressDialog = null
                toast("Update download canceled.")
            } catch (e: Exception) {
                tmpFile.delete()
                runCatching { if (dlg.isShowing) dlg.dismiss() }
                progressDialog = null
                toast("Update download failed: ${e.message ?: "network error"}")
            } finally {
                activeCall = null
            }
        }
    }

    private fun verifyApkFile(file: File, expectedSize: Long): Boolean {
        if (!file.isFile || file.length() < 1024L) return false
        if (expectedSize > 0 && file.length() != expectedSize) return false
        val magic = ByteArray(4)
        FileInputStream(file).use { if (it.read(magic) < 4) return false }
        // APK is a ZIP archive starting with PK\x03\x04
        return magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
    }

    private fun installApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallApk = apkFile
            ThemeViews.showStyledDialog(
                activity,
                AlertDialog.Builder(activity)
                    .setTitle("Allow app installs")
                    .setMessage(
                        "Android requires permission for MovieBox to install updates. " +
                            "Enable \"Install unknown apps\" for MovieBox, then return here."
                    )
                    .setPositiveButton("Open Settings") { _, _ ->
                        runCatching {
                            activity.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${activity.packageName}")
                                )
                            )
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ -> pendingInstallApk = null }
            )
            return
        }
        launchInstallerIntent(apkFile)
    }

    private fun launchInstallerIntent(apkFile: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        }.onFailure {
            toast("Could not open installer: ${it.message ?: "unknown error"}")
        }
    }

    private fun toast(msg: String) {
        if (!activity.isFinishing && !activity.isDestroyed) {
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
