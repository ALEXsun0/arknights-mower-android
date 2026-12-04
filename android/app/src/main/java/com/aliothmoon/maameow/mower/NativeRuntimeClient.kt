package com.aliothmoon.maameow.mower

import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** The native shell uses the same authenticated API as its WebView. */
object NativeRuntimeClient {
    fun call(path: String, event: String? = null): String = request(path, event?.let {
        require(path == "/android/runtime-event" && it in setOf("game_exit", "backend_exit", "low_fps"))
        JSONObject().put("event", it)
    })

    data class IdleAction(val value: String, val generation: String?)

    fun idleAction(): IdleAction {
        // Read the generation first so a concurrent restore can only make this edit stale.
        val profiles = openConnection("/config-profiles", 20000)
        val generation = try {
            profiles.setRequestProperty("Accept", "application/json")
            when (profiles.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> null // Older cores have no profiles API.
                HttpURLConnection.HTTP_OK -> profiles.inputStream.bufferedReader().use {
                    (JSONObject(it.readText()).get("generation") as? String)
                        ?.takeIf(String::isNotBlank) ?: error("无法读取当前配置版本")
                }
                else -> error("无法读取当前配置版本")
            }
        } finally {
            profiles.disconnect()
        }
        val config = JSONObject(request("/conf"))
        val value = when {
            config.optBoolean("return_home_when_idle") -> "home"
            config.optBoolean("exit_game_when_idle") -> "exit"
            else -> "idle"
        }
        return IdleAction(value, generation)
    }
    fun saveIdleAction(action: String, generation: String?) {
        require(action in setOf("idle", "home", "exit"))
        val payload = JSONObject()
            .put("return_home_when_idle", action == "home")
            .put("exit_game_when_idle", action == "exit")
            .put("close_simulator_when_idle", false)
        request("/conf", payload, generation = generation)
    }
    fun saveScreenshotHours(hours: Double) {
        require(hours.isFinite() && hours >= 0)
        request("/conf", JSONObject().put("screenshot", hours))
    }
    fun saveTheme(theme: String) {
        require(theme in setOf("light", "dark"))
        request("/conf", JSONObject().put("theme", theme))
    }
    fun apkUpdate(action: String? = null, checkId: String? = null): JSONObject {
        require(action == null || action in setOf("check", "download"))
        val payload = action?.let { JSONObject().put("action", it).apply {
            if (checkId != null) put("check_id", checkId)
        } }
        return JSONObject(request("/android/apk-update", payload, if (action == "check") 180000 else 20000))
    }
    private fun openConnection(path: String, timeout: Int): HttpURLConnection {
        require(path in setOf("/status", "/stop", "/log", "/android/runtime-event", "/conf", "/config-profiles", "/android/apk-update"))
        val uri = Uri.parse(MowerService.url ?: error("请先启动 Mower 服务"))
        val connection = URL("http://127.0.0.1:${uri.port}$path").openConnection() as HttpURLConnection
        connection.setRequestProperty("token", uri.getQueryParameter("token"))
        connection.connectTimeout = 1000; connection.readTimeout = timeout
        return connection
    }

    private fun request(path: String, payload: JSONObject? = null, timeout: Int = 20000,
                        generation: String? = null): String {
        val connection = openConnection(path, timeout)
        try {
            if (generation != null) connection.setRequestProperty("X-Mower-Config-Generation", generation)
            if (payload != null) {
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                if (path == "/android/apk-update") connection.setRequestProperty("X-Mower-Update", "1")
                connection.outputStream.use { it.write(payload.toString().toByteArray()) }
            }
            check(connection.responseCode == 200) {
                if (generation != null && connection.responseCode == HttpURLConnection.HTTP_CONFLICT) {
                    val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    val error = detail?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (error?.optString("code") == "configuration_changed") {
                        "当前配置已切换，请重新选择任务结束后的操作"
                    } else {
                        error?.optString("message")?.takeIf(String::isNotBlank) ?: "Mower 暂时未响应"
                    }
                } else if (path == "/android/apk-update") "APK 更新请求失败，请检查 Mower 网络代理设置后重新检查"
                else "Mower 暂时未响应"
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally { connection.disconnect() }
    }
    fun stopTasks() { check(call("/stop").trim() == "true") { "任务尚未停止，请稍后重试" } }
}
