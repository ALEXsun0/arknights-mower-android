package com.aliothmoon.maameow.mower

import java.util.concurrent.TimeUnit

/** Honor/Huawei read touch_disable_mode as the panel lights. Restore even on a failed wake. */
internal class ProximityGuard(
    private val journal: RecoveryJournal,
    private val read: (Int) -> String = { command(it, "get") },
    private val write: (Int, String) -> Unit = { user, value ->
        if (value == "null") command(user, "delete") else command(user, "put", value)
    },
    private val warn: (String) -> Unit = { android.util.Log.w("Mower", it) },
) {
    companion object {
        private fun command(user: Int, operation: String, vararg value: String): String {
            require(user >= 0)
            val process = ProcessBuilder("/system/bin/settings", "--user", user.toString(),
                operation, "system", "touch_disable_mode", *value).redirectErrorStream(true).start()
            try {
                check(process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0)
                return process.inputStream.bufferedReader().use { it.readText().trim() }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    @Synchronized fun recover(): Boolean = runCatching {
        val (user, original) = journal.proximity() ?: return true
        when (read(user)) {
            "0" -> {
                write(user, original)
                check(read(user) == original)
            }
            "1", "null" -> Unit // The system or the user already changed it.
            else -> error("防误触状态未知")
        }
        journal.saveProximity(null)
        true
    }.getOrElse {
        warn("未能恢复防误触设置，已保留恢复记录")
        false
    }

    @Synchronized fun <T> duringWake(enabled: Boolean, user: Int, wake: () -> T): T {
        if (!enabled || user < 0 || !recover()) return wake()
        val original = runCatching { read(user) }.getOrNull()
        if (original != "1" && original != "null") return wake()
        if (runCatching { journal.saveProximity(user to original) }.isFailure) {
            warn("无法保存防误触设置，跳过临时调整")
            return wake()
        }
        try {
            val changed = runCatching {
                write(user, "0")
                read(user) == "0"
            }.getOrDefault(false)
            if (!changed) warn("系统未确认防误触设置，沿用原唤醒流程")
            return wake()
        } finally {
            recover()
        }
    }
}
