package com.aliothmoon.maameow.mower

import android.app.ActivityManager
import android.os.Build
import com.aliothmoon.maameow.third.FakeContext

/** 仅取上次确认游戏存活之后的主进程记录，不将系统原始描述写入通知。 */
internal object GameExitDiagnostics {
    fun query(pkg: String, since: Long): String {
        if (Build.VERSION.SDK_INT < 30 || since <= 0) return ""
        return runCatching {
            val exit = FakeContext.get().getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(pkg, 0, 12)
                .filter { it.processName == pkg && it.timestamp >= since }
                .maxByOrNull { it.timestamp } ?: return ""
            explain(exit.reason, exit.status)
        }.getOrDefault("")
    }

    fun explain(reason: Int, status: Int) = when (reason) {
        1 -> "游戏自行退出"
        2 -> if (status == 9) "游戏收到强制终止信号，可能与后台限制有关" else "游戏因信号 $status 退出"
        3 -> "系统因内存不足关闭游戏，请减少后台应用"
        4, 5, 7 -> "游戏崩溃或初始化失败"
        6 -> "游戏无响应"
        9, 14 -> "系统因资源或冻结策略终止游戏，请检查后台运行设置"
        10 -> "游戏被强制停止"
        8, 15, 16 -> "游戏权限、安装状态或版本发生变化"
        else -> "系统记录的游戏退出原因码为 $reason"
    }
}
