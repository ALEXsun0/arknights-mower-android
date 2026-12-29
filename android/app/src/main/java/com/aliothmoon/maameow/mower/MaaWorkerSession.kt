package com.aliothmoon.maameow.mower

import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject

/** A new worker may reconnect the display, but may not inherit a task queue or its callbacks. */
internal class MaaWorkerSession(
    private val launch: (Int) -> MaaWorker,
    private val cancelTouch: (Int) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val budget: (String) -> Long = {
        when (it) {
            "maa_prepare", "maa_navigation" -> 60_000L
            "maa_stop", "maa_connect_result" -> 4_000L
            else -> 10_000L
        }
    },
) {
    private val executor = Executors.newSingleThreadExecutor { job ->
        Thread(job, "maa-controller").apply { isDaemon = true }
    }
    private var current: MaaWorker? = null
    private var connected = false
    private var connectingUntil: Long? = null
    private var target = -1
    private var resetRequired = true
    private var stopDue: Long? = null
    private var pendingClose = false
    private var failures = 0
    private var lastFailure = ""

    @Synchronized fun close() {
        val old = current ?: return
        pendingClose = true
        connected = false
        connectingUntil = null
        try {
            old.close()
            current = null
            pendingClose = false
        } finally {
            resetRequired = true
            stopDue = null
            if (target > 0) runCatching { cancelTouch(target) }
        }
    }

    private fun discard(reason: String): Nothing {
        failures++
        lastFailure = reason
        close()
        error("$reason，原任务已中断，不会自动重放")
    }

    private fun request(worker: MaaWorker, method: String, request: JSONObject): Any {
        val task = executor.submit<JSONObject> { worker.exchange(request) }
        val response = try {
            task.get(budget(method), TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            task.cancel(true)
            try {
                discard(if (error is TimeoutException) "MAA 独立进程调用超时" else "MAA 独立进程连接中断")
            } finally {
                if (error is InterruptedException) Thread.currentThread().interrupt()
            }
        }
        check(response.getBoolean("ok")) { response.optString("error", "MAA 调用失败") }
        return response.get("result")
    }

    @Synchronized fun call(json: JSONObject, display: Int, hash: String): Any {
        val method = json.getString("method")
        if (pendingClose) close()
        // A cancelled caller may never send the final result poll. Retire that attempt too.
        if (connectingUntil?.let { clock() >= it } == true) {
            failures++
            lastFailure = "MAA 独立进程连接未确认"
            close()
        }
        if (current?.alive == false) {
            failures++
            lastFailure = "MAA 独立进程已退出"
            close()
        }
        if (method == "maa_status" && current == null) {
            return JSONObject().put("version", "unloaded").put("running", false)
                .put("component_hash", hash).put("worker_lost", true)
                .put("worker_failures", failures).put("worker_error", lastFailure)
        }
        if (method == "maa_stop" && current == null) return true
        if (method == "maa_prepare") {
            check(display > 0)
            if (display != target) close()
            if (current == null) {
                target = display
                current = launch(display)
            }
        }
        val worker = checkNotNull(current) { "MAA 独立进程已中断，请重新连接" }
        check(connected || method in setOf("maa_prepare", "maa_status", "maa_connect_result", "maa_stop")) {
            "MAA 连接尚未确认"
        }
        if (resetRequired && method !in setOf("maa_status", "maa_prepare", "maa_connect_result",
                "maa_stop", "maa_reset", "maa_confirmed", "maa_navigation", "maa_connected")) {
            error("MAA 进程已切换，原任务已中断，请重新创建任务")
        }
        val result = try {
            request(worker, method, json)
        } catch (error: Exception) {
            if (current != null && (method == "maa_connect_result" || (method == "maa_prepare" && !connected))) {
                discard("MAA 独立进程未能连接控制器")
            }
            throw error
        }
        when (method) {
            "maa_prepare" -> {
                connected = false
                connectingUntil = clock() + MaaConnection.TIMEOUT_MS
            }
            "maa_connect_result" -> {
                connected = result == true
                if (connected) connectingUntil = null
                if (!connected && json.getJSONObject("params").optBoolean("last_wait")) {
                    discard("MAA 独立进程连接超时")
                }
            }
            "maa_reset" -> { resetRequired = false; stopDue = null }
            "maa_stop" -> if (stopDue == null) stopDue = clock() + 10_000L
            "maa_running" -> checkStopped(result == true)
            "maa_status" -> {
                val status = result as JSONObject
                checkStopped(status.getBoolean("running"))
                status.put("worker_lost", !connected && connectingUntil == null).put("worker_failures", failures).put("worker_error", lastFailure)
            }
        }
        return result
    }

    private fun checkStopped(running: Boolean) {
        if (!running) stopDue = null
        else if (stopDue?.let { clock() >= it } == true) discard("MAA 停止超时")
    }
}
