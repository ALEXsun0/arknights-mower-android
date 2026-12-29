package com.aliothmoon.maameow.mower

import android.app.Application
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.Display
import com.aliothmoon.maameow.RemoteService
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MaaCoreReloadTest {
    private val oldHash = "a".repeat(64)
    private val newHash = "b".repeat(64)
    private val events = mutableListOf<String>()
    private lateinit var bridge: MowerBridge
    private lateinit var current: Backend
    private lateinit var hashFile: File
    private var retireFailure = false
    private var connectFailure = false
    private var shutdownDuringRetire = false
    private var serviceRestarts = 0
    private var backendCalls = 0

    private inner class Backend(val generation: Int) {
        val binder = Binder()
        var loaded = ""
        var stopOk = true
        var duringStart: () -> Unit = {}
        var duringConnect: () -> Unit = {}
        var lost = false
        var duringAudioCheck: () -> Unit = {}
        var running = false
        var gameAlive = false
        var installed = ""
        var displayId = -1
        var displayValid = false
        var displayState = Display.STATE_ON
        var displayProbes = 0
        var wakeOk = true
        var nextDisplayId = generation + 10
        var failMaaPrepare = false
        var invalidateDuringMaaPrepare = false
        val remote = Proxy.newProxyInstance(RemoteService::class.java.classLoader,
            arrayOf(RemoteService::class.java)) { _, method, args ->
            backendCalls++
            if (method.name == "isAppAlive") duringAudioCheck()
            when (method.name) {
                "asBinder" -> binder
                "maaRpc" -> {
                    val request = JSONObject(args!![0] as String)
                    val result: Any = when (request.getString("method")) {
                        "maa_status" -> JSONObject().put("component_hash", loaded).put("running", running)
                            .put("worker_lost", lost)
                            .put("version", if (loaded.isEmpty()) "unloaded" else "v6.$generation")
                        "maa_prepare" -> {
                            check(!failMaaPrepare) { "MAA Android 控制器连接失败" }
                            events += "load:$generation"
                            loaded = installed
                            if (invalidateDuringMaaPrepare) displayValid = false
                            generation
                        }
                        "maa_connect_result" -> {
                            duringConnect()
                            lost = false
                            assertEquals(generation, request.getJSONObject("params").getInt("id"))
                            true
                        }
                        "maa_start" -> { duringStart(); events += "start"; running = true; true }
                        "maa_stop" -> { if (stopOk) running = false; stopOk }
                        "maa_reset" -> { check(!running); events += "reset"; 0 }
                        else -> error("Unexpected MAA call: $request")
                    }
                    JSONObject().put("ok", true).put("result", result).toString()
                }
                "installCore" -> { (args!![0] as ParcelFileDescriptor).close(); installed = args[1] as String; true }
                "isAppAlive" -> if (gameAlive) 1 else 0
                "isAppOnVirtualDisplay" -> gameAlive && displayValid
                "setVirtualDisplayMode" -> true
                "setVirtualDisplayResolution" -> null
                "systemRpc" -> {
                    check(JSONObject(args!![0] as String).getString("action") == "display_status")
                    displayProbes++
                    JSONObject().put("ok", true).put("result",
                        displayStatusResult(displayId, displayValid, { wakeOk }, { displayState })).toString()
                }
                "stopVirtualDisplay" -> {
                    events += "stop-display:$displayId"
                    displayId = -1
                    displayValid = false
                    null
                }
                "startVirtualDisplay" -> {
                    if (displayId < 0) {
                        events += "display:$generation"
                        displayId = nextDisplayId++
                        displayValid = true
                        displayState = Display.STATE_ON
                        wakeOk = true
                    }
                    displayId
                }
                "touchDown", "touchMove", "touchUp" -> {
                    events += "${method.name}:${args!!.joinToString()}"
                    check(displayValid) { "触控按下失败：display=$displayId" }
                    null
                }
                "touchCancel" -> null
                "mowerGame" -> {
                    events += "game:$generation"
                    if (args!![1] as Boolean) {
                        check(displayValid && displayState == Display.STATE_ON) { "后台显示器处于休眠状态" }
                        gameAlive = true
                    } else gameAlive = false
                    true
                }
                else -> error("Unexpected backend call: ${method.name}")
            }
        } as RemoteService
    }

    @Before fun setup() {
        MowerService.stopping = false; MowerService.manual = false
        MowerService.previewing = false; MowerService.unlocking = false
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("android-system", 0).edit().clear().commit()
        context.getSharedPreferences("game-audio-recovery", 0).edit().clear().commit()
        hashFile = File(context.filesDir, "mower-data/maa-component.sha256")
        hashFile.parentFile!!.mkdirs(); hashFile.writeText(oldHash)
        File(hashFile.parentFile, "maa-component.zip").writeText("package fixture")
        current = Backend(1)
        bridge = MowerBridge(context, "session-token", updateRestart = { serviceRestarts++ },
            currentService = { current.remote }, connectService = {
                check(!connectFailure) { "connection failed" }; current.remote
            }, retireService = {
                assertSame(current.remote, it)
                events += "retire:${current.generation}"
                check(!retireFailure) { "old process still alive" }
                if (shutdownDuringRetire) MowerService.stopping = true
                current = Backend(current.generation + 1)
            })
        bridge.start()
    }

    @After fun cleanup() {
        MowerService.engine = null
        bridge.close(); MowerService.stopping = false; MowerService.manual = false
        MowerService.previewing = false; MowerService.unlocking = false
    }

    private fun call(method: String, hash: String = newHash, token: String? = "session-token",
                     params: JSONObject = JSONObject().put("component_hash", hash)): JSONObject =
        Socket("127.0.0.1", bridge.port).use { socket ->
            socket.soTimeout = 5000
            val request = JSONObject().put("method", method).put("params", params)
            if (token != null) request.put("token", token)
            val bytes = request.toString().toByteArray()
            DataOutputStream(socket.getOutputStream()).apply { writeInt(bytes.size); write(bytes); flush() }
            val input = DataInputStream(socket.getInputStream())
            JSONObject(String(ByteArray(input.readInt()).also(input::readFully)))
        }

    private fun prepareOld() {
        val response = call("prepare")
        assertTrue(response.toString(), response.getBoolean("ok"))
        events.clear(); hashFile.writeText(newHash)
    }

    @Test fun heldMotionOnPreparedDisplayRejectsUnauthorizedOrPartialBatches() {
        prepareOld()
        val down = JSONObject("""{"kind":"DOWN","points":[[100,200]]}""")
        fun motion(p: JSONObject, token: String? = "session-token") =
            call("motion_events", token = token, params = p).getBoolean("ok")
        assertFalse(motion(down, null))
        assertFalse(motion(down, "wrong-token"))
        MowerService.manual = true
        try { assertFalse(motion(down)) } finally { MowerService.manual = false }
        assertFalse(motion(JSONObject("""{"kind":"MOVE","points":[[10,20],[1920,20]]}""")))
        assertTrue(events.isEmpty())
        assertTrue(motion(down))
        assertTrue(motion(JSONObject("""{"kind":"MOVE","points":[[110,210],[120,220]]}""")))
        assertTrue(motion(JSONObject("""{"kind":"UP","points":[[120,220]]}""")))
        assertEquals(listOf("touchDown:100, 200, 0", "touchMove:110, 210, 0",
            "touchMove:120, 220, 0", "touchUp:120, 220, 0"), events)
    }

    @Test fun workerRecoveryRetainsDisplayAndNeverAppliesPendingUpdateOrReplaysTasks() {
        prepareOld()
        MowerService.active = true
        try {
            current.lost = true
            assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
            for (flag in listOf("manual", "preview", "unlock", "stop", "running", "asleep")) {
                MowerService.manual = flag == "manual"
                MowerService.previewing = flag == "preview"
                MowerService.unlocking = flag == "unlock"
                MowerService.stopping = flag == "stop"
                current.running = flag == "running"
                current.displayState = if (flag == "asleep") Display.STATE_OFF else Display.STATE_ON
                bridge.recoverWorkerIfLost()
                assertTrue(events.isEmpty())
            }
            current.displayState = Display.STATE_ON
            connectFailure = true
            bridge.recoverWorkerIfLost()
            assertEquals(listOf("load:1"), events)
            assertEquals(oldHash, current.loaded)
            assertEquals(11, current.displayId)
            assertTrue(call("status").getJSONObject("result").getBoolean("prepared"))
            current.lost = true
            bridge.recoverWorkerIfLost()
            assertEquals(listOf("load:1"), events)
        } finally { MowerService.active = false }
    }

    @Test fun lateConnectDoesNotPublishAfterStopOrServiceReplacement() {
        current.duringConnect = { MowerService.stopping = true }
        assertFalse(call("prepare").getBoolean("ok"))
        MowerService.stopping = false
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
        current.duringConnect = { current = Backend(2) }
        assertFalse(call("prepare").getBoolean("ok"))
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
        assertTrue(call("prepare").getBoolean("ok"))
    }

    @Test fun serviceReplacementDuringReloadDoesNotRetireTheNewProcess() {
        prepareOld()
        current.duringAudioCheck = { current = Backend(2) }
        assertFalse(call("maa_reload").getBoolean("ok"))
        assertTrue(events.isEmpty())
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
    }

    @Test fun launchAfterIdleReconnectsSleepingDisplayBeforeStartingGame() {
        assertTrue(call("prepare").getBoolean("ok"))
        events.clear()
        current.displayState = Display.STATE_OFF

        val result = call("launch")
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1", "game:1"), events)
        assertEquals(12, call("status").getJSONObject("result").getInt("display_id"))

        events.clear()
        assertTrue(call("launch").getBoolean("ok"))
        assertEquals(listOf("game:1"), events)
    }

    @Test fun captureRecoveryReconnectsUnwakeableDisplayWithoutActivatingPendingUpdate() {
        prepareOld()
        current.displayValid = false
        MowerService.active = true
        try {
            assertTrue(bridge.recoverTaskGame(captureDemand = true))
            assertEquals(listOf("stop-display:11", "display:1", "load:1", "game:1"), events)
            assertEquals(oldHash, current.loaded)
        } finally { MowerService.active = false }
    }

    @Test fun taskCaptureChecksPowerEvenWhenGameIsStillOnTheDisplay() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.gameAlive = true
        current.displayState = Display.STATE_OFF
        current.displayProbes = 0
        events.clear()
        MowerService.active = true
        try {
            assertTrue(bridge.recoverTaskGame(captureDemand = true))
            assertEquals(listOf("stop-display:11", "display:1", "load:1", "game:1"), events)
            assertEquals(2, current.displayProbes)
        } finally { MowerService.active = false }
    }

    @Test fun healthyTaskCaptureAndIdleExitNeverRebuildTheDisplay() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.gameAlive = true
        current.displayProbes = 0
        events.clear()
        MowerService.active = true
        try {
            assertFalse(bridge.recoverTaskGame(captureDemand = true))
            assertEquals(1, current.displayProbes)
            assertTrue(events.isEmpty())
            current.displayState = Display.STATE_OFF
            assertTrue(call("exit_game").getBoolean("ok"))
            assertFalse(current.gameAlive)
            assertFalse(bridge.recoverTaskGame())
            assertEquals(1, current.displayProbes)
            assertEquals(listOf("game:1"), events)
        } finally { MowerService.active = false }
    }

    @Test fun failedWakeDoesNotInvalidateAnExistingDisplayOrBypassPhoneChecks() {
        assertTrue(call("prepare").getBoolean("ok"))
        events.clear()
        current.wakeOk = false
        current.displayState = Display.STATE_UNKNOWN
        assertFalse(call("launch").getBoolean("ok"))
        assertFalse(call("prepare").getBoolean("ok"))
        val power = shadowOf(RuntimeEnvironment.getApplication().getSystemService(PowerManager::class.java))
        power.setIsInteractive(false)
        MowerService.active = true
        try {
            current.gameAlive = true
            current.displayState = Display.STATE_OFF
            assertFalse(call("launch").getBoolean("ok"))
            assertFalse(call("prepare").getBoolean("ok"))
            assertThrows(IllegalStateException::class.java) { bridge.recoverTaskGame(captureDemand = true) }
            assertTrue(events.isEmpty())
            assertEquals(11, current.displayId)
            assertTrue(call("status").getJSONObject("result").getBoolean("prepared"))
        } finally {
            power.setIsInteractive(true)
            MowerService.active = false
        }
        assertTrue(call("launch").getBoolean("ok"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1", "game:1"), events)
    }

    @Test fun failedWakeIsNotReadyEvenWhenTheDisplayStillReportsOn() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.wakeOk = false
        events.clear()
        assertTrue(call("launch").getBoolean("ok"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1", "game:1"), events)
    }

    @Test fun sleepingPhoneAndUnknownDisplayDoNotCauseDestructiveReconnection() {
        assertTrue(call("prepare").getBoolean("ok"))
        events.clear()
        current.displayState = Display.STATE_UNKNOWN
        assertFalse(call("launch").getBoolean("ok"))
        current.displayState = Display.STATE_OFF
        val power = shadowOf(RuntimeEnvironment.getApplication().getSystemService(PowerManager::class.java))
        power.setIsInteractive(false)
        try {
            assertFalse(call("launch").getBoolean("ok"))
            assertTrue(events.isEmpty())
            assertTrue(call("status").getJSONObject("result").getBoolean("prepared"))
        } finally { power.setIsInteractive(true) }
    }

    @Test fun launchCannotReplaceBusyDisplayOrUseFailedReconnection() {
        assertTrue(call("prepare").getBoolean("ok"))
        events.clear()
        current.displayValid = false
        for (flag in listOf("running", "manual", "preview", "unlock", "stop")) {
            current.running = flag == "running"
            MowerService.manual = flag == "manual"
            MowerService.previewing = flag == "preview"
            MowerService.unlocking = flag == "unlock"
            MowerService.stopping = flag == "stop"
            assertFalse(call("launch").getBoolean("ok"))
            assertTrue(events.isEmpty())
        }
        MowerService.stopping = false
        current.invalidateDuringMaaPrepare = true
        assertFalse(call("launch").getBoolean("ok"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1"), events)
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
    }

    @Test fun prepareReplacesInvalidDisplayWithoutReplayingFailedTap() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.displayValid = false
        events.clear()
        val failedTap = call("tap", params = JSONObject().put("x", 100).put("y", 200))
        assertFalse(failedTap.getBoolean("ok"))
        assertEquals(listOf("touchDown:100, 200, 0"), events)

        val prepared = call("prepare")
        assertTrue(prepared.toString(), prepared.getBoolean("ok"))
        assertEquals(12, prepared.getJSONObject("result").getInt("display_id"))
        assertEquals(listOf("touchDown:100, 200, 0", "stop-display:11", "display:1", "load:1"), events)

        events.clear()
        assertTrue(call("prepare").getBoolean("ok"))
        assertTrue(events.isEmpty())
        assertEquals(0, serviceRestarts)
    }

    @Test fun prepareKeepsControllerAvailableToStopMaaWhenInvalidDisplayCannotBeReplaced() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.running = true
        events.clear()
        assertTrue(call("prepare").getBoolean("ok"))
        assertTrue(events.isEmpty())

        current.displayValid = false
        assertFalse(call("prepare").getBoolean("ok"))
        assertTrue(events.isEmpty())
        assertTrue(call("maa_stop").getBoolean("ok"))
        assertTrue(call("prepare").getBoolean("ok"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1"), events)
    }

    @Test fun prepareRebindsToDifferentValidDisplayWithoutReplacingIt() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.displayId = 20
        events.clear()

        val prepared = call("prepare")
        assertTrue(prepared.toString(), prepared.getBoolean("ok"))
        assertEquals(20, prepared.getJSONObject("result").getInt("display_id"))
        assertEquals(listOf("load:1"), events)
    }

    @Test fun failedRebindLeavesDisplayAvailableForNextPrepare() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.displayValid = false
        current.failMaaPrepare = true
        events.clear()

        assertFalse(call("prepare").getBoolean("ok"))
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
        assertEquals(listOf("stop-display:11", "display:1"), events)

        current.failMaaPrepare = false
        val prepared = call("prepare")
        assertTrue(prepared.toString(), prepared.getBoolean("ok"))
        assertEquals(12, prepared.getJSONObject("result").getInt("display_id"))
        assertEquals(listOf("stop-display:11", "display:1", "load:1"), events)
    }

    @Test fun prepareDoesNotPublishDisplayThatBecomesInvalidWhileMaaConnects() {
        current.invalidateDuringMaaPrepare = true

        assertFalse(call("prepare").getBoolean("ok"))
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))

        current.invalidateDuringMaaPrepare = false
        val prepared = call("prepare")
        assertTrue(prepared.toString(), prepared.getBoolean("ok"))
        assertEquals(12, prepared.getJSONObject("result").getInt("display_id"))
        assertEquals(listOf("display:1", "load:1", "stop-display:11", "display:1", "load:1"), events)
    }

    @Test fun displayStatusIsInternalAndPrepareRequiresBridgeAuthentication() {
        assertFalse(call("display_status").getBoolean("ok"))
        assertFalse(call("prepare", token = null).getBoolean("ok"))
        assertFalse(call("prepare", token = "invalid").getBoolean("ok"))
        assertEquals(0, backendCalls)
    }

    @Test fun updateReplacesNativeProcessAndReconnectsLiveGameWithoutRestartingService() {
        prepareOld(); current.gameAlive = true
        val port = bridge.port
        val result = call("maa_reload")
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue(result.getJSONObject("result").getBoolean("activated"))
        assertEquals(listOf("retire:1", "display:2", "load:2", "game:2"), events)
        assertEquals(newHash, current.loaded)
        assertEquals(port, bridge.port); assertEquals(0, serviceRestarts)
        assertTrue(call("status").getJSONObject("result").getBoolean("prepared"))
        events.clear(); assertTrue(call("maa_reload").getBoolean("ok")); assertTrue(events.isEmpty())
    }

    @Test fun nextPrepareActivatesChangedCoreWithoutLaunchingAnIdleGame() {
        prepareOld()
        assertTrue(call("prepare").getBoolean("ok"))
        assertEquals(listOf("retire:1", "display:2", "load:2"), events)
        assertEquals(newHash, current.loaded)
        assertEquals(0, serviceRestarts)
    }

    @Test fun unusedCoreWaitsForNextConnection() {
        hashFile.writeText(newHash)
        val result = call("maa_reload")
        assertTrue(result.getBoolean("ok"))
        assertFalse(result.getJSONObject("result").getBoolean("activated"))
        assertTrue(events.isEmpty())
        assertTrue(call("prepare").getBoolean("ok")); assertEquals(newHash, current.loaded)
    }

    @Test fun unauthenticatedOrStaleRequestsCannotTouchBackend() {
        hashFile.writeText(newHash)
        assertFalse(call("maa_reload", token = null).getBoolean("ok"))
        assertFalse(call("maa_reload", token = "invalid").getBoolean("ok"))
        assertFalse(call("maa_reload", hash = oldHash).getBoolean("ok"))
        assertFalse(call("maa_reload", hash = "../bad").getBoolean("ok"))
        assertTrue(events.isEmpty()); assertEquals(1, current.generation)
        assertEquals(0, backendCalls)
    }

    @Test fun activeTaskAndManualUsePreventReplacement() {
        prepareOld()
        current.running = true
        assertFalse(call("maa_reload").getJSONObject("result").getBoolean("activated"))
        assertFalse(call("prepare").getBoolean("ok"))
        current.running = false
        for (flag in listOf("manual", "preview", "unlock", "stop")) {
            MowerService.manual = flag == "manual"; MowerService.previewing = flag == "preview"
            MowerService.unlocking = flag == "unlock"; MowerService.stopping = flag == "stop"
            assertFalse(call("maa_reload").getJSONObject("result").getBoolean("activated"))
        }
        assertTrue(events.isEmpty()); assertEquals(oldHash, current.loaded)
        MowerService.stopping = false
        assertTrue(call("prepare").getBoolean("ok"))
        assertEquals(newHash, current.loaded)
    }

    @Test fun failedExitNeverStartsReplacementAndKeepsBridgeOnline() {
        prepareOld(); retireFailure = true
        assertFalse(call("maa_reload").getBoolean("ok"))
        assertEquals(listOf("retire:1"), events)
        assertEquals(oldHash, current.loaded)
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
        assertEquals(0, serviceRestarts)
    }

    @Test fun failedReconnectReportsFailureAndExplicitPrepareCanRecover() {
        prepareOld(); connectFailure = true
        assertFalse(call("maa_reload").getBoolean("ok"))
        assertEquals(listOf("retire:1"), events)
        assertFalse(call("status").getJSONObject("result").getBoolean("prepared"))
        connectFailure = false
        assertTrue(call("prepare").getBoolean("ok")); assertEquals(newHash, current.loaded)
        assertEquals(0, serviceRestarts)
    }

    @Test fun stoppingDuringExitCancelsReplacement() {
        prepareOld(); shutdownDuringRetire = true
        assertFalse(call("maa_reload").getBoolean("ok"))
        assertEquals(listOf("retire:1"), events)
        assertEquals(0, serviceRestarts)
    }

    @Test fun cancelledDuringAudioSetupDoesNotStartMaa() {
        assertTrue(call("prepare").getBoolean("ok"))
        RuntimeEnvironment.getApplication().getSharedPreferences("android-system", 0)
            .edit().putBoolean("mute_game", true).commit()
        events.clear()
        current.duringAudioCheck = { MowerService.stopping = true }
        assertFalse(call("maa_start").getBoolean("ok"))
        assertTrue(MowerService.stopping)
        assertFalse(current.running)
        assertEquals(listOf("reset"), events)
    }

    @Test fun manualTakeoverDuringSetupBlocksStartUntilControlReturns() {
        assertTrue(call("prepare").getBoolean("ok"))
        RuntimeEnvironment.getApplication().getSharedPreferences("android-system", 0)
            .edit().putBoolean("mute_game", true).commit()
        events.clear()
        current.duringAudioCheck = { MowerService.manual = true }
        assertFalse(call("maa_start").getBoolean("ok"))
        assertTrue(MowerService.manual)
        assertEquals(listOf("reset"), events)
        current.duringAudioCheck = {}
        MowerService.manual = false
        assertTrue(call("maa_start").getBoolean("ok"))
        assertEquals(listOf("reset", "start"), events)
    }

    @Test fun cancellationCannotStopAnAlreadyRunningTask() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.running = true
        MowerService.stopping = true
        events.clear()
        assertFalse(call("maa_start").getBoolean("ok"))
        assertTrue(current.running)
        assertTrue(events.isEmpty())
    }

    @Test fun activeMaaKeepsItsConnectionWhenAskedToSwitchGame() {
        assertTrue(call("prepare").getBoolean("ok"))
        current.running = true
        events.clear()
        assertTrue(call("prepare").getBoolean("ok"))
        val other = JSONObject().put("package", "com.hypergryph.arknights.bilibili")
        assertFalse(call("prepare", params = other).getBoolean("ok"))
        assertTrue(events.isEmpty())
        assertTrue(call("maa_stop").getBoolean("ok"))
        assertTrue(call("prepare", params = other).getBoolean("ok"))
        assertEquals(listOf("load:1"), events)
    }

    @Test fun takeoverBlocksStartAfterStopBeforeUiResumes() = runBlocking {
        assertTrue(call("prepare").getBoolean("ok"))
        MowerService.engine = bridge
        current.running = true
        events.clear()
        val queue = LinkedBlockingQueue<Runnable>()
        val ui = Executor { queue.add(it) }.asCoroutineDispatcher()
        val takeover = async(ui, start = CoroutineStart.UNDISPATCHED) {
            bridge.takeManualControl { }
        }
        // Hold the UI continuation after both stop calls have returned.
        val resume = checkNotNull(queue.poll(5, TimeUnit.SECONDS))
        try {
            assertFalse(current.running)
            assertFalse(MowerService.manual)
            assertFalse(call("maa_start").getBoolean("ok"))
            assertFalse(current.running)
        } finally {
            resume.run()
        }
        takeover.await()
        assertTrue(MowerService.manual)
        assertFalse(call("maa_start").getBoolean("ok"))
    }

    @Test fun takeoverStopsStartAlreadyInsideBinder() = runBlocking {
        assertTrue(call("prepare").getBoolean("ok"))
        MowerService.engine = bridge
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopping = CountDownLatch(1)
        current.duringStart = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val start = async(Dispatchers.IO) { call("maa_start") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val takeover = async(start = CoroutineStart.UNDISPATCHED) {
            bridge.takeManualControl { stopping.countDown() }
        }
        try { assertTrue(stopping.await(5, TimeUnit.SECONDS)) }
        finally { release.countDown() }
        assertTrue(start.await().getBoolean("ok"))
        takeover.await()
        assertTrue(MowerService.manual)
        assertFalse(current.running)
    }

    @Test fun failedStopDoesNotGrantControlOrBlockFutureStart() = runBlocking {
        assertTrue(call("prepare").getBoolean("ok"))
        MowerService.engine = bridge
        current.stopOk = false
        assertTrue(runCatching { bridge.takeManualControl { } }.isFailure)
        assertFalse(MowerService.manual)
        assertTrue(call("maa_start").getBoolean("ok"))
    }

    @Test fun takeoverBlocksStartBeforePythonStopAndClearsPendingOnFailure() = runBlocking {
        assertTrue(call("prepare").getBoolean("ok"))
        MowerService.engine = bridge
        val failure = runCatching {
            bridge.takeManualControl {
                assertFalse(call("maa_start").getBoolean("ok"))
                error("Python stop failed")
            }
        }.exceptionOrNull()
        assertEquals("Python stop failed", failure?.message)
        assertFalse(MowerService.manual)
        assertTrue(call("maa_start").getBoolean("ok"))
    }
}
