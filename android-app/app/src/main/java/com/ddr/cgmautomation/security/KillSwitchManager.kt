package com.ddr.cgmautomation.security

import android.content.Intent
import android.net.Uri
import com.ddr.cgmautomation.update.UpdateManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class KillSwitchPolicy(
    val enabled: Boolean = true,
    val disabled: Boolean = false,
    val revoked: Boolean = false,
    val wipeData: Boolean = false,
    val wipeDataSpecified: Boolean = false,
    val minVersion: String = "",
    val expiresAtRaw: String = "",
    val expiresAtMs: Long? = null,
    val offlineGraceHours: Int = 0,
    val title: String = KillSwitchManager.DEFAULT_DISABLED_TITLE,
    val message: String = KillSwitchManager.DEFAULT_DISABLED_MESSAGE,
    val showUninstallButton: Boolean = true
)

data class KillSwitchDecision(
    val status: Status,
    val wipeData: Boolean = false,
    val title: String = KillSwitchManager.DEFAULT_DISABLED_TITLE,
    val message: String = KillSwitchManager.DEFAULT_DISABLED_MESSAGE,
    val showUninstallButton: Boolean = true,
    val offlineGraceHours: Int = 0,
    val fromServer: Boolean = false,
    val reason: String = ""
) {
    enum class Status {
        ALLOWED,
        LOCKED,
        OFFLINE_LOCKED
    }

    val isLocked: Boolean
        get() = status == Status.LOCKED || status == Status.OFFLINE_LOCKED
}

/**
 * Checks a read-only HTTPS JSON kill-switch config (secret GitHub Gist) so the admin can
 * remotely lock the app, wipe saved local credentials/sessions, and prompt users to uninstall.
 * Uses only standard HTTPS GET — no sensitive Android permissions required.
 */
object KillSwitchManager {
    const val DEFAULT_CONFIG_URL =
        "https://gist.githubusercontent.com/ddrchromebook-tech/a2d4a01a7907b2d440b9b22fc1d05598/raw/cgm_kill_switch.json"
    const val DEFAULT_DISABLED_TITLE = "App Disabled by Admin"
    const val DEFAULT_DISABLED_MESSAGE =
        "This app has been disabled by the administrator. All saved data has been cleared. Please uninstall the app or contact admin."

    private const val MAX_CONFIG_BYTES = 16 * 1024
    private const val MAX_REDIRECTS = 3
    private val VERSION_REGEX = Regex("^[vV]?\\d+(\\.\\d+){0,3}$")
    private val TRUSTED_HOSTS = setOf(
        "gist.githubusercontent.com",
        "gist.github.com"
    )

    private fun JSONObject.optCleanString(key: String): String =
        if (!has(key) || isNull(key)) "" else optString(key, "").trim()

    internal fun isTrustedConfigUrl(urlStr: String): Boolean = runCatching {
        if (urlStr.isBlank() || urlStr.any { it == '\\' || it.code < 32 }) return@runCatching false
        val url = URL(urlStr)
        val host = url.host.lowercase()
        url.protocol.equals("https", ignoreCase = true) &&
            url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            host in TRUSTED_HOSTS
    }.getOrDefault(false)

    internal fun parseExpiryMs(raw: String): Long? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        runCatching { return Instant.parse(clean).toEpochMilli() }
        // Date-only format (YYYY-MM-DD): treat as end of that UTC day so it remains usable through that date.
        if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(clean)) {
            return runCatching {
                LocalDate.parse(clean).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return null
    }

    internal fun parsePolicyJson(rawJson: String): KillSwitchPolicy? {
        val clean = rawJson.trimStart('\uFEFF').trim()
        if (clean.isEmpty() || clean.length > MAX_CONFIG_BYTES) return null
        val json = runCatching { JSONObject(clean) }.getOrNull() ?: return null

        val enabled = if (json.has("enabled") && !json.isNull("enabled")) json.optBoolean("enabled", true) else true
        val disabled = if (json.has("disabled") && !json.isNull("disabled")) json.optBoolean("disabled", false) else false
        val revoked = if (json.has("revoked") && !json.isNull("revoked")) json.optBoolean("revoked", false) else false
        val wipeSpecified = json.has("wipeData") && !json.isNull("wipeData")
        val wipeData = if (wipeSpecified) json.optBoolean("wipeData", false) else false
        val rawMinVer = json.optCleanString("minVersion")
        val minVersion = if (VERSION_REGEX.matches(rawMinVer)) rawMinVer.trimStart('v', 'V') else ""
        val expiresAtRaw = json.optCleanString("expiresAt")
        val expiresAtMs = parseExpiryMs(expiresAtRaw)
        val offlineGraceHours = if (json.has("offlineGraceHours") && !json.isNull("offlineGraceHours")) {
            json.optInt("offlineGraceHours", 0).coerceIn(0, 8760)
        } else {
            0
        }
        val title = json.optCleanString("title").take(80).ifBlank { DEFAULT_DISABLED_TITLE }
        val message = json.optCleanString("message").take(500).ifBlank { DEFAULT_DISABLED_MESSAGE }
        val showUninstall = if (json.has("showUninstallButton") && !json.isNull("showUninstallButton")) {
            json.optBoolean("showUninstallButton", true)
        } else {
            true
        }

        return KillSwitchPolicy(
            enabled = enabled,
            disabled = disabled,
            revoked = revoked,
            wipeData = wipeData,
            wipeDataSpecified = wipeSpecified,
            minVersion = minVersion,
            expiresAtRaw = expiresAtRaw,
            expiresAtMs = expiresAtMs,
            offlineGraceHours = offlineGraceHours,
            title = title,
            message = message,
            showUninstallButton = showUninstall
        )
    }

    internal fun evaluatePolicy(
        policy: KillSwitchPolicy,
        currentVersion: String,
        nowMs: Long = System.currentTimeMillis()
    ): KillSwitchDecision {
        val isDisabled = !policy.enabled || policy.disabled || policy.revoked
        if (isDisabled) {
            val shouldWipe = if (policy.wipeDataSpecified) policy.wipeData else true
            return KillSwitchDecision(
                status = KillSwitchDecision.Status.LOCKED,
                wipeData = shouldWipe,
                title = policy.title,
                message = policy.message,
                showUninstallButton = policy.showUninstallButton,
                offlineGraceHours = policy.offlineGraceHours,
                fromServer = true,
                reason = "Remote kill-switch disabled app"
            )
        }
        if (policy.expiresAtMs != null && nowMs >= policy.expiresAtMs) {
            val msg = if (policy.message == DEFAULT_DISABLED_MESSAGE) {
                "This app build expired on ${policy.expiresAtRaw}. Please contact admin or install the latest version."
            } else {
                policy.message
            }
            return KillSwitchDecision(
                status = KillSwitchDecision.Status.LOCKED,
                wipeData = policy.wipeData,
                title = if (policy.title == DEFAULT_DISABLED_TITLE) "App Expired" else policy.title,
                message = msg,
                showUninstallButton = policy.showUninstallButton,
                offlineGraceHours = policy.offlineGraceHours,
                fromServer = true,
                reason = "App expired (${policy.expiresAtRaw})"
            )
        }
        if (policy.minVersion.isNotBlank() && UpdateManager.compareVersions(currentVersion, policy.minVersion) < 0) {
            return KillSwitchDecision(
                status = KillSwitchDecision.Status.LOCKED,
                wipeData = policy.wipeData,
                title = "Update Required",
                message = "Version v$currentVersion is no longer supported. Minimum required version is v${policy.minVersion}. Please install the latest APK or contact admin.",
                showUninstallButton = policy.showUninstallButton,
                offlineGraceHours = policy.offlineGraceHours,
                fromServer = true,
                reason = "Below minVersion ${policy.minVersion}"
            )
        }
        return KillSwitchDecision(
            status = KillSwitchDecision.Status.ALLOWED,
            wipeData = policy.wipeData,
            offlineGraceHours = policy.offlineGraceHours,
            fromServer = true,
            reason = if (policy.wipeData) "Remote wipe requested" else "Enabled"
        )
    }

    internal fun evaluateOfflineFallback(
        persistedLocked: Boolean,
        persistedTitle: String,
        persistedMessage: String,
        persistedShowUninstall: Boolean,
        offlineGraceHours: Int,
        lastOkCheckMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): KillSwitchDecision {
        if (persistedLocked) {
            return KillSwitchDecision(
                status = KillSwitchDecision.Status.LOCKED,
                wipeData = false,
                title = persistedTitle.ifBlank { DEFAULT_DISABLED_TITLE },
                message = persistedMessage.ifBlank { DEFAULT_DISABLED_MESSAGE },
                showUninstallButton = persistedShowUninstall,
                offlineGraceHours = offlineGraceHours,
                fromServer = false,
                reason = "Locked (cached state; offline)"
            )
        }
        if (offlineGraceHours > 0 && lastOkCheckMs > 0L) {
            val elapsedMs = nowMs - lastOkCheckMs
            val maxOfflineMs = offlineGraceHours.toLong() * 3_600_000L
            if (elapsedMs > maxOfflineMs) {
                return KillSwitchDecision(
                    status = KillSwitchDecision.Status.OFFLINE_LOCKED,
                    wipeData = false,
                    title = "Verification Required",
                    message = "Unable to verify app status for more than $offlineGraceHours hour(s). Connect to the internet and tap Retry Check.",
                    showUninstallButton = false,
                    offlineGraceHours = offlineGraceHours,
                    fromServer = false,
                    reason = "Exceeded offline grace period (${offlineGraceHours}h)"
                )
            }
        }
        return KillSwitchDecision(
            status = KillSwitchDecision.Status.ALLOWED,
            wipeData = false,
            offlineGraceHours = offlineGraceHours,
            fromServer = false,
            reason = "Offline (allowed)"
        )
    }

    fun checkRemote(
        currentVersion: String,
        persistedLocked: Boolean,
        persistedTitle: String,
        persistedMessage: String,
        persistedShowUninstall: Boolean,
        persistedGraceHours: Int,
        lastOkCheckMs: Long,
        configUrl: String = DEFAULT_CONFIG_URL,
        nowMs: Long = System.currentTimeMillis()
    ): KillSwitchDecision {
        val rawBody = runCatching { fetchConfigBody(configUrl, nowMs) }.getOrNull()
        val policy = rawBody?.let { parsePolicyJson(it) }
        if (policy != null) {
            return evaluatePolicy(policy, currentVersion, nowMs)
        }
        return evaluateOfflineFallback(
            persistedLocked = persistedLocked,
            persistedTitle = persistedTitle,
            persistedMessage = persistedMessage,
            persistedShowUninstall = persistedShowUninstall,
            offlineGraceHours = persistedGraceHours,
            lastOkCheckMs = lastOkCheckMs,
            nowMs = nowMs
        )
    }

    private fun fetchConfigBody(baseUrl: String, nowMs: Long): String? {
        val sep = if (baseUrl.contains('?')) "&" else "?"
        var currentUrl = "${baseUrl.trim()}${sep}ts=$nowMs"
        var redirects = 0
        while (true) {
            if (!isTrustedConfigUrl(currentUrl)) return null
            val parsed = URL(currentUrl)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json, text/plain")
                setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("User-Agent", "CGM-Automation-Android")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty() || ++redirects > MAX_REDIRECTS) return null
                    currentUrl = URL(parsed, location).toString()
                    continue
                }
                if (code !in 200..299) return null
                return BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(2048)
                    while (sb.length < MAX_CONFIG_BYTES) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    fun buildUninstallIntent(packageName: String): Intent =
        Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
