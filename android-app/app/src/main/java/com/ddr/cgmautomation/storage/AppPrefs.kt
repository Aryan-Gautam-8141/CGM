package com.ddr.cgmautomation.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("cgm_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var inMemoryToken: String? = null
    private val secretMemoryCache = mutableMapOf<String, String>()

    var autoSubmit: Boolean
        get() = prefs.getBoolean("auto_submit", false)
        set(value) = prefs.edit().putBoolean("auto_submit", value).apply()

    var deviceMode: String
        get() = prefs.getString(KEY_DEVICE_MODE, MODE_GPSBULL).orEmpty().ifBlank { MODE_GPSBULL }
        set(value) = prefs.edit().putString(KEY_DEVICE_MODE, if (value == MODE_TRAXSMART) MODE_TRAXSMART else MODE_GPSBULL).apply()

    var githubToken: String
        get() = readToken()
        set(value) = saveToken(value.trim())

    fun getVentelPhone(slot: Int): String = synchronized(prefsLock) {
        prefs.getString("${KEY_VENTEL_PHONE_PREFIX}$slot", "").orEmpty().trim()
    }

    fun setVentelPhone(slot: Int, phone: String) = synchronized(prefsLock) {
        val clean = phone.trim()
        val prev = prefs.getString("${KEY_VENTEL_PHONE_PREFIX}$slot", "").orEmpty().trim()
        prefs.edit().putString("${KEY_VENTEL_PHONE_PREFIX}$slot", clean).commit()
        if (prev != clean) {
            saveEncryptedSecret("${KEY_VENTEL_TOKEN_PREFIX}$slot", "")
        }
    }

    fun getVentelPassword(slot: Int): String = readEncryptedSecret("${KEY_VENTEL_PASS_PREFIX}$slot")

    fun setVentelPassword(slot: Int, password: String) = synchronized(prefsLock) {
        val clean = password.trim()
        val prev = readEncryptedSecret("${KEY_VENTEL_PASS_PREFIX}$slot")
        saveEncryptedSecret("${KEY_VENTEL_PASS_PREFIX}$slot", clean)
        if (prev != clean) {
            saveEncryptedSecret("${KEY_VENTEL_TOKEN_PREFIX}$slot", "")
        }
    }

    fun loadVentelTokens(slot: Int): String = readEncryptedSecret("${KEY_VENTEL_TOKEN_PREFIX}$slot")

    fun saveVentelTokens(slot: Int, json: String) = saveEncryptedSecret("${KEY_VENTEL_TOKEN_PREFIX}$slot", json)

    fun getPortalUsername(mode: String): String = synchronized(prefsLock) {
        val key = if (mode == MODE_TRAXSMART) KEY_PORTAL_USER_TRAX else KEY_PORTAL_USER_BULL
        prefs.getString(key, "").orEmpty().trim()
    }

    fun setPortalUsername(mode: String, username: String): Unit = synchronized(prefsLock) {
        val key = if (mode == MODE_TRAXSMART) KEY_PORTAL_USER_TRAX else KEY_PORTAL_USER_BULL
        prefs.edit().putString(key, username.trim()).commit()
    }

    fun getPortalPassword(mode: String): String {
        val key = if (mode == MODE_TRAXSMART) KEY_PORTAL_PASS_TRAX else KEY_PORTAL_PASS_BULL
        return readEncryptedSecret(key)
    }

    fun setPortalPassword(mode: String, password: String) {
        val key = if (mode == MODE_TRAXSMART) KEY_PORTAL_PASS_TRAX else KEY_PORTAL_PASS_BULL
        saveEncryptedSecret(key, password.trim())
    }

    private fun readEncryptedSecret(key: String): String = synchronized(prefsLock) {
        secretMemoryCache[key]?.let { return@synchronized it }
        val encrypted = prefs.getString(key, null)
        if (encrypted.isNullOrBlank()) {
            secretMemoryCache[key] = ""
            return@synchronized ""
        }
        val decrypted = decryptFromStorage(encrypted)
        if (decrypted != null) {
            secretMemoryCache[key] = decrypted
            return@synchronized decrypted
        }
        // Do not cache empty string on a transient Keystore failure so a later read can recover.
        ""
    }

    private fun saveEncryptedSecret(key: String, value: String) = synchronized(prefsLock) {
        if (value.isEmpty()) {
            secretMemoryCache[key] = ""
            prefs.edit().remove(key).commit()
            return@synchronized
        }
        val encrypted = encryptForStorage(value)
        if (encrypted != null) {
            secretMemoryCache[key] = value
            prefs.edit().putString(key, encrypted).commit()
        } else {
            secretMemoryCache[key] = value
        }
    }

    private fun readToken(): String = synchronized(prefsLock) {
        inMemoryToken?.let { return it }

        val encrypted = prefs.getString(KEY_TOKEN_ENC, null)
        if (!encrypted.isNullOrBlank()) {
            val decrypted = decryptFromStorage(encrypted)
            if (decrypted != null) {
                inMemoryToken = decrypted
                return decrypted
            }
            return ""
        }

        // Migrate any legacy plaintext token into encrypted storage and remove the plaintext entry.
        val legacy = prefs.getString(KEY_TOKEN_LEGACY, "").orEmpty().trim()
        if (legacy.isNotEmpty()) {
            saveToken(legacy)
            return legacy
        }
        inMemoryToken = ""
        return ""
    }

    private fun saveToken(token: String): Unit = synchronized(prefsLock) {
        inMemoryToken = token
        if (token.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN_ENC).remove(KEY_TOKEN_LEGACY).commit()
            return@synchronized
        }
        val encrypted = encryptForStorage(token)
        if (encrypted != null) {
            prefs.edit().putString(KEY_TOKEN_ENC, encrypted).remove(KEY_TOKEN_LEGACY).commit()
        } else {
            // Never fall back to persisting credentials in plaintext; keep in memory only for this session.
            prefs.edit().remove(KEY_TOKEN_LEGACY).commit()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(TOKEN_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            TOKEN_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptForStorage(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        "$ivB64:$ctB64"
    }.getOrNull()

    private fun decryptFromStorage(blob: String): String? = runCatching {
        val sep = blob.indexOf(':')
        if (sep <= 0 || sep >= blob.lastIndex) return@runCatching null
        val iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP)
        val ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    fun appendLog(kind: String, subject: String, status: String, detail: String) = synchronized(prefsLock) {
        val arr = getLogsArray()
        val time = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
        val entry = JSONObject().apply {
            put("time", time)
            put("kind", kind.take(40))
            put("subject", subject.take(120))
            put("status", status.take(40))
            put("detail", detail.take(500))
        }
        val updated = JSONArray()
        updated.put(entry)
        val max = minOf(arr.length(), 49)
        for (i in 0 until max) {
            val prev = arr.optJSONObject(i) ?: continue
            updated.put(prev)
        }
        prefs.edit().putString(KEY_AUDIT_LOGS, updated.toString()).apply()
    }

    fun formatLogsText(): String = synchronized(prefsLock) {
        val arr = getLogsArray()
        if (arr.length() == 0) return "No entries yet."
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            sb.append("[${o.optString("time")}] ${o.optString("kind")} ${o.optString("subject")} -> ${o.optString("status")}\n")
            val detail = o.optString("detail")
            if (detail.isNotEmpty()) {
                sb.append("  $detail\n")
            }
            sb.append("\n")
        }
        return sb.toString().trimEnd().ifEmpty { "No entries yet." }
    }

    fun clearLogs() = synchronized(prefsLock) {
        prefs.edit().remove(KEY_AUDIT_LOGS).apply()
    }

    fun setPendingLookupImei(imei: String, nowMs: Long = System.currentTimeMillis()) = synchronized(prefsLock) {
        prefs.edit()
            .putString(KEY_PENDING_LOOKUP_IMEI, imei.trim())
            .putLong(KEY_PENDING_LOOKUP_AT, nowMs)
            .apply()
    }

    fun getActivePendingLookupImei(nowMs: Long = System.currentTimeMillis()): String = synchronized(prefsLock) {
        val imei = prefs.getString(KEY_PENDING_LOOKUP_IMEI, "").orEmpty().trim()
        val at = prefs.getLong(KEY_PENDING_LOOKUP_AT, 0L)
        if (imei.isEmpty() || at <= 0L || (nowMs - at) > PENDING_LOOKUP_TTL_MS) {
            return@synchronized ""
        }
        imei
    }

    fun clearPendingLookupImei() = synchronized(prefsLock) {
        prefs.edit().remove(KEY_PENDING_LOOKUP_IMEI).remove(KEY_PENDING_LOOKUP_AT).apply()
    }

    fun savePendingBotBlock(
        rawBlock: String,
        imei: String,
        iccid: String,
        capturedAtMs: Long,
        sourceLabel: String = "WhatsApp Business"
    ) = synchronized(prefsLock) {
        prefs.edit()
            .putString(KEY_BOT_RAW_BLOCK, rawBlock.take(50_000))
            .putString(KEY_BOT_IMEI, imei.take(30))
            .putString(KEY_BOT_ICCID, iccid.take(30))
            .putString(KEY_BOT_SOURCE, sourceLabel.take(40))
            .putLong(KEY_BOT_CAPTURED_AT, capturedAtMs)
            .apply()
    }

    fun consumePendingBotBlock(nowMs: Long = System.currentTimeMillis()): Triple<String, String, String>? = synchronized(prefsLock) {
        val raw = prefs.getString(KEY_BOT_RAW_BLOCK, null)
        val imei = prefs.getString(KEY_BOT_IMEI, "").orEmpty()
        val source = prefs.getString(KEY_BOT_SOURCE, "WhatsApp Business").orEmpty().ifBlank { "WhatsApp Business" }
        val at = prefs.getLong(KEY_BOT_CAPTURED_AT, 0L)
        prefs.edit()
            .remove(KEY_BOT_RAW_BLOCK)
            .remove(KEY_BOT_IMEI)
            .remove(KEY_BOT_ICCID)
            .remove(KEY_BOT_SOURCE)
            .remove(KEY_BOT_CAPTURED_AT)
            .apply()
        if (raw.isNullOrBlank() || at <= 0L || (nowMs - at) > BOT_CAPTURE_TTL_MS) {
            return@synchronized null
        }
        Triple(raw, imei, source)
    }

    private fun getLogsArray(): JSONArray {
        val raw = prefs.getString(KEY_AUDIT_LOGS, "[]") ?: "[]"
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    companion object {
        private val prefsLock = Any()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TOKEN_KEY_ALIAS = "cgm_github_token_key"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_TOKEN_ENC = "github_token_enc"
        private const val KEY_TOKEN_LEGACY = "github_token"
        private const val KEY_DEVICE_MODE = "device_mode"
        const val MODE_GPSBULL = "GPSBULL"
        const val MODE_TRAXSMART = "TRAXSMART"
        private const val KEY_VENTEL_PHONE_PREFIX = "ventel_phone_"
        private const val KEY_VENTEL_PASS_PREFIX = "ventel_pass_enc_"
        private const val KEY_VENTEL_TOKEN_PREFIX = "ventel_token_enc_"
        private const val KEY_PORTAL_USER_BULL = "portal_user_bull"
        private const val KEY_PORTAL_PASS_BULL = "portal_pass_bull_enc"
        private const val KEY_PORTAL_USER_TRAX = "portal_user_trax"
        private const val KEY_PORTAL_PASS_TRAX = "portal_pass_trax_enc"
        private const val KEY_AUDIT_LOGS = "audit_logs"
        private const val KEY_PENDING_LOOKUP_IMEI = "pending_lookup_imei"
        private const val KEY_PENDING_LOOKUP_AT = "pending_lookup_at"
        private const val KEY_BOT_RAW_BLOCK = "bot_raw_block"
        private const val KEY_BOT_IMEI = "bot_imei"
        private const val KEY_BOT_ICCID = "bot_iccid"
        private const val KEY_BOT_SOURCE = "bot_source"
        private const val KEY_BOT_CAPTURED_AT = "bot_captured_at"
        private const val PENDING_LOOKUP_TTL_MS = 5L * 60L * 1000L
        private const val BOT_CAPTURE_TTL_MS = 10L * 60L * 1000L
    }
}
