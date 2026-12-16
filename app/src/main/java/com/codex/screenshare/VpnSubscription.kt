package com.codex.screenshare

import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal class VpnProblem(val description: String, val status: ShareStatus? = null) : Exception()

internal object VpnSubscription {
    private const val LIMIT = 2 * 1024 * 1024

    // Derive a stable, provider-specific ID. Never send the Android ID itself.
    private fun deviceKey(context: Context, host: String): String {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        if (androidId.isNullOrBlank()) throw VpnProblem("Android не предоставил идентификатор")
        val data = "${context.packageName}:$host:$androidId".toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(data).take(16)
            .joinToString("") { "%02x".format(it) }
    }

    fun cached(context: Context): VpnProfiles.Catalog? = try {
        VpnCache.forApp(context).read()
    } catch (error: Exception) {
        DebugLog.e(context, "[VPN] Сохранённая подписка недоступна или изменилась", error)
        null
    }

    internal fun validate(content: String): VpnProfiles.Catalog {
        val catalog = VpnProfiles.read(content)
        if (catalog.nodes.isEmpty()) {
            throw VpnProblem("В подписке нет поддерживаемых узлов VLESS или Trojan с TLS/Reality",
                if (content.isBlank()) ShareStatus.NO_SUBSCRIPTION else ShareStatus.SUBSCRIPTION_UNAVAILABLE)
        }
        return catalog
    }

    suspend fun download(context: Context, diagnostics: VpnDiagnostics): VpnProfiles.Catalog {
        val url = URL(BuildConfig.VPN_SUBSCRIPTION)
        require(url.protocol == "https" && url.userInfo == null)
        val http = url.openConnection() as HttpsURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.connectTimeout = 8000
            http.readTimeout = 10000
            http.setRequestProperty("User-Agent", "ScreenShare/" + BuildConfig.VERSION_NAME + " (Android)")
            http.setRequestProperty("x-hwid", deviceKey(context, url.host))
            http.setRequestProperty("x-device-os", "Android")
            val status = http.responseCode
            currentCoroutineContext().ensureActive()
            diagnostics.status("Подписка · HTTP $status")
            if (http.getHeaderField("x-hwid-limit-exceeded").toBoolean())
                throw VpnProblem("Провайдер сообщил о превышении лимита устройств", ShareStatus.VPN_LIMIT)
            if (http.getHeaderField("x-hwid-not-supported").toBoolean())
                throw VpnProblem("Провайдер не принял идентификатор устройства")
            if (status != 200) throw VpnProblem("VPN-подписка недоступна (HTTP $status)",
                if (status == 404 || status == 410) ShareStatus.NO_SUBSCRIPTION else ShareStatus.SUBSCRIPTION_UNAVAILABLE)
            val content = http.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val result = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = reader.read(buf)
                    if (count < 0) break
                    if (result.length + count > LIMIT) throw VpnProblem("Превышен размер VPN-подписки")
                    result.append(buf, 0, count)
                }
                result.toString()
            }
            val catalog = validate(content)
            currentCoroutineContext().ensureActive()
            try {
                VpnCache.forApp(context).save(content)
                diagnostics.status("Подписка сохранена на устройстве")
            } catch (error: Exception) {
                DebugLog.e(context, "[VPN] Сохранение подписки", error)
                diagnostics.status("Не удалось сохранить подписку. Используем загруженные профили")
            }
            return catalog
        } finally {
            http.disconnect()
        }
    }
}
