package com.codex.screenshare

import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal object SessionApi {
    private const val HOST = "192.0.2.10:5173"
    const val SIGNAL_URL = "wss://$HOST"
    class Session(val id: UUID, val control: String, val token: String, val url: String)
    class Failure(val status: Int) : IOException()

    private fun connection(method: String, suffix: String, timeout: Int) =
        (URL("https://$HOST/api/sessions$suffix").openConnection() as HttpsURLConnection).apply {
            requestMethod = method
            connectTimeout = timeout
            readTimeout = timeout
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("X-Screen-Request", "1")
        }

    fun create(): Session {
        val body = JSONObject()
            .put("name", "Android " + UUID.randomUUID().toString().take(6))
            .put("accessCode", BuildConfig.ACCESS_CODE)
            .toString().toByteArray()
        val http = connection("POST", "", 10000)
        try {
            http.doOutput = true
            http.setFixedLengthStreamingMode(body.size)
            http.setRequestProperty("Content-Type", "application/json")
            http.outputStream.use { it.write(body) }
            val status = http.responseCode
            if (status != 201) throw Failure(status)
            val json = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
            return Session(UUID.fromString(json.getString("id")), json.getString("controlToken"),
                json.getString("token"), json.getString("url"))
        } finally {
            http.disconnect()
        }
    }

    fun delete(session: Session): Int {
        val http = connection("DELETE", "/${session.id}", 3500)
        try {
            http.setRequestProperty("Authorization", "Bearer ${session.control}")
            return http.responseCode
        } finally {
            http.disconnect()
        }
    }
}
