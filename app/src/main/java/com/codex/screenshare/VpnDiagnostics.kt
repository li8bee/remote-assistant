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
    private class Row(val label: String, var tcp: String = "ожидание", var tunnel: String = "ожидание",
                      var delay: String = "")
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
        rows.clear()
        selected = ""
        summary = "Совместимых профилей: ${if (list.truncated) "более " else ""}${list.nodes.size}. " +
            "Пропущено: ${list.skipped}, повторов: ${list.duplicates}."
        if (list.truncated) summary += " Показаны первые ${list.nodes.size}."
        summary += " Сравниваем отклик через VPN у ${VpnReachability.SHORTLIST} самых быстрых по TCP профилей."
        log(summary)
        list.nodes.forEachIndexed { index, profile ->
            rows.add(Row(profile.label))
            log("№${index + 1} ${profile.label}")
        }
        render()
    }

    @Synchronized fun tcp(index: Int, result: String) {
        if (finished) return
        rows[index].tcp = result
        log("№${index + 1} TCP — $result")
    }

    @Synchronized fun shortlist(indices: List<Int>) {
        rows.forEachIndexed { index, row ->
            if (index !in indices) row.tunnel = "не прошёл отбор по TCP"
        }
        log("По времени TCP — " + indices.joinToString { "№${it + 1}" })
        render()
    }

    @Synchronized fun delay(index: Int, result: String) {
        rows[index].delay = result
        log("№${index + 1} отклик через VPN — $result")
    }

    @Synchronized fun order(indices: List<Int>, measured: Boolean) {
        val basis = if (measured) "по отклику через VPN" else "по TCP, нет замеров через VPN"
        log("Порядок подключения ($basis) — " + indices.joinToString { "№${it + 1}" })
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
                append("\n\n№${i + 1}  ${row.label}\nTCP — ${row.tcp}")
                if (row.delay.isNotEmpty()) append("\nОтклик через VPN — ${row.delay}")
                append("\nVPN — ${row.tunnel}")
            }
        }
    }
}
