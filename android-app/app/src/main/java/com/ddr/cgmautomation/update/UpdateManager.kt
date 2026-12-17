package com.ddr.cgmautomation.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val status: Status,
    val currentVersion: String,
    val latestVersion: String = "",
    val downloadUrl: String = "",
    val releaseNotes: String = "",
    val source: String = "",
    val message: String = ""
) {
    enum class Status {
        UP_TO_DATE,
        UPDATE_AVAILABLE,
        MANUAL_BROWSER_NEEDED,
        ERROR
    }
}

object UpdateManager {
    const val GITHUB_RELEASES_WEB_URL = "https://github.com/ddrchromebook-tech/CGM/releases"
    private const val GITHUB_LATEST_API = "https://api.github.com/repos/ddrchromebook-tech/CGM/releases/latest"

    fun compareVersions(a: String, b: String): Int {
        val partsA = a.trim().removePrefix("v").split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val partsB = b.trim().removePrefix("v").split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val len = maxOf(partsA.size, partsB.size)
        for (i in 0 until len) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    fun checkForUpdates(currentVersion: String, pcBridgeUrl: String, githubToken: String): UpdateInfo {
        // 1. Try GitHub Releases API (supports public repos or private repos with optional token).
        val ghAttempt = runCatching { queryGitHubLatest(currentVersion, githubToken) }
        ghAttempt.getOrNull()?.let { result ->
            if (result.status == UpdateInfo.Status.UPDATE_AVAILABLE || result.status == UpdateInfo.Status.UP_TO_DATE) {
                return result
            }
        }

        // 2. Fall back to PC Wi-Fi Bridge (/api/version) if configured.
        val cleanBridge = pcBridgeUrl.trim().trimEnd('/')
        if (cleanBridge.startsWith("http://") || cleanBridge.startsWith("https://")) {
            val pcAttempt = runCatching { queryPcBridge(currentVersion, cleanBridge) }
            pcAttempt.getOrNull()?.let { return it }
        }

        val ghFailure = ghAttempt.exceptionOrNull()?.message ?: ghAttempt.getOrNull()?.message.orEmpty()
        return if (ghFailure.contains("404") || ghFailure.contains("401") || ghFailure.contains("403")) {
            UpdateInfo(
                status = UpdateInfo.Status.MANUAL_BROWSER_NEEDED,
                currentVersion = currentVersion,
                message = "Repo is private or requires login. Tap \"GitHub Releases\" to check in browser, or connect PC Wi-Fi Bridge."
            )
        } else {
            UpdateInfo(
                status = UpdateInfo.Status.ERROR,
                currentVersion = currentVersion,
                message = ghFailure.ifEmpty { "Unable to reach GitHub or PC Bridge." }
            )
        }
    }

    private fun queryGitHubLatest(currentVersion: String, githubToken: String): UpdateInfo {
        val conn = (URL(GITHUB_LATEST_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "CGM-Automation-Android")
            if (githubToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${githubToken.trim()}")
            }
        }

        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return UpdateInfo(
                    status = UpdateInfo.Status.ERROR,
                    currentVersion = currentVersion,
                    message = "GitHub HTTP $code"
                )
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").removePrefix("v")
            val notes = json.optString("body", "")
            val assets = json.optJSONArray("assets")
            var apkUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        apkUrl = if (githubToken.isNotBlank()) {
                            asset.optString("url")
                        } else {
                            asset.optString("browser_download_url")
                        }
                        break
                    }
                }
            }

            if (tag.isNotEmpty() && compareVersions(tag, currentVersion) > 0 && apkUrl.isNotEmpty()) {
                UpdateInfo(
                    status = UpdateInfo.Status.UPDATE_AVAILABLE,
                    currentVersion = currentVersion,
                    latestVersion = tag,
                    downloadUrl = apkUrl,
                    releaseNotes = notes,
                    source = "GitHub Release",
                    message = "Update v$tag is available!"
                )
            } else {
                UpdateInfo(
                    status = UpdateInfo.Status.UP_TO_DATE,
                    currentVersion = currentVersion,
                    latestVersion = tag.ifEmpty { currentVersion },
                    source = "GitHub Release",
                    message = "You are on the latest version (v$currentVersion)."
                )
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun queryPcBridge(currentVersion: String, cleanBridge: String): UpdateInfo {
        val conn = (URL("$cleanBridge/api/version").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4000
            readTimeout = 6000
            setRequestProperty("Accept", "application/json")
        }

        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("PC Bridge HTTP $code")
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val latest = json.optString("version", "0.0.0")
            val dlPath = json.optString("downloadPath", "")
            if (dlPath.isNotEmpty() && compareVersions(latest, currentVersion) > 0) {
                UpdateInfo(
                    status = UpdateInfo.Status.UPDATE_AVAILABLE,
                    currentVersion = currentVersion,
                    latestVersion = latest,
                    downloadUrl = "$cleanBridge$dlPath",
                    releaseNotes = "Latest APK ready on your PC (${json.optString("fileName")}).",
                    source = "PC Wi-Fi Bridge",
                    message = "Update v$latest is available from PC Bridge!"
                )
            } else {
                UpdateInfo(
                    status = UpdateInfo.Status.UP_TO_DATE,
                    currentVersion = currentVersion,
                    latestVersion = latest,
                    source = "PC Wi-Fi Bridge",
                    message = "You are on the latest version (v$currentVersion)."
                )
            }
        } finally {
            conn.disconnect()
        }
    }

    fun downloadApkFile(context: Context, downloadUrl: String, githubToken: String): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "cgm-update.apk")

        val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 10000
            readTimeout = 60000
            setRequestProperty("User-Agent", "CGM-Automation-Android")
            if (githubToken.isNotBlank() && downloadUrl.contains("api.github.com")) {
                setRequestProperty("Authorization", "Bearer ${githubToken.trim()}")
                setRequestProperty("Accept", "application/octet-stream")
            }
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Download failed (HTTP $code)")
            }
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            }
            return outFile
        } finally {
            conn.disconnect()
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
