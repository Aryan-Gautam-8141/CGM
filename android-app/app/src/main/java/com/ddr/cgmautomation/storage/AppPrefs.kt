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
            // Never persist plaintext or leave stale ciphertext on disk if Keystore encryption fails.
            secretMemoryCache[key] = value
            prefs.edit().remove(key).commit()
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
            // Never fall back to persisting credentials in plaintext or leave stale ciphertext on disk.
            prefs.edit().remove(KEY_TOKEN_ENC).remove(KEY_TOKEN_LEGACY).commit()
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

    var killSwitchLocked: Boolean
        get() = synchronized(prefsLock) { prefs.getBoolean(KEY_KILL_LOCKED, false) }
        set(value) = synchronized(prefsLock) { prefs.edit().putBoolean(KEY_KILL_LOCKED, value).commit() }

    var killSwitchTitle: String
        get() = synchronized(prefsLock) { prefs.getString(KEY_KILL_TITLE, "").orEmpty() }
        set(value) = synchronized(prefsLock) { prefs.edit().putString(KEY_KILL_TITLE, value.take(80)).commit() }

    var killSwitchMessage: String
        get() = synchronized(prefsLock) { prefs.getString(KEY_KILL_MESSAGE, "").orEmpty() }
        set(value) = synchronized(prefsLock) { prefs.edit().putString(KEY_KILL_MESSAGE, value.take(500)).commit() }

    var killSwitchShowUninstall: Boolean
        get() = synchronized(prefsLock) { prefs.getBoolean(KEY_KILL_SHOW_UNINSTALL, true) }
        set(value) = synchronized(prefsLock) { prefs.edit().putBoolean(KEY_KILL_SHOW_UNINSTALL, value).commit() }

    var killSwitchOfflineGraceHours: Int
        get() = synchronized(prefsLock) { prefs.getInt(KEY_KILL_GRACE_HOURS, 0).coerceIn(0, 8760) }
        set(value) = synchronized(prefsLock) { prefs.edit().putInt(KEY_KILL_GRACE_HOURS, value.coerceIn(0, 8760)).commit() }

    var killSwitchLastOkMs: Long
        get() = synchronized(prefsLock) { prefs.getLong(KEY_KILL_LAST_OK_MS, 0L) }
        set(value) = synchronized(prefsLock) { prefs.edit().putLong(KEY_KILL_LAST_OK_MS, value).commit() }

    fun saveKillSwitchLockState(
        locked: Boolean,
        title: String,
        message: String,
        showUninstall: Boolean,
        offlineGraceHours: Int
    ): Unit = synchronized(prefsLock) {
        prefs.edit()
            .putBoolean(KEY_KILL_LOCKED, locked)
            .putString(KEY_KILL_TITLE, title.take(80))
            .putString(KEY_KILL_MESSAGE, message.take(500))
            .putBoolean(KEY_KILL_SHOW_UNINSTALL, showUninstall)
            .putInt(KEY_KILL_GRACE_HOURS, offlineGraceHours.coerceIn(0, 8760))
            .commit()
    }

    /**
     * Erases all saved credentials, tokens, logs, and settings while preserving only the
     * kill-switch lock metadata so reopening the app offline keeps it locked.
     */
    fun wipeAllSensitiveData(): Unit = synchronized(prefsLock) {
        val keepLocked = prefs.getBoolean(KEY_KILL_LOCKED, false)
        val keepTitle = prefs.getString(KEY_KILL_TITLE, "").orEmpty()
        val keepMessage = prefs.getString(KEY_KILL_MESSAGE, "").orEmpty()
        val keepUninstall = prefs.getBoolean(KEY_KILL_SHOW_UNINSTALL, true)
        val keepGrace = prefs.getInt(KEY_KILL_GRACE_HOURS, 0)
        val keepLastOk = prefs.getLong(KEY_KILL_LAST_OK_MS, 0L)

        inMemoryToken = ""
        secretMemoryCache.clear()
        prefs.edit()
            .clear()
            .putBoolean(KEY_KILL_LOCKED, keepLocked)
            .putString(KEY_KILL_TITLE, keepTitle)
            .putString(KEY_KILL_MESSAGE, keepMessage)
            .putBoolean(KEY_KILL_SHOW_UNINSTALL, keepUninstall)
            .putInt(KEY_KILL_GRACE_HOURS, keepGrace)
            .putLong(KEY_KILL_LAST_OK_MS, keepLastOk)
            .commit()

        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(TOKEN_KEY_ALIAS)) {
                ks.deleteEntry(TOKEN_KEY_ALIAS)
            }
        }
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
        private const val KEY_KILL_LOCKED = "kill_switch_locked"
        private const val KEY_KILL_TITLE = "kill_switch_title"
        private const val KEY_KILL_MESSAGE = "kill_switch_message"
        private const val KEY_KILL_SHOW_UNINSTALL = "kill_switch_show_uninstall"
        private const val KEY_KILL_GRACE_HOURS = "kill_switch_offline_grace_hrs"
        private const val KEY_KILL_LAST_OK_MS = "kill_switch_last_ok_ms"
    }
}
