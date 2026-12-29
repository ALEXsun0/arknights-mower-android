package com.aliothmoon.maameow.mower

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A callback can arrive before AsstAsyncConnect returns its ID. Keep the two sides independent. */
internal class MaaConnection {
    companion object {
        const val ASYNC_CALL_INFO = 4
        const val POLL_MS = 1500L
        const val TIMEOUT_MS = 9500L
    }

    private val done = CountDownLatch(1)
    private val early = mutableMapOf<Int, Boolean>()
    @Volatile private var success = false
    @Volatile private var id = 0

    fun submit(start: () -> Int): Int {
        val request = start()
        check(request > 0) { "MAA 拒绝连接 Android 控制器" }
        synchronized(this) {
            id = request
            early[request]?.let { complete(it) }
            early.clear()
        }
        return request
    }

    @Synchronized fun accept(detail: String) {
        if (finished()) return
        val payload = runCatching { JSONObject(detail) }.getOrNull() ?: return
        if (payload.optString("what") != "Connect") return
        val eventId = payload.optInt("async_call_id")
        if (eventId <= 0) return
        val ok = payload.optJSONObject("details")?.opt("ret") == true
        if (id == 0) early.putIfAbsent(eventId, ok)
        else if (id == eventId) complete(ok)
    }

    private fun complete(ok: Boolean) {
        success = ok
        done.countDown()
    }

    fun finished() = done.count == 0L

    fun await(request: Int, timeoutMs: Long): Boolean {
        check(request == id && id > 0) { "MAA 连接请求已改变" }
        if (!done.await(timeoutMs.coerceIn(0, POLL_MS), TimeUnit.MILLISECONDS)) return false
        check(success) { "MAA Android 控制器连接失败" }
        return true
    }
}

internal fun awaitMaaConnection(
    active: () -> Boolean,
    clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    await: (Long, Boolean) -> Boolean,
) {
    val deadline = clock() + MaaConnection.TIMEOUT_MS
    while (true) {
        check(active()) { "后台服务已切换或正在停止，已取消 MAA 连接" }
        val remaining = deadline - clock()
        check(remaining > 0) { "MAA Android 控制器连接超时，请停止并重新启动后台服务" }
        val connected = await(minOf(remaining, MaaConnection.POLL_MS), remaining <= MaaConnection.POLL_MS)
        check(active()) { "后台服务已切换或正在停止，已取消 MAA 连接" }
        if (connected && clock() <= deadline) return
    }
}
