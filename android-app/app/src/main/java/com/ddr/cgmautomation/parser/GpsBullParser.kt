package com.ddr.cgmautomation.parser

import android.content.Context
import com.ddr.cgmautomation.model.DateParts
import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.DistrictInfo
import com.ddr.cgmautomation.model.InstallWarrantyDates
import com.ddr.cgmautomation.model.NetworkSlot
import com.ddr.cgmautomation.model.VehicleEntry
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

class RtoMapping(jsonText: String) {
    private val rtoCodes = mutableMapOf<String, DistrictInfo>()
    private val fallbackOtherState: DistrictInfo

    init {
        val root = JSONObject(jsonText)
        val codesObj = root.getJSONObject("rtoCodes")
        val keys = codesObj.keys()
        while (keys.hasNext()) {
            val code = keys.next()
            val item = codesObj.getJSONObject(code)
            val aliasesJson = item.optJSONArray("aliases")
            val aliases = mutableListOf<String>()
            if (aliasesJson != null) {
                for (i in 0 until aliasesJson.length()) {
                    aliases.add(aliasesJson.getString(i))
                }
            }
            val district = item.getString("district")
            if (aliases.isEmpty()) aliases.add(district)
            rtoCodes[code] = DistrictInfo(
                rtoCode = code,
                rtoOffice = item.optString("rtoOffice", district),
                district = district,
                aliases = aliases,
                isOtherState = false
            )
        }

        val fallbackObj = root.getJSONObject("fallbackOtherState")
        val fallbackAliasesJson = fallbackObj.getJSONArray("aliases")
        val fallbackAliases = mutableListOf<String>()
        for (i in 0 until fallbackAliasesJson.length()) {
            fallbackAliases.add(fallbackAliasesJson.getString(i))
        }
        fallbackOtherState = DistrictInfo(
            rtoCode = "OTHER",
            rtoOffice = "Other State",
            district = fallbackObj.getString("district"),
            aliases = fallbackAliases,
            isOtherState = true
        )
    }

    fun resolveFromReg(rawReg: String): DistrictInfo {
        val reg = GpsBullParser.normalizeVehicleReg(rawReg)
        val twoDigit = Regex("^([A-Z]{2})([0-9]{2})").find(reg)
        val oneDigit = Regex("^([A-Z]{2})([0-9])(?=[A-Z])").find(reg)

        val (stateCode, rtoCode) = when {
            twoDigit != null -> twoDigit.groupValues[1] to "${twoDigit.groupValues[1]}${twoDigit.groupValues[2]}"
            oneDigit != null -> oneDigit.groupValues[1] to "${oneDigit.groupValues[1]}0${oneDigit.groupValues[2]}"
            else -> throw IllegalArgumentException("Cannot extract RTO code from Vehicle Reg \"$reg\".")
        }

        if (stateCode == "GJ") {
            return rtoCodes[rtoCode]
                ?: throw IllegalArgumentException("Unknown Gujarat RTO code \"$rtoCode\" from \"$reg\".")
        }

        return fallbackOtherState.copy(rtoCode = rtoCode)
    }

    companion object {
        fun fromAssets(context: Context): RtoMapping {
            val text = context.assets.open("rto_districts.json").bufferedReader().use { it.readText() }
            return RtoMapping(text)
        }
    }
}

object GpsBullParser {
    private val NETWORK_MAP = mapOf(
        "A" to NetworkSlot("Airtel", "1", "phone1"),
        "B" to NetworkSlot("BSNL", "9", "phone2"),
        "V" to NetworkSlot("Vodafone", "2", "phone3")
    )

    private const val MAX_INPUT_LENGTH = 50_000
    private val INVISIBLE_CHARS_REGEX = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\uFEFF]")
    private val IMEI_REGEX = Regex("^[1-9][0-9]{6,21}$")
    private val ICCID_REGEX = Regex("^[A-Z0-9]{18,22}$")
    private val SIM_REGEX = Regex("^[1-9][0-9]{9,29}$")
    private val REG_REGEX = Regex("^[A-Z]{2}[0-9]{1,2}[A-Z0-9]{1,25}$")

    private fun sanitizeInput(rawText: String): String =
        rawText.replace(INVISIBLE_CHARS_REGEX, "").replace('\u00A0', ' ')

    fun isValidImei(rawImei: String): Boolean =
        IMEI_REGEX.matches(sanitizeInput(rawImei).replace(Regex("\\s+"), ""))

    fun splitDeviceBlocks(rawText: String): List<String> {
        val sanitized = sanitizeInput(rawText)
        if (sanitized.isBlank()) return emptyList()
        val lines = sanitized.replace("\r\n", "\n").trim().split("\n")
        val blocks = mutableListOf<String>()
        var current = mutableListOf<String>()

        for (line in lines) {
            val trimmed = line.trim()
            val isDetailsHeader = Regex("^\\*?Details\\*?", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            val isUidLine = Regex("^UID\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            val isImeiLine = Regex("^IMEI\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            val hasImeiAlready = current.any { Regex("^IMEI\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(it.trim()) }

            if ((isDetailsHeader && current.isNotEmpty()) || ((isUidLine || isImeiLine) && hasImeiAlready)) {
                blocks.add(current.joinToString("\n").trim())
                current = mutableListOf()
            }
            current.add(line)
        }
        if (current.isNotEmpty()) {
            val joined = current.joinToString("\n").trim()
            if (joined.isNotEmpty()) blocks.add(joined)
        }

        return blocks.filter {
            Regex("IMEI\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(it) ||
                Regex("ICCID\\s*:", RegexOption.IGNORE_CASE).containsMatchIn(it)
        }
    }

    private fun extractField(block: String, labelPattern: String): String {
        val regex = Regex("^\\s*$labelPattern\\s*:\\s*(.+?)\\s*$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        return regex.find(block)?.groupValues?.get(1)?.trim().orEmpty()
    }

    fun parseDeviceBlock(block: String, index: Int = 0): DeviceEntry {
        val cleanBlock = sanitizeInput(block)
        val label = "Device #${index + 1}"
        val imei = extractField(cleanBlock, "IMEI").replace(Regex("\\s+"), "")
        val iccid = extractField(cleanBlock, "ICCID").replace(Regex("\\s+"), "").uppercase(Locale.US)
        val phone1 = extractField(cleanBlock, "Phone\\s*1").replace(Regex("\\D+"), "")
        val phone2 = extractField(cleanBlock, "Phone\\s*2").replace(Regex("\\D+"), "")
        val phone3 = extractField(cleanBlock, "Phone\\s*3").replace(Regex("\\D+"), "")
        val billingNetworkRaw = extractField(cleanBlock, "Billing\\s*Network")

        require(IMEI_REGEX.matches(imei)) {
            "$label: Invalid or missing IMEI (\"$imei\"). Must be 7-22 digits."
        }
        require(ICCID_REGEX.matches(iccid)) {
            "$label (IMEI $imei): Invalid or missing ICCID (\"$iccid\"). Must be 18-22 alphanumeric characters."
        }

        val symbols = billingNetworkRaw.uppercase(Locale.US)
            .split("+")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        require(symbols.size == 2) {
            "$label (IMEI $imei): Expected 2 symbols in \"Billing Network\" (e.g., A+V, V+B), got \"$billingNetworkRaw\"."
        }
        require(symbols[0] != symbols[1]) {
            "$label (IMEI $imei): Duplicate Billing Network symbol \"${symbols[0]}\" in \"$billingNetworkRaw\". E SIM 1 and E SIM 2 must be different operators."
        }

        val phones = mapOf("phone1" to phone1, "phone2" to phone2, "phone3" to phone3)
        val resolved = symbols.mapIndexed { slotIdx, sym ->
            val mapping = NETWORK_MAP[sym]
                ?: throw IllegalArgumentException(
                    "$label (IMEI $imei): Unsupported Billing Network symbol \"$sym\" in \"$billingNetworkRaw\". Supported: A (Airtel), B (BSNL), V (Vodafone)."
                )
            val sim = phones[mapping.phoneField].orEmpty()
            require(SIM_REGEX.matches(sim)) {
                "$label (IMEI $imei): Missing or invalid ${mapping.phoneField} for E SIM ${slotIdx + 1} (${mapping.providerName}): \"$sim\"."
            }
            mapping to sim
        }

        val vehicleRegRaw = extractField(cleanBlock, "Vehicle(?:\\s*Reg(?:\\s*No\\.?)?|\\s*No\\.?)?")

        return DeviceEntry(
            uid = extractField(cleanBlock, "UID"),
            vahan = extractField(cleanBlock, "Vahan"),
            imei = imei,
            iccid = iccid,
            billingNetwork = symbols.joinToString("+"),
            esim1Number = resolved[0].second,
            esim1ProviderName = resolved[0].first.providerName,
            esim1ProviderValue = resolved[0].first.providerValue,
            esim2Number = resolved[1].second,
            esim2ProviderName = resolved[1].first.providerName,
            esim2ProviderValue = resolved[1].first.providerValue,
            vehicleReg = if (vehicleRegRaw.isNotEmpty()) normalizeVehicleReg(vehicleRegRaw) else "",
            rawBlock = cleanBlock
        )
    }

    fun parseDevices(rawText: String): List<DeviceEntry> {
        val sanitized = sanitizeInput(rawText)
        require(sanitized.length <= MAX_INPUT_LENGTH) {
            "Input too large (max $MAX_INPUT_LENGTH characters)."
        }
        val blocks = splitDeviceBlocks(sanitized)
        require(blocks.isNotEmpty()) { "No GPSBull device blocks found (missing IMEI / ICCID fields)." }
        return blocks.mapIndexed { idx, block -> parseDeviceBlock(block, idx) }
    }

    fun formatSimSequence(devices: List<DeviceEntry>): String =
        devices.flatMap { listOf(it.esim1Number, it.esim2Number) }
            .filter { it.isNotBlank() }
            .joinToString("\n")

    fun normalizeVehicleReg(rawReg: String): String {
        val cleaned = sanitizeInput(rawReg).uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        require(REG_REGEX.matches(cleaned) && cleaned.length in 5..29) {
            "Invalid Vehicle Reg \"$rawReg\". Expected full plate like GJ16UU5529 (5-29 alphanumeric chars)."
        }
        return cleaned
    }

    private fun isLeapYear(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    private fun formatDDMMYYYY(year: Int, month: Int, day: Int): String =
        String.format(Locale.US, "%02d/%02d/%04d", day, month, year)

    fun computeInstallAndWarrantyDates(today: LocalDate = LocalDate.now()): InstallWarrantyDates {
        val y = today.year
        val m = today.monthValue
        val d = today.dayOfMonth

        val wy = y + 1
        val wd = if (m == 2 && d == 29 && !isLeapYear(wy)) 28 else d

        return InstallWarrantyDates(
            installDate = formatDDMMYYYY(y, m, d),
            warrantyEndDate = formatDDMMYYYY(wy, m, wd),
            installParts = DateParts(y, m, d),
            warrantyParts = DateParts(wy, m, wd)
        )
    }

    fun buildVehicleEntry(
        rawReg: String,
        rawImei: String,
        rtoMapping: RtoMapping,
        today: LocalDate = LocalDate.now(),
        includeOptionalServiceType: Boolean = true
    ): VehicleEntry {
        val reg = normalizeVehicleReg(rawReg)
        val imei = rawImei.replace(Regex("\\s+"), "")
        require(IMEI_REGEX.matches(imei)) { "Invalid Device IMEI \"$rawImei\" for vehicle $reg." }

        val districtInfo = rtoMapping.resolveFromReg(reg)
        val dates = computeInstallAndWarrantyDates(today)

        return VehicleEntry(
            vehicleReg = reg,
            imei = imei,
            rtoCode = districtInfo.rtoCode,
            rtoOffice = districtInfo.rtoOffice,
            districtName = districtInfo.district,
            districtAliases = districtInfo.aliases,
            serviceTypeName = if (includeOptionalServiceType) "Mineral Carrying" else "(blank)",
            serviceTypeValue = if (includeOptionalServiceType) "1" else "",
            installDate = dates.installDate,
            warrantyEndDate = dates.warrantyEndDate,
            installParts = dates.installParts,
            warrantyParts = dates.warrantyParts
        )
    }
}
