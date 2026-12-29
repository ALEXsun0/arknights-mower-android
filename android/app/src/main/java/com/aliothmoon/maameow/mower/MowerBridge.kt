package com.aliothmoon.maameow.mower

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Base64
import android.view.Display
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.manager.RemoteServiceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Private, authenticated, single-writer bridge to the embedded engine. */
class MowerBridge(private val context: Context, private val token: String,
                  private val updateRestart: (() -> Unit)? = null,
                  private val currentService: () -> RemoteService? = { RemoteServiceManager.getInstanceOrNull() },
                  private val connectService: () -> RemoteService = { runBlocking { RemoteServiceManager.getInstance() } },
                  private val retireService: (RemoteService) -> Unit = { runBlocking { RemoteServiceManager.retireForCoreUpdate(it) } },
) : AutoCloseable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = listener.localPort
    @Volatile private var closed = false
    private val takingControl = AtomicBoolean()
    private val settings = AndroidSystemSettings(context)
    private val audioRecovery = GameAudioRecovery(context)
    private var prepared = false
    private var lastAliveMs = 0L
    private var expectedGameRunning = false
        set(value) {
            if (!value) lastAliveMs = 0
            else if (!field) lastAliveMs = System.currentTimeMillis()
            field = value
        }
    private val gameRecovery = GameRecoveryPolicy()
    private val workerRecovery = GameRecoveryPolicy()
    private var nextGameProbe = 0L
    private var recoveredBinder: android.os.IBinder? = null
    private var systemError: String? = null

    private fun system(s: RemoteService, action: String, p: JSONObject = JSONObject()): Any {
        val response = JSONObject(s.systemRpc(p.put("action", action).toString()))
        check(response.getBoolean("ok")) { response.optString("error") }
        return response.get("result")
    }

    private fun restoreAudio(s: RemoteService) = audioRecovery.restore(s)

    private fun applyAudio(s: RemoteService) {
        if (!settings.enabled("mute_game") || ((MowerService.manual || MowerService.previewing) && settings.enabled("preview_sound"))) {
            restoreAudio(s); return
        }
        if (s.isAppAlive(packageName) != 1) { restoreAudio(s); return }
        audioRecovery.mute(s, packageName)
    }

    private fun wake(s: RemoteService, dismiss: Boolean): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        fun unlock() {
            val result = UnlockSettings(context).unlock(s)
            AndroidSystemSettings.lastAction = UnlockSettings.resultText(result)
            check(result == com.aliothmoon.maameow.constant.WakeUnlockResult.OK) { AndroidSystemSettings.lastAction }
        }
        // Let the controller sample the panel before a separate wake can hide a cold start.
        val unlocking = dismiss && keyguard.isKeyguardLocked
        if (unlocking) unlock() else system(s, "wake",
            JSONObject().put("proximity_guard", settings.enabled("proximity_guard")))
        for (i in 0 until 20) { if (power.isInteractive) break; Thread.sleep(100) }
        check(power.isInteractive) { "系统未唤醒屏幕" }
        if (!unlocking && dismiss && keyguard.isKeyguardLocked) unlock()
        AndroidSystemSettings.lastAction = if (keyguard.isKeyguardLocked) {
            if (keyguard.isKeyguardSecure) "屏幕已唤醒；安全锁屏需要在手机上认证" else "屏幕已唤醒；滑动锁屏仍未解除"
        } else "屏幕已唤醒，当前无锁屏"
        return settings.deviceState()
    }

    @Synchronized fun maintainSystem() {
        if (closed) return
        val s = currentService()
        if (s == null) { if (prepared) systemError = "Shizuku 已断开，请恢复授权后点击重新连接"; return }
        try {
            if (recoveredBinder != s.asBinder()) { restoreAudio(s); recoveredBinder = s.asBinder() }
            if (prepared && s.asBinder() == serviceBinder) {
                if (settings.enabled("recover_game") && !MowerService.manual && s.isAppAlive(packageName) == 1 && !s.isAppOnVirtualDisplay(packageName)) {
                    check(s.mowerGame(packageName, true)) { "游戏返回后台显示器失败" }
                    AndroidSystemSettings.lastAction = "已将游戏移回后台显示器"
                }
                applyAudio(s)
            }
            systemError = null
        } catch (e: Exception) { systemError = e.message }
    }

    @Synchronized fun systemSettingsState(): JSONObject = settingsState()
    fun saveSystemSettings(request: JSONObject): JSONObject = dispatch("system_settings_save", request) as JSONObject
    fun performSystemAction(action: String): JSONObject = dispatch("system_action", JSONObject().put("action", action)) as JSONObject

    private fun settingsState(): JSONObject = settings.snapshot().put("device", settings.deviceState())
        .put("engine", status()).put("audio_restore_pending", audioRecovery.pending)
        .put("error", systemError ?: JSONObject.NULL)
        .put("audio_mode", runCatching {
            (system(remote(), "audio_get", JSONObject().put("package", packageName)) as JSONObject).getString("mode")
        }.getOrDefault("unknown"))

    private var packageName = "com.hypergryph.arknights"
    private var displayId = -1
    private var serviceBinder: android.os.IBinder? = null
    fun start() = thread(name = "mower-bridge") {
        while (!closed) {
            val socket = try { listener.accept() } catch (_: Exception) { break }
            socket.use {
                it.soTimeout = 10000
                var restart = false
                val response = try {
                    val input = DataInputStream(it.getInputStream())
                    val size = input.readInt()
                    require(size in 1..1048576) { "Request too large" }
                    val bytes = ByteArray(size).also(input::readFully)
                    val request = JSONObject(String(bytes, Charsets.UTF_8))
                    check(MessageDigest.isEqual(token.toByteArray(), request.optString("token").toByteArray())) { "Unauthorized" }
                    val method = request.getString("method")
                    val result = dispatch(method, request.optJSONObject("params") ?: JSONObject())
                    restart = method == "mower_restart" || method == "mower_restart_job"
                    JSONObject().put("ok", true).put("result", result)
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
                }
                runCatching {
                    val data = response.toString().toByteArray()
                    DataOutputStream(it.getOutputStream()).apply { writeInt(data.size); write(data); flush() }
                }
                // The request is accepted before shutdown can close this bridge.
                if (restart) updateRestart?.invoke()
            }
        }
    }

    internal suspend fun takeManualControl(stopTasks: () -> Unit = NativeRuntimeClient::stopTasks) {
        check(!MowerService.manual && takingControl.compareAndSet(false, true)) { "游戏正在手动接管" }
        try {
            withContext(Dispatchers.IO) {
                check(!MowerService.stopping && MowerService.engine === this@MowerBridge) { "后台服务已切换或正在停止" }
                // Python 停止过程中可能调用桥接服务，不能持有 dispatch 的锁。
                stopTasks()
                // 和最后一次启动检查及 Binder 调用串行，确保已经放行的启动先完成。
                check(dispatch("maa_stop", JSONObject()) == true) { "MAA 任务尚未停止，请稍后重试" }
            }
            check(!closed && !MowerService.stopping && MowerService.engine === this) { "后台服务已切换或正在停止" }
            MowerService.manual = true
        } finally {
            takingControl.set(false)
        }
    }

    fun openGame() {
        dispatch("prepare", JSONObject())
        dispatch("launch", JSONObject().put("task", false))
    }

    private fun remote(): RemoteService = currentService()
        ?: error("请在手机上启动并授权 Shizuku，然后重启 Mower 服务")

    private fun ensurePrepared(): RemoteService {
        val service = remote()
        check(prepared && service.asBinder() == serviceBinder) { "引擎连接已重建，请重新连接后台游戏" }
        return service
    }

    private fun componentHash() = java.io.File(context.filesDir, "mower-data/maa-component.sha256").readText().trim()

    private fun reloadCore(expected: String): JSONObject {
        val installed = componentHash()
        require(expected.matches(Regex("[a-f0-9]{64}")) && expected == installed) { "MAA 安装版本已改变，请重新检查更新" }
        val current = currentService()
        val state = current?.let { JSONObject(it.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result") }
        val activated = MaaCoreActivation.activate(expected, installed,
            state?.optString("component_hash", "") ?: "", prepared && current?.asBinder() == serviceBinder,
            state?.optBoolean("running") ?: false,
            closed || MowerService.stopping || MowerService.manual || MowerService.previewing || MowerService.unlocking) {
            val old = checkNotNull(current)
            val gameAlive = old.isAppAlive(packageName) == 1
            check(currentService()?.asBinder() == old.asBinder() && old.asBinder().isBinderAlive) {
                "后台服务已切换或断开，已取消 MAA 核心切换"
            }
            val wantedGame = expectedGameRunning
            prepared = false
            serviceBinder = null
            displayId = -1
            restoreAudio(old)
            retireService(old)
            check(!closed && !MowerService.stopping) { "服务正在停止，已取消 MAA 核心切换" }
            try {
                prepare(JSONObject().put("package", packageName))
                if (gameAlive) check(ensurePrepared().mowerGame(packageName, true)) { "MAA 已加载，但游戏未能重新连接后台显示器" }
                expectedGameRunning = wantedGame
                nextGameProbe = 0L
                applyAudio(ensurePrepared())
                status().getString("maa_component_hash")
            } catch (failure: Exception) {
                prepared = false
                throw failure
            }
        }
        return JSONObject().put("activated", activated).put("component_hash", installed)
    }

    private class DisplayStatus(result: JSONObject) {
        val id = result.getInt("display_id")
        val valid = id > 0 && result.getBoolean("display_valid")
        val state = result.optInt("display_state", Display.STATE_UNKNOWN)
        val wakeOk = valid && result.getBoolean("display_wake_ok")
        val readyForGame get() = wakeOk && state == Display.STATE_ON
    }

    private fun displayStatus(s: RemoteService) = DisplayStatus(system(s, "display_status") as JSONObject)

    private fun prepareGameDisplay(s: RemoteService, observed: DisplayStatus? = null) {
        if (settings.enabled("wake_on_launch")) {
            wake(s, settings.enabled("dismiss_keyguard"))
            prepareDisplay(s, displayStatus(s))
        } else {
            prepareDisplay(s, observed ?: displayStatus(s))
        }
    }

    private fun prepare(p: JSONObject): JSONObject {
        val useVdm = settings.enabled("use_vdm")
        require(!useVdm || android.os.Build.VERSION.SDK_INT >= 34) { "VDM 需要 Android 14 或更高版本" }
        val requested = p.optString("package", packageName)
        require(requested in setOf("com.hypergryph.arknights", "com.hypergryph.arknights.bilibili")) { "暂支持官服和 B 服" }
        val current = connectService()
        val hash = componentHash()
        val coreState = JSONObject(current.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result")
        if (requested != packageName || !prepared || current.asBinder() != serviceBinder) {
            check(!coreState.getBoolean("running")) { "MAA 正在运行，请先停止当前任务再重新连接" }
        }
        val loaded = coreState.optString("component_hash", "")
        if (loaded.isNotEmpty() && loaded != hash) {
            check(reloadCore(hash).getBoolean("activated")) { "MAA 核心等待空闲切换，请结束当前任务或手动操作后重新连接" }
            return prepare(p)
        }
        prepareDisplay(current, displayStatus(current), DisplaySetup(requested, coreState, hash, useVdm))
        return status()
    }

    private data class DisplaySetup(
        val game: String, val coreState: JSONObject, val hash: String, val useVdm: Boolean,
    )

    // Tasks reuse the active backend and MAA core even if an update is pending.
    private fun prepareDisplay(current: RemoteService, display: DisplayStatus, setup: DisplaySetup? = null) {
        val requested = setup?.game ?: packageName
        val sameService = prepared && current.asBinder() == serviceBinder
        check(setup != null || sameService) { "引擎连接已重建，请重新连接后台游戏" }
        fun usable(status: DisplayStatus): Boolean {
            if (!status.valid) return false
            if (status.readyForGame || (setup != null && status.wakeOk)) return true
            check(status.state != Display.STATE_UNKNOWN) { "无法确认后台显示器状态，请重新连接" }
            check(context.getSystemService(PowerManager::class.java).isInteractive) {
                "后台显示器处于休眠状态，请先唤醒手机后再打开游戏"
            }
            return false
        }
        val currentId = display.id
        val displayValid = usable(display)
        check(!MowerService.stopping) { "Mower 服务正在停止" }
        if (sameService && requested == packageName && displayValid && currentId == displayId &&
            setup?.coreState?.optBoolean("worker_lost") != true) return

        val replaceDisplay = !displayValid && (currentId > 0 || sameService)
        if (replaceDisplay || (sameService && currentId != displayId)) {
            val maa = setup?.coreState ?: JSONObject(current.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result")
            check(!maa.getBoolean("running")) { "MAA 正在运行，请先停止当前任务再重新连接后台显示器" }
            check(!MowerService.manual && !MowerService.previewing && !MowerService.unlocking) {
                "请退出游戏画面或结束解锁后再重新连接后台显示器"
            }
        }

        prepared = false
        displayId = -1
        val reuseDisplay = sameService && requested == packageName && displayValid
        val targetId = if (reuseDisplay) {
            currentId
        } else {
            restoreAudio(current)
            recoveredBinder = current.asBinder()
            if (replaceDisplay) current.stopVirtualDisplay()
            if (setup != null) {
                check(current.setVirtualDisplayMode(if (setup.useVdm) 3 else 2)) { "后台显示模式设置失败，请停止并重新启动服务；VDM 需要 Android 14 或更高版本" }
                current.setVirtualDisplayResolution(1920, 1080, 320)
            }
            val startedId = current.startVirtualDisplay()
            check(startedId > 0) { "无法创建后台游戏显示器" }
            if (setup != null) {
                val component = java.io.File(context.filesDir, "mower-data/maa-component.zip")
                check(current.installCore(ParcelFileDescriptor.open(component, ParcelFileDescriptor.MODE_READ_ONLY), setup.hash))
            }
            startedId
        }
        connectController(current)
        val confirmedDisplay = displayStatus(current)
        check(confirmedDisplay.id == targetId && usable(confirmedDisplay)) {
            "重新连接期间后台显示器已失效，请重试"
        }
        check(controllerActive(current)) { "后台服务已切换或正在停止，已取消 MAA 连接" }
        packageName = requested
        serviceBinder = current.asBinder()
        displayId = targetId
        nextGameProbe = 0L
        prepared = true
    }

    private fun controllerActive(current: RemoteService) = !closed && !MowerService.stopping &&
        !takingControl.get() && currentService()?.asBinder() == current.asBinder() && current.asBinder().isBinderAlive

    private fun connectController(current: RemoteService, recovering: Boolean = false) {
        fun active() = controllerActive(current) && (!recovering || canRecoverWorker())
        check(active()) { "后台服务已切换或正在停止，已取消 MAA 连接" }
        val options = JSONObject().put("worker", settings.enabled("maa_worker"))
            .put("bridge_library", java.io.File(context.applicationInfo.nativeLibraryDir, "libbridge.so").path)
        val connected = JSONObject(current.maaRpc(JSONObject().put("method", "maa_prepare")
            .put("params", options).toString()))
        check(active()) { "后台服务已切换或正在停止，已取消 MAA 连接" }
        check(connected.getBoolean("ok")) { connected.optString("error") }
        val requestId = connected.getInt("result")
        awaitMaaConnection(::active) { timeout, last ->
            val params = JSONObject().put("id", requestId).put("timeout_ms", timeout).put("last_wait", last)
            val result = JSONObject(current.maaRpc(JSONObject().put("method", "maa_connect_result")
                .put("params", params).toString()))
            if (active()) check(result.getBoolean("ok")) { result.optString("error") }
            result.optBoolean("result")
        }
    }

    private fun canRecoverWorker() = MowerService.active && !MowerService.manual &&
        !MowerService.unlocking && !MowerService.previewing

    @Synchronized internal fun recoverWorkerIfLost() {
        val current = currentService() ?: return
        if (!prepared || current.asBinder() != serviceBinder || !controllerActive(current) || !canRecoverWorker()) return
        val status = JSONObject(current.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result")
        if (!status.optBoolean("worker_lost") || status.optBoolean("running")) return
        val display = displayStatus(current)
        if (display.id != displayId || !display.readyForGame) return
        if (!workerRecovery.acquire(android.os.SystemClock.elapsedRealtime())) {
            systemError = "MAA 独立进程短时间内反复退出，已限制自动重载"
            return
        }
        // Do not call prepare() here. It can create a new service or apply a pending update.
        connectController(current, recovering = true)
        check(displayStatus(current).id == displayId && controllerActive(current))
        AndroidSystemSettings.lastAction = "MAA 独立进程已重载，已中断的任务不会自动重放"
    }

    @Synchronized fun gameState(): JSONObject {
        val s = remote()
        val game = (system(s, "game_status", JSONObject().put("package", packageName).put("monitor", settings.enabled("fps_monitor"))) as JSONObject)
        game.optString("native_crash").takeIf { it.isNotBlank() }?.let { report ->
            runCatching { java.io.File(context.filesDir, "python.log").appendText("\n${java.time.Instant.now()} $report\n") }
        }
        AndroidSystemSettings.displayWarning = if (game.has("display_warning")) game.getString("display_warning") else if (game.optInt("display_flag_tier", -1) > 0) {
            "系统未授予独立后台显示权限：锁屏或熄屏会暂停后台游戏，操作游戏可能切换手机焦点。请保持亮屏运行。"
        } else ""
        if (expectedGameRunning && game.optBoolean("alive")) lastAliveMs = System.currentTimeMillis()
        return game.put("expected_running", expectedGameRunning)
    }

    @Synchronized internal fun recordGameExit(): String {
        if (!expectedGameRunning || lastAliveMs == 0L) return ""
        val since = lastAliveMs
        lastAliveMs = 0
        val reason = runCatching {
            system(remote(), "game_exit", JSONObject().put("package", packageName).put("since", since)) as String
        }.getOrDefault("")
        if (reason.isNotEmpty()) {
            android.util.Log.w("Mower", reason)
            runCatching { java.io.File(context.filesDir, "python.log").appendText("\n${java.time.Instant.now()} $reason\n") }
        }
        return reason
    }
    @Synchronized internal fun refreshMainDisplay() { system(remote(), "keep_bright") }
    @Synchronized fun sleepPhone(): Int = system(remote(), "sleep") as Int

    /** Only the task's next capture may recover an intentional solver exit.
     * The periodic monitor must respect idle exits and never launch from idle. */
    @Synchronized fun recoverTaskGame(captureDemand: Boolean = false): Boolean {
        if (!GameRecoveryPolicy.eligible(settings.enabled("keep_game_alive"),
                !closed && !MowerService.stopping && MowerService.active,
                MowerService.manual || MowerService.unlocking, expectedGameRunning, captureDemand)) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (captureDemand && now < nextGameProbe) return false
        val s = ensurePrepared()
        val alive = s.isAppAlive(packageName) == 1
        val onDisplay = alive && s.isAppOnVirtualDisplay(packageName)
        if (alive && !onDisplay && !settings.enabled("recover_game")) return false
        val observed = if (onDisplay) displayStatus(s) else null
        if (observed != null && observed.id == displayId && observed.readyForGame) {
            nextGameProbe = now + 5000
            return false
        }
        if (!alive) recordGameExit()
        // Do not interrupt a live MAA controller and accidentally report its task as completed.
        val maa = JSONObject(s.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result")
        check(!maa.optBoolean("running")) { "MAA 执行期间游戏退出，请停止任务后重新启动" }
        if (!captureDemand && JSONObject(NativeRuntimeClient.call("/status")).optString("status") != "working") return false
        // If recovery fails, the monitor must still know a working task needs the game.
        expectedGameRunning = true
        check(gameRecovery.acquire(now)) { "游戏短时间内反复退出，已限制自动恢复，请查看诊断日志" }
        prepareGameDisplay(s, observed)
        check(s.mowerGame(packageName, true)) { "后台游戏自动恢复失败" }
        lastAliveMs = System.currentTimeMillis()
        expectedGameRunning = true
        nextGameProbe = android.os.SystemClock.elapsedRealtime() + 5000
        applyAudio(s)
        val message = "任务需要游戏画面，已自动恢复后台游戏（10 分钟最多 3 次）"
        AndroidSystemSettings.lastAction = message
        android.util.Log.i("Mower", message)
        runCatching { java.io.File(context.filesDir, "python.log").appendText("\n${java.time.Instant.now()} $message\n") }
        return true
    }

    private fun status(): JSONObject {
        val s = currentService()
        val maa = runCatching { JSONObject(s!!.maaRpc("{\"method\":\"maa_status\"}")).getJSONObject("result") }.getOrNull()
        return JSONObject().put("protocol", 1).put("connected", s != null)
            .put("prepared", prepared && s?.asBinder() == serviceBinder && maa?.optBoolean("worker_lost") != true)
            .put("display_id", displayId).put("resolution", JSONArray(listOf(1920, 1080)))
            .put("backend", "background-display")
            .put("apk_version", com.aliothmoon.maameow.BuildConfig.VERSION_NAME).put("apk_code", com.aliothmoon.maameow.BuildConfig.VERSION_CODE)
            .put("debug", com.aliothmoon.maameow.BuildConfig.DEBUG)
            .put("android_version", android.os.Build.VERSION.RELEASE)
            .put("maa_version", maa?.optString("version", "unloaded") ?: "unloaded")
            .put("maa_component_hash", maa?.optString("component_hash", "") ?: "")
    }

    private fun point(a: JSONArray): Pair<Int, Int> {
        require(a.length() == 2)
        val x = a.getInt(0); val y = a.getInt(1)
        require(x in 0..1919 && y in 0..1079) { "Touch outside game display" }
        return x to y
    }

    private fun screenshot(s: RemoteService): String {
        val fd = s.mowerFrame() ?: error("后台画面尚未就绪")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun checkMaaStart() {
        if (!MowerService.stopping && !takingControl.get() && !MowerService.manual && !MowerService.unlocking) return
        // 仅清理原进程中尚未启动的队列，核心在同一临界区核对空闲状态。
        runCatching {
            val response = JSONObject(ensurePrepared().maaRpc("{\"method\":\"maa_reset\"}"))
            check(response.getBoolean("ok")) { response.optString("error") }
        }.onFailure { android.util.Log.w("Mower", "清理未启动的 MAA 任务失败", it) }
        error(if (MowerService.stopping) "Mower 服务正在停止" else "游戏画面正在手动操作，请先返回 WebUI")
    }

    @Synchronized private fun dispatch(method: String, p: JSONObject): Any {
        check(!closed) { "Mower 服务正在停止" }
        if (method == "task_screen_begin" || method == "task_screen_end") {
            val monitor = checkNotNull(MowerService.monitor) { "任务监测尚未就绪" }
            if (method == "task_screen_begin") monitor.beginRun() else monitor.endRun()
            return true
        }
        if (method == "maa_start") checkMaaStart()
        if (method in setOf("tap", "swipe", "motion_events", "key", "text")) check(!MowerService.manual && !MowerService.unlocking) { "游戏画面正在手动操作，请先返回 WebUI" }
        if (method == "maa_start" || (method == "launch" && p.optBoolean("task", true)) ||
            (method == "screenshot" && p.optBoolean("require_game"))) {
            MowerService.monitor?.beforeTaskAction()
        }
        if (method == "status") return status()
        if (method == "maa_reload") return reloadCore(p.getString("component_hash"))
        if (method == "mower_restart" || method == "mower_restart_job") {
            check(updateRestart != null && MowerService.active && !MowerService.stopping) { "服务无法自动重启，请手动停止并重新启动" }
            val id = p.getString("id")
            require(id.matches(Regex("[a-f0-9]{64}"))) { "Mower 更新版本无效" }
            val state = JSONObject(java.io.File(context.filesDir, "mower-data/mower-programs/active.json").readText())
            check(state.optString("id") == id && state.optBoolean("pending") && !state.optBoolean("booting")) { "没有匹配的待启动 Mower 更新" }
            if (method == "mower_restart_job") {
                RuntimeRestart.acceptRequest(java.io.File(context.filesDir, "mower-data"), p.getString("job"), id)
            }
            return true
        }
        if (method == "apk_info" || method == "apk_install") {
            val id = p.getString("id")
            val result = AndroidAppUpdate.inspect(context, id)
            if (method == "apk_install") {
                val activity = AndroidSystemSettings.foreground ?: error("请先把手机上的 Mower 打开到前台，再安装更新")
                result.put("message", activity.installUpdate(AndroidAppUpdate.file(context, id)))
            }
            return result
        }
        if (method == "system_settings") return settingsState()
        if (method == "system_settings_save") {
            settings.save(p)
            systemError = null
            try {
                currentService()?.let {
                    if (prepared && it.asBinder() == serviceBinder) applyAudio(it)
                    else if (!settings.enabled("mute_game")) restoreAudio(it)
                } ?: run { systemError = "已保存；Shizuku 连接恢复后应用游戏设置" }
            } catch (e: Exception) { systemError = "已保存，但应用失败：${e.message}" }
            return settingsState()
        }
        if (method == "system_action") {
            when (p.getString("action")) {
                "reconnect" -> { prepare(JSONObject()); maintainSystem() }
                "restore_audio" -> {
                    settings.save(settings.snapshot().put("settings", settings.values().put("mute_game", false)))
                    audioRecovery.repair(remote())
                    systemError = null
                    AndroidSystemSettings.lastAction = "已关闭自动静音，并确认游戏声音权限已恢复"
                }
                "test_wake" -> wake(remote(), settings.enabled("dismiss_keyguard"))
                "battery_settings", "app_settings", "shizuku" -> {
                    val activity = AndroidSystemSettings.foreground ?: error("请先将手机上的 Mower 打开到前台，再点击此按钮")
                    AndroidSystemSettings.lastAction = "已请求在手机上打开系统设置"
                    activity.openSystemSettings(p.getString("action"))
                }
                else -> error("不支持的系统操作")
            }
            return settingsState()
        }
        if (method.startsWith("maa_")) {
            if (method == "maa_start") {
                if (settings.enabled("wake_on_launch")) wake(ensurePrepared(), settings.enabled("dismiss_keyguard"))
                applyAudio(ensurePrepared())
            }
            val service = ensurePrepared()
            if (method == "maa_start") checkMaaStart()
            val response = JSONObject(service.maaRpc(JSONObject().put("method", method).put("params", p).toString()))
            check(response.getBoolean("ok")) { response.optString("error") }
            return response.get("result")
        }
        if (method == "python_update_available") {
            val version = p.getString("version")
            require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
            MowerNotifications.event(context, "MAA Python 兼容接口 $version 可更新，请打开 WebUI 软件更新中的兼容接口更新。", false)
            return true
        }
        if (method == "prepare") return prepare(p)
        val s = ensurePrepared()
        return when (method) {
            "screenshot" -> {
                if (p.optBoolean("require_game")) recoverTaskGame(captureDemand = true)
                screenshot(s)
            }
            "game_status" -> JSONObject().put("alive", s.isAppAlive(packageName) == 1)
                .put("on_display", s.isAppAlive(packageName) == 1 && s.isAppOnVirtualDisplay(packageName))
            "launch", "exit_game" -> {
                if (method == "launch") prepareGameDisplay(s)
                check(s.mowerGame(packageName, method == "launch")) {
                    if (method == "launch") "游戏启动后未进入后台显示器" else "游戏关闭后进程仍在运行"
                }
                expectedGameRunning = method == "launch"
                nextGameProbe = 0L
                if (method == "launch") applyAudio(s) else restoreAudio(s)
                true
            }
            "key" -> { check(s.mowerKey(p.getInt("code"))); true }
            "text" -> { check(s.mowerText(p.getString("text"))); true }
            "tap" -> {
                val (x, y) = point(JSONArray(listOf(p.getInt("x"), p.getInt("y"))))
                MowerTap.perform(
                    down = { s.touchDown(x, y, 0) },
                    up = { s.touchUp(x, y, 0) },
                    cancel = { s.touchCancel() },
                )
                true
            }
            "motion_events" -> {
                val kind = p.getString("kind")
                val raw = p.getJSONArray("points")
                require(raw.length() in 1..64)
                require(kind == "MOVE" || (kind in setOf("DOWN", "UP") && raw.length() == 1))
                val points = (0 until raw.length()).map { point(raw.getJSONArray(it)) }
                try {
                    for ((x, y) in points) {
                        when (kind) {
                            "DOWN" -> s.touchDown(x, y, 0)
                            "MOVE" -> s.touchMove(x, y, 0)
                            "UP" -> s.touchUp(x, y, 0)
                        }
                    }
                } catch (e: Exception) {
                    runCatching { s.touchCancel() }
                    throw e
                }
                true
            }
            "swipe" -> {
                val raw = p.getJSONArray("points"); val durations = p.getJSONArray("durations")
                require(raw.length() in 2..64 && durations.length() == raw.length() - 1)
                val path = GameSwipePath((0 until raw.length()).map {
                    val pair = raw.getJSONArray(it)
                    require(pair.length() == 2)
                    pair.getInt(0) to pair.getInt(1)
                })
                val times = (0 until durations.length()).map { durations.getInt(it).also { d -> require(d in 1..10000) } }
                require(times.sum() <= 30000)
                val wait = p.optInt("up_wait", 0).also { require(it in 0..3000) }
                MowerSwipe.perform(
                    path, times, wait,
                    down = { x, y -> s.touchDown(x, y, 0) },
                    move = { x, y -> s.touchMove(x, y, 0) },
                    up = { x, y -> s.touchUp(x, y, 0) },
                    cancel = { s.touchCancel() },
                    capture = if (p.optBoolean("capture")) ({ screenshot(s) }) else null,
                ) ?: true
            }
            else -> error("Unknown bridge operation")
        }
    }

    @Synchronized override fun close() {
        closed = true
        listener.close()
        runCatching { currentService()?.let { restoreAudio(it) } }
            .onFailure { AndroidSystemSettings.lastAction = "声音恢复待重试，请重新启动服务后检查后台与系统设置" }
        runCatching { currentService()?.let { it.stopVirtualDisplay() } }
    }
}
