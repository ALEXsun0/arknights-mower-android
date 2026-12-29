package com.aliothmoon.maameow.mower

import android.graphics.Bitmap
import com.aliothmoon.maameow.constant.TextInjectResult
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Surface
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.bridge.NativeBridgeLib
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.remote.internal.BackgroundDisplay
import com.aliothmoon.maameow.third.Workarounds
import kotlin.concurrent.thread
import com.aliothmoon.maameow.root.ProcessExit

/** Shizuku owns the display and official Android MAA core; Python owns scheduling. */
class BackgroundGameService(private val host: android.content.Context? = null) : RemoteService.Stub() {
    companion object { @JvmStatic var current: BackgroundGameService? = null; private set }
    private val maa = AndroidMaaCore()
    private var component = ""
    @Volatile private var workerMode: Boolean? = null
    private val worker = MaaWorkerSession(
        launch = { display -> MaaWorkerProcess.launch(checkNotNull(host), component, display) },
        cancelTouch = { InputControlUtils.cancel(it) },
    )
    private val recovery = RecoveryJournal(java.io.File("/data/local/tmp/mower-recovery"))
    private var staleFrames = StaleFrameGuard()
    private val proximity = ProximityGuard(recovery)
    private val volume = PlayerVolume()
    private val players = PlayerMute(recovery, ::gameUid, {
        audioCommand("/system/bin/settings", "get", "global", "boot_count").trim().toInt()
    }, volume::detach, volume::set)
    private val audio = GameAudioSession({ audioModes(it).packageMode },
        { pkg, mode -> setAudioMode(pkg, mode) }, recovery::saveAudio, players)
    init {
        if (Process.myUid() == 0) {
            // Use the shell identity expected by Android's display attribution checks.
            android.system.Os.setgid(2000)
            android.system.Os.setuid(2000)
        }
        Workarounds.apply()
        check(recovery.claim(Process.myPid(), RecoveryRunner.previousOwner)) { "已有后台进程正在运行或恢复" }
        proximity.recover()
        com.aliothmoon.maameow.remote.internal.PowerController.destroy()
        runCatching { players.recover(::allowed) }
            .onFailure { android.util.Log.w("Mower", "恢复游戏播放器音量失败", it) }
        runCatching { audio.recover(recovery.audio().filterKeys(::allowed)) }
            .onFailure { android.util.Log.w("Mower", "恢复游戏声音失败", it) }
        host?.packageName?.let { name ->
            runCatching {
                recovery.rememberHost(Process.myPid())?.let { NativeCrashReport.collect(it, "$name:background") }
            }.onFailure { android.util.Log.w("Mower", "未能记录后台进程编号", it) }
        }
        current = this
    }
    override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
        val identity = android.os.Binder.clearCallingIdentity()
        try { return super.onTransact(code, data, reply, flags) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }
    @Synchronized override fun installCore(zip: ParcelFileDescriptor, hash: String): Boolean {
        if (workerMode == true && component != hash) {
            zip.close()
            error("MAA 已更新，请先切换核心")
        }
        return maa.install(zip, hash).also { if (it) component = hash }
    }

    @Synchronized private fun coreCall(request: org.json.JSONObject): Any {
        val display = BackgroundDisplay.getDisplayId()
        if (request.getString("method") == "maa_prepare" && workerMode == null) {
            workerMode = request.getJSONObject("params").optBoolean("worker")
        }
        return if (workerMode == true) worker.call(request, display, component) else maa.call(request, display)
    }

    private fun coreStatus() = coreCall(org.json.JSONObject().put("method", "maa_status")) as org.json.JSONObject
    override fun maaRpc(request: String): String = try {
        org.json.JSONObject().put("ok", true).put("result", coreCall(org.json.JSONObject(request))).toString()
    } catch (e: Exception) { org.json.JSONObject().put("ok", false).put("error", e.message).toString() }

    private var width = 1920
    private var height = 1080
    /** Fixed operations only: never expose an arbitrary shell command to the WebUI. */
    @Synchronized override fun systemRpc(request: String): String = try {
        val p = org.json.JSONObject(request)
        val result: Any = when (p.getString("action")) {
            "wake" -> duringWake(p.optBoolean("proximity_guard")) {
                check(com.aliothmoon.maameow.remote.internal.WakeUnlockController.wakeScreen()) { "无法唤醒屏幕" }
                true
            }
            "sleep" -> com.aliothmoon.maameow.remote.internal.WakeUnlockController.lockAndSleep()
            "keep_bright" -> {
                val pm = com.aliothmoon.maameow.third.wrappers.ServiceManager.getPowerManager()
                if (VendorSettings.xiaomi && pm.isScreenOn(0)) pm.userActivity(0)
                true
            }
            "screen_power" -> {
                val power = com.aliothmoon.maameow.remote.internal.PowerController
                power.setFakeScreenPower(p.getBoolean("on"))
            }
            "display_status" -> displayStatusResult(
                BackgroundDisplay.getDisplayId(), BackgroundDisplay.isDisplayValid(),
                BackgroundDisplay::ensureAwake, BackgroundDisplay::getDisplayState,
            )
            "manual_text", "manual_paste" -> {
                val target = display()
                check(BackgroundDisplay.hasOwnFocus() && !coreStatus().getBoolean("running")) { "需要独立焦点虚拟屏并停止 MAA" }
                if (p.getString("action") == "manual_paste") {
                    check(p.getInt("display") == target && BackgroundDisplay.sharesClipboard())
                    InputControlUtils.sendKey(android.view.KeyEvent.KEYCODE_PASTE, 0, target)
                } else {
                    val text = p.getString("text")
                    require(text.length in 1..256)
                    val code = InputControlUtils.injectAsciiText(text, target)
                    val isolated = code == TextInjectResult.UNMAPPABLE && !BackgroundDisplay.sharesClipboard()
                    org.json.JSONObject().put("display", target)
                        .put("code", if (isolated) TextInjectResult.PASTE_UNSUPPORTED else code)
                }
            }
            "game_exit" -> {
                val pkg = p.getString("package")
                require(allowed(pkg))
                GameExitDiagnostics.query(pkg, p.getLong("since"))
            }
            "game_status" -> {
                val core = coreStatus()
                val pkg = p.getString("package"); require(allowed(pkg))
                val (pidStatus, pidOutput) = command("/system/bin/pidof", pkg)
                val alive = pidStatus == 0
                val onDisplay = BackgroundDisplay.getDisplayId() > 0 && alive && isAppOnVirtualDisplay(pkg)
                val displayId = BackgroundDisplay.getDisplayId()
                staleFrames.observe(displayId, pkg, NativeBridgeLib.getFrameCount(), onDisplay,
                    pidStatus == 1 && pidOutput.isBlank(), {
                        val (code, dump) = command("/system/bin/dumpsys", "activity", "activities")
                        code == 0 && StaleFrameGuard.emptyDisplay(dump, displayId)
                    }, { frame ->
                        BackgroundDisplay.isDisplayValid() && BackgroundDisplay.getDisplayId() == displayId &&
                            NativeBridgeLib.clearStaleFrame(frame)
                    })
                if (p.optBoolean("monitor") && onDisplay) com.aliothmoon.maameow.remote.internal.GameFpsMonitor.ensureStarted(pkg)
                else com.aliothmoon.maameow.remote.internal.GameFpsMonitor.stop()
                org.json.JSONObject().put("alive", alive).put("on_display", onDisplay)
                    .put("display_id", BackgroundDisplay.getDisplayId())
                    .put("display_valid", BackgroundDisplay.isDisplayValid())
                    .put("display_flag_tier", BackgroundDisplay.getFlagTier())
                    .put("display_backend", BackgroundDisplay.backendName()).put("display_warning", BackgroundDisplay.warning())
                    .put("display_state", BackgroundDisplay.getDisplayState())
                    .put("frame_count", NativeBridgeLib.getFrameCount())
                    .put("capture", NativeBridgeLib.captureDiagnostics())
                    .put("touch", com.aliothmoon.maameow.maa.DriverClass.touchDiagnostics())
                    .put("native_crash", NativeCrashReport.take())
                    .put("maa_version", core.getString("version"))
                    .put("maa_worker", workerMode == true).put("worker_failures", core.optInt("worker_failures"))
                    .put("worker_error", core.optString("worker_error")).put("worker_lost", core.optBoolean("worker_lost"))
                    .put("fps", com.aliothmoon.maameow.remote.internal.GameFpsMonitor.currentFps())
                    .put("width", width).put("height", height).put("maa_running", core.getBoolean("running"))
            }
            "dismiss_keyguard" -> { check(command("/system/bin/wm", "dismiss-keyguard").first == 0); true }
            "audio_get", "audio_set" -> {
                val pkg = p.getString("package"); require(allowed(pkg))
                if (p.getString("action") == "audio_set") audio.set(pkg, p.getString("mode"))
                val modes = audioModes(pkg)
                val fallback = players.active(pkg)
                org.json.JSONObject().put("mode", if (fallback) "ignore" else modes.packageMode)
                    .put("player_mute", fallback).put("player_pending", players.pending(pkg))
                    .put("uid_mode", modes.uidMode ?: org.json.JSONObject.NULL).put("blocked", fallback || modes.blocked)
            }
            "audio_repair" -> {
                val (code, output) = command("/system/bin/pm", "list", "packages", "--user", "0")
                check(code == 0) { "无法查询已安装的明日方舟" }
                val packages = output.lineSequence().map { it.trim().removePrefix("package:") }.filter { allowed(it) }.toList()
                check(packages.isNotEmpty()) { "未找到已安装的明日方舟" }
                for (pkg in packages) {
                    players.restore(pkg)
                    repairGameAudio({ audioModes(pkg) }) { mode, uid ->
                        if (uid) setAudioMode(pkg, mode, uid = true) else audio.set(pkg, mode)
                    }
                }
                true
            }
            else -> error("不支持的系统操作")
        }
        org.json.JSONObject().put("ok", true).put("result", result).toString()
    } catch (e: Exception) { org.json.JSONObject().put("ok", false).put("error", e.message).toString() }

    private fun display(): Int = BackgroundDisplay.getDisplayId().also { check(it > 0) { "后台显示器尚未启动" } }
    private fun allowed(pkg: String) = pkg in setOf("com.hypergryph.arknights", "com.hypergryph.arknights.bilibili")
    private fun command(vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }
    private fun audioCommand(vararg args: String): String {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("系统声音权限操作超时")
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.exitValue() == 0 && !output.contains("Error", ignoreCase = true)) { "系统声音权限操作失败：$output" }
        return output
    }
    private fun gameUid(pkg: String): Int {
        require(allowed(pkg))
        val output = audioCommand("/system/bin/cmd", "package", "list", "packages", "-U", "--user", "0", pkg)
        val prefix = "package:$pkg uid:"
        return output.lineSequence().single { it.startsWith(prefix) }.removePrefix(prefix).trim().toInt()
    }
    private fun audioModes(pkg: String) = GameAudioModes.parse(
        audioCommand("/system/bin/cmd", "appops", "get", "--user", "0", pkg, "PLAY_AUDIO")
    )
    private fun setAudioMode(pkg: String, mode: String, uid: Boolean = false) {
        require(allowed(pkg))
        require(mode in setOf("allow", "ignore", "deny", "default", "foreground"))
        val args = mutableListOf("/system/bin/cmd", "appops", "set", "--user", "0")
        if (uid) args.add("--uid")
        args.addAll(listOf(pkg, "PLAY_AUDIO", mode))
        audioCommand(*args.toTypedArray())
    }
    private fun <T> duringWake(enabled: Boolean, wake: () -> T): T {
        val user = host?.applicationInfo?.uid?.div(100000) ?: -1
        return proximity.duringWake(enabled && VendorSettings.huaweiOrHonor, user, wake)
    }

    @Synchronized override fun unlockWithProximityGuard(kind: String, credential: String, test: Boolean) =
        duringWake(true) { unlockPhone(kind, credential, test) }

    @Synchronized override fun unlockPhone(kind: String, credential: String, test: Boolean): Int {
        val controller = com.aliothmoon.maameow.remote.internal.WakeUnlockController
        return when (kind) {
            "gesture" -> if (test) controller.testUnlockGesture(credential) else controller.unlockWithGesture(credential)
            "pin", "swipe" -> if (test) controller.testUnlock(if (kind == "pin") credential else "") else controller.unlock(if (kind == "pin") credential else "")
            else -> com.aliothmoon.maameow.constant.WakeUnlockResult.UNSUPPORTED
        }
    }
    override fun startUnlockRecording() = com.aliothmoon.maameow.remote.internal.GestureRecorder.start(90_000)
    override fun pollUnlockRecording() = com.aliothmoon.maameow.remote.internal.GestureRecorder.poll()
    override fun cancelUnlockRecording() = com.aliothmoon.maameow.remote.internal.GestureRecorder.cancel()

    override fun destroy() = ProcessExit.exit("destroy requested") {
        // 应用被强退时也从独立后台进程恢复，不依赖主进程的 onDestroy。
        runCatching { com.aliothmoon.maameow.remote.internal.PowerController.destroy() }
        val preview = thread(name = "preview-shutdown", isDaemon = true) {
            runCatching { NativeBridgeLib.shutdownPreview() }
        }
        preview.join(1_000)
        proximity.recover()
        runCatching { audio.restoreAll() }.onFailure { android.util.Log.e("Mower", "退出前恢复游戏声音失败", it) }
        runCatching { cancelUnlockRecording() }
        runCatching { stopVirtualDisplay() }
    }
    @Synchronized override fun setVirtualDisplayMode(mode: Int) = BackgroundDisplay.setMode(mode)
    override fun setVirtualDisplayResolution(width: Int, height: Int, dpi: Int) {
        require(width == 1920 && height == 1080); this.width = width; this.height = height; BackgroundDisplay.setResolution(width, height, dpi)
    }
    override fun startVirtualDisplay() = BackgroundDisplay.start()
    @Synchronized override fun stopVirtualDisplay() {
        staleFrames = StaleFrameGuard()
        try { audio.restoreAll() }
        finally {
            try {
                com.aliothmoon.maameow.remote.internal.GameFpsMonitor.stop()
                if (workerMode == true) worker.close() else maa.stop()
            } finally {
                try { InputControlUtils.cancel(BackgroundDisplay.getDisplayId()) }
                finally { BackgroundDisplay.stop() }
            }
        }
    }
    override fun setMonitorSurface(surface: Surface?) {
        try {
            if (surface != null && !BackgroundDisplay.ensureAwake()) {
                android.util.Log.w("Mower", "虚拟屏已休眠，请退出预览后重新连接后台服务")
            }
            NativeBridgeLib.setPreviewSurface(surface)
        } finally {
            // Binder deserializes a separate proxy. Native holds its own window reference.
            surface?.release()
        }
    }
    override fun setPreviewPip(pip: Boolean) {
        NativeBridgeLib.setPreviewPip(pip)
    }
    override fun touchDown(x: Int, y: Int, contact: Int) {
        val target = display()
        check(InputControlUtils.down(x * width / 1920, y * height / 1080, contact, target)) {
            "Android 触控按下失败：display=$target, x=$x, y=$y, contact=$contact"
        }
    }
    override fun touchMove(x: Int, y: Int, contact: Int) {
        val target = display()
        check(InputControlUtils.move(x * width / 1920, y * height / 1080, contact, target)) {
            "Android 触控移动失败：display=$target, x=$x, y=$y, contact=$contact"
        }
    }
    override fun touchUp(x: Int, y: Int, contact: Int) {
        val target = display()
        check(InputControlUtils.up(x * width / 1920, y * height / 1080, contact, target)) {
            "Android 触控抬起失败：display=$target, x=$x, y=$y, contact=$contact"
        }
    }
    override fun setTouchMonitor(callback: com.aliothmoon.maameow.ITouchEventCallback?) { InputControlUtils.setTouchCallback(callback) }
    override fun touchCancel() { InputControlUtils.cancel(display()) }
    override fun mowerFrame(): ParcelFileDescriptor? {
        val captured = NativeBridgeLib.getFrameBufferBitmap() ?: return null
        val bitmap = if (captured.width == 1920 && captured.height == 1080) captured else Bitmap.createScaledBitmap(captured, 1920, 1080, true).also { captured.recycle() }
        val pipe = ParcelFileDescriptor.createPipe()
        thread(name = "background-frame") {
            // PNG@100 costs ~1.5s per frame on mid-range SoCs; JPEG q90 encodes the
            // same 1080p frame in ~70ms and the Python side decodes via cv2.imdecode,
            // which is format-agnostic. JPEG stays recognition-equivalent for mower's
            // CV pipeline (measured gray PSNR 43.9dB vs lossless) and matches the JPEG
            // default the desktop DroidCast capture path has shipped for years.
            try { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
            finally { bitmap.recycle() }
        }
        return pipe[0]
    }
    override fun mowerKey(code: Int): Boolean {
        require(code in 0..288)
        return command("/system/bin/input", "-d", display().toString(), "keyevent", code.toString()).first == 0
    }
    override fun mowerText(text: String): Boolean {
        require(text.length <= 256 && text.all { it.code in 32..126 })
        return command("/system/bin/input", "-d", display().toString(), "text", text.replace(" ", "%s")).first == 0
    }
    override fun mowerGame(packageName: String, launch: Boolean): Boolean {
        require(allowed(packageName))
        if (!launch) {
            val (code, output) = command("/system/bin/am", "force-stop", packageName)
            val stopped = GameStateConfirmation.await(GameStateConfirmation.EXIT_TIMEOUT_MS) {
                isAppAlive(packageName) == 0
            }
            if (!stopped) android.util.Log.w("Mower", "游戏关闭确认超时：am=$code ${output.trim()}")
            return stopped
        }
        val id = display()
        check(BackgroundDisplay.isDisplayValid()) { "后台显示器已失效，请重新启动服务" }
        check(BackgroundDisplay.ensureAwake() && BackgroundDisplay.getDisplayState() == android.view.Display.STATE_ON) {
            "后台显示器处于休眠状态，请先唤醒手机后再打开游戏"
        }
        val activities = gameActivities(packageName)
        if (activities.any { it.displayId == id && it.resumed }) return true
        // Move an existing task first: relaunching alone may leave it on the main display.
        if (isAppAlive(packageName) == 1) {
            val existing = activities.firstOrNull { it.present && it.rootTaskId != null && it.displayId != id }
            if (existing != null) {
                command("/system/bin/am", "display", "move-stack", existing.rootTaskId.toString(), id.toString())
                if (GameStateConfirmation.await(1_500L) { gameResumedOnDisplay(packageName, id) }) return true
            }
        }
        val resolved = command("/system/bin/cmd", "package", "resolve-activity", "--brief", packageName).second
            .lineSequence().map { it.trim() }.lastOrNull { it.startsWith("$packageName/") } ?: return false
        val args = mutableListOf("/system/bin/am", "start", "--display", display().toString())
        args.addAll(listOf("-f", "0x10800000", "-n", resolved))
        val (code, output) = command(*args.toTypedArray())
        val resumed = GameStateConfirmation.await(GameStateConfirmation.LAUNCH_TIMEOUT_MS) {
            gameResumedOnDisplay(packageName, id)
        }
        if (!resumed) android.util.Log.w("Mower", "游戏启动确认超时：am=$code ${output.trim()}")
        return resumed
    }
    override fun isAppAlive(packageName: String): Int {
        require(allowed(packageName)); return if (command("/system/bin/pidof", packageName).first == 0) 1 else 0
    }
    override fun isAppOnVirtualDisplay(packageName: String): Boolean {
        require(allowed(packageName))
        val id = BackgroundDisplay.getDisplayId()
        return id > 0 && BackgroundDisplay.isDisplayValid() &&
            gameActivities(packageName).any { it.displayId == id && it.present }
    }
    private fun gameActivities(packageName: String): List<GameActivityState> =
        GameActivityState.parse(command("/system/bin/dumpsys", "activity", "activities").second, packageName)
    private fun gameResumedOnDisplay(packageName: String, displayId: Int): Boolean =
        gameActivities(packageName).any { it.displayId == displayId && it.resumed }
}

internal fun displayStatusResult(
    id: Int, valid: Boolean, ensureAwake: () -> Boolean, state: () -> Int,
) = org.json.JSONObject()
    .put("display_id", id)
    .put("display_valid", valid)
    .put("display_wake_ok", valid && ensureAwake())
    .put("display_state", state())
