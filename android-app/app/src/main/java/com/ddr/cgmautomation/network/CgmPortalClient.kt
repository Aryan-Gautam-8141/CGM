package com.ddr.cgmautomation.network

import android.webkit.CookieManager
import com.ddr.cgmautomation.model.DateParts
import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.VehicleEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class UnassignedDevicesResult(
    val ok: Boolean,
    val sessionExpired: Boolean = false,
    val imeiToDeviceSrNo: Map<String, String> = emptyMap(),
    val error: String = ""
)

data class DepotMapResult(
    val ok: Boolean,
    val sessionExpired: Boolean = false,
    val depotMap: Map<String, Pair<String, String>> = emptyMap(),
    val error: String = "",
    val fromFallback: Boolean = false
)

data class PortalSubmitResult(
    val status: Status,
    val code: String = "",
    val message: String = ""
) {
    enum class Status {
        SUBMITTED,
        ALREADY_EXISTS,
        ALREADY_REGISTERED,
        SESSION_EXPIRED,
        ERROR
    }
}

enum class DetectedPortalProfile {
    GPSBULL,
    TRAXSMART,
    CONFLICT,
    UNKNOWN
}

data class PortalProfileIdentity(
    val detectedProfile: DetectedPortalProfile = DetectedPortalProfile.UNKNOWN,
    val bannerUser: String = "",
    val agencyName: String = "",
    val availableModels: Map<String, String> = emptyMap(),
    val verifiedAtMs: Long = 0L
) {
    val displayName: String
        get() = bannerUser.ifBlank { agencyName }.ifBlank {
            when (detectedProfile) {
                DetectedPortalProfile.GPSBULL -> "GPSBull"
                DetectedPortalProfile.TRAXSMART -> "TraxSmart"
                DetectedPortalProfile.CONFLICT -> "Conflict"
                DetectedPortalProfile.UNKNOWN -> "Unverified"
            }
        }
}

enum class ProfileRouteKind {
    PROCEED_CURRENT,
    AUTO_SWITCH_TO_OTHER_SLOT,
    SHOW_MISMATCH_DIALOG,
    REQUIRE_LOGIN_FOR_TARGET,
    BLOCK_UNVERIFIED
}

data class ProfileRouteDecision(
    val kind: ProfileRouteKind,
    val targetMode: String,
    val detectedName: String = "",
    val message: String = ""
)

data class PortalAccountModelCheck(
    val ok: Boolean,
    val matches: Boolean,
    val sessionExpired: Boolean = false,
    val accountUser: String = "",
    val agencyName: String = "",
    val detectedProfile: DetectedPortalProfile = DetectedPortalProfile.UNKNOWN,
    val availableModels: Map<String, String> = emptyMap(),
    val message: String = ""
)

object CgmPortalClient {
    const val BASE_URL = "https://vtmscgm.gujarat.gov.in/"
    const val DEVICE_LIST_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList"
    const val DEVICE_ADD_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/AddData"
    const val VEHICLE_LIST_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"
    const val VEHICLE_GET_DEVICE_LIST_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/GetDeviceIdList"
    const val VEHICLE_ADD_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/AddData"

    const val MODE_GPSBULL = "GPSBULL"
    const val MODE_TRAXSMART = "TRAXSMART"

    private const val EXPIRED_COOKIE_SENTINEL = "__CGM_EXPIRED__"
    private val sessionLock = Any()

    private class SessionState {
        val cmMutationLock = Any()
        val inMemorySessionCookies = LinkedHashMap<String, String>()
        var sessionEpoch: Long = 0L
        var cachedDepotMap: Map<String, Pair<String, String>> = emptyMap()
        var cachedAccountModels: Map<String, String> = emptyMap()
        var cachedAccountUser: String = ""
        var cachedAgencyName: String = ""
        var cachedIdentity: PortalProfileIdentity? = null
    }

    private val sessionStates = ConcurrentHashMap<String, SessionState>()

    private fun normalizeMode(mode: String): String =
        if (mode.equals(MODE_TRAXSMART, ignoreCase = true)) MODE_TRAXSMART else MODE_GPSBULL

    private fun stateFor(mode: String): SessionState =
        sessionStates.computeIfAbsent(normalizeMode(mode)) { SessionState() }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    private fun JSONObject.optNonNullValueString(key: String): String =
        if (isNull(key)) "" else opt(key)?.toString()?.trim().orEmpty()

    private val fallbackKnownDepots: Map<String, Pair<String, String>> by lazy {
        buildLookupMap(
            listOf(
                "126" to "AMRELI",
                "127" to "JUNAGADH",
                "128" to "KACHCHH_WEST",
                "132" to "KHEDA",
                "133" to "PANCHMAHAL",
                "135" to "BHARUCH",
                "136" to "SURAT",
                "140" to "ARVALLI",
                "142" to "DEVBHUMIDWARKA",
                "145" to "MORBI",
                "146" to "GANDHINAGAR",
                "147" to "AHMEDABAD",
                "148" to "VALSAD",
                "149" to "ANAND",
                "150" to "NARMADA",
                "151" to "NAVSARI",
                "20407" to "Other State"
            )
        )
    }

    fun getCookieMutationLock(mode: String): Any = stateFor(mode).cmMutationLock

    fun clearSessionCaches(mode: String = MODE_GPSBULL) {
        synchronized(sessionLock) {
            val s = stateFor(mode)
            s.sessionEpoch += 1L
            s.cachedDepotMap = emptyMap()
            s.cachedAccountModels = emptyMap()
            s.cachedAccountUser = ""
            s.cachedAgencyName = ""
            s.cachedIdentity = null
            s.inMemorySessionCookies.clear()
        }
    }

    fun cacheAccountModels(
        models: Map<String, String>,
        accountUser: String = "",
        mode: String = MODE_GPSBULL,
        agencyName: String = "",
        identity: PortalProfileIdentity? = null
    ) {
        synchronized(sessionLock) {
            val s = stateFor(mode)
            if (models.isNotEmpty()) {
                s.cachedAccountModels = LinkedHashMap(models)
            }
            if (accountUser.isNotBlank()) {
                s.cachedAccountUser = accountUser.trim()
            }
            if (agencyName.isNotBlank()) {
                s.cachedAgencyName = agencyName.trim()
            }
            if (identity != null) {
                s.cachedIdentity = identity
            }
        }
    }

    fun getCachedIdentityOrNull(mode: String = MODE_GPSBULL): PortalProfileIdentity? = synchronized(sessionLock) {
        stateFor(mode).cachedIdentity
    }

    fun cacheAccountModelsFromJsonArray(
        jsonStr: String,
        accountUser: String = "",
        mode: String = MODE_GPSBULL
    ): Map<String, String> {
        val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return emptyMap()
        val map = LinkedHashMap<String, String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optNonNullString("Text")
            val v = obj.optNonNullValueString("Value")
            if (t.isNotEmpty() && v.isNotEmpty()) {
                map[v] = t
            }
        }
        if (map.isNotEmpty()) {
            cacheAccountModels(map, accountUser, mode)
        }
        return map
    }

    fun getCachedAccountModelsOrNull(mode: String = MODE_GPSBULL): Pair<Map<String, String>, String>? = synchronized(sessionLock) {
        val s = stateFor(mode)
        if (s.cachedAccountModels.isNotEmpty()) LinkedHashMap(s.cachedAccountModels) to s.cachedAccountUser else null
    }

    internal fun parseCookieHeaderToMap(raw: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        mergeCookieString(out, raw)
        return out
    }

    fun saveCookieSnapshot(mode: String, rawCookieHeaders: List<String>, allowEmpty: Boolean = false) {
        synchronized(sessionLock) {
            val s = stateFor(mode)
            val merged = LinkedHashMap<String, String>()
            for (raw in rawCookieHeaders) {
                mergeCookieString(merged, raw)
            }
            if (!allowEmpty && merged.isEmpty()) return
            s.sessionEpoch += 1L
            s.inMemorySessionCookies.clear()
            s.inMemorySessionCookies.putAll(merged)
        }
    }

    fun getCookieSnapshotPairs(mode: String): List<String> = synchronized(sessionLock) {
        stateFor(mode).inMemorySessionCookies.values
            .filter { it.isNotBlank() && it != EXPIRED_COOKIE_SENTINEL }
            .toList()
    }

    internal fun formatCookieForRestore(nameValuePair: String): String {
        val name = nameValuePair.substringBefore('=').trim().lowercase(Locale.US)
        val isAuthCookie = name == "asp.net_sessionid" ||
            name == ".aspxauth" ||
            name.contains("session") ||
            name.contains("auth")
        return if (isAuthCookie) {
            "$nameValuePair; Path=/; Secure; HttpOnly"
        } else {
            "$nameValuePair; Path=/; Secure"
        }
    }

    internal fun hasSessionLikeCookie(pairs: List<String>): Boolean =
        pairs.any { pair ->
            val name = pair.substringBefore('=').trim().lowercase(Locale.US)
            val value = pair.substringAfter('=', "").trim()
            value.isNotEmpty() && (
                name == "asp.net_sessionid" ||
                    name == ".aspxauth" ||
                    name.contains("session") ||
                    name.contains("auth")
                )
        }

    private fun resolveCookieManager(
        cookieManager: CookieManager?,
        useGlobalCookieManager: Boolean
    ): CookieManager? = cookieManager ?: if (useGlobalCookieManager) {
        runCatching { CookieManager.getInstance() }.getOrNull()
    } else {
        null
    }

    private fun safeGetCookie(cm: CookieManager?, url: String): String =
        if (cm == null) "" else runCatching { cm.getCookie(url).orEmpty() }.getOrDefault("")

    private fun buildCookieHeaderLocked(mode: String, urlStr: String, cm: CookieManager?): String {
        val merged = LinkedHashMap<String, String>()
        // Overlay persisted CookieManager cookies first (BASE_URL, then target URL).
        mergeCookieString(merged, safeGetCookie(cm, BASE_URL))
        if (urlStr != BASE_URL) {
            mergeCookieString(merged, safeGetCookie(cm, urlStr))
        }
        // Rotated or explicitly expired Set-Cookie headers override stale async CookieManager reads.
        for ((name, pair) in stateFor(mode).inMemorySessionCookies) {
            if (pair == EXPIRED_COOKIE_SENTINEL) {
                merged.remove(name)
            } else {
                merged[name] = pair
            }
        }
        return merged.values.joinToString("; ")
    }

    private fun mergeCookieString(target: MutableMap<String, String>, raw: String) {
        if (raw.isBlank()) return
        raw.split(';').forEach { part ->
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val name = trimmed.substring(0, eq).trim()
                if (name.isNotEmpty()) {
                    target[name] = trimmed
                }
            }
        }
    }

    private fun recordSetCookieHeaders(
        mode: String,
        urlStr: String,
        headers: Map<String?, List<String>>,
        expectedEpoch: Long,
        cm: CookieManager?
    ) {
        val setCookies = headers.entries
            .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
            .flatMap { it.value.orEmpty() }
        if (setCookies.isEmpty()) return

        synchronized(sessionLock) {
            val s = stateFor(mode)
            if (s.sessionEpoch != expectedEpoch) return
            for (sc in setCookies) {
                val parsedCookie = runCatching { HttpCookie.parse(sc).firstOrNull() }.getOrNull() ?: continue
                val name = parsedCookie.name.trim()
                val value = parsedCookie.value.orEmpty().trim()
                val expired = value.isEmpty() || parsedCookie.maxAge == 0L || parsedCookie.hasExpired()
                if (name.isEmpty()) continue
                if (expired) {
                    s.inMemorySessionCookies[name] = EXPIRED_COOKIE_SENTINEL
                } else {
                    s.inMemorySessionCookies[name] = "$name=$value"
                }
            }
        }

        if (cm == null) return
        val cmLock = stateFor(mode).cmMutationLock
        val latch = CountDownLatch(setCookies.size)
        var anyQueued = false
        synchronized(cmLock) {
            val stale = synchronized(sessionLock) { stateFor(mode).sessionEpoch != expectedEpoch }
            if (stale) return
            for (sc in setCookies) {
                val segments = sc.split(';')
                val isRootPath = segments.drop(1).none {
                    it.trim().startsWith("path=", ignoreCase = true) &&
                        it.trim().substringAfter('=').trim() != "/"
                }
                val accepted = runCatching {
                    cm.setCookie(urlStr, sc) { latch.countDown() }
                    if (isRootPath && urlStr != BASE_URL) {
                        cm.setCookie(BASE_URL, sc, null)
                    }
                    true
                }.getOrDefault(false)
                if (accepted) anyQueued = true else latch.countDown()
            }
            if (anyQueued) {
                runCatching { cm.flush() }
            }
        }
        if (anyQueued) {
            runCatching { latch.await(150L, TimeUnit.MILLISECONDS) }
            val stillValid = synchronized(sessionLock) { stateFor(mode).sessionEpoch == expectedEpoch }
            if (stillValid) {
                synchronized(cmLock) { runCatching { cm.flush() } }
            }
        }
    }

    internal fun cookieNamesForDiagnostics(
        urlStr: String,
        mode: String = MODE_GPSBULL,
        cm: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): String = synchronized(sessionLock) {
        val effectiveCm = resolveCookieManager(cm, useGlobalCookieManager)
        val merged = LinkedHashMap<String, String>()
        mergeCookieString(merged, safeGetCookie(effectiveCm, BASE_URL))
        if (urlStr != BASE_URL) {
            mergeCookieString(merged, safeGetCookie(effectiveCm, urlStr))
        }
        for ((name, pair) in stateFor(mode).inMemorySessionCookies) {
            if (pair == EXPIRED_COOKIE_SENTINEL) merged.remove(name) else merged[name] = pair
        }
        if (merged.isEmpty()) "none" else merged.keys.joinToString(",")
    }

    internal fun isLoginRedirectUrl(urlStr: String): Boolean {
        val loc = urlStr.trim().lowercase(Locale.US)
        if (loc.isEmpty()) return false
        val pathOnly = if (loc.startsWith("http://") || loc.startsWith("https://")) {
            runCatching { URL(loc).path.lowercase(Locale.US) }.getOrDefault(loc.substringBefore('?').substringBefore('#'))
        } else {
            loc.substringBefore('?').substringBefore('#')
        }
        return pathOnly.isEmpty() ||
            pathOnly == "/" ||
            pathOnly.contains("/login") ||
            pathOnly.contains("/account/log") ||
            pathOnly.contains("default.aspx")
    }

    internal fun parseUnassignedDevicesJson(code: Int, body: String): UnassignedDevicesResult {
        if (code !in 200..299) {
            return UnassignedDevicesResult(ok = false, error = "HTTP $code reading device list")
        }
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("[")) {
            return UnassignedDevicesResult(
                ok = false,
                error = "Unexpected device list payload (HTTP $code): ${body.take(120)}"
            )
        }
        return runCatching {
            val arr = JSONArray(body)
            val map = LinkedHashMap<String, String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optNonNullString("Text")
                val valStr = obj.optNonNullValueString("Value")
                if (text.isNotEmpty() && valStr.isNotEmpty()) {
                    map[text] = valStr
                }
            }
            UnassignedDevicesResult(ok = true, imeiToDeviceSrNo = map)
        }.getOrElse { err ->
            UnassignedDevicesResult(ok = false, error = err.message ?: "Invalid device list JSON")
        }
    }

    internal fun parseDepotMapFromResponse(body: String, mode: String = MODE_GPSBULL): DepotMapResult {
        val parsed = extractDepotMapFromHtml(body)
        return if (parsed.isNotEmpty()) {
            synchronized(sessionLock) { stateFor(mode).cachedDepotMap = parsed }
            DepotMapResult(ok = true, depotMap = parsed, fromFallback = false)
        } else {
            // Never poison cachedDepotMap with the partial fallback list; mark fromFallback so callers can refresh/diagnose.
            DepotMapResult(ok = true, depotMap = fallbackKnownDepots, fromFallback = true)
        }
    }

    fun defaultKnownDepots(): Map<String, Pair<String, String>> = fallbackKnownDepots

    fun getCachedDepotMapOrNull(mode: String = MODE_GPSBULL): Map<String, Pair<String, String>>? = synchronized(sessionLock) {
        stateFor(mode).cachedDepotMap.takeIf { it.isNotEmpty() }
    }

    internal fun cacheDepotJsonArray(jsonStr: String, mode: String = MODE_GPSBULL): Map<String, Pair<String, String>> {
        val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return emptyMap()
        val pairs = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optNonNullString("Text")
            val v = obj.optNonNullValueString("Value")
            if (t.isNotEmpty() && v.isNotEmpty()) {
                pairs.add(v to t)
            }
        }
        return if (pairs.isEmpty()) {
            emptyMap()
        } else {
            buildLookupMap(pairs).also { map ->
                synchronized(sessionLock) { stateFor(mode).cachedDepotMap = map }
            }
        }
    }

    fun testPortalReachability(
        userAgent: String,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): String {
        return runCatching {
            val addr = Ipv4TunnelProxy.resolvePreferIpv4("vtmscgm.gujarat.gov.in").hostAddress
            val res = httpRequest(
                urlStr = BASE_URL,
                method = "GET",
                userAgent = userAgent,
                referer = BASE_URL,
                body = null,
                ajax = false,
                mode = mode,
                cookieManager = cookieManager,
                useGlobalCookieManager = useGlobalCookieManager
            )
            "IPv4 ($addr) HTTP ${res.code} (${res.body.length} bytes)"
        }.getOrElse { err ->
            "IPv4 check failed: ${err.javaClass.simpleName}: ${err.message}"
        }
    }

    fun pingKeepAlive(
        userAgent: String,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): UnassignedDevicesResult =
        fetchUnassignedDevices(
            userAgent = userAgent,
            retryWithWarmup = false,
            isKeepAlive = true,
            mode = mode,
            cookieManager = cookieManager,
            useGlobalCookieManager = useGlobalCookieManager
        )

    fun fetchUnassignedDevices(
        userAgent: String,
        retryWithWarmup: Boolean = true,
        isKeepAlive: Boolean = false,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): UnassignedDevicesResult {
        return runCatching {
            var res = httpRequest(
                urlStr = VEHICLE_GET_DEVICE_LIST_URL,
                method = "GET",
                userAgent = userAgent,
                referer = VEHICLE_LIST_URL,
                body = null,
                ajax = true,
                readTimeoutOverrideMs = if (isKeepAlive) 10_000 else 15_000,
                mode = mode,
                cookieManager = cookieManager,
                useGlobalCookieManager = useGlobalCookieManager
            )
            if (res.sessionExpired && retryWithWarmup && res.code != 0) {
                // Right after DeviceMaster/AddData, warm up the Vehicle Master controller once before declaring expiry.
                Thread.sleep(250L)
                val warmRes = httpRequest(
                    urlStr = VEHICLE_LIST_URL,
                    method = "GET",
                    userAgent = userAgent,
                    referer = BASE_URL,
                    body = null,
                    ajax = false,
                    mode = mode,
                    cookieManager = cookieManager,
                    useGlobalCookieManager = useGlobalCookieManager
                )
                if (!warmRes.sessionExpired && warmRes.code in 200..299) {
                    res = httpRequest(
                        urlStr = VEHICLE_GET_DEVICE_LIST_URL,
                        method = "GET",
                        userAgent = userAgent,
                        referer = VEHICLE_LIST_URL,
                        body = null,
                        ajax = true,
                        mode = mode,
                        cookieManager = cookieManager,
                        useGlobalCookieManager = useGlobalCookieManager
                    )
                }
            }
            if (res.sessionExpired) {
                return@runCatching UnassignedDevicesResult(
                    ok = false,
                    sessionExpired = true,
                    error = res.reason.ifBlank { "Session expired" }
                )
            }
            parseUnassignedDevicesJson(res.code, res.body)
        }.getOrElse { err ->
            UnassignedDevicesResult(ok = false, error = err.message ?: "Network error")
        }
    }

    fun ensureDepotMap(
        userAgent: String,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true,
        forceRefresh: Boolean = false
    ): DepotMapResult {
        if (!forceRefresh) {
            getCachedDepotMapOrNull(mode)?.let { existing ->
                return DepotMapResult(ok = true, depotMap = existing, fromFallback = false)
            }
        }

        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_LIST_URL,
                method = "GET",
                userAgent = userAgent,
                referer = BASE_URL,
                body = null,
                ajax = false,
                mode = mode,
                cookieManager = cookieManager,
                useGlobalCookieManager = useGlobalCookieManager
            )
            if (res.sessionExpired) {
                return@runCatching DepotMapResult(
                    ok = false,
                    sessionExpired = true,
                    error = res.reason.ifBlank { "Session expired" }
                )
            }
            if (res.code !in 200..299) {
                return@runCatching DepotMapResult(ok = false, error = "HTTP ${res.code} loading district list")
            }
            parseDepotMapFromResponse(res.body, mode)
        }.getOrElse { err ->
            DepotMapResult(ok = false, error = err.message ?: "Failed to load districts")
        }
    }

    fun resolveDepot(vehicle: VehicleEntry, depotMap: Map<String, Pair<String, String>>): Pair<String, String>? {
        for (alias in vehicle.districtAliases) {
            val exactKey = "EXACT:${alias.trim().uppercase(Locale.US)}"
            depotMap[exactKey]?.let { return it }
        }
        for (alias in vehicle.districtAliases) {
            val normKey = "NORM:${normalizeKey(alias)}"
            depotMap[normKey]?.let { return it }
        }
        // Safe Pass 3: match an unambiguous single portal option whose text starts with or contains
        // a >= 5-char district alias as a standalone word (e.g., "VADODARA CITY" or "DISTRICT - VADODARA").
        val uniqueEntries = LinkedHashMap<String, Pair<String, String>>()
        for ((k, v) in depotMap) {
            if (k.startsWith("EXACT:")) {
                uniqueEntries[v.first] = v
            }
        }
        for (alias in vehicle.districtAliases) {
            val cleanAlias = alias.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]+"), " ").trim()
            if (cleanAlias.length < 5) continue
            val wordRegex = Regex("(^| )${Regex.escape(cleanAlias)}( |$)")
            val matches = uniqueEntries.values.filter { (_, displayText) ->
                val cleanDisplay = displayText.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]+"), " ").trim()
                wordRegex.containsMatchIn(cleanDisplay)
            }
            if (matches.size == 1) {
                return matches.first()
            }
        }
        return null
    }

    internal fun buildDeviceFormEncoded(device: DeviceEntry): String = encodeForm(
        listOf(
            "sort" to "",
            "group" to "",
            "filter" to "",
            "DeviceSrNo" to "0",
            "Iccid" to device.iccid,
            "Device_Id" to device.imei,
            "agencyname" to "",
            "subagencyname" to "",
            "ModelId" to device.modelValue,
            "ModelName" to "",
            "Type" to device.typeValue,
            "SerialNo" to "",
            "IPAddress" to device.imei,
            "PortNo" to "",
            "ServiceProviderId" to device.esim1ProviderValue,
            "ServiceProviderName" to "",
            "DeviceSIMNumber" to device.esim1Number,
            "ServiceProviderId1" to device.esim2ProviderValue,
            "ServiceProviderName1" to "",
            "DeviceSIMNumber1" to device.esim2Number,
            "InstallDate" to "",
            "WarrantyEndDate" to "",
            "Status" to "",
            "devicetype" to "",
            "createdby" to "0",
            "PrimaryTSP" to "",
            "PrimaryMSISDN" to "",
            "FallbackTSP" to "",
            "FallbackMSISDN" to "",
            "isvalidated" to "",
            "validity" to ""
        )
    )

    fun submitDevice(
        device: DeviceEntry,
        userAgent: String,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): PortalSubmitResult {
        val body = buildDeviceFormEncoded(device)
        return runCatching {
            val res = httpRequest(
                urlStr = DEVICE_ADD_URL,
                method = "POST",
                userAgent = userAgent,
                referer = DEVICE_LIST_URL,
                body = body,
                ajax = true,
                readTimeoutOverrideMs = 25_000,
                mode = mode,
                cookieManager = cookieManager,
                useGlobalCookieManager = useGlobalCookieManager
            )
            if (res.sessionExpired) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = res.reason.ifBlank { "Session expired — please solve CAPTCHA & log in again." }
                )
            }
            if (res.code !in 200..299) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = res.reason.ifBlank { "HTTP ${res.code} while adding device." }
                )
            }
            parseDeviceResponse(res.body)
        }.getOrElse { err ->
            PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = err.message ?: "Network error adding device")
        }
    }

    internal fun buildVehicleFormEncoded(
        vehicle: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String
    ): String = encodeForm(
        listOf(
            "sort" to "",
            "group" to "",
            "filter" to "",
            "VehicleId" to "",
            "TotalVehicles" to "",
            "VehicleRegNo" to vehicle.vehicleReg,
            "BusNo" to "",
            "BusTypeID" to vehicle.vehicleTypeValue,
            "BusType" to "",
            "DeviceSrNo" to deviceSrNoVal,
            "DeviceId" to "",
            "MakerId" to vehicle.makerValue,
            "MakerName" to "",
            "DealerId" to "",
            "DealerName" to "",
            "Fule_type_id" to vehicle.fuelTypeValue,
            "FuelType" to "",
            "BusOwnerID" to "",
            "BusOwnerName" to "",
            "DepotId" to depotId,
            "DepotName" to "",
            "Status" to "",
            "BusOwnerName_ID" to "",
            "ServiceTypeId" to vehicle.serviceTypeValue,
            "ServiceTypeName" to "",
            "Division" to "",
            "DivisionId" to "",
            "IMEINo" to "",
            "SerialNo" to "",
            "DeviceSIMNo" to "",
            "InstallDate" to formatPortalDate(vehicle.installParts),
            "WarrantyEndDate" to formatPortalDate(vehicle.warrantyParts),
            "loaded_weight" to "",
            "unloaded_weight" to "",
            "vehicle_description" to "",
            "uploadphoto_front" to "",
            "uploadphoto_back" to "",
            "uploadphoto_side" to "",
            "AgencyName" to "",
            "subAgencyName" to "",
            "path" to "",
            "vehiclemodel" to "",
            "vehiclecapacity" to "",
            "rc_book" to "",
            "permit" to "",
            "engineno" to "",
            "chassisno" to "",
            "is_hmac_implemented" to "",
            "isdisabled" to "false",
            "DisableReasonOption" to "",
            "DisableReasonOther" to "",
            "Remark" to "",
            "disabled_by" to "",
            "disabled_on" to ""
        )
    )

    fun submitVehicle(
        vehicle: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String,
        userAgent: String,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): PortalSubmitResult {
        val body = buildVehicleFormEncoded(vehicle, deviceSrNoVal, depotId)
        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_ADD_URL,
                method = "POST",
                userAgent = userAgent,
                referer = VEHICLE_LIST_URL,
                body = body,
                ajax = true,
                readTimeoutOverrideMs = 25_000,
                mode = mode,
                cookieManager = cookieManager,
                useGlobalCookieManager = useGlobalCookieManager
            )
            if (res.sessionExpired) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = res.reason.ifBlank { "Session expired — please solve CAPTCHA & log in again." }
                )
            }
            if (res.code !in 200..299) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = res.reason.ifBlank { "HTTP ${res.code} while adding vehicle." }
                )
            }
            parseVehicleResponse(res.body)
        }.getOrElse { err ->
            PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = err.message ?: "Network error adding vehicle")
        }
    }

    internal fun formatPortalDate(parts: DateParts): String =
        String.format(Locale.US, "%02d/%02d/%04d 12:00:00 AM", parts.month, parts.day, parts.year)

    internal fun parseDeviceResponse(jsonStr: String): PortalSubmitResult {
        val json = runCatching { JSONObject(jsonStr) }.getOrNull()
            ?: return PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = "Unexpected device response.")
        val errorsObj = json.opt("Errors")
        if (errorsObj != null && errorsObj != JSONObject.NULL) {
            val errStr = errorsObj.toString()
            if (errStr != "{}" && errStr != "null") {
                return PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = "Server error: $errStr")
            }
        }
        val data = json.optJSONArray("Data")
        val code = if (data != null && data.length() > 0) data.opt(0)?.toString()?.trim().orEmpty() else ""
        return when (code) {
            "1" -> PortalSubmitResult(PortalSubmitResult.Status.SUBMITTED, code, "Device inserted successfully.")
            "2" -> PortalSubmitResult(PortalSubmitResult.Status.ALREADY_EXISTS, code, "Device already exists.")
            "5" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Device SIM no already exists.")
            "3" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Device could not be inserted.")
            "0" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Please try again after some time.")
            else -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Unexpected portal status ($code): ${jsonStr.take(200)}")
        }
    }

    internal fun parseVehicleResponse(jsonStr: String): PortalSubmitResult {
        val json = runCatching { JSONObject(jsonStr) }.getOrNull()
            ?: return PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = "Unexpected vehicle response.")
        val errorsObj = json.opt("Errors")
        if (errorsObj != null && errorsObj != JSONObject.NULL) {
            val errStr = errorsObj.toString()
            if (errStr != "{}" && errStr != "null") {
                return PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = "Server error: $errStr")
            }
        }
        val data = json.optJSONArray("Data")
        val code = if (data != null && data.length() > 0) data.opt(0)?.toString()?.trim().orEmpty() else ""
        return when (code) {
            "1" -> PortalSubmitResult(PortalSubmitResult.Status.SUBMITTED, code, "Vehicle inserted successfully.")
            "2" -> PortalSubmitResult(PortalSubmitResult.Status.ALREADY_REGISTERED, code, "Vehicle already exists.")
            "4" -> PortalSubmitResult(PortalSubmitResult.Status.ALREADY_REGISTERED, code, "DeviceId Already Mapped with other Vehicle.")
            "5" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Please select a reason before disabling the vehicle.")
            "6" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "The selected device has been deleted from the portal.")
            "3" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Vehicle could not be inserted.")
            "0" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Something went wrong, please try again later.")
            else -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Unexpected portal status ($code): ${jsonStr.take(200)}")
        }
    }

    internal fun extractModelOptionsFromHtml(html: String): Map<String, String> {
        val pairs = extractDropdownPairsFromHtml(html, "ModelId", windowSize = 40_000)
        val map = LinkedHashMap<String, String>(pairs.size)
        for ((valueId, displayText) in pairs) {
            map[valueId] = displayText
        }
        return map
    }

    private fun decodeHtmlEntities(raw: String): String = raw
        .replace("&amp;", "&")
        .replace("&nbsp;", " ")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    internal fun extractAgencyNameFromHtml(html: String): String {
        if (html.isBlank()) return ""
        var unescaped = html
        repeat(2) {
            val next = unescapeJsTemplateStrings(unescaped)
            if (next == unescaped) return@repeat
            unescaped = next
        }
        val regex = Regex(
            """Agency\s+Name\s*</div>\s*<div[^>]*nk-readonly[^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val raw = regex.find(unescaped)?.groupValues?.get(1).orEmpty()
        if (raw.isBlank()) return ""
        val clean = decodeHtmlEntities(raw.replace(Regex("<[^>]+>"), " "))
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (clean.length in 1..80 && !clean.equals("null", ignoreCase = true)) clean else ""
    }

    private fun normalizeIdentityLabel(s: String): String =
        s.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ")

    internal fun classifyAccountIdentity(
        models: Map<String, String>,
        bannerUser: String,
        agencyName: String,
        expectedBullUser: String = "Proprietorship",
        expectedTraxUser: String = "Sparkle",
        verifiedAtMs: Long = System.currentTimeMillis()
    ): PortalProfileIdentity {
        val cleanBanner = bannerUser.trim()
        val cleanAgency = agencyName.trim()
        val bullNames = buildSet {
            add("proprietorship")
            val norm = normalizeIdentityLabel(expectedBullUser)
            if (norm.isNotEmpty()) add(norm)
        }
        val traxNames = buildSet {
            add("sparkle")
            val norm = normalizeIdentityLabel(expectedTraxUser)
            if (norm.isNotEmpty()) add(norm)
        }

        val normBanner = normalizeIdentityLabel(cleanBanner)
        val normAgency = normalizeIdentityLabel(cleanAgency)
        val bannerMatchesBull = normBanner.isNotEmpty() && normBanner in bullNames
        val bannerMatchesTrax = normBanner.isNotEmpty() && normBanner in traxNames
        val agencyMatchesBull = normAgency.isNotEmpty() && normAgency in bullNames
        val agencyMatchesTrax = normAgency.isNotEmpty() && normAgency in traxNames

        val hasUnknownBanner = normBanner.isNotEmpty() && !bannerMatchesBull && !bannerMatchesTrax
        val hasUnknownAgency = normAgency.isNotEmpty() && !agencyMatchesBull && !agencyMatchesTrax

        val hasBullModel = models.containsKey("102")
        val hasTraxModel = models.containsKey("129")

        val saysBull = bannerMatchesBull || agencyMatchesBull || hasBullModel
        val saysTrax = bannerMatchesTrax || agencyMatchesTrax || hasTraxModel

        val detected = when {
            saysBull && saysTrax -> DetectedPortalProfile.CONFLICT
            hasUnknownBanner || hasUnknownAgency -> DetectedPortalProfile.CONFLICT
            hasBullModel || bannerMatchesBull || agencyMatchesBull -> DetectedPortalProfile.GPSBULL
            hasTraxModel || bannerMatchesTrax || agencyMatchesTrax -> DetectedPortalProfile.TRAXSMART
            else -> DetectedPortalProfile.UNKNOWN
        }
        return PortalProfileIdentity(
            detectedProfile = detected,
            bannerUser = cleanBanner,
            agencyName = cleanAgency,
            availableModels = LinkedHashMap(models),
            verifiedAtMs = verifiedAtMs
        )
    }

    internal fun decideProfileRoute(
        requiredMode: String,
        targetSlotLoggedIn: Boolean,
        targetSlotIdentity: PortalProfileIdentity?,
        otherSlotLoggedIn: Boolean,
        otherSlotIdentity: PortalProfileIdentity?,
        expectedBullUser: String = "Proprietorship",
        expectedTraxUser: String = "Sparkle"
    ): ProfileRouteDecision {
        val normTarget = normalizeMode(requiredMode)
        val normOther = if (normTarget == MODE_TRAXSMART) MODE_GPSBULL else MODE_TRAXSMART
        val expectedProfile = if (normTarget == MODE_TRAXSMART) DetectedPortalProfile.TRAXSMART else DetectedPortalProfile.GPSBULL
        val expectedLabel = if (normTarget == MODE_TRAXSMART) "TraxSmart" else "GPSBull"
        val expectedName = if (normTarget == MODE_TRAXSMART) {
            expectedTraxUser.ifBlank { "Sparkle" }
        } else {
            expectedBullUser.ifBlank { "Proprietorship" }
        }
        val expectedModelDesc = if (normTarget == MODE_TRAXSMART) "TSINDIA140-4G (129)" else "GPSBULL-4G (102)"

        if (targetSlotLoggedIn && targetSlotIdentity != null) {
            if (targetSlotIdentity.detectedProfile == expectedProfile) {
                return ProfileRouteDecision(
                    kind = ProfileRouteKind.PROCEED_CURRENT,
                    targetMode = normTarget,
                    detectedName = targetSlotIdentity.displayName
                )
            }
            val detected = targetSlotIdentity.detectedProfile
            val hasIdentityText = targetSlotIdentity.bannerUser.isNotBlank() ||
                targetSlotIdentity.agencyName.isNotBlank() ||
                targetSlotIdentity.availableModels.isNotEmpty()
            if (detected == DetectedPortalProfile.CONFLICT ||
                (detected != DetectedPortalProfile.UNKNOWN) ||
                hasIdentityText
            ) {
                val foundModels = targetSlotIdentity.availableModels.entries
                    .joinToString(", ") { (id, name) -> "$name ($id)" }
                    .ifBlank { "Unknown" }
                val actualLabel = targetSlotIdentity.displayName
                val detail = buildString {
                    append("You started a $expectedLabel workflow, which MUST run on the $expectedName profile ($expectedModelDesc).\n\n")
                    append("Currently logged in ($expectedLabel slot): $actualLabel\n")
                    if (targetSlotIdentity.agencyName.isNotBlank()) {
                        append("Agency Name: ${targetSlotIdentity.agencyName}\n")
                    }
                    append("Available Models: $foundModels\n\n")
                    append("Nothing was submitted. Tap \"Re-Login as $expectedName\" to clear ONLY this slot's session and sign in with $expectedName.")
                }
                return ProfileRouteDecision(
                    kind = ProfileRouteKind.SHOW_MISMATCH_DIALOG,
                    targetMode = normTarget,
                    detectedName = actualLabel,
                    message = detail
                )
            }
            return ProfileRouteDecision(
                kind = ProfileRouteKind.BLOCK_UNVERIFIED,
                targetMode = normTarget,
                message = "Could not verify the active CGM portal profile for $expectedLabel ($expectedName). Nothing was submitted — please check your network or open Portal Browser and retry."
            )
        }

        if (!targetSlotLoggedIn && otherSlotLoggedIn && otherSlotIdentity?.detectedProfile == expectedProfile) {
            return ProfileRouteDecision(
                kind = ProfileRouteKind.AUTO_SWITCH_TO_OTHER_SLOT,
                targetMode = normOther,
                detectedName = otherSlotIdentity.displayName
            )
        }

        if (!targetSlotLoggedIn) {
            return ProfileRouteDecision(
                kind = ProfileRouteKind.REQUIRE_LOGIN_FOR_TARGET,
                targetMode = normTarget,
                message = "Please log into $expectedLabel ($expectedName) first."
            )
        }

        return ProfileRouteDecision(
            kind = ProfileRouteKind.BLOCK_UNVERIFIED,
            targetMode = normTarget,
            message = "Could not verify the active CGM portal profile for $expectedLabel ($expectedName). Nothing was submitted — please check your network or open Portal Browser and retry."
        )
    }

    internal fun evaluateAccountModelMatch(
        expectedModelValue: String,
        expectedModelName: String,
        availableModels: Map<String, String>,
        accountUser: String = "",
        agencyName: String = "",
        expectedUser: String = "",
        otherExpectedUser: String = "",
        failClosedWhenUnknown: Boolean = false
    ): PortalAccountModelCheck {
        val expectedBull = if (expectedModelValue == "102") expectedUser else otherExpectedUser
        val expectedTrax = if (expectedModelValue == "129") expectedUser else otherExpectedUser
        val identity = classifyAccountIdentity(
            models = availableModels,
            bannerUser = accountUser,
            agencyName = agencyName,
            expectedBullUser = expectedBull.ifBlank { "Proprietorship" },
            expectedTraxUser = expectedTrax.ifBlank { "Sparkle" }
        )
        val requiredProfile = when (expectedModelValue) {
            "129" -> DetectedPortalProfile.TRAXSMART
            "102" -> DetectedPortalProfile.GPSBULL
            else -> DetectedPortalProfile.UNKNOWN
        }
        val displayUser = accountUser.ifBlank { agencyName }

        if (availableModels.isEmpty()) {
            if (!failClosedWhenUnknown) {
                return PortalAccountModelCheck(
                    ok = true,
                    matches = true,
                    accountUser = displayUser,
                    agencyName = agencyName,
                    detectedProfile = identity.detectedProfile,
                    availableModels = emptyMap()
                )
            }
            val msg = "Could not verify which CGM portal profile is active (device model list could not be read).\n\nNothing was submitted. Please retry or open Portal Browser."
            return PortalAccountModelCheck(
                ok = true,
                matches = false,
                accountUser = displayUser,
                agencyName = agencyName,
                detectedProfile = identity.detectedProfile,
                availableModels = emptyMap(),
                message = msg
            )
        }

        val modelMatches = availableModels.containsKey(expectedModelValue)
        val identityConflict = requiredProfile != DetectedPortalProfile.UNKNOWN &&
            identity.detectedProfile != requiredProfile
        if (modelMatches && !identityConflict) {
            return PortalAccountModelCheck(
                ok = true,
                matches = true,
                accountUser = displayUser,
                agencyName = agencyName,
                detectedProfile = identity.detectedProfile,
                availableModels = availableModels
            )
        }
        val foundDesc = availableModels.entries.joinToString(", ") { (id, name) -> "$name ($id)" }
        val userPart = if (displayUser.isNotBlank()) "Logged-in ID: $displayUser\n" else ""
        val agencyPart = if (agencyName.isNotBlank() && !agencyName.equals(displayUser, ignoreCase = true)) "Agency Name: $agencyName\n" else ""
        val displayLower = "$accountUser $agencyName".lowercase(Locale.US)
        val hint = when {
            expectedModelValue == "129" && (availableModels.containsKey("102") || identity.detectedProfile == DetectedPortalProfile.GPSBULL || displayLower.contains("proprietorship")) ->
                "You selected TraxSmart mode, but the portal is currently logged into a GPSBull ID!"
            expectedModelValue == "102" && (availableModels.containsKey("129") || identity.detectedProfile == DetectedPortalProfile.TRAXSMART || displayLower.contains("sparkle")) ->
                "You selected GPSBull mode, but the portal is currently logged into a TraxSmart ID!"
            identity.detectedProfile == DetectedPortalProfile.CONFLICT ->
                "Portal profile mismatch detected for $expectedModelName ($expectedModelValue)!"
            else ->
                "The logged-in CGM portal ID does not support $expectedModelName ($expectedModelValue)."
        }
        return PortalAccountModelCheck(
            ok = true,
            matches = false,
            accountUser = displayUser,
            agencyName = agencyName,
            detectedProfile = identity.detectedProfile,
            availableModels = availableModels,
            message = "$hint\n\n${userPart}${agencyPart}Required Model: $expectedModelName ($expectedModelValue)\nAvailable in this ID: $foundDesc\n\nNothing was submitted. Switch mode or log in with the correct CGM ID in Portal Browser."
        )
    }

    internal fun extractDepotMapFromHtml(html: String): Map<String, Pair<String, String>> {
        val pairs = extractDropdownPairsFromHtml(html, "DepotId", windowSize = 120_000)
        return if (pairs.isEmpty()) emptyMap() else buildLookupMap(pairs)
    }

    private fun unescapeJsTemplateStrings(raw: String): String = raw
        .replace("\\u0022", "\"")
        .replace("\\u0027", "'")
        .replace("\\u003c", "<")
        .replace("\\u003C", "<")
        .replace("\\u003e", ">")
        .replace("\\u003E", ">")
        .replace("\\\"", "\"")
        .replace("\\/", "/")

    private fun unescapeRazorKendoTemplate(raw: String): String = unescapeJsTemplateStrings(raw)
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun extractDropdownPairsFromHtml(
        html: String,
        elementId: String,
        windowSize: Int
    ): List<Pair<String, String>> {
        // 1. Try raw HTML/JS first (plain unescaped Kendo dropdown scripts).
        extractDropdownPairsFromCandidate(html, elementId, windowSize).takeIf { it.isNotEmpty() }?.let { return it }
        // 2. Retry after unescaping JS/JSON string escapes (preserving &quot; inside JSON text values).
        var candidate = html
        repeat(2) {
            val next = unescapeJsTemplateStrings(candidate)
            if (next == candidate) return@repeat
            candidate = next
            extractDropdownPairsFromCandidate(candidate, elementId, windowSize).takeIf { it.isNotEmpty() }?.let { return it }
        }
        // 3. Final pass for HTML-entity-encoded Razor attributes (&quot; / &#39; / &apos;).
        var entityCandidate = candidate
        repeat(2) {
            val next = unescapeRazorKendoTemplate(entityCandidate)
            if (next == entityCandidate) return@repeat
            entityCandidate = next
            extractDropdownPairsFromCandidate(entityCandidate, elementId, windowSize).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    private fun extractDropdownPairsFromCandidate(
        html: String,
        elementId: String,
        windowSize: Int
    ): List<Pair<String, String>> {
        val widgetRegex = Regex(
            """["']\\*#$elementId["']\s*\)\s*\.kendoDropDownList\s*\(""",
            RegexOption.IGNORE_CASE
        )
        val matches = widgetRegex.findAll(html).toList()
        for (match in matches) {
            val pairs = extractPairsAtWidgetOffset(html, match.range.first, match.range.last + 1, windowSize)
            if (pairs.isNotEmpty()) return pairs
        }
        if (matches.isEmpty()) {
            val fallbackIdx = html.indexOf("\"#$elementId\"").takeIf { it >= 0 }
                ?: html.indexOf("'#$elementId'").takeIf { it >= 0 }
                ?: html.indexOf("\\#$elementId").takeIf { it >= 0 }
                ?: return emptyList()
            return extractPairsAtWidgetOffset(html, fallbackIdx, fallbackIdx + elementId.length, windowSize)
        }
        return emptyList()
    }

    private fun extractPairsAtWidgetOffset(
        html: String,
        markerIdx: Int,
        bodyStart: Int,
        windowSize: Int
    ): List<Pair<String, String>> {
        val maxEnd = minOf(html.length, markerIdx + windowSize)
        val nextWidgetIdx = if (bodyStart < maxEnd) html.indexOf(".kendoDropDownList(", startIndex = bodyStart) else -1
        val sliceEnd = if (nextWidgetIdx in bodyStart until maxEnd) nextWidgetIdx else maxEnd
        val block = html.substring(markerIdx, sliceEnd)

        val pairs = mutableListOf<Pair<String, String>>()
        var dsSlice = ""
        val dsKeyMatch = Regex(
            """(?:["']dataSource["']|\bdataSource)\s*:\s*(?:new\s+kendo\.data\.DataSource\s*\(\s*)?(?:\{\s*(?:["']data["']|\bdata)\s*:\s*)?\["""
        ).find(block)
        if (dsKeyMatch != null) {
            val arrStart = block.indexOf('[', dsKeyMatch.range.first)
            if (arrStart >= 0) {
                val arrEnd = findMatchingBracket(block, arrStart)
                if (arrEnd > arrStart) {
                    val arrText = block.substring(arrStart, arrEnd + 1)
                    dsSlice = arrText
                    runCatching {
                        val arr = JSONArray(arrText)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val t = decodeHtmlEntities(obj.optNonNullString("Text")).trim()
                            val v = obj.optNonNullValueString("Value")
                            if (t.isNotEmpty() && v.isNotEmpty()) {
                                pairs.add(v to t)
                            }
                        }
                    }
                }
            }
        }

        // Fallback regex strictly bounded to this widget's dataSource slice (never leaks into sibling dropdowns)
        // Parses Text and Value independently inside each {...} object so extra fields like "Selected":false don't drop items.
        if (pairs.isEmpty() && dsSlice.isNotEmpty()) {
            val objRegex = Regex("""\{[^{}]+\}""")
            val textFieldRegex = Regex("""["']Text["']\s*:\s*["']([^"']+)["']""")
            val valueFieldRegex = Regex("""["']Value["']\s*:\s*["']?([^"',\}\s]+)["']?""")
            objRegex.findAll(dsSlice).forEach { om ->
                val objText = om.value
                val t = decodeHtmlEntities(textFieldRegex.find(objText)?.groupValues?.get(1).orEmpty()).trim()
                val v = valueFieldRegex.find(objText)?.groupValues?.get(1).orEmpty().trim()
                if (t.isNotEmpty() && v.isNotEmpty() && !t.equals("null", true) && !v.equals("null", true)) {
                    pairs.add(v to t)
                }
            }
        }

        return pairs
    }

    private fun buildLookupMap(pairs: List<Pair<String, String>>): Map<String, Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>(pairs.size * 2)
        for ((valueId, displayText) in pairs) {
            val entry = valueId to displayText
            out["EXACT:${displayText.trim().uppercase(Locale.US)}"] = entry
            out["NORM:${normalizeKey(displayText)}"] = entry
        }
        return out
    }

    private fun normalizeKey(s: String): String =
        s.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")

    private fun findMatchingBracket(text: String, openIdx: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIdx until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && inString) {
                escaped = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '[') depth++
                else if (c == ']') {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun encodeForm(fields: List<Pair<String, String>>): String =
        fields.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    private data class HttpRes(
        val code: Int,
        val body: String,
        val sessionExpired: Boolean,
        val location: String = "",
        val reason: String = ""
    )

    internal fun summarizeHttpErrorBody(body: String): String {
        if (body.isBlank()) return ""
        val stripped = body
            .replace(Regex("(?is)<style[^>]*>.*?</style>"), " ")
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.take(220)
    }

    internal fun classifySessionExpired(
        code: Int,
        location: String,
        body: String,
        ajax: Boolean
    ): Boolean {
        if (code == 401) return true
        if (code == 403) {
            // Treat 403 Forbidden (e.g., WAF, Referer/CSRF, role check) as ERROR — not SESSION_EXPIRED —
            // unless the response body explicitly indicates login or session expiry.
            return body.contains("txtCaptcha", ignoreCase = true) ||
                body.contains("CaptchaInputText", ignoreCase = true) ||
                body.contains("btnlogin", ignoreCase = true) ||
                body.contains("session expired", ignoreCase = true) ||
                body.contains("please login", ignoreCase = true) ||
                body.contains("login again", ignoreCase = true) ||
                body.contains("returnurl", ignoreCase = true)
        }
        if (code in 300..399) {
            return isLoginRedirectUrl(location)
        }
        if (code !in 200..299) {
            // Do not misclassify HTTP 4xx/5xx HTML error pages as session expiry.
            return false
        }
        // Check explicit login markers first so a ReturnUrl query parameter on a login page never spoofs auth.
        val hasLoginMarker = body.contains("txtCaptcha", ignoreCase = true) ||
            body.contains("CaptchaInputText", ignoreCase = true) ||
            body.contains("CaptchaCode", ignoreCase = true) ||
            body.contains("btnlogin", ignoreCase = true)
        if (hasLoginMarker) return true
        // Authenticated portal views may include hidden change-password modals or script comments.
        val hasAuthenticatedMarker = body.contains("href=\"/DeviceMaster/ViewDeviceList\"", ignoreCase = true) ||
            body.contains("href=\"/VehicleMaster/ViewVehicleMasterList\"", ignoreCase = true) ||
            body.contains("href='/DeviceMaster/ViewDeviceList'", ignoreCase = true) ||
            body.contains("href='/VehicleMaster/ViewVehicleMasterList'", ignoreCase = true) ||
            body.contains("kendoDropDownList", ignoreCase = true) ||
            body.contains("id=\"DepotId\"", ignoreCase = true) ||
            body.contains("id=\"BusTypeID\"", ignoreCase = true) ||
            body.contains("/Home/LogOff", ignoreCase = true) ||
            body.contains("/Account/LogOff", ignoreCase = true) ||
            body.contains("/Login/LogOut", ignoreCase = true)
        if (hasAuthenticatedMarker) return false
        if (ajax && body.trimStart().startsWith("<")) {
            return body.contains("type=\"password\"", ignoreCase = true) ||
                body.contains("type='password'", ignoreCase = true) ||
                body.contains("session expired", ignoreCase = true)
        }
        return false
    }

    internal fun isAllowedPortalUrl(urlStr: String): Boolean = runCatching {
        val u = URL(urlStr)
        u.protocol.equals("https", ignoreCase = true) &&
            u.userInfo == null &&
            u.host.equals("vtmscgm.gujarat.gov.in", ignoreCase = true) &&
            (u.port == -1 || u.port == 443)
    }.getOrDefault(false)

    private fun openPortalConnection(urlStr: String): HttpURLConnection {
        val parsed = URL(urlStr)
        val proxyPort = runCatching { Ipv4TunnelProxy.ensureStarted() }.getOrDefault(-1)
        val conn = if (proxyPort > 0) {
            parsed.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), proxyPort)))
        } else {
            parsed.openConnection()
        }
        return conn as HttpURLConnection
    }

    private fun httpRequest(
        urlStr: String,
        method: String,
        userAgent: String,
        referer: String,
        body: String?,
        ajax: Boolean,
        readTimeoutOverrideMs: Int = 15_000,
        mode: String = MODE_GPSBULL,
        cookieManager: CookieManager? = null,
        useGlobalCookieManager: Boolean = true
    ): HttpRes {
        require(isAllowedPortalUrl(urlStr)) { "Blocked non-portal URL: $urlStr" }
        val effectiveCm = resolveCookieManager(cookieManager, useGlobalCookieManager)
        val (cookie, reqEpoch) = synchronized(sessionLock) {
            buildCookieHeaderLocked(mode, urlStr, effectiveCm) to stateFor(mode).sessionEpoch
        }
        if (cookie.isBlank() && urlStr != BASE_URL) {
            return HttpRes(
                code = 0,
                body = "",
                sessionExpired = true,
                reason = "Not logged in (no portal cookie)"
            )
        }
        val conn = openPortalConnection(urlStr).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 8000
            readTimeout = readTimeoutOverrideMs
            if (cookie.isNotBlank()) {
                setRequestProperty("Cookie", cookie)
            }
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Referer", referer)
            setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
            if (method.equals("POST", ignoreCase = true)) {
                setRequestProperty("Origin", "https://vtmscgm.gujarat.gov.in")
            }
            setRequestProperty("Accept", if (ajax) "application/json, text/javascript, */*; q=0.01" else "text/html,*/*")
            if (ajax) {
                setRequestProperty("X-Requested-With", "XMLHttpRequest")
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("Accept-Charset", "UTF-8")
            }
        }

        try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body)
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val location = conn.getHeaderField("Location").orEmpty()
            recordSetCookieHeaders(mode, urlStr, conn.headerFields, reqEpoch, effectiveCm)

            if (code in 300..399 || code == 401) {
                val expired = classifySessionExpired(code, location, "", ajax)
                val cookiesMeta = cookieNamesForDiagnostics(urlStr, mode, effectiveCm, useGlobalCookieManager = false)
                val detail = if (location.isNotBlank()) {
                    "HTTP $code -> $location (cookies: $cookiesMeta)"
                } else {
                    "HTTP $code (cookies: $cookiesMeta)"
                }
                return HttpRes(code, "", sessionExpired = expired, location = location, reason = detail)
            }

            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = if (stream != null) {
                readStreamBounded(stream, maxBytes = 2 * 1024 * 1024)
            } else {
                ""
            }
            val expired = classifySessionExpired(code, location, text, ajax)
            val reason = if (expired) {
                "HTTP $code login HTML on ${URL(urlStr).path} (cookies: ${cookieNamesForDiagnostics(urlStr, mode, effectiveCm, useGlobalCookieManager = false)})"
            } else if (code !in 200..299) {
                val snippet = summarizeHttpErrorBody(text)
                if (snippet.isNotEmpty()) "HTTP $code on ${URL(urlStr).path}: $snippet" else "HTTP $code on ${URL(urlStr).path}"
            } else {
                ""
            }
            return HttpRes(code, text, sessionExpired = expired, location = location, reason = reason)
        } finally {
            conn.disconnect()
        }
    }

    private fun readStreamBounded(stream: InputStream, maxBytes: Int): String {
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
}
