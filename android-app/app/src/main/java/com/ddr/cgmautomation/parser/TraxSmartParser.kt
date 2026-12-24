package com.ddr.cgmautomation.parser

import com.ddr.cgmautomation.model.DeviceEntry
import java.util.Locale

data class ScannedDeviceIds(
    val imei: String = "",
    val iccid: String = ""
)

data class VentelSimLookupResult(
    val ok: Boolean,
    val accountLabel: String = "",
    val imei: String = "",
    val iccid: String = "",
    val status: String = "",
    val activationStatus: String = "",
    val isActive: Boolean = false,
    val primaryMsisdn: String = "",
    val primaryMno: String = "",
    val primaryProviderName: String = "",
    val primaryProviderValue: String = "",
    val fallbackMsisdn: String = "",
    val fallbackMno: String = "",
    val fallbackProviderName: String = "",
    val fallbackProviderValue: String = "",
    val error: String = "",
    val fatalForAccount: Boolean = false
) {
    val displayStatus: String
        get() = listOf(status, activationStatus)
            .filter { it.isNotBlank() }
            .distinctBy { it.uppercase(Locale.US) }
            .joinToString(" / ")
            .ifBlank { "UNKNOWN" }

    fun toDeviceEntry(scannedImei: String, scannedIccid: String, vehicleReg: String = ""): DeviceEntry {
        val finalImei = scannedImei.ifBlank { imei }.replace(Regex("\\s+"), "")
        val finalIccid = scannedIccid.ifBlank { iccid }.replace(Regex("\\s+"), "").uppercase(Locale.US)
        require(GpsBullParser.isValidImei(finalImei)) {
            "Invalid or missing IMEI (\"$finalImei\"). Must be 7-22 digits."
        }
        require(Regex("^[A-Z0-9]{18,22}$").matches(finalIccid)) {
            "Invalid or missing ICCID (\"$finalIccid\"). Must be 18-22 alphanumeric characters."
        }
        require(primaryMsisdn.isNotBlank() && primaryProviderValue.isNotBlank()) {
            "Ventel response missing Primary SIM (E SIM 1) number or operator."
        }
        require(fallbackMsisdn.isNotBlank() && fallbackProviderValue.isNotBlank()) {
            "Ventel response missing Secondary SIM (E SIM 2) number or operator."
        }
        return DeviceEntry(
            uid = "",
            vahan = "",
            imei = finalImei,
            iccid = finalIccid,
            billingNetwork = "${primaryProviderName.take(1).uppercase(Locale.US)}+${fallbackProviderName.take(1).uppercase(Locale.US)}",
            modelName = TraxSmartParser.MODEL_NAME,
            modelValue = TraxSmartParser.MODEL_VALUE,
            typeName = TraxSmartParser.TYPE_NAME,
            typeValue = TraxSmartParser.TYPE_VALUE,
            serialNo = "",
            esim1Number = primaryMsisdn,
            esim1ProviderName = primaryProviderName,
            esim1ProviderValue = primaryProviderValue,
            esim2Number = fallbackMsisdn,
            esim2ProviderName = fallbackProviderName,
            esim2ProviderValue = fallbackProviderValue,
            vehicleReg = if (vehicleReg.isNotBlank()) GpsBullParser.normalizeVehicleReg(vehicleReg) else "",
            rawBlock = ""
        )
    }
}

object TraxSmartParser {
    const val MODEL_NAME = "TSINDIA140-4G"
    const val MODEL_VALUE = "129"
    const val TYPE_NAME = "GPS"
    const val TYPE_VALUE = "3"

    private val ACTIVE_STATUSES = setOf("ACTIVE", "OPERATIONAL", "BOOTSTRAP")
    private val INVISIBLE_CHARS = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\uFEFF]")
    // Match labeled IMEI / ICCID strictly without greedily crossing into the next label on the same line.
    private val LABELED_IMEI = Regex(
        "IMEI(?:\\s*NO\\.?)?\\s*[:=\\-]?\\s*([0-9OoIl|](?:[0-9OoIl|\\- ]{10,21}[0-9OoIl|]))(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    private val LABELED_ICCID = Regex(
        "ICCID(?:\\s*NO\\.?)?\\s*[:=\\-]?\\s*([A-Z0-9](?:[A-Z0-9\\- ]{16,25}[A-Z0-9]))(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    private val ICCID_89_TOKEN = Regex("\\b(89[0-9]{16,20}[A-Z0-9]?)\\b", RegexOption.IGNORE_CASE)
    private val IMEI_15_TOKEN = Regex("\\b([1-9][0-9]{14})\\b")

    fun isSimStatusActive(status: String, activationStatus: String): Boolean {
        val act = activationStatus.trim().uppercase(Locale.US)
        val raw = status.trim().uppercase(Locale.US)
        return when {
            act.isNotEmpty() -> act in ACTIVE_STATUSES
            raw.isNotEmpty() -> raw in ACTIVE_STATUSES
            else -> false
        }
    }

    fun mapVentelOperator(mno: String): Pair<String, String>? {
        val norm = mno.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        return when {
            norm.contains("AIRTEL") -> "Airtel" to "1"
            norm == "VI" || norm.startsWith("VI ") || norm.contains("VODAFONE") || norm.contains("IDEA") -> "Vodafone" to "2"
            norm.contains("JIO") || norm.contains("RELIANCE") -> "JIO" to "6"
            norm.contains("BSNL") || norm.contains("BHARAT SANCHAR") -> "BSNL" to "9"
            else -> null
        }
    }

    fun isValidIccid(raw: String): Boolean {
        val clean = raw.replace(INVISIBLE_CHARS, "").replace(Regex("\\s+"), "").uppercase(Locale.US)
        return Regex("^[A-Z0-9]{18,22}$").matches(clean)
    }

    fun isLuhnValid(digits: String): Boolean {
        if (!digits.all(Char::isDigit) || digits.length < 10) return false
        var sum = 0
        var dbl = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (dbl) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            dbl = !dbl
        }
        return sum % 10 == 0
    }

    private fun fixOcrDigits(raw: String): String = raw
        .replace('O', '0').replace('o', '0')
        .replace('I', '1').replace('l', '1').replace('|', '1')
        .replace(Regex("[^0-9]"), "")

    fun extractImeiAndIccid(rawCandidates: List<String>): ScannedDeviceIds {
        val cleanedList = rawCandidates
            .map { it.replace(INVISIBLE_CHARS, "").replace('\u00A0', ' ').trim() }
            .filter { it.isNotEmpty() }
        if (cleanedList.isEmpty()) return ScannedDeviceIds()

        val joined = cleanedList.joinToString("\n")
        var bestIccid = ""
        var bestImei = ""

        // 1. Labeled ICCID match (highest confidence)
        for (m in LABELED_ICCID.findAll(joined)) {
            val rawGroup = m.groupValues[1]
            // Stop at any non-hex-padding alpha keyword inside the capture (e.g., "8991...F IMEI")
            val trimmed = rawGroup.split(Regex("\\s+(?=[A-Za-z]{2,})")).firstOrNull().orEmpty()
            val candidate = trimmed.replace(Regex("[^A-Za-z0-9]"), "").uppercase(Locale.US)
            if (candidate.length in 18..22 && candidate.startsWith("89")) {
                bestIccid = candidate
                break
            }
            if (bestIccid.isEmpty() && candidate.length in 18..22) {
                bestIccid = candidate
            }
        }

        // 2. Unlabeled 89... telecom ICCID tokens (common on 1D barcodes & QR payloads)
        if (bestIccid.isEmpty()) {
            val iccidTokens = mutableListOf<String>()
            for (text in cleanedList + joined) {
                val compact = text.replace(Regex("\\s+"), "")
                for (m in ICCID_89_TOKEN.findAll(text)) {
                    iccidTokens.add(m.groupValues[1].uppercase(Locale.US))
                }
                if (compact.length in 18..22 && compact.startsWith("89") && compact.all { it.isLetterOrDigit() }) {
                    iccidTokens.add(compact.uppercase(Locale.US))
                }
            }
            bestIccid = iccidTokens.firstOrNull { it.length in 19..21 }
                ?: iccidTokens.firstOrNull { it.length in 18..22 }
                ?: ""
        }

        // 3. Labeled IMEI match (highest confidence)
        val labeledImeis = mutableListOf<String>()
        for (m in LABELED_IMEI.findAll(joined)) {
            val firstPart = m.groupValues[1].split(Regex("\\s+(?=[A-Za-z]{2,})")).firstOrNull().orEmpty().trim()
            val wsTokens = firstPart.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val cleanGroup = if (wsTokens.size > 1 && fixOcrDigits(wsTokens[0]).length in 14..16) wsTokens[0] else firstPart
            val digits = fixOcrDigits(cleanGroup)
            if (digits.length in 7..22 && !digits.startsWith("0") && !digits.startsWith("8991") &&
                digits != bestIccid && (bestIccid.isEmpty() || !bestIccid.contains(digits))
            ) {
                labeledImeis.add(digits)
            }
        }
        bestImei = labeledImeis.firstOrNull { it.length == 15 && isLuhnValid(it) }
            ?: labeledImeis.firstOrNull { it.length == 15 }
            ?: labeledImeis.firstOrNull().orEmpty()

        // 4. Unlabeled 15-digit IMEI token (excluding any substring of ICCID)
        if (bestImei.isEmpty()) {
            val imeiTokens = mutableListOf<String>()
            for (text in cleanedList + joined) {
                for (m in IMEI_15_TOKEN.findAll(text)) {
                    val tok = m.groupValues[1]
                    if (bestIccid.isNotEmpty() && bestIccid.contains(tok)) continue
                    if (tok.startsWith("8991") || tok.startsWith("890")) continue
                    imeiTokens.add(tok)
                }
                val compactDigits = text.replace(Regex("[\\s\\-]"), "")
                if (compactDigits.length == 15 && compactDigits.all(Char::isDigit) && !compactDigits.startsWith("0")) {
                    if ((bestIccid.isEmpty() || !bestIccid.contains(compactDigits)) && !compactDigits.startsWith("8991")) {
                        imeiTokens.add(compactDigits)
                    }
                }
            }
            bestImei = imeiTokens.firstOrNull { isLuhnValid(it) }
                ?: imeiTokens.firstOrNull().orEmpty()
        }

        return ScannedDeviceIds(imei = bestImei, iccid = bestIccid)
    }
}
