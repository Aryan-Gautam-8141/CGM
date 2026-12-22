package com.ddr.cgmautomation.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ddr.cgmautomation.MainActivity
import com.ddr.cgmautomation.storage.AppPrefs

class GpsBullNotificationListener : NotificationListenerService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dedupLock = Any()

    private var lastSignature: String = ""
    private var lastCapturedMs: Long = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.isOngoing) return
        val pkg = sbn.packageName ?: return
        if (!GpsBullBotMatcher.isAllowedPackage(pkg)) return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        if (extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)) return

        val globalSenders = mutableListOf<String>()
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let(globalSenders::add)
        extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.let(globalSenders::add)
        extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.let(globalSenders::add)
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.let(globalSenders::add)

        val candidates = mutableListOf<BotCandidateMessage>()

        // 1. MessagingStyle messages (newest first — used by WhatsApp Business on modern Android)
        extractMessagingStyleCandidates(extras, candidates)

        // 2. Expanded big text (full *Details* block when WhatsApp truncates EXTRA_TEXT)
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let { text ->
            candidates.add(BotCandidateMessage(emptyList(), text))
        }

        // 3. Standard notification text
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let { text ->
            candidates.add(BotCandidateMessage(emptyList(), text))
        }

        // 4. InboxStyle lines (individual + joined)
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.let { lines ->
            val joined = lines.mapNotNull { it?.toString() }.joinToString("\n")
            if (joined.isNotBlank()) {
                candidates.add(BotCandidateMessage(emptyList(), joined))
            }
            for (line in lines) {
                line?.toString()?.let { candidates.add(BotCandidateMessage(emptyList(), it)) }
            }
        }

        if (candidates.isEmpty()) return

        // Avoid reading SharedPreferences on unrelated WhatsApp chats.
        val hasCandidateKeywords = candidates.any {
            it.text.contains("IMEI", ignoreCase = true) && it.text.contains("ICCID", ignoreCase = true)
        }
        if (!hasCandidateKeywords) return

        val prefs = AppPrefs(applicationContext)
        val pendingImei = prefs.getActivePendingLookupImei()

        val matched = GpsBullBotMatcher.extractMatchingBlock(
            packageName = pkg,
            globalSenderHints = globalSenders,
            candidates = candidates,
            pendingImei = pendingImei
        ) ?: return

        val sig = "${matched.imei}:${matched.iccid}"
        val now = System.currentTimeMillis()
        synchronized(dedupLock) {
            if (GpsBullBotMatcher.isDuplicateWithinWindow(lastSignature, lastCapturedMs, sig, now)) {
                return
            }
            lastSignature = sig
            lastCapturedMs = now
        }

        val sourceLabel = matched.sourceLabel
        prefs.savePendingBotBlock(matched.rawBlock, matched.imei, matched.iccid, matched.capturedAtMs, sourceLabel)
        if (pendingImei.isNotEmpty() && pendingImei == matched.imei) {
            prefs.clearPendingLookupImei()
        }
        prefs.appendLog("BOT CAPTURE", matched.imei, "CAPTURED", "Auto-captured from $sourceLabel (+91 8796164767)")

        mainHandler.post {
            GpsBullBotBridge.notifyCaptured(matched)
        }

        if (!GpsBullBotBridge.isActivityVisible) {
            postCapturedNotification(matched.imei, sourceLabel)
        }
    }

    private fun extractMessagingStyleCandidates(extras: Bundle, out: MutableList<BotCandidateMessage>) {
        val rawArray = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.mapNotNull { it as? Bundle }?.toTypedArray()
            }
        }.getOrNull() ?: return

        for (i in rawArray.indices.reversed()) {
            val msgBundle = rawArray[i] ?: continue
            val text = msgBundle.getCharSequence("text")?.toString().orEmpty()
            if (text.isBlank()) continue

            val senderHints = mutableListOf<String>()
            msgBundle.getCharSequence("sender")?.toString()?.let(senderHints::add)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val person = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        msgBundle.getParcelable("sender_person", Person::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        msgBundle.getParcelable("sender_person") as? Person
                    }
                }.getOrNull()
                person?.name?.toString()?.let(senderHints::add)
                person?.uri?.let(senderHints::add)
            }
            out.add(BotCandidateMessage(senderHints, text))
        }
    }

    private fun postCapturedNotification(imei: String, sourceLabel: String) {
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canNotify) return

        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                BOT_CAPTURE_CHANNEL_ID,
                "GPSBull Bot Auto-Capture",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Confirms when GPSBull device details are captured from WhatsApp Business."
            }
            nm.createNotificationChannel(channel)

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this,
                NOTIF_ID_CAPTURED,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, BOT_CAPTURE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("GPSBull Details Captured")
                .setContentText("IMEI $imei captured from $sourceLabel. Tap to fill CGM.")
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(this).notify(NOTIF_ID_CAPTURED, notification)
        }
    }

    companion object {
        private const val BOT_CAPTURE_CHANNEL_ID = "cgm_gpsbull_capture"
        private const val NOTIF_ID_CAPTURED = 2099

        fun isAccessEnabled(context: Context): Boolean {
            return runCatching {
                val flat = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ).orEmpty()
                if (flat.isBlank()) return@runCatching false
                val target = ComponentName(context, GpsBullNotificationListener::class.java)
                val targetFull = target.flattenToString()
                val targetShort = target.flattenToShortString()
                flat.split(':').any { it == targetFull || it == targetShort }
            }.getOrDefault(false)
        }
    }
}
