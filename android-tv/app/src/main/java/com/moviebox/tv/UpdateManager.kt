package com.moviebox.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.text.format.Formatter
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import okhttp3.Call
import com.moviebox.tv.livetv.AppDohDns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub Releases (MrGodFavourite/MovieBox-Tv) for newer APKs,
 * picks the best matching ABI split, downloads with progress, and launches Android's installer.
 */
class UpdateManager(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val palette: ThemePalette,
    private val handler: Handler,
    private val ioExecutor: ExecutorService
) {
    companion object {
        private const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/MrGodFavourite/MovieBox-Tv/releases/latest"
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val PREF_LAST_CHECK = "last_update_check_ms"
        private const val PREF_SKIPPED_RUN = "skipped_release_run"
    }

    private data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long
    )

    private data class ReleaseInfo(
        val tagName: String,
        val runNumber: Int,
        val title: String,
        val notes: String,
        val asset: ReleaseAsset
    )

    private val client: OkHttpClient by lazy {
        AppDohDns.sharedHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var checking = false
    @Volatile
    private var activeCall: Call? = null
    @Volatile
    private var pendingInstallApk: File? = null
    private var progressDialog: AlertDialog? = null

    fun checkForUpdates(manual: Boolean) {
        if (checking || ioExecutor.isShutdown) return
        val currentRun = BuildConfig.RELEASE_RUN_NUMBER
        if (!manual) {
            if (currentRun <= 0) return
            val lastCheck = prefs.getLong(PREF_LAST_CHECK, 0L)
            if (System.currentTimeMillis() - lastCheck < CHECK_INTERVAL_MS) return
        } else {
            Toast.makeText(activity, "Checking for updates...", Toast.LENGTH_SHORT).show()
        }

        checking = true
        ioExecutor.execute {
            try {
                val release = fetchLatestRelease()
                prefs.edit().putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply()

                if (release == null) {
                    if (manual) postToast("Could not check for updates right now.")
                    return@execute
                }

                val isNewer = release.runNumber > currentRun
                if (!isNewer) {
                    if (manual) {
                        val verLabel = if (currentRun > 0) {
                            "v${BuildConfig.VERSION_NAME} (#$currentRun)"
                        } else {
                            "v${BuildConfig.VERSION_NAME}"
                        }
                        postToast("MovieBox is up to date ($verLabel).")
                    }
                    return@execute
                }

                if (!manual && prefs.getInt(PREF_SKIPPED_RUN, -1) == release.runNumber) {
                    return@execute
                }

                handler.post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showUpdatePrompt(release, manual)
                    }
                }
            } catch (_: Exception) {
                if (manual) postToast("Update check failed. Check your internet connection.")
            } finally {
                checking = false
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
        try {
            if (progressDialog?.isShowing == true) progressDialog?.dismiss()
        } catch (_: Exception) {
        }
        progressDialog = null
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        val req = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "MovieBox-Tv/${BuildConfig.VERSION_NAME}")
            .build()

        var lastError: Exception? = null
        for (attempt in 1..2) {
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return null

                    val json = JSONObject(body)
                    val tag = json.optString("tag_name", "").trim()
                    val runNumber = Regex("""(\d+)""").find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: return null
                    val title = json.optString("name", tag).trim().ifEmpty { tag }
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
                    return ReleaseInfo(tag, runNumber, title, notes, chosen)
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) {
                    try {
                        Thread.sleep(600L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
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
            ?: assets.first()
    }

    private fun showUpdatePrompt(release: ReleaseInfo, manual: Boolean) {
        val sizeStr = if (release.asset.sizeBytes > 0) {
            Formatter.formatShortFileSize(activity, release.asset.sizeBytes)
        } else {
            "unknown size"
        }
        val notesSnippet = release.notes
            .takeIf { it.isNotBlank() }
            ?.let { if (it.length > 400) it.take(400) + "..." else it }
        val message = buildString {
            append("${release.title}\n")
            append("Package: ${release.asset.name} ($sizeStr)")
            if (!notesSnippet.isNullOrBlank()) {
                append("\n\n$notesSnippet")
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("Update available (${release.tagName})")
            .setMessage(message)
            .setPositiveButton("Update now") { _, _ -> downloadAndInstall(release) }
            .setNegativeButton("Later", null)
        if (!manual) {
            builder.setNeutralButton("Skip this version") { _, _ ->
                prefs.edit().putInt(PREF_SKIPPED_RUN, release.runNumber).apply()
            }
        }
        palette.showStyledDialog(builder)
    }

    private fun downloadAndInstall(release: ReleaseInfo) {
        if (ioExecutor.isShutdown) return
        val dp = palette::dp

        val statusTv = TextView(activity).apply {
            text = "Starting download..."
            setTextColor(palette.colText)
            textSize = 14f
            setPadding(0, 0, 0, dp(10))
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
            setPadding(dp(20), dp(14), dp(20), dp(10))
            addView(statusTv)
            addView(bar)
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Downloading ${release.tagName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                activeCall?.cancel()
            }
            .create()
        palette.styleDialogWindow(dlg)
        progressDialog?.dismiss()
        progressDialog = dlg
        dlg.show()

        // Own thread, so playback and backup tasks are not blocked by the download.
        kotlin.concurrent.thread {
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val tmpFile = File(updatesDir, "moviebox-update.apk.tmp")
            val outFile = File(updatesDir, "moviebox-update.apk")
            try {
                val req = Request.Builder()
                    .url(release.asset.downloadUrl)
                    .header("User-Agent", "MovieBox-Tv/${BuildConfig.VERSION_NAME}")
                    .build()
                val call = client.newCall(req)
                activeCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw Exception("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw Exception("Empty response")
                    val total = if (body.contentLength() > 0) body.contentLength() else release.asset.sizeBytes

                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastUiUpdate = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate >= 120L) {
                                    lastUiUpdate = now
                                    val dlSnap = downloaded
                                    handler.post {
                                        if (total > 0) {
                                            val pct = ((dlSnap * 100L) / total).toInt().coerceIn(0, 100)
                                            bar.isIndeterminate = false
                                            bar.progress = pct
                                            statusTv.text = "${Formatter.formatShortFileSize(activity, dlSnap)} / ${Formatter.formatShortFileSize(activity, total)} ($pct%)"
                                        } else {
                                            bar.isIndeterminate = true
                                            statusTv.text = "Downloaded ${Formatter.formatShortFileSize(activity, dlSnap)}..."
                                        }
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }

                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }

                handler.post {
                    try {
                        if (dlg.isShowing) dlg.dismiss()
                    } catch (_: Exception) {
                    }
                    progressDialog = null
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        installApk(outFile)
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                val canceled = activeCall?.isCanceled() == true
                handler.post {
                    try {
                        if (dlg.isShowing) dlg.dismiss()
                    } catch (_: Exception) {
                    }
                    progressDialog = null
                    if (canceled) {
                        Toast.makeText(activity, "Update download canceled.", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            activity,
                            "Update download failed: ${e.message ?: "network error"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                activeCall = null
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallApk = apkFile
            palette.showStyledDialog(
                AlertDialog.Builder(activity)
                    .setTitle("Allow app installs")
                    .setMessage(
                        "Android requires permission for MovieBox to install updates. " +
                            "Enable \"Install unknown apps\" for MovieBox, then return here to finish installing."
                    )
                    .setPositiveButton("Open Settings") { _, _ ->
                        try {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")
                            )
                            activity.startActivity(intent)
                        } catch (_: Exception) {
                            Toast.makeText(activity, "Open Android Settings to allow unknown app installs.", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        pendingInstallApk = null
                    }
            )
            return
        }
        launchInstallerIntent(apkFile)
    }

    private fun launchInstallerIntent(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                activity,
                "Could not open installer: ${e.message ?: "unknown error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun postToast(msg: String) {
        handler.post {
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
