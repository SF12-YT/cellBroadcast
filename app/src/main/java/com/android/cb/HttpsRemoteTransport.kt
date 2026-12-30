package com.android.cb

import android.content.Context
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Private app configuration. The host app's future provisioning flow should write these
 * values into this app's private preferences; never put a bearer token in an APK or URL.
 */
internal data class TransportConfig(
    val baseUrl: String,
    val deviceId: String,
    val bearerToken: String
) {
    companion object {
        private const val PREFS = "cellbroadcast_transport"

        fun read(context: Context): TransportConfig? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val base = prefs.getString("base_url", null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val device = prefs.getString("device_id", null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val token = prefs.getString("bearer_token", null)?.takeIf { it.isNotBlank() }
                ?: return null
            validate(base, device, token)
            return TransportConfig(base.trimEnd('/'), device, token)
        }

        internal fun validate(baseUrl: String, deviceId: String, token: String) {
            val uri = try { URI(baseUrl) } catch (_: Exception) {
                throw IllegalArgumentException("Invalid transport endpoint URI")
            }
            require(uri.scheme.equals("https", ignoreCase = true)) { "Transport endpoint must use HTTPS" }
            require(!uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) {
                "Transport endpoint must be a plain HTTPS origin/path"
            }
            require(deviceId.matches(Regex("[A-Za-z0-9._-]{1,128}"))) { "Invalid device ID" }
            require(token.length in 16..4096) { "Invalid bearer token length" }
        }
    }
}

internal data class RemoteCommand(val requestId: String)
internal data class CommandBatch(val commands: List<RemoteCommand>, val nextCursor: String?)

internal class HttpsRemoteTransport(private val config: TransportConfig) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private const val MAX_REPORT_BYTES = 128 * 1024
    }

    /** Upload one queued report. The caller deletes it only after this exact ACK is verified. */
    @Throws(IOException::class)
    fun uploadReport(payload: String): JSONObject {
        require(payload.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES) { "Report exceeds transport limit" }
        val report = JSONObject(payload)
        val body = JSONObject().apply {
            put("deviceId", config.deviceId)
            put("report", report)
        }.toString()
        return request("POST", "/v1/reports", body)
    }

    /** Fetch pending host commands after an opaque server-issued cursor. */
    @Throws(IOException::class)
    fun fetchCommands(cursor: String?): CommandBatch {
        val query = cursor?.let { "?cursor=" + java.net.URLEncoder.encode(it, Charsets.UTF_8.name()) } ?: ""
        val response = request("GET", "/v1/devices/${config.deviceId}/commands$query", null)
        val array = response.optJSONArray("commands") ?: JSONArray()
        if (array.length() > 50) throw IOException("Command batch exceeds limit")
        val commands = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index) ?: throw IOException("Malformed command at index $index")
            val requestId = item.optString("requestId", "")
            if (requestId.isBlank() || requestId.length > 128 ||
                !requestId.matches(Regex("[A-Za-z0-9._:-]+"))
            ) throw IOException("Invalid command request ID")
            RemoteCommand(requestId)
        }
        val nextCursor = response.optString("nextCursor").takeIf { it.isNotBlank() && it != "null" }
        if (nextCursor != null && nextCursor.length > 2048) throw IOException("Cursor exceeds limit")
        return CommandBatch(commands, nextCursor)
    }

    private fun request(method: String, path: String, body: String?): JSONObject {
        val connection = (URL(config.baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                BufferedOutputStream(connection.outputStream).use {
                    it.write(body.toByteArray(Charsets.UTF_8))
                    it.flush()
                }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Transport HTTP status $status")
            val input = BufferedInputStream(connection.inputStream)
            val bytes = ByteArrayOutputStream()
            input.use { stream ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_BYTES) throw IOException("Transport response exceeds limit")
                    bytes.write(buffer, 0, count)
                }
            }
            val raw = bytes.toString(Charsets.UTF_8.name())
            return if (raw.isBlank()) JSONObject() else JSONObject(raw)
        } finally {
            connection.disconnect()
        }
    }
}
