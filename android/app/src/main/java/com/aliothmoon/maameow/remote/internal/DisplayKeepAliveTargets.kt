package com.aliothmoon.maameow.remote.internal

/** 物理屏只在假熄屏期间保活。独立虚拟屏平时仍接收用户活动。 */
internal class DisplayKeepAliveTargets(
    private val sdk: Int,
    private val acquire: (Int) -> AutoCloseable,
    private val reportFailure: (Throwable) -> Unit,
) {
    private var physical = -1
    private var virtual = -1
    private var independent = false
    private var ticksUntilCheck = 0
    private var asleepReported = false
    @get:Synchronized var lockedDisplay = -1
        private set
    private var wakeLock: AutoCloseable? = null

    @Synchronized fun physical(id: Int) {
        if (physical != id) resetCheck()
        physical = id
        updateLock()
    }

    @Synchronized fun virtual(id: Int, independent: Boolean) {
        if (virtual != id || this.independent != independent) resetCheck()
        virtual = id
        this.independent = independent
        updateLock()
    }

    @Synchronized fun clear() {
        resetCheck()
        physical = -1
        virtual = -1
        updateLock()
    }

    // Android 12 起可按显示器编号请求唤醒锁。共用显示组时，退出假熄屏必须一并释放。
    private fun fakeScreenTarget() = if (sdk >= 31 && physical == 0 && virtual > 0) virtual else -1

    private fun updateLock() {
        val target = fakeScreenTarget()
        if (target == lockedDisplay) return
        try {
            wakeLock?.let { lock ->
                try {
                    lock.close()
                } catch (failure: Exception) {
                    // 退出假熄屏后可能不再有保活任务，立即用原令牌再释放一次。
                    reportFailure(failure)
                    lock.close()
                }
            }
            wakeLock = null
            lockedDisplay = -1
            if (target > 0) {
                wakeLock = acquire(target)
                lockedDisplay = target
            }
        } catch (failure: Exception) {
            // 厂商系统拒绝唤醒锁时，仍保留原有的用户活动和自动熄屏设置。
            reportFailure(failure)
        }
    }

    private fun resetCheck() {
        ticksUntilCheck = 0
        asleepReported = false
    }

    // 复用 4 秒一次的用户活动任务。只有确认恢复交互或切换显示器后，才处理下一次休眠。
    @Synchronized fun checkSleep(interactive: (Int) -> Boolean?, onSleep: (Int) -> Unit) {
        if (sdk < 34 || !independent || fakeScreenTarget() <= 0) return
        if (ticksUntilCheck > 0) {
            ticksUntilCheck--
            return
        }
        ticksUntilCheck = 2
        when (interactive(virtual)) {
            true -> asleepReported = false
            false -> if (!asleepReported) {
                asleepReported = true
                onSleep(virtual)
            }
            null -> Unit
        }
    }

    @Synchronized fun snapshot(): List<Int> = buildList {
        if (physical >= 0) add(physical)
        if (virtual > 0 && virtual != physical && (fakeScreenTarget() > 0 || (sdk >= 33 && independent))) {
            add(virtual)
        }
    }
}
