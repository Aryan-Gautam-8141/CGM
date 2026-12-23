package com.ddr.cgmautomation.network

import com.ddr.cgmautomation.parser.TraxSmartParser
import com.ddr.cgmautomation.parser.VentelSimLookupResult
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

data class VentelAccountConfig(
    val slot: Int,
    val label: String,
    val phone: String,
    val password: String
)

data class VentelTokenCache(
    val accessToken: String = "",
    val refreshToken: String = "",
    val accessExpiresAtMs: Long = 0L,
    val refreshExpiresAtMs: Long = 0L
) {
    fun isAccessValid(nowMs: Long = System.currentTimeMillis()): Boolean =
        accessToken.isNotBlank() && accessExpiresAtMs > (nowMs + 60_000L)

    fun isRefreshValid(nowMs: Long = System.currentTimeMillis()): Boolean =
        refreshToken.isNotBlank() && refreshExpiresAtMs > (nowMs + 60_000L)

    fun toJson(): String = JSONObject().apply {
        put("accessToken", accessToken)
        put("refreshToken", refreshToken)
        put("accessExpiresAtMs", accessExpiresAtMs)
        put("refreshExpiresAtMs", refreshExpiresAtMs)
    }.toString()

    companion object {
        fun fromJson(raw: String): VentelTokenCache {
            if (raw.isBlank()) return VentelTokenCache()
            return runCatching {
                val o = JSONObject(raw)
                VentelTokenCache(
                    accessToken = o.optString("accessToken", ""),
                    refreshToken = o.optString("refreshToken", ""),
                    accessExpiresAtMs = o.optLong("accessExpiresAtMs", 0L),
                    refreshExpiresAtMs = o.optLong("refreshExpiresAtMs", 0L)
                )
            }.getOrDefault(VentelTokenCache())
        }
    }
}

interface VentelTokenStore {
    fun loadTokens(slot: Int): VentelTokenCache
    fun saveTokens(slot: Int, cache: VentelTokenCache)
    fun clearTokens(slot: Int)
}

object VentelClient {
    private const val API_BASE = "https://api.ventel.in/v1"
    private const val LOGIN_URL = "$API_BASE/auth/login"
    private const val REFRESH_URL = "$API_BASE/auth/refresh-tokens"
    private const val SIM_LOOKUP_URL = "$API_BASE/sim?number="
    private const val MAX_RESPONSE_BYTES = 1024 * 1024
    // Public client-side password transport key from Ventel's web bundle (src/config/aes.secret.js).
    private const val VENTEL_PUBLIC_AES_KEY_HEX =
        "7e5432f8f34fc4972cafbb1fdececc2e72cfdcece09d686e153b205731df683b"

    private val lookupPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ventel-lookup").apply { isDaemon = true }
    }

    internal fun isAllowedVentelUrl(urlStr: String): Boolean = runCatching {
        val u = URL(urlStr)
        u.protocol.equals("https", ignoreCase = true) &&
            u.userInfo == null &&
            u.host.equals("api.ventel.in", ignoreCase = true) &&
            (u.port == -1 || u.port == 443)
    }.getOrDefault(false)

    internal fun normalizeVentelUsername(rawPhone: String): String {
        val digits = rawPhone.replace(Regex("\\D+"), "")
        return when {
            digits.length == 10 -> "+91$digits"
            digits.length == 12 && digits.startsWith("91") -> "+$digits"
            digits.length == 11 && digits.startsWith("0") -> "+91${digits.substring(1)}"
            else -> throw IllegalArgumentException("Enter a valid 10-digit Ventel phone number.")
        }
    }

    // AES/ECB/PKCS5Padding is strictly mandated by Ventel's server login endpoint (not local storage;
    // local credentials & tokens are stored with Android Keystore AES/GCM/NoPadding in AppPrefs).
    @android.annotation.SuppressLint("GetInstance")
    internal fun encryptPasswordHex(plainPassword: String): String {
        val keyBytes = hexToBytes(VENTEL_PUBLIC_AES_KEY_HEX)
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val encrypted = cipher.doFinal(plainPassword.toByteArray(Charsets.UTF_8))
        return encrypted.joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }
    }

    internal fun decodeJwtExpiryMs(jwt: String, fallbackOffsetMs: Long): Long {
        val now = System.currentTimeMillis()
        val parts = jwt.split('.')
        if (parts.size < 2) return now + fallbackOffsetMs
        return runCatching {
            val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
            val expSec = JSONObject(String(payloadBytes, Charsets.UTF_8)).optLong("exp", 0L)
            if (expSec > 0L) expSec * 1000L else now + fallbackOffsetMs
        }.getOrDefault(now + fallbackOffsetMs)
    }

    internal fun buildLookupQueries(iccid: String, imei: String): List<String> {
        val cleanIccid = iccid.trim().uppercase(Locale.US)
        val cleanImei = imei.trim()
        val list = mutableListOf<String>()
        if (cleanIccid.isNotBlank()) {
            list.add(cleanIccid)
            // Labels/barcodes sometimes include trailing hex padding 'F' while Ventel stores 20-char ICCID.
            val stripped = cleanIccid.trimEnd('F')
            if (stripped.length in 18..21 && stripped != cleanIccid) {
                list.add(stripped)
            }
        }
        if (cleanImei.isNotBlank()) {
            list.add(cleanImei)
        }
        return list.distinct()
    }

    internal fun parseSimLookupResponse(
        jsonBody: String,
        accountLabel: String,
        fallbackQueryIccid: String,
        fallbackQueryImei: String,
        searchQuery: String = ""
    ): VentelSimLookupResult {
        val root = runCatching { JSONObject(jsonBody) }.getOrNull()
            ?: return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "Invalid Ventel response.")
        if (!root.optBoolean("success", true)) {
            return VentelSimLookupResult(
                ok = false,
                accountLabel = accountLabel,
                error = root.optString("message", "Ventel lookup failed.")
            )
        }
        val data = root.optJSONObject("data")
            ?: return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "SIM not found.")
        val sims = data.optJSONArray("sims")
        if (sims == null || sims.length() == 0) {
            return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "SIM not found.")
        }
        // Strictly map sim.primary -> E SIM 1 and sim.fallback -> E SIM 2 (ignore provisioned[]).
        // If multiple rows return for a query, prefer an exact ICCID / IMEI match.
        val needle = searchQuery.ifBlank { fallbackQueryIccid.ifBlank { fallbackQueryImei } }.trim().uppercase(Locale.US)
        val needleBare = needle.trimEnd('F')
        var sim: JSONObject? = null
        if (sims.length() > 1 && needle.isNotBlank()) {
            for (i in 0 until sims.length()) {
                val cand = sims.optJSONObject(i) ?: continue
                val pIccid = cand.optJSONObject("primary")?.optString("ICCID", "").orEmpty().trim().uppercase(Locale.US)
                val fIccid = cand.optJSONObject("fallback")?.optString("ICCID", "").orEmpty().trim().uppercase(Locale.US)
                val dImei = cand.optJSONObject("device")?.optString("imei", "").orEmpty().trim().uppercase(Locale.US)
                if (pIccid == needle || pIccid == needleBare || fIccid == needle || fIccid == needleBare || dImei == needle) {
                    sim = cand
                    break
                }
            }
        }
        if (sim == null) {
            if (sims.length() > 1 && needle.isNotBlank()) {
                return VentelSimLookupResult(
                    ok = false,
                    accountLabel = accountLabel,
                    error = "Multiple SIMs returned (${sims.length()}) without exact match."
                )
            }
            sim = sims.optJSONObject(0)
        }
        if (sim == null) {
            return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "Empty SIM object.")
        }
        val primary = sim.optJSONObject("primary")
            ?: return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "Missing primary SIM details.")
        val fallback = sim.optJSONObject("fallback")
            ?: return VentelSimLookupResult(ok = false, accountLabel = accountLabel, error = "Missing fallback SIM details.")

        val primaryMsisdn = primary.optString("MSISDN", "").replace(Regex("\\D+"), "")
        val primaryMno = primary.optString("MNO", "").trim()
        val primaryIccid = primary.optString("ICCID", "").trim().uppercase(Locale.US)
        val fallbackMsisdn = fallback.optString("MSISDN", "").replace(Regex("\\D+"), "")
        val fallbackMno = fallback.optString("MNO", "").trim()

        val primaryMapped = TraxSmartParser.mapVentelOperator(primaryMno)
            ?: return VentelSimLookupResult(
                ok = false,
                accountLabel = accountLabel,
                error = "Unsupported Primary operator: \"$primaryMno\""
            )
        val fallbackMapped = TraxSmartParser.mapVentelOperator(fallbackMno)
            ?: return VentelSimLookupResult(
                ok = false,
                accountLabel = accountLabel,
                error = "Unsupported Secondary operator: \"$fallbackMno\""
            )
        if (primaryMsisdn.length !in 10..30 || fallbackMsisdn.length !in 10..30) {
            return VentelSimLookupResult(
                ok = false,
                accountLabel = accountLabel,
                error = "Invalid MSISDN length in Ventel response (Primary=${primaryMsisdn.length}, Secondary=${fallbackMsisdn.length})."
            )
        }

        val status = sim.optString("status", "").trim()
        val activationStatus = sim.optString("activationStatus", "").trim()
        val deviceObj = sim.optJSONObject("device")
        val linkedImei = deviceObj?.optString("imei", "").orEmpty().replace(Regex("\\s+"), "")

        return VentelSimLookupResult(
            ok = true,
            accountLabel = accountLabel,
            imei = fallbackQueryImei.ifBlank { linkedImei },
            iccid = fallbackQueryIccid.ifBlank { primaryIccid },
            status = status,
            activationStatus = activationStatus,
            isActive = TraxSmartParser.isSimStatusActive(status, activationStatus),
            primaryMsisdn = primaryMsisdn,
            primaryMno = primaryMno,
            primaryProviderName = primaryMapped.first,
            primaryProviderValue = primaryMapped.second,
            fallbackMsisdn = fallbackMsisdn,
            fallbackMno = fallbackMno,
            fallbackProviderName = fallbackMapped.first,
            fallbackProviderValue = fallbackMapped.second
        )
    }

    fun lookupAcrossAccounts(
        accounts: List<VentelAccountConfig>,
        tokenStore: VentelTokenStore,
        iccid: String,
        imei: String
    ): VentelSimLookupResult {
        val activeAccounts = accounts.filter { it.phone.isNotBlank() && it.password.isNotBlank() }
        if (activeAccounts.isEmpty()) {
            return VentelSimLookupResult(
                ok = false,
                error = "Ventel M2M accounts not configured. Open Updates & Log -> Ventel Accounts and save both logins once."
            )
        }
        val queries = buildLookupQueries(iccid, imei)
        if (queries.isEmpty()) {
            return VentelSimLookupResult(ok = false, error = "Enter or scan an ICCID (or IMEI) first.")
        }

        val matchRef = AtomicReference<VentelSimLookupResult?>(null)
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(activeAccounts.size)
        val finishedCount = AtomicInteger(0)

        for (account in activeAccounts) {
            lookupPool.execute {
                try {
                    var found: VentelSimLookupResult? = null
                    var lastErr = "SIM not found."
                    for (q in queries) {
                        if (matchRef.get() != null) break
                        val res = lookupSingleAccount(account, tokenStore, q, iccid, imei)
                        if (res.ok) {
                            found = res
                            break
                        }
                        lastErr = res.error.ifBlank { lastErr }
                        // If auth failed outright, don't retry second query against the same bad credentials.
                        if (lastErr.contains("login failed", ignoreCase = true) ||
                            lastErr.contains("401") ||
                            lastErr.contains("invalid credential", ignoreCase = true) ||
                            lastErr.contains("incorrect password", ignoreCase = true) ||
                            lastErr.contains("Invalid 10-digit", ignoreCase = true)
                        ) {
                            break
                        }
                    }
                    if (found != null) {
                        matchRef.compareAndSet(null, found)
                        // Release waiter immediately once a match succeeds.
                        while (latch.count > 0L) latch.countDown()
                    } else {
                        errors.add("${account.label}: $lastErr")
                    }
                } catch (err: Throwable) {
                    errors.add("${account.label}: ${err.message ?: "Lookup error"}")
                } finally {
                    finishedCount.incrementAndGet()
                    latch.countDown()
                }
            }
        }

        latch.await(25, TimeUnit.SECONDS)
        matchRef.get()?.let { return it }

        val msg = if (errors.isNotEmpty()) {
            errors.joinToString(" | ")
        } else {
            "SIM details not found in configured Ventel accounts."
        }
        return VentelSimLookupResult(ok = false, error = msg)
    }

    private data class AuthResult(val token: String? = null, val error: String = "")

    private fun lookupSingleAccount(
        account: VentelAccountConfig,
        tokenStore: VentelTokenStore,
        query: String,
        originalIccid: String,
        originalImei: String
    ): VentelSimLookupResult {
        var auth = ensureAccessToken(account, tokenStore, forceRefresh = false)
        var token = auth.token
            ?: return VentelSimLookupResult(
                ok = false,
                accountLabel = account.label,
                error = auth.error.ifBlank { "Ventel login failed (check phone/password)." }
            )

        val url = SIM_LOOKUP_URL + URLEncoder.encode(query, "UTF-8")
        var res = ventelHttp(url, "GET", body = null, bearerToken = token)
        if (res.code == 401) {
            auth = ensureAccessToken(account, tokenStore, forceRefresh = true)
            token = auth.token
                ?: return VentelSimLookupResult(
                    ok = false,
                    accountLabel = account.label,
                    error = auth.error.ifBlank { "Ventel session refresh/login failed." }
                )
            res = ventelHttp(url, "GET", body = null, bearerToken = token)
        }
        if (res.code !in 200..299) {
            return VentelSimLookupResult(ok = false, accountLabel = account.label, error = "HTTP ${res.code}")
        }
        return parseSimLookupResponse(res.body, account.label, originalIccid, originalImei, searchQuery = query)
    }

    private fun ensureAccessToken(
        account: VentelAccountConfig,
        tokenStore: VentelTokenStore,
        forceRefresh: Boolean
    ): AuthResult {
        val cached = tokenStore.loadTokens(account.slot)
        if (!forceRefresh && cached.isAccessValid()) {
            return AuthResult(token = cached.accessToken)
        }
        if (cached.isRefreshValid()) {
            val refreshed = refreshAccessToken(account.slot, cached.refreshToken, tokenStore)
            if (refreshed.token != null) return refreshed
        }
        return loginAndCache(account, tokenStore)
    }

    private fun refreshAccessToken(
        slot: Int,
        refreshToken: String,
        tokenStore: VentelTokenStore
    ): AuthResult = runCatching {
        val payload = JSONObject().put("refreshToken", refreshToken).toString()
        val res = ventelHttp(REFRESH_URL, "POST", payload, bearerToken = null)
        if (res.code !in 200..299) {
            return@runCatching AuthResult(error = "Refresh HTTP ${res.code}")
        }
        val cache = parseTokenBundle(res.body, fallbackRefresh = refreshToken)
            ?: return@runCatching AuthResult(error = "Refresh response missing token (${describeTokenStructureKeys(res.body)})")
        tokenStore.saveTokens(slot, cache)
        AuthResult(token = cache.accessToken)
    }.getOrElse { err ->
        AuthResult(error = err.message ?: "Refresh error")
    }

    private fun loginAndCache(account: VentelAccountConfig, tokenStore: VentelTokenStore): AuthResult = runCatching {
        val username = normalizeVentelUsername(account.phone)
        val encryptedPassword = encryptPasswordHex(account.password)
        val payload = JSONObject()
            .put("username", username)
            .put("password", encryptedPassword)
            .toString()
        val res = ventelHttp(LOGIN_URL, "POST", payload, bearerToken = null)
        if (res.code !in 200..299) {
            val serverMsg = runCatching { JSONObject(res.body).optString("message", "") }.getOrDefault("").trim()
            val detail = if (serverMsg.isNotEmpty()) "Login failed (HTTP ${res.code}: ${serverMsg.take(80)})" else "Login failed (HTTP ${res.code})"
            return@runCatching AuthResult(error = detail)
        }
        val rootObj = runCatching { JSONObject(res.body) }.getOrNull()
        if (rootObj != null && !rootObj.optBoolean("success", true)) {
            val msg = rootObj.optString("message", "").trim().ifEmpty { "Login failed." }
            return@runCatching AuthResult(error = "Login failed (${msg.take(80)})")
        }
        val cache = parseTokenBundle(res.body, fallbackRefresh = "")
            ?: return@runCatching AuthResult(error = "Login response missing token (${describeTokenStructureKeys(res.body)})")
        tokenStore.saveTokens(account.slot, cache)
        AuthResult(token = cache.accessToken)
    }.getOrElse { err ->
        AuthResult(error = err.message ?: "Login network error")
    }

    private fun parseExpiresFieldMs(obj: JSONObject?): Long? {
        if (obj == null || !obj.has("expires") || obj.isNull("expires")) return null
        val num = obj.optLong("expires", Long.MIN_VALUE)
        if (num != Long.MIN_VALUE && num > 0L) {
            return if (num < 10_000_000_000L) num * 1000L else num
        }
        val raw = obj.optString("expires", "").trim()
        if (raw.isEmpty()) return null
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
    }

    // Returns only JSON key names (never values) to diagnose auth schema drift safely.
    internal fun describeTokenStructureKeys(jsonBody: String): String {
        val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return "non-json"
        fun keysOf(o: JSONObject): String =
            o.keys().asSequence().toList().sorted().take(12).joinToString(",")
        val data = root.optJSONObject("data")
        val tokenObj = data?.optJSONObject("token") ?: data?.optJSONObject("tokens")
        return buildString {
            append("root=[")
            append(keysOf(root))
            append("]")
            if (data != null) {
                append(" data=[")
                append(keysOf(data))
                append("]")
            }
            if (tokenObj != null) {
                append(" token=[")
                append(keysOf(tokenObj))
                append("]")
            }
        }
    }

    internal fun parseTokenBundle(jsonBody: String, fallbackRefresh: String): VentelTokenCache? {
        val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return null
        if (!root.optBoolean("success", true)) return null
        val data = root.optJSONObject("data") ?: root
        // Ventel /v1/auth/login returns data.token.{access,refresh};
        // /v1/auth/refresh-tokens returns data.{access,refresh?} directly.
        val container = data.optJSONObject("token")
            ?: data.optJSONObject("tokens")
            ?: data
        val accessObj = container.optJSONObject("access")
            ?: data.optJSONObject("access")
        val refreshObj = container.optJSONObject("refresh")
            ?: data.optJSONObject("refresh")
        val accessToken = accessObj?.optString("token", "")
            ?.takeIf { it.isNotBlank() }
            ?: container.optString("accessToken", "").takeIf { it.isNotBlank() }
            ?: data.optString("accessToken", "").takeIf { it.isNotBlank() }
            ?: return null
        val refreshToken = refreshObj?.optString("token", "")
            ?.takeIf { it.isNotBlank() }
            ?: container.optString("refreshToken", "").takeIf { it.isNotBlank() }
            ?: data.optString("refreshToken", "").takeIf { it.isNotBlank() }
            ?: fallbackRefresh
        val accessFallbackOffset = 23L * 3600L * 1000L
        val refreshFallbackOffset = 89L * 24L * 3600L * 1000L
        val accessExp = parseExpiresFieldMs(accessObj)
            ?: decodeJwtExpiryMs(accessToken, accessFallbackOffset)
        val refreshExp = if (refreshToken.isNotBlank()) {
            parseExpiresFieldMs(refreshObj)
                ?: decodeJwtExpiryMs(refreshToken, refreshFallbackOffset)
        } else {
            0L
        }
        return VentelTokenCache(accessToken, refreshToken, accessExp, refreshExp)
    }

    private data class RawRes(val code: Int, val body: String)

    private fun ventelHttp(urlStr: String, method: String, body: String?, bearerToken: String?): RawRes {
        require(isAllowedVentelUrl(urlStr)) { "Blocked non-Ventel URL." }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "CGM-Automation-Android")
            if (!bearerToken.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        return try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body)
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = if (stream != null) readBounded(stream, MAX_RESPONSE_BYTES) else ""
            RawRes(code, text)
        } finally {
            conn.disconnect()
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { s ->
            while (total < maxBytes) {
                val n = s.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
