package com.aliothmoon.maameow.mower

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import com.aliothmoon.maameow.domain.service.GameFpsAdvisor
import com.aliothmoon.maameow.manager.RemoteServiceManager
import org.json.JSONObject

internal fun screenStateLabel(state: Int, interactive: Boolean): String = when (state) {
    Display.STATE_ON, Display.STATE_ON_SUSPEND, Display.STATE_VR -> "on"
    Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "doze"
    Display.STATE_OFF -> "off"
    else -> if (interactive) "on" else "off"
}

/** Observes Mower's own working/sleeping state; it never creates a second task queue. */
class MowerRuntimeMonitor(
    private val context: Context,
    private val readStatus: () -> JSONObject = { JSONObject(NativeRuntimeClient.call("/status")) },
    private val sleepPhone: (MowerBridge) -> Int = { it.sleepPhone() },
    private val hideBeforeSleep: () -> Boolean = MowerScreenSaver::hideBeforeSleep,
    private val manualScreenOff: () -> Boolean = { MowerScreenSaver.manuallyOff },
) {
    private val settings = AndroidSystemSettings(context)
    private val cycles = TaskCyclePolicy()
    private val advisor = GameFpsAdvisor(windowSize = 3, maxIdleStreak = 1) // Samples every five seconds.
    private var missingSamples = 0
    private var nextWake = ""
    private var lastNotification = ""
    private var lastDisplayObservation = ""
    @Volatile var gameFps = -1f; private set
    private fun externalAlert(event: String) {
        if (settings.enabled("external_device_alerts")) runCatching { NativeRuntimeClient.call("/android/runtime-event", event) }
            .onFailure { AndroidSystemSettings.lastAction = "设备提醒发送失败，详情请查看运行日志" }
    }
    fun beginRun() = cycles.beginRun(context.getSystemService(PowerManager::class.java).isInteractive)
    fun endRun() = cycles.endRun()
    fun beforeTaskAction() = cycles.beforeTaskAction(context.getSystemService(PowerManager::class.java).isInteractive)
    fun tick() {
        if (MowerService.url == null) return
        val state = readStatus()
        val name = state.optString("status", "stopped")
        val manual = MowerService.manual || MowerService.unlocking
        val screenOn = context.getSystemService(PowerManager::class.java).isInteractive
        val cycle = cycles.update(name, screenOn, manual, settings.enabled("preserve_screen_on"))
        if (cycle.started) { advisor.reset(); MowerScreenSaver.resetCycle(); missingSamples = 0 }
        val engine = MowerService.engine ?: return
        val game = runCatching { engine.gameState() }.getOrNull()
        if (name == "working" && !manual && screenOn && VendorSettings.xiaomi &&
            settings.enabled("xiaomi_keep_bright") && game?.optBoolean("on_display") == true) {
            runCatching { engine.refreshMainDisplay() }
                .onFailure { android.util.Log.w("Mower", "主屏防变暗失败", it) }
        }
        if (game != null) {
            val primary = context.getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_UNKNOWN
            val observation = "screen_on=$screenOn primary=${screenStateLabel(primary, screenOn)}" +
                " display=${game.optInt("display_id", -1)} state=${game.optInt("display_state", 0)}" +
                " valid=${game.optBoolean("display_valid")} alive=${game.optBoolean("alive")}" +
                " on_display=${game.optBoolean("on_display")} maa=${game.optString("maa_version")}" +
                " running=${game.optBoolean("maa_running")} worker=${game.optBoolean("maa_worker")}" +
                " worker_lost=${game.optBoolean("worker_lost")} worker_failures=${game.optInt("worker_failures")}" +
                " worker_error=${game.optString("worker_error")}"
            if (observation != lastDisplayObservation || game.optBoolean("maa_running")) {
                lastDisplayObservation = observation
                val message = "后台显示状态 $observation frame_count=${game.optLong("frame_count", -1)}" +
                    " ${game.optString("capture")} ${game.optString("touch")}"
                android.util.Log.i("Mower", message)
                runCatching { java.io.File(context.filesDir, "python.log").appendText("\n${java.time.Instant.now()} $message\n") }
            }
        }
        if (game?.optBoolean("worker_lost") == true) {
            runCatching { engine.recoverWorkerIfLost() }.onFailure {
                AndroidSystemSettings.lastAction = it.message ?: "MAA 独立进程重载失败"
                android.util.Log.w("Mower", "MAA 独立进程重载失败", it)
            }
        }
        gameFps = game?.optDouble("fps", -1.0)?.toFloat() ?: -1f
        if (name == "working" && !manual) {
            val expected = game?.optBoolean("expected_running") == true
            val missing = expected && !game.optBoolean("alive")
            missingSamples = if (missing) missingSamples + 1 else 0
            val disconnected = RemoteServiceManager.getInstanceOrNull() == null
            if (missingSamples >= 2 && !disconnected) {
                // A solver may intentionally close the game after our first sample.
                val latest = engine.gameState()
                if (!latest.optBoolean("expected_running") || latest.optBoolean("alive")) missingSamples = 0
            }
            val exitReason = if (missingSamples >= 2 && !disconnected) engine.recordGameExit() else ""
            if (missingSamples >= 2 && !disconnected && settings.enabled("keep_game_alive")) {
                runCatching { engine.recoverTaskGame() }.onSuccess { recovered ->
                    if (recovered) missingSamples = 0
                }.onFailure {
                    AndroidSystemSettings.lastAction = it.message ?: "后台游戏自动恢复失败"
                }
            }
            if (settings.enabled("disconnect_stop") && (missingSamples >= 2 || disconnected)) {
                if (JSONObject(NativeRuntimeClient.call("/status")).optString("status") != "working") {
                    missingSamples = 0
                    return
                }
                NativeRuntimeClient.stopTasks()
                runCatching { RemoteServiceManager.getInstanceOrNull()?.maaRpc("{\"method\":\"maa_stop\"}") }
                MowerScreenSaver.hide()
                val message = if (disconnected) "Shizuku 连接中断，已停止任务，请恢复连接后手动启动。" else
                    exitReason.ifEmpty { "游戏进程退出且未能恢复" } + "，已停止任务，请检查游戏后手动启动。"
                AndroidSystemSettings.lastAction = message
                MowerNotifications.event(context, message, true)
                externalAlert(if (disconnected) "backend_exit" else "game_exit")
                missingSamples = 0
                return
            }
            if (settings.enabled("low_fps_alert")) advisor.onSample(gameFps)?.let {
                val message = "后台游戏持续低帧率：中位数 ${it.medianFps} FPS（每 5 秒采样，本轮提醒）"
                android.util.Log.w("Mower", message)
                runCatching {
                    java.io.File(context.filesDir, "python.log").appendText("\n${java.time.Instant.now()} $message\n")
                }
                externalAlert("low_fps")
                MowerNotifications.event(context, "后台游戏持续低帧率（约 ${it.medianFps.toInt()} FPS），请检查省电设置或设备温度。", false)
            }
            if (settings.enabled("screen_saver") && !MowerVisibility.visible && !MowerService.previewing) {
                runCatching { MowerScreenSaver.show(context, settings.enabled("hardware_screen_off")) }
                    .onFailure { AndroidSystemSettings.lastAction = it.message ?: "屏保未启动" }
            } else MowerScreenSaver.hide(automatic = true)
        } else if (cycle.completed && settings.enabled("sleep_when_idle") && cycle.maySleep && !manualScreenOff()) {
            if (hideBeforeSleep()) {
                val code = sleepPhone(engine)
                AndroidSystemSettings.lastAction = if (code == 0) "本轮任务完成，手机已锁屏休眠" else UnlockSettings.resultText(code)
            } else AndroidSystemSettings.lastAction = "屏保尚未关闭，已跳过锁屏"
        } else MowerScreenSaver.hide(automatic = true)
        val next = state.optString("next_task_time", "")
        if (name == "sleeping" && next.isNotEmpty() && next != nextWake) {
            MowerWakeReceiver.schedule(context, state.optLong("remaining_seconds", 0)); nextWake = next
        } else if ((name != "sleeping" || next.isEmpty()) && nextWake.isNotEmpty()) { MowerWakeReceiver.cancel(context); nextWake = "" }
        val text = when (name) { "working" -> "Mower 正在工作"; "sleeping" -> "等待下次任务 ${next.takeLast(8)}"; else -> "Mower 已就绪，调度未启动" } +
            if (gameFps >= 0) " · ${gameFps.toInt()} FPS" else ""
        if (text != lastNotification) { MowerNotifications.update(context, text); lastNotification = text }
    }
}
