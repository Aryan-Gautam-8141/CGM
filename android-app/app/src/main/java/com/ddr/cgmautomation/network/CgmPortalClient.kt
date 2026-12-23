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
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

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
    val error: String = ""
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

data class PortalAccountModelCheck(
    val ok: Boolean,
    val matches: Boolean,
    val sessionExpired: Boolean = false,
    val accountUser: String = "",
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

    private val sessionLock = Any()
    private val inMemorySessionCookies = LinkedHashMap<String, String>()

    @Volatile
    private var cachedDepotMap: Map<String, Pair<String, String>> = emptyMap()
    @Volatile
    private var cachedAccountModels: Map<String, String> = emptyMap()
    @Volatile
    private var cachedAccountUser: String = ""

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

    fun clearSessionCaches() {
        synchronized(sessionLock) {
            cachedDepotMap = emptyMap()
            cachedAccountModels = emptyMap()
            cachedAccountUser = ""
            inMemorySessionCookies.clear()
        }
    }

    fun cacheAccountModels(models: Map<String, String>, accountUser: String = "") {
        if (models.isNotEmpty()) {
            cachedAccountModels = LinkedHashMap(models)
        }
        if (accountUser.isNotBlank()) {
            cachedAccountUser = accountUser.trim()
        }
    }

    fun cacheAccountModelsFromJsonArray(jsonStr: String, accountUser: String = ""): Map<String, String> {
        val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return emptyMap()
        val map = LinkedHashMap<String, String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optString("Text", "").trim()
            val v = obj.opt("Value")?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && v.isNotEmpty()) {
                map[v] = t
            }
        }
        if (map.isNotEmpty()) {
            cacheAccountModels(map, accountUser)
        }
        return map
    }

    fun getCachedAccountModelsOrNull(): Pair<Map<String, String>, String>? {
        val m = cachedAccountModels
        return if (m.isNotEmpty()) m to cachedAccountUser else null
    }

    private fun safeGetCookie(url: String): String =
        runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")

    private fun buildCookieHeader(urlStr: String): String {
        val merged = LinkedHashMap<String, String>()
        // Overlay persisted WebView CookieManager cookies first (BASE_URL, then target URL).
        mergeCookieString(merged, safeGetCookie(BASE_URL))
        if (urlStr != BASE_URL) {
            mergeCookieString(merged, safeGetCookie(urlStr))
        }
        // Fill any rotated cookies captured from recent HTTP Set-Cookie headers if CookieManager hasn't flushed yet.
        for ((name, pair) in inMemorySessionCookies) {
            if (!merged.containsKey(name)) {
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

    private fun recordSetCookieHeaders(urlStr: String, headers: Map<String?, List<String>>) {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        val setCookies = headers.entries
            .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
            .flatMap { it.value.orEmpty() }
        if (setCookies.isEmpty()) return

        for (sc in setCookies) {
            val segments = sc.split(';')
            val parsedCookie = runCatching { HttpCookie.parse(sc).firstOrNull() }.getOrNull()
            if (parsedCookie != null) {
                val name = parsedCookie.name.trim()
                val value = parsedCookie.value.orEmpty().trim()
                val expired = value.isEmpty() || parsedCookie.maxAge == 0L || parsedCookie.hasExpired()
                if (expired) {
                    inMemorySessionCookies.remove(name)
                } else if (name.isNotEmpty()) {
                    inMemorySessionCookies[name] = "$name=$value"
                }
            }
            val isRootPath = segments.drop(1).none {
                it.trim().startsWith("path=", ignoreCase = true) &&
                    it.trim().substringAfter('=').trim() != "/"
            }
            runCatching {
                cm?.setCookie(urlStr, sc)
                if (isRootPath && urlStr != BASE_URL) {
                    cm?.setCookie(BASE_URL, sc)
                }
            }
        }
        runCatching { cm?.flush() }
    }

    internal fun cookieNamesForDiagnostics(urlStr: String): String {
        val merged = LinkedHashMap<String, String>()
        mergeCookieString(merged, safeGetCookie(BASE_URL))
        if (urlStr != BASE_URL) {
            mergeCookieString(merged, safeGetCookie(urlStr))
        }
        for ((name, pair) in inMemorySessionCookies) {
            if (!merged.containsKey(name)) merged[name] = pair
        }
        return if (merged.isEmpty()) "none" else merged.keys.joinToString(",")
    }

    internal fun isLoginRedirectUrl(urlStr: String): Boolean {
        val loc = urlStr.trim().lowercase(Locale.US)
        val pathOnly = loc.substringBefore('?').substringBefore('#')
        return pathOnly.isEmpty() ||
            pathOnly == "/" ||
            pathOnly == "https://vtmscgm.gujarat.gov.in" ||
            pathOnly == "https://vtmscgm.gujarat.gov.in/" ||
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
                val text = obj.optString("Text", "").trim()
                val valStr = obj.opt("Value")?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() && valStr.isNotEmpty()) {
                    map[text] = valStr
                }
            }
            UnassignedDevicesResult(ok = true, imeiToDeviceSrNo = map)
        }.getOrElse { err ->
            UnassignedDevicesResult(ok = false, error = err.message ?: "Invalid device list JSON")
        }
    }

    internal fun parseDepotMapFromResponse(body: String): DepotMapResult {
        val parsed = extractDepotMapFromHtml(body)
        return if (parsed.isNotEmpty()) {
            cachedDepotMap = parsed
            DepotMapResult(ok = true, depotMap = parsed)
        } else {
            DepotMapResult(ok = true, depotMap = fallbackKnownDepots)
        }
    }

    fun defaultKnownDepots(): Map<String, Pair<String, String>> = fallbackKnownDepots

    fun getCachedDepotMapOrNull(): Map<String, Pair<String, String>>? =
        cachedDepotMap.takeIf { it.isNotEmpty() }

    internal fun cacheDepotJsonArray(jsonStr: String): Map<String, Pair<String, String>> {
        val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return emptyMap()
        val pairs = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val t = obj.optString("Text", "").trim()
            val v = obj.opt("Value")?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && v.isNotEmpty()) {
                pairs.add(v to t)
            }
        }
        return if (pairs.isEmpty()) {
            emptyMap()
        } else {
            buildLookupMap(pairs).also { cachedDepotMap = it }
        }
    }

    fun testPortalReachability(userAgent: String): String {
        return runCatching {
            val addr = Ipv4TunnelProxy.resolvePreferIpv4("vtmscgm.gujarat.gov.in").hostAddress
            val res = httpRequest(
                urlStr = BASE_URL,
                method = "GET",
                userAgent = userAgent,
                referer = BASE_URL,
                body = null,
                ajax = false
            )
            "IPv4 ($addr) HTTP ${res.code} (${res.body.length} bytes)"
        }.getOrElse { err ->
            "IPv4 check failed: ${err.javaClass.simpleName}: ${err.message}"
        }
    }

    fun pingKeepAlive(userAgent: String): UnassignedDevicesResult =
        fetchUnassignedDevices(userAgent, retryWithWarmup = false, isKeepAlive = true)

    fun fetchUnassignedDevices(
        userAgent: String,
        retryWithWarmup: Boolean = true,
        isKeepAlive: Boolean = false
    ): UnassignedDevicesResult {
        return runCatching {
            var res = httpRequest(
                urlStr = VEHICLE_GET_DEVICE_LIST_URL,
                method = "GET",
                userAgent = userAgent,
                referer = VEHICLE_LIST_URL,
                body = null,
                ajax = true,
                readTimeoutOverrideMs = if (isKeepAlive) 10_000 else 15_000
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
                    ajax = false
                )
                if (!warmRes.sessionExpired && warmRes.code in 200..299) {
                    res = httpRequest(
                        urlStr = VEHICLE_GET_DEVICE_LIST_URL,
                        method = "GET",
                        userAgent = userAgent,
                        referer = VEHICLE_LIST_URL,
                        body = null,
                        ajax = true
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

    fun ensureDepotMap(userAgent: String): DepotMapResult {
        val existing = cachedDepotMap
        if (existing.isNotEmpty()) {
            return DepotMapResult(ok = true, depotMap = existing)
        }

        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_LIST_URL,
                method = "GET",
                userAgent = userAgent,
                referer = BASE_URL,
                body = null,
                ajax = false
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
            parseDepotMapFromResponse(res.body)
        }.getOrElse { err ->
            if (fallbackKnownDepots.isNotEmpty()) {
                DepotMapResult(ok = true, depotMap = fallbackKnownDepots)
            } else {
                DepotMapResult(ok = false, error = err.message ?: "Failed to load districts")
            }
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

    fun submitDevice(device: DeviceEntry, userAgent: String): PortalSubmitResult {
        val body = buildDeviceFormEncoded(device)
        return runCatching {
            val res = httpRequest(
                urlStr = DEVICE_ADD_URL,
                method = "POST",
                userAgent = userAgent,
                referer = DEVICE_LIST_URL,
                body = body,
                ajax = true,
                readTimeoutOverrideMs = 25_000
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
        userAgent: String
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
                readTimeoutOverrideMs = 25_000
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

    internal fun evaluateAccountModelMatch(
        expectedModelValue: String,
        expectedModelName: String,
        availableModels: Map<String, String>,
        accountUser: String = ""
    ): PortalAccountModelCheck {
        if (availableModels.isEmpty()) {
            return PortalAccountModelCheck(
                ok = true,
                matches = true,
                accountUser = accountUser,
                availableModels = emptyMap()
            )
        }
        val matches = availableModels.containsKey(expectedModelValue)
        if (matches) {
            return PortalAccountModelCheck(
                ok = true,
                matches = true,
                accountUser = accountUser,
                availableModels = availableModels
            )
        }
        val foundDesc = availableModels.entries.joinToString(", ") { (id, name) -> "$name ($id)" }
        val userPart = if (accountUser.isNotBlank()) "Logged-in ID: $accountUser\n" else ""
        val hint = when {
            expectedModelValue == "129" && availableModels.containsKey("102") ->
                "You selected TraxSmart mode, but the portal is currently logged into a GPSBull ID!"
            expectedModelValue == "102" && availableModels.containsKey("129") ->
                "You selected GPSBull mode, but the portal is currently logged into a TraxSmart ID!"
            else ->
                "The logged-in CGM portal ID does not support $expectedModelName ($expectedModelValue)."
        }
        return PortalAccountModelCheck(
            ok = true,
            matches = false,
            accountUser = accountUser,
            availableModels = availableModels,
            message = "$hint\n\n${userPart}Required Model: $expectedModelName ($expectedModelValue)\nAvailable in this ID: $foundDesc\n\nNothing was submitted. Switch mode or log in with the correct CGM ID in Portal Browser."
        )
    }

    internal fun extractDepotMapFromHtml(html: String): Map<String, Pair<String, String>> {
        val pairs = extractDropdownPairsFromHtml(html, "DepotId", windowSize = 120_000)
        return if (pairs.isEmpty()) emptyMap() else buildLookupMap(pairs)
    }

    private fun extractDropdownPairsFromHtml(
        html: String,
        elementId: String,
        windowSize: Int
    ): List<Pair<String, String>> {
        val markerIdx = html.indexOf("\"#$elementId\"").takeIf { it >= 0 }
            ?: html.indexOf("'#$elementId'").takeIf { it >= 0 }
            ?: html.indexOf("\\#$elementId").takeIf { it >= 0 }
            ?: html.indexOf(elementId).takeIf { it >= 0 }
            ?: return emptyList()

        val sliceEnd = minOf(html.length, markerIdx + windowSize)
        val block = html.substring(markerIdx, sliceEnd)

        val pairs = mutableListOf<Pair<String, String>>()
        // Try parsing Kendo dataSource JSON array directly
        val dsKeyIdx = block.indexOf("\"dataSource\":")
        if (dsKeyIdx >= 0) {
            val arrStart = block.indexOf('[', dsKeyIdx)
            if (arrStart >= 0) {
                val arrEnd = findMatchingBracket(block, arrStart)
                if (arrEnd > arrStart) {
                    val arrText = block.substring(arrStart, arrEnd + 1)
                    runCatching {
                        val arr = JSONArray(arrText)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val t = obj.optString("Text", "").trim()
                            val v = obj.opt("Value")?.toString()?.trim().orEmpty()
                            if (t.isNotEmpty() && v.isNotEmpty()) {
                                pairs.add(v to t)
                            }
                        }
                    }
                }
            }
        }

        // Fallback regex if JSON was embedded inside an escaped Razor/Kendo script template (either key order)
        if (pairs.isEmpty()) {
            val unescaped = block
                .replace("\\u0022", "\"")
                .replace("\\u0027", "'")
                .replace("\\\"", "\"")
            val textFirst = Regex("""\{[^{}]*?["']Text["']\s*:\s*["']([^"']+)["']\s*,\s*["']Value["']\s*:\s*["']?([^"',\}]+)["']?[^{}]*\}""")
            textFirst.findAll(unescaped).forEach { m ->
                val t = m.groupValues[1].trim()
                val v = m.groupValues[2].trim()
                if (t.isNotEmpty() && v.isNotEmpty()) {
                    pairs.add(v to t)
                }
            }
            if (pairs.isEmpty()) {
                val valueFirst = Regex("""\{[^{}]*?["']Value["']\s*:\s*["']?([^"',\}]+)["']?\s*,\s*["']Text["']\s*:\s*["']([^"']+)["'][^{}]*\}""")
                valueFirst.findAll(unescaped).forEach { m ->
                    val v = m.groupValues[1].trim()
                    val t = m.groupValues[2].trim()
                    if (t.isNotEmpty() && v.isNotEmpty()) {
                        pairs.add(v to t)
                    }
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
        // Authenticated portal views (e.g., Dashboard / DeviceMaster / VehicleMaster) may include
        // hidden change-password modals or script comments; never treat them as login pages.
        val hasAuthenticatedMarker = body.contains("DeviceMaster/ViewDeviceList", ignoreCase = true) ||
            body.contains("VehicleMaster/ViewVehicleMasterList", ignoreCase = true) ||
            body.contains("kendoDropDownList", ignoreCase = true) ||
            body.contains("id=\"DepotId\"", ignoreCase = true) ||
            body.contains("id=\"BusTypeID\"", ignoreCase = true) ||
            body.contains("LogOff", ignoreCase = true) ||
            body.contains("Logout", ignoreCase = true)
        if (hasAuthenticatedMarker) return false
        val hasLoginMarker = body.contains("txtCaptcha", ignoreCase = true) ||
            body.contains("CaptchaInputText", ignoreCase = true) ||
            body.contains("CaptchaCode", ignoreCase = true) ||
            body.contains("btnlogin", ignoreCase = true)
        if (hasLoginMarker) return true
        if (ajax && body.trimStart().startsWith("<")) {
            return body.contains("type=\"password\"", ignoreCase = true) ||
                body.contains("type='password'", ignoreCase = true) ||
                body.contains("session expired", ignoreCase = true)
        }
        return false
    }

    private val ipv4SslSocketFactory: SSLSocketFactory by lazy {
        val delegate = HttpsURLConnection.getDefaultSSLSocketFactory()
        object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
                delegate.createSocket(s, host, port, autoClose)

            override fun createSocket(host: String, port: Int): Socket {
                val raw = Socket()
                return try {
                    raw.soTimeout = 15_000
                    raw.connect(InetSocketAddress(Ipv4TunnelProxy.resolvePreferIpv4(host), port), 8000)
                    delegate.createSocket(raw, host, port, true)
                } catch (t: Throwable) {
                    runCatching { raw.close() }
                    throw t
                }
            }

            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
                val raw = Socket()
                return try {
                    raw.soTimeout = 15_000
                    raw.bind(InetSocketAddress(localHost, localPort))
                    raw.connect(InetSocketAddress(Ipv4TunnelProxy.resolvePreferIpv4(host), port), 8000)
                    delegate.createSocket(raw, host, port, true)
                } catch (t: Throwable) {
                    runCatching { raw.close() }
                    throw t
                }
            }

            override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port)

            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                delegate.createSocket(address, port, localAddress, localPort)
        }
    }

    internal fun isAllowedPortalUrl(urlStr: String): Boolean = runCatching {
        val u = URL(urlStr)
        u.protocol.equals("https", ignoreCase = true) &&
            u.userInfo == null &&
            u.host.equals("vtmscgm.gujarat.gov.in", ignoreCase = true) &&
            (u.port == -1 || u.port == 443)
    }.getOrDefault(false)

    private fun httpRequest(
        urlStr: String,
        method: String,
        userAgent: String,
        referer: String,
        body: String?,
        ajax: Boolean,
        readTimeoutOverrideMs: Int = 15_000
    ): HttpRes = synchronized(sessionLock) {
        require(isAllowedPortalUrl(urlStr)) { "Blocked non-portal URL: $urlStr" }
        val cookie = buildCookieHeader(urlStr)
        if (cookie.isBlank() && urlStr != BASE_URL) {
            return@synchronized HttpRes(
                code = 0,
                body = "",
                sessionExpired = true,
                reason = "Not logged in (no portal cookie)"
            )
        }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            if (this is HttpsURLConnection) {
                sslSocketFactory = ipv4SslSocketFactory
            }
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
            recordSetCookieHeaders(urlStr, conn.headerFields)

            if (code in 300..399 || code == 401) {
                val expired = classifySessionExpired(code, location, "", ajax)
                val cookiesMeta = cookieNamesForDiagnostics(urlStr)
                val detail = if (location.isNotBlank()) {
                    "HTTP $code -> $location (cookies: $cookiesMeta)"
                } else {
                    "HTTP $code (cookies: $cookiesMeta)"
                }
                return@synchronized HttpRes(code, "", sessionExpired = expired, location = location, reason = detail)
            }

            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = if (stream != null) {
                readStreamBounded(stream, maxBytes = 2 * 1024 * 1024)
            } else {
                ""
            }
            val expired = classifySessionExpired(code, location, text, ajax)
            val reason = if (expired) {
                "HTTP $code login HTML on ${URL(urlStr).path} (cookies: ${cookieNamesForDiagnostics(urlStr)})"
            } else if (code !in 200..299) {
                val snippet = summarizeHttpErrorBody(text)
                if (snippet.isNotEmpty()) "HTTP $code on ${URL(urlStr).path}: $snippet" else "HTTP $code on ${URL(urlStr).path}"
            } else {
                ""
            }
            return@synchronized HttpRes(code, text, sessionExpired = expired, location = location, reason = reason)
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
