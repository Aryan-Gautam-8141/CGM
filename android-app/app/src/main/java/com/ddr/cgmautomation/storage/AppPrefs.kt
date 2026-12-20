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

    var autoSubmit: Boolean
        get() = prefs.getBoolean("auto_submit", false)
        set(value) = prefs.edit().putBoolean("auto_submit", value).apply()

    var githubToken: String
        get() = readToken()
        set(value) = saveToken(value.trim())

    @Synchronized
    private fun readToken(): String {
        inMemoryToken?.let { return it }

        val encrypted = prefs.getString(KEY_TOKEN_ENC, null)
        if (!encrypted.isNullOrBlank()) {
            val decrypted = decryptFromStorage(encrypted).orEmpty()
            inMemoryToken = decrypted
            return decrypted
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

    @Synchronized
    private fun saveToken(token: String) {
        inMemoryToken = token
        if (token.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN_ENC).remove(KEY_TOKEN_LEGACY).apply()
            return
        }
        val encrypted = encryptForStorage(token)
        if (encrypted != null) {
            prefs.edit().putString(KEY_TOKEN_ENC, encrypted).remove(KEY_TOKEN_LEGACY).apply()
        } else {
            // Never fall back to persisting credentials in plaintext; keep in memory only for this session.
            prefs.edit().remove(KEY_TOKEN_LEGACY).apply()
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

    @Synchronized
    fun appendLog(kind: String, subject: String, status: String, detail: String) {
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

    @Synchronized
    fun formatLogsText(): String {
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

    @Synchronized
    fun clearLogs() {
        prefs.edit().remove(KEY_AUDIT_LOGS).apply()
    }

    private fun getLogsArray(): JSONArray {
        val raw = prefs.getString(KEY_AUDIT_LOGS, "[]") ?: "[]"
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TOKEN_KEY_ALIAS = "cgm_github_token_key"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_TOKEN_ENC = "github_token_enc"
        private const val KEY_TOKEN_LEGACY = "github_token"
        private const val KEY_AUDIT_LOGS = "audit_logs"
    }
}
