package com.ddr.cgmautomation.network

import com.ddr.cgmautomation.model.BridgeResponse
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object PcBridgeClient {

    fun testHealth(baseUrl: String): BridgeResponse {
        return request(baseUrl, "/health", "GET", null)
    }

    fun sendDevice(baseUrl: String, rawText: String, autoSubmit: Boolean): BridgeResponse {
        val body = JSONObject().apply {
            put("rawText", rawText)
            put("autoSubmit", autoSubmit)
        }
        val res = request(baseUrl, "/api/device", "POST", body)
        return res
    }

    fun sendVehicle(baseUrl: String, vehicleReg: String, imei: String, autoSubmit: Boolean): BridgeResponse {
        val body = JSONObject().apply {
            put("vehicleReg", vehicleReg)
            put("imei", imei)
            put("autoSubmit", autoSubmit)
        }
        return request(baseUrl, "/api/vehicle", "POST", body)
    }

    private fun request(baseUrl: String, path: String, method: String, jsonBody: JSONObject?): BridgeResponse {
        val cleanBase = baseUrl.trim().trimEnd('/')
        require(cleanBase.startsWith("http://") || cleanBase.startsWith("https://")) {
            "Invalid PC Bridge URL: \"$baseUrl\""
        }

        val url = URL("$cleanBase$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 120000
            setRequestProperty("Accept", "application/json")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }

        return try {
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody.toString())
                    writer.flush()
                }
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                "{}"
            }

            val json = JSONObject(text)
            val first = json.optJSONObject("first")
            val ok = json.optBoolean("ok", code in 200..299)
            val status = first?.optString("status")?.takeIf { it.isNotEmpty() }
                ?: json.optString("status", if (ok) "OK" else "ERROR")
            val message = first?.optString("message")?.takeIf { it.isNotEmpty() }
                ?: json.optString("message", if (ok) "Connected (${json.optString("service")})" else "HTTP $code")
            val district = json.optString("district", "")
            BridgeResponse(ok = ok, status = status, message = message, district = district)
        } finally {
            conn.disconnect()
        }
    }
}
