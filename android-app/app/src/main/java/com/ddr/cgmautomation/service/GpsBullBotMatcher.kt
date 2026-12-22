package com.ddr.cgmautomation.service

import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.parser.GpsBullParser
import java.util.Locale

data class CapturedBotBlock(
    val rawBlock: String,
    val imei: String,
    val iccid: String,
    val capturedAtMs: Long,
    val sourceLabel: String = "WhatsApp Business"
)

data class BotCandidateMessage(
    val senderHints: List<String>,
    val text: String
)

object GpsBullBotMatcher {
    const val BOT_PHONE_E164 = "918796164767"
    const val BOT_PHONE_DISPLAY = "+91 8796164767"
    const val BOT_PHONE_LOCAL = "8796164767"
    const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"
    const val WHATSAPP_STANDARD_PACKAGE = "com.whatsapp"

    val ALLOWED_PACKAGES = setOf(
        WHATSAPP_BUSINESS_PACKAGE,
        WHATSAPP_STANDARD_PACKAGE
    )

    private const val MAX_BODY_CHARS = 50_000
    private val IMEI_LABEL_REGEX = Regex("IMEI\\s*:", RegexOption.IGNORE_CASE)
    private val ICCID_LABEL_REGEX = Regex("ICCID\\s*:", RegexOption.IGNORE_CASE)
    private val NON_DIGITS_REGEX = Regex("\\D+")

    fun isAllowedPackage(packageName: String?): Boolean =
        packageName != null && packageName in ALLOWED_PACKAGES

    fun isGpsBullSender(senderHints: List<String>): Boolean {
        for (hint in senderHints) {
            if (hint.isBlank()) continue
            if (hint.contains("gpsbull", ignoreCase = true)) {
                return true
            }
            val digits = hint.replace(NON_DIGITS_REGEX, "")
            if (digits == BOT_PHONE_LOCAL || digits == BOT_PHONE_E164 || digits == "0$BOT_PHONE_LOCAL") {
                return true
            }
        }
        return false
    }

    fun buildWhatsAppLookupUrl(rawImei: String): String {
        val clean = rawImei.replace(Regex("\\s+"), "")
        require(GpsBullParser.isValidImei(clean)) {
            "Enter a valid IMEI (7-22 digits) for GPSBull Bot."
        }
        return "https://wa.me/$BOT_PHONE_E164?text=$clean"
    }

    fun buildSignature(device: DeviceEntry): String =
        "${device.imei}:${device.iccid}:${device.billingNetwork}"

    fun extractMatchingBlock(
        packageName: String?,
        globalSenderHints: List<String>,
        candidates: List<BotCandidateMessage>,
        pendingImei: String = ""
    ): CapturedBotBlock? {
        if (!isAllowedPackage(packageName)) return null
        val cleanPending = pendingImei.trim()
        val parsedMatches = mutableListOf<CapturedBotBlock>()

        for (candidate in candidates) {
            val raw = candidate.text.trim()
            if (raw.isEmpty() || raw.length > MAX_BODY_CHARS) continue
            if (!IMEI_LABEL_REGEX.containsMatchIn(raw) || !ICCID_LABEL_REGEX.containsMatchIn(raw)) continue

            // If MessagingStyle provided per-message sender hints, verify them strictly
            // so a group/conversation title cannot spoof a different sender.
            val effectiveSenders = if (candidate.senderHints.any { it.isNotBlank() }) {
                candidate.senderHints
            } else {
                globalSenderHints
            }
            if (!isGpsBullSender(effectiveSenders)) continue

            val devices = runCatching { GpsBullParser.parseDevices(raw) }.getOrNull().orEmpty()
            if (devices.isEmpty()) continue

            for (dev in devices) {
                val blockText = dev.rawBlock.ifBlank { raw }
                val captured = CapturedBotBlock(
                    rawBlock = blockText,
                    imei = dev.imei,
                    iccid = dev.iccid,
                    capturedAtMs = System.currentTimeMillis(),
                    sourceLabel = formatBotDisplaySource(packageName)
                )
                if (cleanPending.isNotEmpty() && dev.imei == cleanPending) {
                    return captured
                }
                parsedMatches.add(captured)
            }
        }

        return parsedMatches.firstOrNull()
    }

    fun isDuplicateWithinWindow(
        previousSignature: String,
        previousTimestampMs: Long,
        newDeviceSignature: String,
        nowMs: Long,
        windowMs: Long = 10_000L
    ): Boolean = previousSignature == newDeviceSignature && (nowMs - previousTimestampMs) in 0L..windowMs

    fun formatBotDisplaySource(packageName: String?): String = when (packageName?.lowercase(Locale.US)) {
        WHATSAPP_BUSINESS_PACKAGE -> "WhatsApp Business"
        WHATSAPP_STANDARD_PACKAGE -> "WhatsApp"
        else -> "WhatsApp"
    }
}

object GpsBullBotBridge {
    @Volatile
    var isActivityVisible: Boolean = false

    @Volatile
    private var listener: ((CapturedBotBlock) -> Unit)? = null

    fun setListener(callback: ((CapturedBotBlock) -> Unit)?) {
        listener = callback
    }

    fun notifyCaptured(block: CapturedBotBlock) {
        listener?.invoke(block)
    }
}
