package com.ddr.cgmautomation.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

data class UpdateInfo(
    val status: Status,
    val currentVersion: String,
    val latestVersion: String = "",
    val downloadUrl: String = "",
    val releaseNotes: String = "",
    val source: String = "",
    val message: String = "",
    val httpCode: Int = 0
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
    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private const val MIN_APK_BYTES = 1024L
    private const val MAX_REDIRECTS = 5
    private val downloadInProgress = AtomicBoolean(false)
    private val VERSION_TAG_REGEX = Regex("^[vV]?\\d+(\\.\\d+){0,3}$")
    private val TRUSTED_GITHUB_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    fun compareVersions(a: String, b: String): Int {
        val partsA = a.trim().trimStart('v', 'V').split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val partsB = b.trim().trimStart('v', 'V').split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val len = maxOf(partsA.size, partsB.size)
        for (i in 0 until len) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    internal fun isTrustedDownloadUrl(urlStr: String): Boolean = runCatching {
        if (urlStr.any { it == '\\' || it.code < 32 }) return@runCatching false
        val url = URL(urlStr)
        val host = url.host.lowercase()
        url.protocol.equals("https", ignoreCase = true) &&
            url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            host in TRUSTED_GITHUB_HOSTS
    }.getOrDefault(false)

    fun checkForUpdates(currentVersion: String, githubToken: String): UpdateInfo {
        val ghAttempt = runCatching { queryGitHubLatest(currentVersion, githubToken) }
        ghAttempt.getOrNull()?.let { result ->
            if (result.status == UpdateInfo.Status.UPDATE_AVAILABLE || result.status == UpdateInfo.Status.UP_TO_DATE) {
                return result
            }
            if (result.httpCode == 403 && result.message.contains("rate limit", ignoreCase = true)) {
                return UpdateInfo(
                    status = UpdateInfo.Status.ERROR,
                    currentVersion = currentVersion,
                    httpCode = 403,
                    message = result.message
                )
            }
            if (result.httpCode == 401 || result.httpCode == 403 || result.httpCode == 404) {
                return UpdateInfo(
                    status = UpdateInfo.Status.MANUAL_BROWSER_NEEDED,
                    currentVersion = currentVersion,
                    httpCode = result.httpCode,
                    message = "Repo is private or requires login. Tap \"GitHub Releases\" to check in browser."
                )
            }
            return result
        }

        val ghFailure = ghAttempt.exceptionOrNull()?.message.orEmpty()
        return UpdateInfo(
            status = UpdateInfo.Status.ERROR,
            currentVersion = currentVersion,
            message = ghFailure.ifEmpty { "Unable to reach GitHub Releases." }
        )
    }

    private fun queryGitHubLatest(currentVersion: String, githubToken: String): UpdateInfo {
        val conn = (URL(GITHUB_LATEST_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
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
                val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.trim().orEmpty()
                val msg = if (code == 403 && remaining == "0") {
                    "GitHub API rate limit reached (60/hr). Try later, add a token, or tap GitHub Releases."
                } else {
                    "GitHub HTTP $code"
                }
                return UpdateInfo(
                    status = UpdateInfo.Status.ERROR,
                    currentVersion = currentVersion,
                    httpCode = code,
                    message = msg
                )
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (sb.length < 512 * 1024) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
            val json = JSONObject(body)
            val rawTag = json.optNonNullString("tag_name")
            val tag = if (VERSION_TAG_REGEX.matches(rawTag)) rawTag.trimStart('v', 'V') else ""
            val notes = json.optNonNullString("body").take(1000)
            val assets = json.optJSONArray("assets")
            var apkUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optNonNullString("name").endsWith(".apk", ignoreCase = true)) {
                        val candidate = if (githubToken.isNotBlank()) {
                            asset.optNonNullString("url")
                        } else {
                            asset.optNonNullString("browser_download_url")
                        }
                        if (isTrustedDownloadUrl(candidate)) {
                            apkUrl = candidate
                            break
                        }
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

    fun downloadApkFile(
        context: Context,
        downloadUrl: String,
        githubToken: String,
        onProgress: ((percent: Int) -> Unit)? = null
    ): File {
        if (!downloadInProgress.compareAndSet(false, true)) {
            throw IllegalStateException("An update download is already in progress.")
        }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val partFile = File(dir, "cgm-update.apk.part")
        val outFile = File(dir, "cgm-update.apk")

        var currentUrl = downloadUrl.trim()
        var redirects = 0
        try {
            while (true) {
                if (!isTrustedDownloadUrl(currentUrl)) {
                    throw SecurityException("Untrusted update download URL blocked.")
                }
                val parsed = URL(currentUrl)
                val conn = (parsed.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 10000
                    readTimeout = 60000
                    setRequestProperty("User-Agent", "CGM-Automation-Android")
                    // Never forward Authorization header outside api.github.com (e.g., on CDN redirects).
                    if (githubToken.isNotBlank() && parsed.host.equals("api.github.com", ignoreCase = true)) {
                        setRequestProperty("Authorization", "Bearer ${githubToken.trim()}")
                        setRequestProperty("Accept", "application/octet-stream")
                    }
                }

                try {
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")?.trim().orEmpty()
                        if (location.isEmpty() || ++redirects > MAX_REDIRECTS) {
                            throw IllegalStateException("Too many or invalid redirects while downloading update.")
                        }
                        currentUrl = URL(parsed, location).toString()
                        continue
                    }
                    if (code !in 200..299) {
                        throw IllegalStateException("Download failed (HTTP $code)")
                    }
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_APK_BYTES) {
                        throw IllegalStateException("Update file exceeds maximum allowed size (80 MB).")
                    }

                    var totalBytes = 0L
                    var lastReportedPct = -1
                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(16_384)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                totalBytes += n
                                if (totalBytes > MAX_APK_BYTES) {
                                    throw IllegalStateException("Update download exceeded maximum allowed size (80 MB).")
                                }
                                output.write(buf, 0, n)
                                if (onProgress != null && contentLength > 0L) {
                                    val pct = ((totalBytes * 100L) / contentLength).toInt().coerceIn(0, 100)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                    if (contentLength > 0L && totalBytes != contentLength) {
                        throw IllegalStateException("Incomplete APK download ($totalBytes/$contentLength bytes). Please retry.")
                    }
                    if (totalBytes < MIN_APK_BYTES || !hasZipMagicHeader(partFile) || !hasAndroidManifestInApk(partFile)) {
                        throw IllegalStateException("Downloaded file is not a valid APK package.")
                    }
                    verifyDownloadedApkIdentity(context, partFile)
                    if (outFile.exists() && !outFile.delete()) {
                        throw IllegalStateException("Unable to replace previous update file.")
                    }
                    if (!partFile.renameTo(outFile)) {
                        partFile.copyTo(outFile, overwrite = true)
                        partFile.delete()
                    }
                    if (onProgress != null && lastReportedPct < 100) {
                        onProgress(100)
                    }
                    return outFile
                } catch (t: Throwable) {
                    runCatching { partFile.delete() }
                    throw t
                } finally {
                    conn.disconnect()
                }
            }
        } finally {
            downloadInProgress.set(false)
        }
    }

    private fun verifyDownloadedApkIdentity(context: Context, apkFile: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw IllegalStateException("Downloaded APK metadata could not be read.")
        if (archive.packageName != context.packageName) {
            throw SecurityException("Downloaded APK package mismatch (${archive.packageName}).")
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return
        val expectedDigests = signingCertDigests(installed)
        val actualDigests = signingCertDigests(archive)
        if (expectedDigests.isNotEmpty() && (actualDigests.isEmpty() || expectedDigests != actualDigests)) {
            throw SecurityException("Downloaded APK signing certificate does not match installed app.")
        }
    }

    private fun signingCertDigests(info: android.content.pm.PackageInfo): Set<String> {
        val md = MessageDigest.getInstance("SHA-256")
        val sigBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val sigs = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
            sigs?.map { it.toByteArray() }.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }
        return sigBytes.map { bytes ->
            md.reset()
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    internal fun hasAndroidManifestInApk(file: File): Boolean = runCatching {
        ZipFile(file).use { zip -> zip.getEntry("AndroidManifest.xml") != null }
    }.getOrDefault(false)

    internal fun hasZipMagicHeader(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 4L) return@runCatching false
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) != 4) return@runCatching false
        }
        header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }.getOrDefault(false)

    fun canInstallPackages(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        require(apkFile.exists() && apkFile.length() >= MIN_APK_BYTES) {
            "APK file is missing or incomplete."
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
