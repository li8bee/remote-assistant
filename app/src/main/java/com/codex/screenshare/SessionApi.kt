package com.codex.screenshare

import android.net.Network
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal object SessionApi {
    const val SERVER_IP = BuildConfig.SERVER_IP
    private const val HOST = "$SERVER_IP:${BuildConfig.SERVER_PORT}"
    const val HEALTH_URL = "https://$HOST/api/health"
    const val SIGNAL_URL = "wss://$HOST"
    class Session(val id: UUID, val control: String, val token: String, val url: String,
        val controllerIdentity: String?, val feedback: Boolean)
    class Failure(val status: Int) : IOException()

    private fun connection(network: Network?, method: String, suffix: String, timeout: Int): HttpsURLConnection {
        val url = URL("https://$HOST/api/sessions$suffix")
        return ((network?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection).apply {
            requestMethod = method
            connectTimeout = timeout
            readTimeout = timeout
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("X-Screen-Request", "1")
        }
    }

    fun create(network: Network?, controlRequested: Boolean): Session {
        val body = JSONObject()
            .put("name", "Android " + UUID.randomUUID().toString().take(6))
            .put("accessCode", BuildConfig.ACCESS_CODE)
            .apply { if (controlRequested) put("mode", "control").put("controlFeedback", 1) }
            .toString().toByteArray()
        val http = connection(network, "POST", "", 10000)
        try {
            http.doOutput = true
            http.setFixedLengthStreamingMode(body.size)
            http.setRequestProperty("Content-Type", "application/json")
            http.outputStream.use { it.write(body) }
            val status = http.responseCode
            if (status != 201) throw Failure(status)
            val json = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
            return Session(UUID.fromString(json.getString("id")), json.getString("controlToken"),
                json.getString("token"), json.getString("url"),
                if (controlRequested) (json.opt("controllerIdentity") as? String)
                    ?.takeIf { it.isNotBlank() && it.length <= 128 } else null,
                controlRequested && json.opt("controlFeedback") == 1)
        } finally {
            http.disconnect()
        }
    }

    fun delete(network: Network?, session: Session): Int {
        val http = connection(network, "DELETE", "/${session.id}", 3500)
        try {
            http.setRequestProperty("Authorization", "Bearer ${session.control}")
            return http.responseCode
        } finally {
            http.disconnect()
        }
    }
}
