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

object CgmPortalClient {
    const val BASE_URL = "https://vtmscgm.gujarat.gov.in/"
    const val DEVICE_LIST_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList"
    const val DEVICE_ADD_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/AddData"
    const val VEHICLE_LIST_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"
    const val VEHICLE_GET_DEVICE_LIST_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/GetDeviceIdList"
    const val VEHICLE_ADD_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/AddData"

    @Volatile
    private var cachedDepotMap: Map<String, Pair<String, String>> = emptyMap()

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
        cachedDepotMap = emptyMap()
    }

    private fun safeGetCookie(url: String): String =
        runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")

    fun testPortalReachability(userAgent: String): String {
        return runCatching {
            val addr = Ipv4TunnelProxy.resolvePreferIpv4("vtmscgm.gujarat.gov.in").hostAddress
            val res = httpRequest(
                urlStr = BASE_URL,
                method = "GET",
                cookie = safeGetCookie(BASE_URL),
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

    fun fetchUnassignedDevices(userAgent: String): UnassignedDevicesResult {
        val cookie = safeGetCookie(BASE_URL)
        if (cookie.isBlank()) {
            return UnassignedDevicesResult(ok = false, sessionExpired = true, error = "Not logged in")
        }

        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_GET_DEVICE_LIST_URL,
                method = "GET",
                cookie = cookie,
                userAgent = userAgent,
                referer = VEHICLE_LIST_URL,
                body = null,
                ajax = true
            )
            if (res.sessionExpired) {
                return@runCatching UnassignedDevicesResult(ok = false, sessionExpired = true, error = "Session expired")
            }
            if (res.code !in 200..299) {
                return@runCatching UnassignedDevicesResult(ok = false, error = "HTTP ${res.code} reading device list")
            }
            val arr = JSONArray(res.body)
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
            UnassignedDevicesResult(ok = false, error = err.message ?: "Network error")
        }
    }

    fun ensureDepotMap(userAgent: String): DepotMapResult {
        val existing = cachedDepotMap
        if (existing.size >= 40) {
            return DepotMapResult(ok = true, depotMap = existing)
        }
        val cookie = safeGetCookie(BASE_URL)
        if (cookie.isBlank()) {
            return DepotMapResult(ok = false, sessionExpired = true, error = "Not logged in")
        }

        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_LIST_URL,
                method = "GET",
                cookie = cookie,
                userAgent = userAgent,
                referer = BASE_URL,
                body = null,
                ajax = false
            )
            if (res.sessionExpired) {
                return@runCatching DepotMapResult(ok = false, sessionExpired = true, error = "Session expired")
            }
            if (res.code !in 200..299) {
                return@runCatching DepotMapResult(ok = false, error = "HTTP ${res.code} loading district list")
            }
            val parsed = extractDepotMapFromHtml(res.body)
            if (parsed.isNotEmpty()) {
                cachedDepotMap = parsed
                DepotMapResult(ok = true, depotMap = parsed)
            } else {
                DepotMapResult(ok = true, depotMap = fallbackKnownDepots)
            }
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

    fun submitDevice(device: DeviceEntry, userAgent: String): PortalSubmitResult {
        val cookie = safeGetCookie(BASE_URL)
        if (cookie.isBlank()) {
            return PortalSubmitResult(PortalSubmitResult.Status.SESSION_EXPIRED, message = "Not logged in")
        }

        val form = listOf(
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

        return runCatching {
            val res = httpRequest(
                urlStr = DEVICE_ADD_URL,
                method = "POST",
                cookie = cookie,
                userAgent = userAgent,
                referer = DEVICE_LIST_URL,
                body = encodeForm(form),
                ajax = true
            )
            if (res.sessionExpired) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = "Session expired — please solve CAPTCHA & log in again."
                )
            }
            if (res.code !in 200..299) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = "HTTP ${res.code} while adding device."
                )
            }
            parseDeviceResponse(res.body)
        }.getOrElse { err ->
            PortalSubmitResult(PortalSubmitResult.Status.ERROR, message = err.message ?: "Network error adding device")
        }
    }

    fun submitVehicle(
        vehicle: VehicleEntry,
        deviceSrNoVal: String,
        depotId: String,
        userAgent: String
    ): PortalSubmitResult {
        val cookie = safeGetCookie(BASE_URL)
        if (cookie.isBlank()) {
            return PortalSubmitResult(PortalSubmitResult.Status.SESSION_EXPIRED, message = "Not logged in")
        }

        val form = listOf(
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

        return runCatching {
            val res = httpRequest(
                urlStr = VEHICLE_ADD_URL,
                method = "POST",
                cookie = cookie,
                userAgent = userAgent,
                referer = VEHICLE_LIST_URL,
                body = encodeForm(form),
                ajax = true
            )
            if (res.sessionExpired) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.SESSION_EXPIRED,
                    message = "Session expired — please solve CAPTCHA & log in again."
                )
            }
            if (res.code !in 200..299) {
                return@runCatching PortalSubmitResult(
                    PortalSubmitResult.Status.ERROR,
                    message = "HTTP ${res.code} while adding vehicle."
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
            "3" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Vehicle could not be inserted.")
            "0" -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Something went wrong, please try again later.")
            else -> PortalSubmitResult(PortalSubmitResult.Status.ERROR, code, "Unexpected portal status ($code): ${jsonStr.take(200)}")
        }
    }

    internal fun extractDepotMapFromHtml(html: String): Map<String, Pair<String, String>> {
        val markerIdx = html.indexOf("\"#DepotId\"").takeIf { it >= 0 }
            ?: html.indexOf("'#DepotId'").takeIf { it >= 0 }
            ?: html.indexOf("DepotId").takeIf { it >= 0 }
            ?: return emptyMap()

        val sliceEnd = minOf(html.length, markerIdx + 25_000)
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

        // Fallback regex if JSON was embedded inside an escaped Razor/Kendo script template
        if (pairs.isEmpty()) {
            val unescaped = block
                .replace("\\u0022", "\"")
                .replace("\\u0027", "'")
                .replace("\\\"", "\"")
            val itemRegex = Regex("""\{[^{}]*?["']Text["']\s*:\s*["']([^"']+)["']\s*,\s*["']Value["']\s*:\s*["']?([^"',\}]+)["']?[^{}]*\}""")
            itemRegex.findAll(unescaped).forEach { m ->
                val t = m.groupValues[1].trim()
                val v = m.groupValues[2].trim()
                if (t.isNotEmpty() && v.isNotEmpty()) {
                    pairs.add(v to t)
                }
            }
        }

        return if (pairs.isEmpty()) emptyMap() else buildLookupMap(pairs)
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

    private data class HttpRes(val code: Int, val body: String, val sessionExpired: Boolean)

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
            u.host.equals("vtmscgm.gujarat.gov.in", ignoreCase = true) &&
            (u.port == -1 || u.port == 443)
    }.getOrDefault(false)

    private fun httpRequest(
        urlStr: String,
        method: String,
        cookie: String,
        userAgent: String,
        referer: String,
        body: String?,
        ajax: Boolean
    ): HttpRes {
        require(isAllowedPortalUrl(urlStr)) { "Blocked non-portal URL: $urlStr" }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            if (this is HttpsURLConnection) {
                sslSocketFactory = ipv4SslSocketFactory
            }
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 8000
            readTimeout = 15000
            setRequestProperty("Cookie", cookie)
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Referer", referer)
            setRequestProperty("Origin", "https://vtmscgm.gujarat.gov.in")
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
            runCatching {
                val cm = CookieManager.getInstance()
                conn.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                    .flatMap { it.value.orEmpty() }
                    .forEach { sc -> cm.setCookie(BASE_URL, sc) }
                cm.flush()
            }

            if (code in 300..399 || code == 401 || code == 403) {
                return HttpRes(code, "", sessionExpired = true)
            }

            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = if (stream != null) {
                readStreamBounded(stream, maxBytes = 2 * 1024 * 1024)
            } else {
                ""
            }
            val looksLikeLogin = text.contains("txtCaptcha", ignoreCase = true) ||
                text.contains("CaptchaInputText", ignoreCase = true) ||
                text.contains("btnlogin", ignoreCase = true) ||
                (ajax && text.trimStart().startsWith("<"))
            return HttpRes(code, text, sessionExpired = looksLikeLogin)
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
