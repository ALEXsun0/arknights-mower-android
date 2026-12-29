package com.aliothmoon.maameow.remote.internal

import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import com.aliothmoon.maameow.constant.WakeUnlockResult
import com.aliothmoon.maameow.domain.models.UnlockGesture
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.remote.internal.ScreenPowerAttempts.SleepAction
import com.aliothmoon.maameow.remote.internal.ScreenPowerAttempts.WakeAction
import com.aliothmoon.maameow.remote.internal.WakeUnlockController.LOCK_SETTLE_MS
import com.aliothmoon.maameow.remote.internal.WakeUnlockController.lockAndSleep
import com.aliothmoon.maameow.remote.internal.WakeUnlockController.unlock
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.third.wrappers.PowerManager
import com.aliothmoon.maameow.third.wrappers.ServiceManager
import com.aliothmoon.maameow.third.wrappers.WindowManager

/** 唤醒/解锁/锁屏；提权进程内完成，凭证支持纯数字 PIN 与录制手势 */
object WakeUnlockController {

    private const val TAG = "WakeUnlock"

    private const val SCREEN_ON_TIMEOUT_MS = 5_000L
    private const val KEY_WAKE_TIMEOUT_MS = 2_000L
    private const val KEYGUARD_GONE_TIMEOUT_MS = 5_000L

    /** bouncer 就绪基线，设备本就活跃时够用 */
    private const val BOUNCER_SETTLE_MS = 1_200L

    /** 限制稳定等待，避免拉长定时任务启动耗时 */
    private const val BOUNCER_SETTLE_MAX_MS = 5_000L
    private const val COLD_BOUNCER_SETTLE_MS = 2_000L
    private const val GESTURE_SETTLE_MS = 800L
    private const val COLD_GESTURE_SETTLE_MS = 2_400L
    private const val GESTURE_SETTLE_MAX_MS = 3_000L
    private const val DIGIT_GAP_MS = 50L

    /** 测试：上锁/息屏后等待系统稳定再解锁 */
    private const val LOCK_SETTLE_MS = 500L
    private const val SCREEN_OFF_TIMEOUT_MS = 3_000L

    /**
     * 设置页自测：先 [lockAndSleep]，等待 [LOCK_SETTLE_MS] 后再 [unlock]
     * 整段在提权进程内完成，避免息屏后 App 侧协程被挂起
     */
    fun testUnlock(credential: String): Int {
        val lockCode = lockAndSleep()
        if (lockCode != WakeUnlockResult.OK) return lockCode
        Ln.i("$TAG: locked for test, settle ${LOCK_SETTLE_MS}ms")
        Thread.sleep(LOCK_SETTLE_MS)
        return unlock(credential)
    }

    /** 设置页自测：手势版 */
    fun testUnlockGesture(gestureJson: String): Int {
        val lockCode = lockAndSleep()
        if (lockCode != WakeUnlockResult.OK) return lockCode
        Ln.i("$TAG: locked for gesture test, settle ${LOCK_SETTLE_MS}ms")
        Thread.sleep(LOCK_SETTLE_MS)
        return unlockWithGesture(gestureJson)
    }

    /** lockNow 上锁并 goToSleep 息屏 */
    fun lockAndSleep(): Int {
        val pm = ServiceManager.getPowerManager()
        val wm = ServiceManager.getWindowManager()

        if (!wm.lockNow()) {
            Ln.w("$TAG: lockNow unavailable")
            return WakeUnlockResult.UNSUPPORTED
        }
        if (!pollUntil(KEYGUARD_GONE_TIMEOUT_MS) { wm.isKeyguardLocked == true }) {
            // 锁屏方式为「无」时 lockNow 后 keyguard 永不出现；滑动/密码锁屏均会出现，
            // 超时且非 secure 即视为未设置锁屏，此时也无需息屏验证
            if (wm.isKeyguardSecure(0) != true) {
                Ln.i("$TAG: keyguard never appeared and not secure — no lock screen configured")
                return WakeUnlockResult.NO_KEYGUARD
            }
            Ln.w("$TAG: keyguard did not lock after lockNow")
            return WakeUnlockResult.LOCK_FAILED
        }

        if (!ensureScreenOff(pm)) {
            Ln.w("$TAG: screen still on after sleep attempts (keyguard already locked)")
        } else {
            Ln.i("$TAG: screen locked and off")
        }
        return WakeUnlockResult.OK
    }

    internal fun bouncerSettleMs(wakeCostMs: Long, coldWake: Boolean = false): Long {
        val base = if (coldWake) COLD_BOUNCER_SETTLE_MS else BOUNCER_SETTLE_MS
        return (base + wakeCostMs * 2).coerceAtMost(BOUNCER_SETTLE_MAX_MS)
    }

    internal fun gestureSettleMs(wakeCostMs: Long, coldWake: Boolean = false): Long {
        val base = if (coldWake) COLD_GESTURE_SETTLE_MS else GESTURE_SETTLE_MS
        return (base + if (coldWake) wakeCostMs * 2 else 0L).coerceAtMost(GESTURE_SETTLE_MAX_MS)
    }

    /** 被别的来源抢先点亮时 isScreenOn 已为 true，面板却还在 OFF/DOZE 过渡，仍按冷唤醒等 */
    internal fun isColdWake(screenWasOn: Boolean, initialDisplay: Int): Boolean = when (initialDisplay) {
        Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> true
        else -> !screenWasOn
    }

    internal fun panelReady(interactive: Boolean, state: Int): Boolean =
        interactive && (state == Display.STATE_ON || state == Display.STATE_UNKNOWN)

    private fun panelReady(pm: PowerManager) =
        panelReady(pm.isScreenOn(0), ServiceManager.getDisplayManager().getDisplayState(0))

    private fun lightPanel(pm: PowerManager): Boolean =
        ensureScreenOn(pm) && pollUntil(2_000L, 50L) { panelReady(pm) }

    private fun keyguardResult(wm: WindowManager): Int? = when (wm.isKeyguardLocked) {
        false -> WakeUnlockResult.OK
        null -> WakeUnlockResult.UNSUPPORTED
        true -> null
    }

    private data class Wake(val cold: Boolean, val costMs: Long)

    private fun wakePanel(pm: PowerManager): Wake? {
        val start = SystemClock.elapsedRealtime()
        val cold = isColdWake(pm.isScreenOn(0), ServiceManager.getDisplayManager().getDisplayState(0))
        if (!lightPanel(pm)) return null
        if (cold) pm.userActivity(0)
        return Wake(cold, SystemClock.elapsedRealtime() - start)
    }

    /** Only repeat screen preparation. Never submit a PIN or recorded gesture twice. */
    internal fun beforeInput(
        ready: () -> Boolean,
        keyguardResult: () -> Int?,
        relight: () -> Boolean,
        resettle: () -> Int?,
    ): Int? {
        keyguardResult()?.let { return it }
        if (!ready()) {
            if (!relight()) return WakeUnlockResult.WAKE_FAILED
            keyguardResult()?.let { return it }
            resettle()?.let { return it }
            if (!ready()) return WakeUnlockResult.WAKE_FAILED
        }
        return keyguardResult()
    }

    private fun beforeInput(pm: PowerManager, wm: WindowManager, resettle: () -> Int?) =
        beforeInput({ panelReady(pm) }, { keyguardResult(wm) }, {
            if (lightPanel(pm)) { pm.userActivity(0); true } else false
        }, resettle)

    /** 亮屏并解除锁屏；@param credential 纯数字 PIN，无凭证锁屏传空串 */
    fun unlock(credential: String): Int {
        val pm = ServiceManager.getPowerManager()
        val wm = ServiceManager.getWindowManager()

        val wake = wakePanel(pm) ?: return WakeUnlockResult.WAKE_FAILED
        if (wake.cold) Thread.sleep(300L)
        keyguardResult(wm)?.let { return it }

        val secure = wm.isKeyguardSecure(0) ?: false
        Ln.i("$TAG: keyguard locked, secure=$secure")

        if (!wm.dismissKeyguard()) {
            Ln.w("$TAG: dismissKeyguard unavailable on this ROM")
            return WakeUnlockResult.UNSUPPORTED
        }
        Ln.i("$TAG: dismissKeyguard requested")

        if (!secure) {
            return if (pollUntil(KEYGUARD_GONE_TIMEOUT_MS) { wm.isKeyguardLocked == false }) {
                Ln.i("$TAG: unlocked (insecure keyguard)")
                WakeUnlockResult.OK
            } else {
                Ln.w("$TAG: insecure keyguard did not dismiss")
                WakeUnlockResult.CREDENTIAL_REJECTED
            }
        }

        if (credential.isEmpty()) {
            Ln.w("$TAG: secure keyguard but no credential configured")
            return WakeUnlockResult.CREDENTIAL_REQUIRED
        }
        if (credential.length !in 4..16 || credential.any { it !in '0'..'9' }) {
            Ln.w("$TAG: only numeric PIN is supported")
            return WakeUnlockResult.CREDENTIAL_REQUIRED
        }

        Thread.sleep(bouncerSettleMs(wake.costMs, wake.cold))
        beforeInput(pm, wm) {
            Thread.sleep(300L)
            keyguardResult(wm)?.let { return@beforeInput it }
            if (!wm.dismissKeyguard()) return@beforeInput WakeUnlockResult.UNSUPPORTED
            Thread.sleep(COLD_BOUNCER_SETTLE_MS)
            null
        }?.let { return it }

        val injectStartMs = SystemClock.elapsedRealtime()
        for (c in credential) {
            val keyCode = KeyEvent.KEYCODE_0 + (c - '0')
            InputControlUtils.keyDown(keyCode, 0)
            InputControlUtils.keyUp(keyCode, 0)
            Thread.sleep(DIGIT_GAP_MS)
        }
        // 部分 ROM 会自动提交；补 ENTER 兼容需确认的 PIN
        InputControlUtils.keyDown(KeyEvent.KEYCODE_ENTER, 0)
        InputControlUtils.keyUp(KeyEvent.KEYCODE_ENTER, 0)
        Ln.i("$TAG: injection done in ${SystemClock.elapsedRealtime() - injectStartMs}ms")

        val pollStartMs = SystemClock.elapsedRealtime()
        return if (pollUntil(KEYGUARD_GONE_TIMEOUT_MS) { wm.isKeyguardLocked == false }) {
            Ln.i("$TAG: unlocked (PIN accepted) after ${SystemClock.elapsedRealtime() - pollStartMs}ms")
            WakeUnlockResult.OK
        } else {
            // 不重试，避免连续输错触发系统锁定
            Ln.w(
                "$TAG: still locked ${SystemClock.elapsedRealtime() - pollStartMs}ms after PIN" +
                        " injection — wrong PIN, or bouncer was not ready and swallowed the keys"
            )
            WakeUnlockResult.CREDENTIAL_REJECTED
        }
    }

    /**
     * 亮屏并回放录制的解锁手势
     * @param gestureJson 空串表示未录制
     */
    fun unlockWithGesture(gestureJson: String): Int {
        val gesture = UnlockGesture.parseOrNull(gestureJson) { Ln.w("$TAG: $it") }
        if (gesture == null || gesture.steps.isEmpty()) {
            Ln.w("$TAG: no usable gesture recorded")
            return WakeUnlockResult.GESTURE_EMPTY
        }

        val pm = ServiceManager.getPowerManager()
        val wm = ServiceManager.getWindowManager()

        val wake = wakePanel(pm) ?: return WakeUnlockResult.WAKE_FAILED
        keyguardResult(wm)?.let { return it }

        fun stableScreen(settle: Long) = awaitStableScreenGeometry(
            read = { ScreenGeometry.current() },
            now = { SystemClock.uptimeMillis() },
            sleep = { Thread.sleep(it) },
            settleMs = settle,
        )
        var observed = stableScreen(gestureSettleMs(wake.costMs, wake.cold))
        beforeInput(pm, wm) {
            observed = stableScreen(COLD_GESTURE_SETTLE_MS)
            null
        }?.let { return it }
        val screen = observed ?: return WakeUnlockResult.GESTURE_SCREEN_MISMATCH
        if (screen.rotation != gesture.rotation || screen.width != gesture.screenWidth || screen.height != gesture.screenHeight) {
            Ln.w("$TAG: lock screen geometry differs from recording; record again")
            return WakeUnlockResult.GESTURE_SCREEN_MISMATCH
        }

        val actions = UnlockGestureReplay.timeline(gesture, screen.width, screen.height)
        Ln.i("$TAG: replaying ${gesture.steps.size} steps / ${actions.size} actions")
        val stats = UnlockGestureReplay.execute(actions) {
            ServiceManager.getPowerManager().userActivity(0)
        }
        if (!stats.allAccepted) Ln.w("$TAG: gesture input incomplete: $stats")

        return if (pollUntil(KEYGUARD_GONE_TIMEOUT_MS) { wm.isKeyguardLocked == false }) {
            Ln.i("$TAG: unlocked (gesture accepted)")
            WakeUnlockResult.OK
        } else {
            // 与 PIN 一致：不重试，避免连错触发系统锁定
            Ln.w("$TAG: still locked after gesture replay — 轨迹失效，或 keyguard 忽略注入事件")
            WakeUnlockResult.CREDENTIAL_REJECTED
        }
    }

    /** 只亮屏，不碰 keyguard；录制手势时用，和回放走同一条唤醒路径 */
    fun wakeScreen(): Boolean = lightPanel(ServiceManager.getPowerManager())

    private fun ensureScreenOn(pm: PowerManager): Boolean =
        ScreenPowerAttempts.run(
            actions = ScreenPowerAttempts.wakeActions,
            alreadyDone = { pm.isScreenOn(0) },
            perform = { action ->
                when (action) {
                    WakeAction.BINDER -> {
                        if (!pm.wakeUp()) {
                            Ln.w("$TAG: wakeUp() invoke failed, polling then falling back to keys")
                        }
                    }

                    WakeAction.KEY_WAKEUP -> {
                        Ln.w("$TAG: injecting KEYCODE_WAKEUP")
                        injectKey(KeyEvent.KEYCODE_WAKEUP)
                    }

                    WakeAction.KEY_POWER -> if (!pm.isScreenOn(0)) {
                        Ln.w("$TAG: injecting KEYCODE_POWER")
                        injectKey(KeyEvent.KEYCODE_POWER)
                    }
                }
            },
            pollAfter = { action ->
                val timeout = if (action == WakeAction.BINDER) {
                    SCREEN_ON_TIMEOUT_MS
                } else {
                    KEY_WAKE_TIMEOUT_MS
                }
                val on = pollUntil(timeout) { pm.isScreenOn(0) }
                if (!on) Ln.w("$TAG: screen still off after $action")
                on
            },
        )

    private fun ensureScreenOff(pm: PowerManager): Boolean =
        ScreenPowerAttempts.run(
            actions = ScreenPowerAttempts.sleepActions,
            alreadyDone = { !pm.isScreenOn(0) },
            perform = { action ->
                when (action) {
                    SleepAction.BINDER -> {
                        if (!pm.goToSleep()) {
                            Ln.w("$TAG: goToSleep() invoke failed, polling then falling back to keys")
                        }
                    }

                    SleepAction.KEY_SLEEP -> {
                        Ln.w("$TAG: injecting KEYCODE_SLEEP")
                        injectKey(KeyEvent.KEYCODE_SLEEP)
                    }

                    SleepAction.KEY_POWER -> if (pm.isScreenOn(0)) {
                        Ln.w("$TAG: injecting KEYCODE_POWER")
                        injectKey(KeyEvent.KEYCODE_POWER)
                    }
                }
            },
            pollAfter = { action ->
                val timeout = if (action == SleepAction.BINDER) {
                    SCREEN_OFF_TIMEOUT_MS
                } else {
                    KEY_WAKE_TIMEOUT_MS
                }
                val off = pollUntil(timeout) { !pm.isScreenOn(0) }
                if (!off) Ln.w("$TAG: screen still on after $action")
                off
            },
        )

    private fun injectKey(keyCode: Int) {
        InputControlUtils.keyDown(keyCode, 0)
        InputControlUtils.keyUp(keyCode, 0)
    }

}
