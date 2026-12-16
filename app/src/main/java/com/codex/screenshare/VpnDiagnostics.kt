package com.codex.screenshare

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class VpnDiagnostics(private val write: (String) -> Unit) {
    companion object {
        private val display = MutableStateFlow("После запуска здесь появятся профили и результаты проверок.")
        val report = display.asStateFlow()

        fun failure(error: Throwable): String = when (error) {
            is SocketTimeoutException -> "истекло время ожидания"
            is UnknownHostException -> "ошибка DNS"
            is ConnectException -> "не удалось подключиться"
            is SSLException -> "ошибка TLS"
            is VpnProblem -> error.description
            else -> error.javaClass.simpleName
        }
    }

    private val rows = mutableListOf<Row>()
    private class Row(val label: String, var tcp: String, var tunnel: String)
    private var summary = ""
    private var status = ""
    private var selected = ""
    private var finished = false

    @Synchronized fun status(message: String) {
        status = message
        log(message)
        render()
    }

    @Synchronized fun catalog(list: VpnProfiles.Catalog) {
        val count = list.candidates.size
        summary = "Совместимых профилей: ${if (list.truncated) "более " else ""}${list.nodes.size}. " +
            "Пропущено: ${list.skipped}, повторов: ${list.duplicates}."
        if (list.truncated) summary += " Показаны первые ${list.nodes.size}."
        if (count > 0) summary += " VPN проверяется по порядку до первого успеха. Лимит попыток — $count."
        log(summary)
        list.nodes.forEachIndexed { index, profile ->
            val initial = if (index < count) "ожидание" else "вне первых ${VpnProfiles.MAX_ATTEMPTS}"
            rows.add(Row(profile.label, "ожидание", initial))
            log("№${index + 1} ${profile.label} · VPN — $initial")
        }
        render()
    }

    @Synchronized fun tcp(index: Int, result: String) {
        if (finished) return
        rows[index].tcp = result
        log("№${index + 1} TCP — $result")
        render()
    }

    @Synchronized fun tunnel(index: Int, result: String, success: Boolean = false) {
        rows[index].tunnel = result
        log("№${index + 1} VPN — $result")
        if (success) {
            selected = "Выбран №${index + 1} · ${rows[index].label}"
            log(selected)
            rows.filter { it.tunnel == "ожидание" }.forEach { it.tunnel = "пропущен после выбора" }
        }
        render()
    }

    @Synchronized fun finish() {
        finished = true
        rows.forEach {
            if (it.tcp == "ожидание") it.tcp = "нет результата"
            if (it.tunnel == "ожидание" || it.tunnel == "проверка…") it.tunnel = "проверка не завершена"
        }
        status = if (selected.isEmpty()) "VPN остановлен · $status" else "VPN остановлен"
        log("Проверки завершены, VPN остановлен")
        render()
    }

    private fun log(message: String) = write("[VPN] $message")

    private fun render() {
        if (!BuildConfig.DEBUG) return
        display.value = buildString {
            append(status)
            if (selected.isNotEmpty()) append("\n").append(selected)
            if (summary.isNotEmpty()) append("\n").append(summary)
            rows.forEachIndexed { i, row ->
                append("\n\n№${i + 1}  ${row.label}\nTCP — ${row.tcp}\nVPN — ${row.tunnel}")
            }
        }
    }
}
