package com.ddr.cgmautomation.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("cgm_prefs", Context.MODE_PRIVATE)

    var pcBridgeUrl: String
        get() = prefs.getString("pc_bridge_url", "http://192.168.1.10:8787") ?: "http://192.168.1.10:8787"
        set(value) = prefs.edit().putString("pc_bridge_url", value.trim()).apply()

    var autoSubmit: Boolean
        get() = prefs.getBoolean("auto_submit", false)
        set(value) = prefs.edit().putBoolean("auto_submit", value).apply()

    var githubToken: String
        get() = prefs.getString("github_token", "") ?: ""
        set(value) = prefs.edit().putString("github_token", value.trim()).apply()

    fun appendLog(kind: String, subject: String, status: String, detail: String) {
        val arr = getLogsArray()
        val time = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
        val entry = JSONObject().apply {
            put("time", time)
            put("kind", kind)
            put("subject", subject)
            put("status", status)
            put("detail", detail)
        }
        val updated = JSONArray()
        updated.put(entry)
        val max = minOf(arr.length(), 49)
        for (i in 0 until max) {
            updated.put(arr.getJSONObject(i))
        }
        prefs.edit().putString("audit_logs", updated.toString()).apply()
    }

    fun formatLogsText(): String {
        val arr = getLogsArray()
        if (arr.length() == 0) return "No entries yet."
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            sb.append("[${o.optString("time")}] ${o.optString("kind")} ${o.optString("subject")} -> ${o.optString("status")}\n")
            val detail = o.optString("detail")
            if (detail.isNotEmpty()) {
                sb.append("  $detail\n")
            }
            sb.append("\n")
        }
        return sb.toString().trimEnd()
    }

    fun clearLogs() {
        prefs.edit().remove("audit_logs").apply()
    }

    private fun getLogsArray(): JSONArray {
        val raw = prefs.getString("audit_logs", "[]") ?: "[]"
        return runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
    }
}
